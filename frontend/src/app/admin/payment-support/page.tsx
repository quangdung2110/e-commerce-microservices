import { PaymentSupportList } from "@/components/payment-support/payment-support-list";

export const metadata = { title: "Hỗ trợ thanh toán" };

export default function AdminPaymentSupportPage() {
  return <PaymentSupportList audience="admin" />;
}
