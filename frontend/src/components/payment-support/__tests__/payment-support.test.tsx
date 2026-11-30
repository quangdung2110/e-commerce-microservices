// @vitest-environment jsdom
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import type { ReactNode } from "react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";

import { CreatePaymentSupport } from "@/components/payment-support/create-payment-support";
import { PaymentSupportDetail } from "@/components/payment-support/payment-support-detail";
import { PaymentSupportList } from "@/components/payment-support/payment-support-list";
import { httpError, problem } from "@/lib/api/__tests__/helpers";
import { paymentSupportApi, type PaymentSupportTicket } from "@/lib/api/payment-support";
import { useAuthStore } from "@/store/useAuthStore";

const router = vi.hoisted(() => ({ push: vi.fn() }));
vi.mock("next/navigation", () => ({ useRouter: () => router }));
vi.mock("@/lib/api/payment-support", () => ({
  paymentSupportApi: { list: vi.fn(), detail: vi.fn(), create: vi.fn(), message: vi.fn(), update: vi.fn() },
}));

const ticketId = "6e5504ea-5ca4-4011-b564-f6b8e7abc001";
const buyerId = "6e5504ea-5ca4-4011-b564-f6b8e7abc002";
const now = "2026-11-22T08:00:00Z";
const ticket: PaymentSupportTicket = {
  ticket: {
    ticket_id: ticketId,
    buyer_id: buyerId,
    order_id: "7001",
    order_code: "OD-7001",
    category: "DUPLICATE_CHARGE",
    status: "OPEN",
    created_at: now,
    updated_at: now,
  },
  description: "Tôi bị trừ tiền hai lần. <b>Văn bản.</b>",
  payment_transaction_id: "txn-7001",
  version: 1,
  updates: [],
};

function setup(element: ReactNode) {
  const client = new QueryClient({ defaultOptions: { queries: { retry: false }, mutations: { retry: false } } });
  return render(<QueryClientProvider client={client}>{element}</QueryClientProvider>);
}

beforeEach(() => {
  vi.resetAllMocks();
  useAuthStore.getState().setSession(`e30.${btoa(JSON.stringify({ sub: buyerId, roles: ["USER"] }))}.test`);
});
afterEach(cleanup);

describe("Hỗ trợ thanh toán", () => {
  it("gửi lý do và mô tả cùng ID đơn rồi mở yêu cầu đã lưu", async () => {
    vi.mocked(paymentSupportApi.create).mockResolvedValue({ ticket_id: ticketId });
    setup(<CreatePaymentSupport orderId="7001" />);
    expect(screen.getByText("Đơn #7001")).toBeTruthy();
    expect((screen.getByRole("button", { name: "Gửi yêu cầu" }) as HTMLButtonElement).disabled).toBe(true);
    fireEvent.change(screen.getByLabelText("Vấn đề gặp phải"), { target: { value: "REFUND_NOT_RECEIVED" } });
    fireEvent.change(screen.getByLabelText("Mô tả vấn đề"), { target: { value: " Chưa nhận tiền hoàn " } });
    fireEvent.click(screen.getByRole("button", { name: "Gửi yêu cầu" }));
    await waitFor(() => expect(router.push).toHaveBeenCalledWith(`/payment-support/${ticketId}`));
    expect(paymentSupportApi.create).toHaveBeenCalledWith({
      category: "REFUND_NOT_RECEIVED", description: "Chưa nhận tiền hoàn", order_id: "7001",
    }, expect.any(String));
  });

  it("gửi báo cáo chưa có đơn và giữ nguyên mã khi thử lại sau lỗi máy chủ", async () => {
    vi.mocked(paymentSupportApi.create)
      .mockRejectedValueOnce(httpError(503))
      .mockResolvedValueOnce({ ticket_id: ticketId });
    setup(<CreatePaymentSupport />);
    expect(screen.queryByLabelText("Vấn đề gặp phải")).toBeNull();
    fireEvent.change(screen.getByLabelText("Mô tả vấn đề"), { target: { value: "14:20 đã trừ 250.000 đ" } });
    fireEvent.click(screen.getByRole("button", { name: "Gửi yêu cầu" }));
    const retry = await screen.findByRole("button", { name: "Gửi lại yêu cầu" });
    expect((screen.getByLabelText("Mô tả vấn đề") as HTMLTextAreaElement).disabled).toBe(true);
    fireEvent.click(retry);
    await waitFor(() => expect(router.push).toHaveBeenCalledWith(`/payment-support/${ticketId}`));
    const calls = vi.mocked(paymentSupportApi.create).mock.calls;
    expect(calls[0][0]).toEqual({ category: "CHARGED_NO_ORDER", description: "14:20 đã trừ 250.000 đ" });
    expect(calls[1]).toEqual(calls[0]);
  });

  it("tải trang tiếp theo và truyền bộ lọc admin về API", async () => {
    vi.mocked(paymentSupportApi.list).mockResolvedValueOnce({ items: [ticket.ticket], next_cursor: "page-2" })
      .mockResolvedValue({ items: [], next_cursor: null });
    setup(<PaymentSupportList audience="admin" />);
    const link = await screen.findByRole("link", { name: /Bị trừ tiền nhiều lần/ });
    expect(link.getAttribute("href")).toBe(`/admin/payment-support/${ticketId}`);
    fireEvent.click(screen.getByRole("button", { name: "Tải thêm yêu cầu" }));
    await waitFor(() => expect(paymentSupportApi.list).toHaveBeenCalledWith(
      "admin", { cursor: "page-2" }, expect.any(AbortSignal),
    ));

    fireEvent.change(screen.getByLabelText("Trạng thái"), { target: { value: "IN_PROGRESS" } });
    fireEvent.change(screen.getByLabelText("Vấn đề"), { target: { value: "DUPLICATE_CHARGE" } });
    fireEvent.change(screen.getByLabelText("ID đơn hàng"), { target: { value: "7001" } });
    fireEvent.click(screen.getByRole("button", { name: "Lọc yêu cầu" }));
    await waitFor(() => expect(paymentSupportApi.list).toHaveBeenCalledWith(
      "admin", { status: "IN_PROGRESS", category: "DUPLICATE_CHARGE", order_id: "7001", cursor: undefined },
      expect.any(AbortSignal),
    ));
  });

  it("tải lại phiên bản sau xung đột admin và cho gửi lại bản nháp", async () => {
    vi.mocked(paymentSupportApi.detail).mockResolvedValueOnce(ticket).mockResolvedValue({
      ...ticket, ticket: { ...ticket.ticket, status: "IN_PROGRESS" }, version: 2,
    });
    vi.mocked(paymentSupportApi.update)
      .mockRejectedValueOnce(httpError(409, problem("STALE_PAYMENT_SUPPORT_VERSION", 409)))
      .mockResolvedValueOnce({ ticket_id: ticketId, version: 3, status: "RESOLVED" });
    setup(<PaymentSupportDetail audience="admin" ticketId={ticketId} />);
    fireEvent.change(await screen.findByLabelText("Cập nhật trạng thái"), { target: { value: "RESOLVED" } });
    fireEvent.change(screen.getByLabelText("Phản hồi cho khách hàng"), { target: { value: "Đã kiểm tra thanh toán." } });
    fireEvent.click(screen.getByRole("button", { name: "Lưu cập nhật" }));
    expect(await screen.findByText(/Yêu cầu vừa thay đổi/)).toBeTruthy();
    const submit = screen.getByRole("button", { name: "Lưu cập nhật" }) as HTMLButtonElement;
    await waitFor(() => expect(submit.disabled).toBe(false));
    fireEvent.click(submit);
    await waitFor(() => expect(paymentSupportApi.update).toHaveBeenCalledTimes(2));
    const calls = vi.mocked(paymentSupportApi.update).mock.calls;
    expect(calls[0][1]).toEqual({ expected_version: 1, message: "Đã kiểm tra thanh toán.", status: "RESOLVED" });
    expect(calls[1][1]).toEqual({ ...calls[0][1], expected_version: 2 });
    expect(calls[0][2]).not.toBe(calls[1][2]);
  });

  it("hiện phản hồi dạng chữ và cho người mua mở lại yêu cầu bằng tin nhắn", async () => {
    vi.mocked(paymentSupportApi.detail).mockResolvedValue({
      ...ticket,
      ticket: { ...ticket.ticket, status: "RESOLVED" },
      updates: [{ version: 2, author: "ADMIN", message: "Đã kiểm tra", previous_status: "OPEN",
        status: "RESOLVED", created_at: now }],
      version: 2,
    });
    vi.mocked(paymentSupportApi.message).mockResolvedValue({ ticket_id: ticketId, version: 3, status: "OPEN" });
    setup(<PaymentSupportDetail audience="buyer" ticketId={ticketId} />);
    expect((await screen.findByText(ticket.description)).querySelector("b")).toBeNull();
    expect(screen.getByText("Đã kiểm tra")).toBeTruthy();
    expect(screen.getByText("Gửi thêm thông tin sẽ mở lại yêu cầu này.")).toBeTruthy();
    expect(screen.queryByLabelText("Cập nhật trạng thái")).toBeNull();
    fireEvent.change(screen.getByLabelText("Nội dung bổ sung"), { target: { value: "Tôi vẫn gặp vấn đề." } });
    fireEvent.click(screen.getByRole("button", { name: "Gửi và mở lại yêu cầu" }));
    await waitFor(() => expect(paymentSupportApi.message).toHaveBeenCalledWith(
      ticketId, { message: "Tôi vẫn gặp vấn đề." }, expect.any(String),
    ));
  });
});
