"use client";

import Link from "next/link";
import { ArrowLeft, RotateCw } from "lucide-react";
import { useState, type FormEvent } from "react";

import { PageHeader } from "@/components/admin/page-header";
import { CATEGORY_LABELS, PaymentSupportStatusBadge, STATUS_LABELS } from "@/components/payment-support/payment-support-labels";
import { Alert } from "@/components/ui/alert";
import { Button } from "@/components/ui/button";
import { Card, CardContent, CardHeader, CardTitle } from "@/components/ui/card";
import { ErrorState } from "@/components/ui/error-state";
import { NativeSelect } from "@/components/ui/native-select";
import { Skeleton } from "@/components/ui/skeleton";
import { Textarea } from "@/components/ui/textarea";
import { usePaymentSupportTicket, useUpdatePaymentSupportTicket } from "@/hooks/use-payment-support";
import { isCommandOutcomeUnknown } from "@/lib/admin-command";
import type { PaymentSupportAudience, PaymentSupportStatus, PaymentSupportTicket } from "@/lib/api/payment-support";
import { problemCode, problemStatus } from "@/lib/api/problem";
import { formatDateTime } from "@/lib/format";

export function PaymentSupportDetail({ audience, ticketId }: { audience: PaymentSupportAudience; ticketId: string }) {
  const query = usePaymentSupportTicket(audience, ticketId);
  const admin = audience === "admin";
  const result = query.data;
  const ticket = result?.ticket;

  return (
    <section className="space-y-6">
      <Link href={admin ? "/admin/payment-support" : "/payment-support"}
        className="focus-ring inline-flex min-h-11 items-center gap-2 rounded-lg text-[14px] text-muted-foreground hover:text-foreground">
        <ArrowLeft className="size-4" aria-hidden />Tất cả yêu cầu
      </Link>
      {query.isPending ? <Skeleton className="h-72 rounded-xl" aria-busy="true" aria-label="Đang tải yêu cầu" /> : null}
      {query.isError ? <ErrorState error={query.error}
        message={problemStatus(query.error) === 404 ? "Không tìm thấy yêu cầu hỗ trợ." : undefined}
        onRetry={problemStatus(query.error) === 404 ? undefined : () => void query.refetch()} /> : null}
      {result && ticket ? (
        <>
          <PageHeader title={CATEGORY_LABELS[ticket.category]}
            action={<div className="flex flex-wrap items-center gap-3">
              <PaymentSupportStatusBadge status={ticket.status} />
              <Button variant="outline" disabled={query.isFetching} onClick={() => void query.refetch()}>
                <RotateCw aria-hidden className={query.isFetching ? "animate-spin" : undefined} />Tải lại trao đổi
              </Button>
            </div>} />
          <div className="grid gap-5 xl:grid-cols-[minmax(0,2fr)_minmax(0,1fr)]">
            <div className="space-y-5">
              <Card>
                <CardHeader><CardTitle>Trao đổi</CardTitle></CardHeader>
                <CardContent>
                  <ol className="divide-y divide-border">
                    <li className="space-y-2 pb-4">
                      <ConversationAuthor label={admin ? "Khách hàng" : "Bạn"} dateTime={ticket.created_at} />
                      <p className="whitespace-pre-wrap wrap-anywhere text-[15px]">{result.description}</p>
                    </li>
                    {result.updates.map((update) => (
                      <li key={update.version} className="space-y-2 py-4 last:pb-0">
                        <ConversationAuthor label={update.author === "ADMIN" ? "Đội ngũ hỗ trợ" : admin ? "Khách hàng" : "Bạn"}
                          dateTime={update.created_at} />
                        {update.message ? <p className="whitespace-pre-wrap wrap-anywhere text-[15px]">{update.message}</p> : null}
                        {update.previous_status !== update.status ? <p className="flex flex-wrap items-center gap-2 text-caption text-muted-foreground">
                          Đổi trạng thái thành <PaymentSupportStatusBadge status={update.status} />
                        </p> : null}
                      </li>
                    ))}
                  </ol>
                </CardContent>
              </Card>
              <ConversationForm key={ticketId} audience={audience} result={result} refresh={() => void query.refetch()} />
            </div>
            <Card className="self-start">
              <CardHeader><CardTitle>Thông tin yêu cầu</CardTitle></CardHeader>
              <CardContent>
                <dl className="space-y-4 text-[14px]">
                  <div className="space-y-1">
                    <dt className="text-muted-foreground">Đơn hàng</dt>
                    <dd>{ticket.order_id ? (
                      <Link href={`${admin ? "/admin" : ""}/orders/${ticket.order_id}`}
                        className="focus-ring rounded font-medium text-clay-strong underline underline-offset-4">#{ticket.order_id}</Link>
                    ) : "Chưa liên kết đơn hàng"}</dd>
                    {admin && ticket.order_code ? <dd className="break-all font-mono text-caption">{ticket.order_code}</dd> : null}
                  </div>
                  <div className="space-y-1"><dt className="text-muted-foreground">Mã yêu cầu</dt><dd className="break-all font-mono text-caption">{ticket.ticket_id}</dd></div>
                  {admin ? <>
                    <div className="space-y-1"><dt className="text-muted-foreground">ID khách hàng</dt><dd className="break-all font-mono text-caption">{ticket.buyer_id}</dd></div>
                    <div className="space-y-1"><dt className="text-muted-foreground">Mã giao dịch thanh toán</dt><dd className="break-all font-mono text-caption">{result.payment_transaction_id ?? "Chưa liên kết"}</dd></div>
                  </> : null}
                  <div className="space-y-1"><dt className="text-muted-foreground">Cập nhật gần nhất</dt><dd><time dateTime={ticket.updated_at}>{formatDateTime(ticket.updated_at)}</time></dd></div>
                </dl>
              </CardContent>
            </Card>
          </div>
        </>
      ) : null}
    </section>
  );
}

function ConversationAuthor({ label, dateTime }: { label: string; dateTime: string }) {
  return <div className="flex flex-wrap items-baseline justify-between gap-x-4 gap-y-1">
    <span className="text-[14px] font-medium">{label}</span>
    <time dateTime={dateTime} className="text-caption text-muted-foreground">{formatDateTime(dateTime)}</time>
  </div>;
}

function ConversationForm({ audience, result, refresh }: {
  audience: PaymentSupportAudience;
  result: PaymentSupportTicket;
  refresh: () => void;
}) {
  const admin = audience === "admin";
  const update = useUpdatePaymentSupportTicket(result.ticket.ticket_id);
  const [message, setMessage] = useState("");
  const [status, setStatus] = useState<PaymentSupportStatus | "">("");
  const uncertain = update.isError && isCommandOutcomeUnknown(update.error);
  const locked = update.isPending || uncertain;
  const stale = update.isError && problemCode(update.error) === "STALE_PAYMENT_SUPPORT_VERSION";
  const priorVersion = update.variables?.audience === "admin" ? update.variables.body.expected_version : 0;
  const statusChange = status && status !== result.ticket.status ? status : undefined;
  const reopen = !admin && result.ticket.status === "RESOLVED";
  const hasUpdate = Boolean(message.trim() || statusChange);

  function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (update.isPending || update.isRetryDelayed || (stale && result.version <= priorVersion)) return;
    const intent = uncertain ? update.variables : undefined;
    if (!intent && !hasUpdate) return;
    update.mutate(intent ?? (admin
      ? { audience, body: { expected_version: result.version, message: message.trim() || undefined, status: statusChange } }
      : { audience, body: { message: message.trim() } }), {
      onSuccess: () => {
        setMessage("");
        setStatus("");
      },
      onError: (error) => {
        if (problemCode(error) === "STALE_PAYMENT_SUPPORT_VERSION") refresh();
      },
    });
  }

  return (
    <Card>
      <CardHeader><CardTitle>{admin ? "Phản hồi và cập nhật" : "Gửi thêm thông tin"}</CardTitle></CardHeader>
      <CardContent>
        <form onSubmit={submit} className="space-y-4">
          {admin ? <div className="space-y-2">
            <label className="text-[14px] font-medium" htmlFor="support-update-status">Cập nhật trạng thái</label>
            <NativeSelect id="support-update-status" value={status} disabled={locked}
              onChange={(event) => setStatus(event.target.value as PaymentSupportStatus | "")}>
              <option value="">Giữ nguyên trạng thái</option>
              {Object.entries(STATUS_LABELS).map(([key, label]) => <option key={key} value={key}>{label}</option>)}
            </NativeSelect>
          </div> : null}
          {reopen ? <Alert>Gửi thêm thông tin sẽ mở lại yêu cầu này.</Alert> : null}
          <div className="space-y-2">
            <label className="text-[14px] font-medium" htmlFor="support-update-message">{admin ? "Phản hồi cho khách hàng" : "Nội dung bổ sung"}</label>
            <Textarea id="support-update-message" value={message} onChange={(event) => setMessage(event.target.value)}
              maxLength={2000} required={!admin} disabled={locked} aria-describedby="support-update-help" />
            <p id="support-update-help" className="text-caption text-muted-foreground">
              {admin ? "Khách hàng có thể đọc phản hồi và các thay đổi trạng thái." : "Hãy giữ riêng số thẻ, mã CVV và OTP."}
            </p>
          </div>
          {update.isError ? <ErrorState error={update.error}
            message={stale ? "Yêu cầu vừa thay đổi. Hãy đọc trao đổi mới trước khi gửi lại."
              : uncertain ? "Chưa nhận được xác nhận. Hãy gửi lại nội dung này để kiểm tra kết quả." : undefined} /> : null}
          {update.isRetryDelayed ? <Alert>Thử lại sau {update.retryDelaySeconds} giây.</Alert> : null}
          <Button type="submit" variant="clay"
            disabled={(!hasUpdate && !uncertain) || update.isPending || update.isRetryDelayed || (stale && result.version <= priorVersion)}>
            {update.isPending ? "Đang gửi…" : uncertain ? "Gửi lại" : admin ? "Lưu cập nhật" : reopen ? "Gửi và mở lại yêu cầu" : "Gửi bổ sung"}
          </Button>
        </form>
      </CardContent>
    </Card>
  );
}
