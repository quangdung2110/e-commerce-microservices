"use client";

import { useQuery, useQueryClient } from "@tanstack/react-query";

import { useCommand } from "@/hooks/use-command";
import { useCursorInfiniteList } from "@/hooks/use-cursor-list";
import {
  paymentSupportApi,
  type CreatePaymentSupportTicket,
  type PaymentSupportAdminUpdate,
  type PaymentSupportAudience,
  type PaymentSupportBuyerMessage,
  type PaymentSupportFilters,
} from "@/lib/api/payment-support";
import { useAuthStore } from "@/store/useAuthStore";

function scope(audience: PaymentSupportAudience, accountId?: string) {
  return ["payment-support", accountId, audience] as const;
}

function lists(audience: PaymentSupportAudience, accountId?: string) {
  return [...scope(audience, accountId), "list"] as const;
}

function detail(audience: PaymentSupportAudience, accountId: string | undefined, ticketId: string) {
  return [...scope(audience, accountId), "detail", ticketId] as const;
}

export function usePaymentSupportTickets(audience: PaymentSupportAudience, filters: PaymentSupportFilters) {
  const accountId = useAuthStore((state) => state.claims?.sub);
  return useCursorInfiniteList({
    queryKey: [...lists(audience, accountId), filters],
    fetchPage: (cursor, signal) => paymentSupportApi.list(audience, { ...filters, cursor }, signal),
    enabled: Boolean(accountId),
  });
}

export function usePaymentSupportTicket(audience: PaymentSupportAudience, ticketId: string) {
  const accountId = useAuthStore((state) => state.claims?.sub);
  return useQuery({
    queryKey: detail(audience, accountId, ticketId),
    queryFn: ({ signal }) => paymentSupportApi.detail(audience, ticketId, signal),
    enabled: Boolean(accountId),
  });
}

export function useCreatePaymentSupportTicket() {
  const accountId = useAuthStore((state) => state.claims?.sub);
  const client = useQueryClient();
  return useCommand({
    mutationFn: (body: CreatePaymentSupportTicket, { commandId }) => paymentSupportApi.create(body, commandId),
    onSuccess: () => {
      void client.invalidateQueries({ queryKey: lists("buyer", accountId) });
    },
  });
}

type ConversationIntent =
  | { audience: "buyer"; body: PaymentSupportBuyerMessage }
  | { audience: "admin"; body: PaymentSupportAdminUpdate };

export function useUpdatePaymentSupportTicket(ticketId: string) {
  const accountId = useAuthStore((state) => state.claims?.sub);
  const client = useQueryClient();
  return useCommand({
    mutationFn: (intent: ConversationIntent, { commandId }) =>
      intent.audience === "admin"
        ? paymentSupportApi.update(ticketId, intent.body, commandId)
        : paymentSupportApi.message(ticketId, intent.body, commandId),
    onSuccess: async (_result, { audience }) => {
      await Promise.all([
        client.invalidateQueries({ queryKey: detail(audience, accountId, ticketId) }),
        client.invalidateQueries({ queryKey: lists(audience, accountId) }),
      ]);
    },
  });
}
