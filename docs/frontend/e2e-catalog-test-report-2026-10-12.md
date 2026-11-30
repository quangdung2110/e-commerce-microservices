# Catalog live E2E report — 2026-10-12

Environment: existing local runtime, frontend at `http://localhost:3000`, Gateway at `http://localhost:8088`; Product and Promotion were already warmed. All PASS evidence below came from browser UI flows. Admin role was confirmed in the account menu; credentials and account identifier are omitted.

No source, service, or design files were changed. No rebuild, deploy, SQL mutation, fake event, logout, or cleanup was performed. Existing dirty worktree changes were preserved.

| Branch | Result | Findings |
|---|---|---|
| CAT01 list/filter/reload | PASS | Unfiltered page showed 20 rows, page 2 showed 10; next/previous navigation worked. Keyboard selection of Status=Draft changed the URL to `?status=DRAFT`; adding Category=Điện thoại changed it to `?status=DRAFT&category_id=01a0eb4f-696d-779a-8131-d0070ecf00bb`. The rendered table contained only Điện thoại Terra Lite (Nháp). Reload retained the query, selected filters, and matching row. |
| CAT02 Admin create + reload | PASS | Created a phone-category product with one active SKU and positive base price. Reopened detail and reloaded; product remained Nháp and the SKU remained Đang bán at 123.456 ₫. Product ID: `01a12fd0-106c-7261-8225-e7270d0d9ab2`; SKU ID: `01a12fd0-107e-7b71-a879-7d9d2edf862f`. |
| CAT02 buyer search | PASS | Storefront search for the fixture slug returned `0 sản phẩm phù hợp` and `Chưa có kết quả phù hợp`; no fixture card or product details were shown. |
| CAT02 direct PDP | PASS after UI retry; transient timeout recorded | Initial UI load returned the generic unavailable fallback (trace b0fd7cc180100e3c56e2bf19d6760a91); a later UI load also timed out (trace d72bd5ce222fe24f62b4e77cddb2fb62). The visible retry button then rendered the not-found page. No fixture details were exposed. Parent confirmed real BFF→Product timeouts with a configured 400 ms deadline; no frontend catch-all misclassification was found. The deeper cause of the latency was not established. |
| CAT03 required fields and slug format | PASS (browser validation) | Missing SKU, missing category, and a slug containing spaces each triggered native browser validation and stopped submission. No product was created by these attempts; no backend validation request was observed for these cases. |
| CAT03 duplicate slug and SKU | PASS | Existing slug was rejected with “Slug này đã được dùng. Vui lòng chọn slug khác.” Existing seed SKU `TL-64` was rejected with “Mã SKU đã được dùng. Vui lòng chọn mã khác.” Both requests stayed on the create form and created no product. Seed product reference for the duplicate SKU: `01a0eb4f-6ea7-75a4-aed9-072168a610d3`. |
| CAT03 non-leaf category | BLOCKED / not exercised | The create form exposed only leaf categories, so the UI offered no way to submit a non-leaf category without bypassing the tested UI path. |

The created QA fixture is intentionally left in place:

- Name: `QA-E2E-CAT-20261012 Product`
- Slug: `qa-e2e-cat-20261012-product`
- Product ID: `01a12fd0-106c-7261-8225-e7270d0d9ab2`
- SKU: `QA-E2E-CAT-20261012-SKU-01`
- SKU ID: `01a12fd0-107e-7b71-a879-7d9d2edf862f`
- State: product Nháp; SKU Đang bán; base price 123.456 ₫

No other fixture was changed or deleted. No request/correlation ID was surfaced in the catalog list or duplicate-validation UI. The two transient PDP fallback traces above are recorded for the initial timeout behavior; the subsequent UI retry rendered not-found.
