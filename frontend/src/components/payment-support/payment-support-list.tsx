"use client";

import Link from "next/link";
import { ChevronRight, LifeBuoy, Plus } from "lucide-react";
import { useState, type FormEvent } from "react";

import { PageHeader } from "@/components/admin/page-header";
import { CATEGORY_LABELS, PaymentSupportStatusBadge, STATUS_LABELS } from "@/components/payment-support/payment-support-labels";
import { Alert } from "@/components/ui/alert";
import { Button, buttonVariants } from "@/components/ui/button";
import { EmptyState } from "@/components/ui/empty-state";
import { ErrorState } from "@/components/ui/error-state";
import { Input } from "@/components/ui/input";
import { NativeSelect } from "@/components/ui/native-select";
import { Skeleton } from "@/components/ui/skeleton";
import { usePaymentSupportTickets } from "@/hooks/use-payment-support";
import type {
  PaymentSupportAudience,
  PaymentSupportCategory,
  PaymentSupportFilters,
  PaymentSupportStatus,
} from "@/lib/api/payment-support";
import { formatDateTime } from "@/lib/format";
import { cn } from "@/lib/utils";

export function PaymentSupportList({ audience }: { audience: PaymentSupportAudience }) {
  const admin = audience === "admin";
  const [filters, setFilters] = useState<PaymentSupportFilters>({});
  const [filterError, setFilterError] = useState("");
  const query = usePaymentSupportTickets(audience, filters);
  const items = query.data?.pages.flatMap((page) => page.items) ?? [];
  const base = admin ? "/admin/payment-support" : "/payment-support";

  function applyFilters(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    const form = new FormData(event.currentTarget);
    const orderId = String(form.get("order_id") ?? "").trim();
    if (orderId && (!/^[1-9][0-9]{0,18}$/.test(orderId) || BigInt(orderId) > BigInt("9223372036854775807"))) {
      setFilterError("ID đơn hàng phải là số nguyên dương hợp lệ.");
      return;
    }
    setFilterError("");
    setFilters({
      order_id: orderId || undefined,
      category: (form.get("category") || undefined) as PaymentSupportCategory | undefined,
      status: (form.get("status") || undefined) as PaymentSupportStatus | undefined,
    });
  }

  return (
    <section className="space-y-6">
      <PageHeader
        title={admin ? "Hỗ trợ thanh toán" : "Yêu cầu hỗ trợ thanh toán"}
        description={admin
          ? "Xem và phản hồi các vấn đề thanh toán do khách hàng báo."
          : "Theo dõi trạng thái và trao đổi với đội ngũ hỗ trợ."}
        action={admin ? undefined : (
          <Link href="/payment-support/new" className={cn(buttonVariants({ variant: "clay" }))}>
            <Plus aria-hidden /> Báo bị trừ tiền nhưng chưa có đơn
          </Link>
        )}
      />

      <form onSubmit={applyFilters} className="space-y-3 rounded-xl border border-border bg-surface-2 p-4">
        <div className={cn("grid items-end gap-3", admin ? "sm:grid-cols-2 xl:grid-cols-[1fr_1fr_1fr_auto]" : "sm:grid-cols-[minmax(12rem,16rem)_auto] sm:justify-start")}>
          <div className="space-y-1.5">
            <label className="text-[14px] font-medium" htmlFor="support-filter-status">Trạng thái</label>
            <NativeSelect id="support-filter-status" name="status">
              <option value="">Tất cả trạng thái</option>
              {Object.entries(STATUS_LABELS).map(([key, label]) => <option key={key} value={key}>{label}</option>)}
            </NativeSelect>
          </div>
          {admin ? (
            <>
              <div className="space-y-1.5">
                <label className="text-[14px] font-medium" htmlFor="support-filter-category">Vấn đề</label>
                <NativeSelect id="support-filter-category" name="category">
                  <option value="">Tất cả vấn đề</option>
                  {Object.entries(CATEGORY_LABELS).map(([key, label]) => <option key={key} value={key}>{label}</option>)}
                </NativeSelect>
              </div>
              <div className="space-y-1.5">
                <label className="text-[14px] font-medium" htmlFor="support-filter-order">ID đơn hàng</label>
                <Input id="support-filter-order" name="order_id" inputMode="numeric" maxLength={19}
                  aria-invalid={Boolean(filterError)} aria-describedby={filterError ? "support-filter-error" : undefined} />
              </div>
            </>
          ) : null}
          <Button type="submit" variant="outline">Lọc yêu cầu</Button>
        </div>
        {filterError ? <Alert id="support-filter-error" variant="danger">{filterError}</Alert> : null}
      </form>

      {query.isError ? (
        <ErrorState error={query.error} onRetry={() => void (query.isFetchNextPageError ? query.fetchNextPage() : query.refetch())} />
      ) : null}
      {query.isPending ? (
        <div className="space-y-3" aria-busy="true" aria-label="Đang tải yêu cầu">
          <Skeleton className="h-24 rounded-xl" />
          <Skeleton className="h-24 rounded-xl" />
        </div>
      ) : items.length ? (
        <ul className="divide-y divide-border overflow-hidden rounded-xl border border-border bg-surface-overlay">
          {items.map((ticket) => (
            <li key={ticket.ticket_id}>
              <Link
                href={`${base}/${ticket.ticket_id}`}
                className="focus-ring flex items-center gap-4 px-4 py-4 hover:bg-surface-2 sm:px-5"
              >
                <div className="min-w-0 flex-1 space-y-1.5">
                  <div className="flex flex-wrap items-center gap-2">
                    <span className="font-medium">{CATEGORY_LABELS[ticket.category]}</span>
                    <PaymentSupportStatusBadge status={ticket.status} />
                  </div>
                  <div className="flex flex-wrap gap-x-4 gap-y-1 text-caption text-muted-foreground">
                    <span>{ticket.order_id ? `Đơn #${ticket.order_id}` : "Chưa liên kết đơn hàng"}</span>
                    <time dateTime={ticket.updated_at}>Cập nhật {formatDateTime(ticket.updated_at)}</time>
                    {admin ? <span className="break-all">Khách hàng {ticket.buyer_id}</span> : null}
                  </div>
                </div>
                <ChevronRight className="size-4 shrink-0 text-muted-foreground" aria-hidden />
              </Link>
            </li>
          ))}
        </ul>
      ) : query.isSuccess ? (
        <EmptyState icon={LifeBuoy} title="Không có yêu cầu phù hợp"
          description={admin ? "Thử thay đổi bộ lọc để xem các yêu cầu khác." : "Bạn có thể báo vấn đề từ trang chi tiết đơn hàng hoặc dùng mẫu ở trên nếu chưa thấy đơn."}
          action={admin ? undefined : <Link href="/orders" className={cn(buttonVariants({ variant: "outline" }))}>Xem đơn hàng</Link>} />
      ) : null}
      {query.hasNextPage ? (
        <Button variant="outline" disabled={query.isFetching} onClick={() => void query.fetchNextPage()}>
          {query.isFetchingNextPage ? "Đang tải…" : "Tải thêm yêu cầu"}
        </Button>
      ) : null}
    </section>
  );
}
