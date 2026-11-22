import { PaymentSupportDetail } from "@/components/payment-support/payment-support-detail";

export const metadata = { title: "Chi tiết yêu cầu hỗ trợ thanh toán" };

export default async function AdminPaymentSupportDetailPage({ params }: { params: Promise<{ ticketId: string }> }) {
  const { ticketId } = await params;
  return <PaymentSupportDetail audience="admin" ticketId={ticketId} />;
}
