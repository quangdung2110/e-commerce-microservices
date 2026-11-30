# Admin promotions E2E test report — 2026-10-12

Tested the Admin campaign and voucher flows through the running frontend UI. PASS applies only to the branches described below, not every variant under each checklist ID. No source code or design docs were changed; no rebuild, deploy, SQL mutation, fake event, campaign publish, voucher claim, or direct grant was performed.

Runtime: frontend localhost:3000, gateway localhost:8088, existing frontend build ID kHfDo2If8yA3jcfyBBV5k. Browser: Codex in-app browser tab 2. IAB tabs share cookies, so this was a tab-level separation only; the Admin cookie was shared with the catalog test tab. The promotions tab remained signed in as Admin for the parent task handoff.

| Case | Result | Observed outcome |
| --- | --- | --- |
| PROMO01 — filters, DRAFT create/edit/reload | PASS | Publication status and phase filters applied through native keyboard interaction, survived full reload, and both the filter-bar and empty-state reset buttons cleared URL and controls. Created and edited a DRAFT campaign, then verified the saved name, schedule, and revision after reload. |
| PROMO01 cursor pagination | NOT TESTABLE | The list contained four campaigns; the next-page control was disabled, so no next cursor was available. |
| PROMO02 — three definitions and client validation | PASS | Created PUBLIC_SAVE, LIMITED_CLAIM, and DIRECT_GRANT definitions with percentage/fixed discounts, VND amounts, budgets, claim/redemption limits, and the three validity policies. Invalid percentage and zero cap were rejected client-side before any save. All three definitions were read back from the UI after reload. |
| PROMO03 — builder, persistence and empty-group guard | PASS | Saved a nested AND/OR rule, verified the visible allowlist and operators, and verified the rule after reload. An empty nested group was rejected client-side. Backend malformed-rule and missing-fact evaluation were not exercised. |
| PROMO04 | NOT RUN | No publish transition was attempted; the fixture was kept DRAFT and all promotion definitions remained editable. |
| PROMO09 | NOT RUN | Optional stale-revision concurrency check was not attempted. |

## Fixtures left in the local environment

Campaign 5, code QA-E2E-PROMO-20261012, remains DRAFT with final name “Promotion E2E QA 2026-10-12 edited” and schedule 2026-10-13 09:00 to 2026-10-20 18:00 GMT+7. It was revision 2 after the campaign edit and revision 5 after adding the three voucher definitions.

| Voucher ID | Code / mode | Saved definition |
| --- | --- | --- |
| 7 | QA-E2E-PROMO-PUB-20261012 / PUBLIC_SAVE | 12.34% (1234 bp), cap 25,000 VND, minimum order 200,000 VND, 7 days after save, maximum 50 redemptions, budget 100,000 VND. |
| 8 | QA-E2E-PROMO-LIMIT-20261012 / LIMITED_CLAIM | Fixed 15,000 VND, minimum order 100,000 VND, claim pool 3, maximum 3 redemptions, budget 45,000 VND, validity until campaign end; nested rule recorded below. |
| 9 | QA-E2E-PROMO-DIRECT-20261012 / DIRECT_GRANT | 7.5% (750 bp), cap 10,000 VND, minimum order 50,000 VND, fixed expiry 2026-10-22 23:59 GMT+7, maximum 10 redemptions, budget 50,000 VND. |

The campaign and all vouchers remain DRAFT. The voucher list showed zero claims, zero redemptions, and zero consumed budget. The Direct Grant action was disabled because the campaign was DRAFT. No wallet was created or modified.

## Validation and limitations

The PUBLIC_SAVE form rejected 100.01% with “Phần trăm giảm phải từ 0,01 đến 100, tối đa hai chữ số thập phân.” With a valid percentage, a zero maximum discount was rejected with “Mức giảm tối đa phải lớn hơn 0 hoặc để trống.” The nested rule editor rejected an empty OR group with “Điều kiện › 2: nhóm chưa có điều kiện nào.”

The UI did not expose request IDs. Evidence uses the campaign and voucher record IDs plus the observed Admin routes. Console warning/error logs were empty in the sampled UI states. CUA interaction quirks encountered during filter selection and datetime-local entry are documented separately and were ruled out as product failures.

See the evidence files in docs/frontend/e2e-promotions-evidence-2026-10-12/.
