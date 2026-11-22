import { api } from "@/lib/api/client";
import { idempotencyHeaders } from "@/lib/api/command";
import type { components, operations } from "@/lib/api/generated/order";

type Schemas = components["schemas"];

export type PaymentSupportCategory = Schemas["PaymentSupportCategory"];
export type PaymentSupportStatus = Schemas["PaymentSupportStatus"];
export type PaymentSupportTicket = Schemas["PaymentSupportTicketDetail"];
export type CreatePaymentSupportTicket = Schemas["CreatePaymentSupportTicket"];
export type PaymentSupportAdminUpdate = Schemas["PaymentSupportAdminUpdate"];
export type PaymentSupportBuyerMessage = Schemas["PaymentSupportBuyerMessage"];
export type PaymentSupportFilters = NonNullable<operations["listPaymentSupportTicketsAsAdmin"]["parameters"]["query"]>;
export type PaymentSupportAudience = "buyer" | "admin";

const BUYER = "/api/v1/payment-support-tickets";
const ADMIN = "/api/v1/admin/payment-support-tickets";

function ticketUrl(audience: PaymentSupportAudience, ticketId: string) {
  return `${audience === "admin" ? ADMIN : BUYER}/${encodeURIComponent(ticketId)}`;
}

export const paymentSupportApi = {
  list: async (audience: PaymentSupportAudience, params: PaymentSupportFilters, signal?: AbortSignal) =>
    (await api.get<Schemas["PaymentSupportTicketPage"]>(audience === "admin" ? ADMIN : BUYER, { params, signal })).data,

  detail: async (audience: PaymentSupportAudience, ticketId: string, signal?: AbortSignal) =>
    (await api.get<PaymentSupportTicket>(ticketUrl(audience, ticketId), { signal })).data,

  create: async (body: CreatePaymentSupportTicket, commandId: string) =>
    (await api.post<Schemas["PaymentSupportTicketCreated"]>(BUYER, body,
      { headers: idempotencyHeaders(commandId) })).data,

  message: async (ticketId: string, body: PaymentSupportBuyerMessage, commandId: string) =>
    (await api.post<Schemas["PaymentSupportUpdateReceipt"]>(`${ticketUrl("buyer", ticketId)}/messages`, body,
      { headers: idempotencyHeaders(commandId) })).data,

  update: async (ticketId: string, body: PaymentSupportAdminUpdate, commandId: string) =>
    (await api.post<Schemas["PaymentSupportUpdateReceipt"]>(`${ticketUrl("admin", ticketId)}/updates`, body,
      { headers: idempotencyHeaders(commandId) })).data,
};
