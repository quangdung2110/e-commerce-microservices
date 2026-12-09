package com.platform.productservice.service;

import com.platform.productservice.common.DomainException;
import com.platform.productservice.common.ErrorCode;
import com.platform.productservice.domain.entity.ProductEntity;
import com.platform.productservice.domain.entity.ProductMediaEntity;
import com.platform.productservice.domain.entity.SkuEntity;
import com.platform.productservice.domain.enums.ProductStatus;
import com.platform.productservice.domain.enums.SkuStatus;
import com.platform.productservice.infrastructure.persistence.ProductMediaRepository;
import com.platform.productservice.infrastructure.persistence.ProductRepository;
import com.platform.productservice.infrastructure.persistence.SkuRepository;
import com.platform.productservice.service.support.BuyerDetailAssembler;
import com.platform.productservice.service.support.CatalogAssembler;
import com.platform.productservice.service.support.CursorCodec;
import com.platform.productservice.web.dto.BuyerDtos;
import com.platform.productservice.web.dto.ProductDtos;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Read path quản trị. Đây không phải API browse/search cho shopper: Search sở
 * hữu năng lực đó và dựng read model từ catalog event.
 *
 * <p>Ngoại lệ duy nhất là {@link #getBuyerDetail(String)}, point-read catalog
 * cho Product Detail BFF; nó vẫn không phải browse API và không trả tồn kho.
 * Uses a short-TTL L1 cache (5s) outside {@code @Transactional} so hot PDP bursts
 * never acquire a JDBC connection on cache hits.
 */
@Service
@RequiredArgsConstructor
public class ProductQueryService {

    private static final long BUYER_DETAIL_TTL_NANOS = Duration.ofSeconds(5).toNanos();
    private static final int MAX_BUYER_CACHE_ENTRIES = 2048;

    private final ProductRepository productRepository;
    private final SkuRepository skuRepository;
    private final ProductMediaRepository mediaRepository;
    private final CatalogAssembler assembler;
    private final BuyerDetailAssembler buyerAssembler;
    private final CursorCodec cursorCodec;
    private final TransactionTemplate transactionTemplate;

    private record CachedBuyerDetail(BuyerDtos.BuyerProductDetail value, long expiresAtNanos) {
    }

    private final ConcurrentHashMap<String, CachedBuyerDetail> buyerDetailCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CompletableFuture<BuyerDtos.BuyerProductDetail>> buyerInFlight =
            new ConcurrentHashMap<>();

    public void evictBuyerDetailCache() {
        buyerDetailCache.clear();
    }

    @Transactional(readOnly = true)
    public ProductDtos.ProductPageResponse list(UUID categoryId,
                                                ProductStatus status,
                                                String cursor,
                                                int limit) {
        UUID after = cursor == null ? null : cursorCodec.decodeId(cursor);
        List<ProductEntity> products = productRepository.findPage(
                categoryId == null ? null : categoryId.toString(),
                status == null ? null : status.name(),
                after == null ? null : after.toString(),
                limit);

        String nextCursor = products.size() < limit
                ? null
                : cursorCodec.encodeId(products.get(products.size() - 1).getProductId());
        return new ProductDtos.ProductPageResponse(
                products.stream().map(assembler::toProductSummary).toList(), nextCursor);
    }

    @Transactional(readOnly = true)
    public ProductDtos.ProductResponse get(UUID productId) {
        ProductEntity product = productRepository.findById(productId)
                .orElseThrow(() -> DomainException.of(ErrorCode.PRODUCT_NOT_FOUND,
                        "Product " + productId + " does not exist"));
        List<SkuEntity> skus = skuRepository.findByProductIdOrderBySkuCodeAsc(productId);
        List<ProductMediaEntity> media =
                mediaRepository.findByProductIdOrderBySortOrderAscMediaIdAsc(productId);
        return assembler.toProduct(product, skus, media);
    }

    /**
     * Buyer-read theo slug cho Product Detail BFF (ADR-015, ADR-018, WF-PRODUCT-007).
     * Uses 5s L1 cache + singleflight coalescing so concurrent requests for a cold slug
     * share one DB read instead of stampeding PostgreSQL.
     */
    public BuyerDtos.BuyerProductDetail getBuyerDetail(String slug) {
        long now = System.nanoTime();
        CachedBuyerDetail cached = buyerDetailCache.get(slug);
        if (cached != null && now < cached.expiresAtNanos()) {
            return cached.value();
        }
        CompletableFuture<BuyerDtos.BuyerProductDetail> mine = new CompletableFuture<>();
        CompletableFuture<BuyerDtos.BuyerProductDetail> existing = buyerInFlight.putIfAbsent(slug, mine);
        if (existing != null) {
            try {
                return existing.join();
            } catch (CompletionException e) {
                if (e.getCause() instanceof RuntimeException re) {
                    throw re;
                }
                throw e;
            }
        }
        try {
            BuyerDtos.BuyerProductDetail loaded = transactionTemplate.execute(status -> {
                status.setRollbackOnly();
                return loadBuyerDetail(slug);
            });
            if (loaded != null) {
                if (buyerDetailCache.size() >= MAX_BUYER_CACHE_ENTRIES) {
                    buyerDetailCache.clear();
                }
                buyerDetailCache.put(slug, new CachedBuyerDetail(loaded, System.nanoTime() + BUYER_DETAIL_TTL_NANOS));
            }
            mine.complete(loaded);
            return loaded;
        } catch (Throwable t) {
            mine.completeExceptionally(t);
            throw t;
        } finally {
            buyerInFlight.remove(slug, mine);
        }
    }

    private BuyerDtos.BuyerProductDetail loadBuyerDetail(String slug) {
        ProductEntity product = productRepository.findBySlug(slug)
                .filter(candidate -> candidate.getStatus() == ProductStatus.ACTIVE)
                .orElseThrow(() -> DomainException.of(ErrorCode.PRODUCT_NOT_FOUND,
                        "No catalog-active product is published at slug " + slug));

        List<SkuEntity> saleableSkus =
                skuRepository.findByProductIdOrderBySkuCodeAsc(product.getProductId()).stream()
                        .filter(sku -> sku.getStatus() == SkuStatus.ACTIVE)
                        .toList();
        if (saleableSkus.isEmpty()) {
            throw DomainException.of(ErrorCode.PRODUCT_NOT_FOUND,
                    "No catalog-active product is published at slug " + slug);
        }

        UUID productId = product.getProductId();
        // findBuyerGallery already includes the top product-level and per-SKU images ordered by
        // (sort_order, media_id), eliminating a redundant second window-function scan on product_media.
        List<ProductMediaEntity> gallery = mediaRepository.findBuyerGallery(productId,
                BuyerDetailAssembler.PRODUCT_MEDIA_LIMIT, BuyerDetailAssembler.SKU_MEDIA_LIMIT);
        return buyerAssembler.toBuyerDetail(product, saleableSkus, gallery, gallery);
    }
}
