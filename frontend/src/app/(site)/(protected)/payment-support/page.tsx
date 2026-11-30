import { PaymentSupportList } from "@/components/payment-support/payment-support-list";

export const metadata = { title: "Hỗ trợ thanh toán" };

export default function BuyerPaymentSupportPage() {
  return <main className="mx-auto w-full max-w-small px-6 py-10 md:px-8 md:py-14">
    <PaymentSupportList audience="buyer" />
  </main>;
}
