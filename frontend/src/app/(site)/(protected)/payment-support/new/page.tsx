import { CreatePaymentSupport } from "@/components/payment-support/create-payment-support";

export const metadata = { title: "Báo vấn đề thanh toán" };

export default function CreatePaymentSupportPage() {
  return <main className="mx-auto w-full max-w-3xl px-6 py-10 md:px-8 md:py-14">
    <CreatePaymentSupport />
  </main>;
}
