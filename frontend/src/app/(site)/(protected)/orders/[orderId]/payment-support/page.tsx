import { OrderPaymentSupportForm } from "@/components/payment-support/create-payment-support";

export const metadata = { title: "Báo vấn đề thanh toán của đơn hàng" };

export default async function OrderPaymentSupportPage({ params }: { params: Promise<{ orderId: string }> }) {
  const { orderId } = await params;
  return <main className="mx-auto w-full max-w-3xl px-6 py-10 md:px-8 md:py-14">
    <OrderPaymentSupportForm orderId={orderId} />
  </main>;
}
