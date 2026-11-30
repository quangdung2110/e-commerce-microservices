import { Badge } from "@/components/ui/badge";
import type { PaymentSupportCategory, PaymentSupportStatus } from "@/lib/api/payment-support";

export const CATEGORY_LABELS: Record<PaymentSupportCategory, string> = {
  DUPLICATE_CHARGE: "Bị trừ tiền nhiều lần",
  CHARGED_NO_ORDER: "Bị trừ tiền nhưng không thấy đơn hàng",
  REFUND_NOT_RECEIVED: "Chưa nhận được tiền hoàn",
  OTHER: "Vấn đề thanh toán khác",
};

export const STATUS_LABELS: Record<PaymentSupportStatus, string> = {
  OPEN: "Chờ xử lý",
  IN_PROGRESS: "Đang xử lý",
  RESOLVED: "Đã xử lý",
};

const STATUS_VARIANTS = { OPEN: "warning", IN_PROGRESS: "info", RESOLVED: "success" } as const;

export function PaymentSupportStatusBadge({ status }: { status: PaymentSupportStatus }) {
  return <Badge variant={STATUS_VARIANTS[status]}>{STATUS_LABELS[status]}</Badge>;
}
