# Review E2E report — 2026-10-12

## Scope and environment

This was a UI-driven QA run against the existing local frontend at `http://localhost:3000` and gateway at `http://localhost:8088`. The browser was Codex IAB. Its tabs share cookies, so this run does not certify isolation between independent browser contexts. The existing Buyer session was retained; no login/logout or cookie changes were made. No application source, backend design, runtime image, or deployment was changed. QA state changed through the create/edit UI; no direct SQL mutation or fake event injection was performed.

The only entitlement used was the real review entitlement from completed order `770009`: entitlement `d5cf25b9-8c90-47d8-b75c-cc906f9c957b`, for line `9`, SKU `01a0f1ee-d33a-7648-b3dd-a5b0b176dd6e`, quantity 1. Its baseline status was PENDING. The review text used the prefix `QA-E2E-REV-20261012`. No media was attached.

## Results

| Branch | Result | Evidence and limits |
|---|---|---|
| REV01 — completed-order entitlement | **PASS for this fixture** | The pending-reviews UI exposed the item from order 770009 and its create-review action. This confirms the observed real entitlement path for this completed order only; duplicate event/order handling was not tested. |
| REV02 — pending/written tabs and reload | **PASS for observed transitions** | Before creation, the item appeared under pending and written was empty. After creation, written showed the review and remained populated after reload; pending became empty. Other filters, cursor behavior, and product snapshot drift were not tested. |
| REV03 — create without media | **PASS** | The UI created a 4-star review with QA text and no media. The owner view showed it as visible/approved. The entitlement then showed the already-reviewed state. This does not cover media upload or media-specific guards. |
| REV04 — 5001 characters and missing rating | **PASS for client validation only** | With a 5001-character body and no selected rating, the UI showed “Hãy chọn số sao.” and “Nhận xét tối đa 5000 ký tự.” and kept the form open. This did not send an invalid request or establish server-side length/rating validation. |
| REV10 — first edit, clearing text | **PASS** | The UI changed the rating from 4 to 5 and cleared the body. After confirmation, owner detail showed 5 stars, “Không có nội dung, chỉ có điểm sao.”, and that the single edit had been used. |
| REV11 — second-edit UI guard | **PARTIAL: UI affordance only** | After reload, the owner detail still showed the one-edit quota consumed and offered no edit action. The UI therefore blocked a second edit attempt at the affordance level. No second request, backend 409, concurrent edit, or lost-response recovery was exercised. |
| REV12 — public aggregate convergence | **PASS for the observed read surfaces** | After the edit, storefront search showed 5.0 (1), PDP showed 5.0/5 and 1 review, and the public reviews page showed 5.0/5, 1 review, and 0 photo/video reviews. Latency bounds were not measured; content-only neutrality and media-mutation convergence were not tested. |

The 5001-character validation used actual keyboard input and the page's rendered counter/messages, not a DOM-only value assertion. Rating and body edits were made through the rendered form controls. The public reviews page was captured in the CUA session; no binary screenshot export path was available. See the sanitized observations in [evidence](./e2e-reviews-evidence-2026-10-12/README.md).

## Final fixture state

The review created by this run is `a19d1ee0-45c3-4b70-a8f4-34bf3cd52a4f`: rating 5, null body, no media, APPROVED, and one edit consumed. The entitlement is CLAIMED. The supplemental read-only snapshot is [review-after.txt](./e2e-wave-evidence-2026-10-12/review-after.txt); UI observations remain the basis for the E2E results above.

No second review was created, no other entitlement/order was used, and no account or review was deleted, moderated, or taken down. No financial action was performed.
