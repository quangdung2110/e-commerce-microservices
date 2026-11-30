import { PaymentSupportDetail } from "@/components/payment-support/payment-support-detail";

export const metadata = { title: "Chi tiết yêu cầu hỗ trợ thanh toán" };

export default async function BuyerPaymentSupportDetailPage({ params }: { params: Promise<{ ticketId: string }> }) {
  const { ticketId } = await params;
  return <main className="mx-auto w-full max-w-small px-6 py-10 md:px-8 md:py-14">
    <PaymentSupportDetail audience="buyer" ticketId={ticketId} />
  </main>;
}
