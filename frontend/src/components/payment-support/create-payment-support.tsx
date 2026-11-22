"use client";

import Link from "next/link";
import { useRouter } from "next/navigation";
import { ArrowLeft } from "lucide-react";
import { useState, type FormEvent } from "react";

import { CATEGORY_LABELS } from "@/components/payment-support/payment-support-labels";
import { Alert } from "@/components/ui/alert";
import { Button } from "@/components/ui/button";
import { Card, CardContent } from "@/components/ui/card";
import { ErrorState } from "@/components/ui/error-state";
import { NativeSelect } from "@/components/ui/native-select";
import { Skeleton } from "@/components/ui/skeleton";
import { Textarea } from "@/components/ui/textarea";
import { useOrder } from "@/hooks/use-orders";
import { useCreatePaymentSupportTicket } from "@/hooks/use-payment-support";
import { isCommandOutcomeUnknown } from "@/lib/admin-command";
import type { PaymentSupportCategory } from "@/lib/api/payment-support";

export function OrderPaymentSupportForm({ orderId }: { orderId: string }) {
  const order = useOrder(orderId);
  if (order.isPending) return <Skeleton className="h-72" aria-busy="true" aria-label="Đang tải đơn hàng" />;
  if (!order.data) return <ErrorState error={order.error} onRetry={() => void order.refetch()} />;
  return <CreatePaymentSupport orderId={order.data.order_id} />;
}

export function CreatePaymentSupport({ orderId }: { orderId?: string }) {
  const router = useRouter();
  const create = useCreatePaymentSupportTicket();
  const [category, setCategory] = useState<PaymentSupportCategory | "">(orderId ? "" : "CHARGED_NO_ORDER");
  const [description, setDescription] = useState("");
  const uncertain = create.isError && isCommandOutcomeUnknown(create.error);
  const locked = create.isPending || uncertain;

  function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (!category || !description.trim() || create.isPending || create.isRetryDelayed) return;
    create.mutate(
      { category, description: description.trim(), order_id: orderId },
      { onSuccess: ({ ticket_id }) => router.push(`/payment-support/${ticket_id}`) },
    );
  }

  return (
    <div className="space-y-6">
      <Link className="focus-ring inline-flex min-h-11 items-center gap-2 rounded-lg text-[14px] text-muted-foreground hover:text-foreground"
        href={orderId ? `/orders/${orderId}` : "/payment-support"}>
        <ArrowLeft className="size-4" aria-hidden />{orderId ? "Chi tiết đơn hàng" : "Yêu cầu hỗ trợ"}
      </Link>
      <header className="space-y-2">
        <h1 className="font-serif text-headline-2 font-normal">Báo vấn đề thanh toán</h1>
        <p className="text-[15px] text-muted-foreground">
          {orderId ? `Đơn #${orderId}` : CATEGORY_LABELS.CHARGED_NO_ORDER}
        </p>
      </header>
      <Card>
        <CardContent>
          <form onSubmit={submit} className="space-y-5 pt-3">
            {orderId ? (
              <div className="space-y-2">
                <label className="text-[14px] font-medium" htmlFor="support-category">Vấn đề gặp phải</label>
                <NativeSelect id="support-category" value={category} disabled={locked} required
                  onChange={(event) => setCategory(event.target.value as PaymentSupportCategory | "")}>
                  <option value="" disabled>Chọn vấn đề</option>
                  {Object.entries(CATEGORY_LABELS).map(([key, label]) => <option key={key} value={key}>{label}</option>)}
                </NativeSelect>
              </div>
            ) : null}
            <div className="space-y-2">
              <label className="text-[14px] font-medium" htmlFor="support-description">Mô tả vấn đề</label>
              <Textarea id="support-description" value={description} onChange={(event) => setDescription(event.target.value)}
                maxLength={2000} required disabled={locked} aria-describedby="support-description-help" />
              <p id="support-description-help" className="text-caption text-muted-foreground">
                Ghi thời điểm, số tiền và điều bạn thấy khi thanh toán. Hãy giữ riêng số thẻ, mã CVV và OTP.
              </p>
            </div>
            {create.isError ? <ErrorState error={create.error}
              message={uncertain ? "Chưa nhận được xác nhận. Hãy gửi lại yêu cầu này để kiểm tra kết quả." : undefined} /> : null}
            {create.isRetryDelayed ? <Alert>Thử lại sau {create.retryDelaySeconds} giây.</Alert> : null}
            <div className="flex flex-wrap items-center gap-4">
              <Button type="submit" variant="clay" disabled={!category || !description.trim() || create.isPending || create.isRetryDelayed || create.isSuccess}>
                {create.isPending ? "Đang gửi…" : uncertain ? "Gửi lại yêu cầu" : "Gửi yêu cầu"}
              </Button>
              <Link href="/payment-support" className="focus-ring rounded text-[14px] text-muted-foreground underline underline-offset-4">
                Xem yêu cầu đã gửi
              </Link>
            </div>
          </form>
        </CardContent>
      </Card>
    </div>
  );
}
