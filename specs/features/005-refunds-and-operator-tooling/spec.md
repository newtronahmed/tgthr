# Feature 005: Refunds and operator tooling

| Field | Value |
| --- | --- |
| Feature ID | FEAT-005 |
| Status | Implemented |
| Owner | Ahmed Zubairu |
| Area code | REFUND, OPS |
| Created | 2026-11-13 |
| Related | ADR 0013 (refund and loss allocation), ADR 0017 (operator identity and MFA), ADR 0018 (refund shortfall and loss-allocation shape), ADR 0007 (platform fee), ADR 0012/0014 (settlement), `specs/domain/contribution-state-machine.md`, `specs/domain/settlement.md`, `docs/runbooks/payout-operations.md` |

## Problem and outcome

A contribution can need reversal after payment: an operator error, a duplicate charge, a dispute, or
fraud. Before a payout the goal pool can be reduced safely; after a payout the beneficiary has the
money and recovery is a separate manual process. Late payments to closed goals are parked in
`SUSPENSE` and currently have no operator workflow.

When this feature works, an authenticated operator can refund an eligible contribution before payout
with one auditable ledger reversal and one provider refund, resolve `SUSPENSE` items without silently
inflating a goal, and every action is attributable, idempotent and safe against concurrent payouts.

## Actors

- **Operator/finance**: investigates exceptions, requests refunds, resolves suspense and records
  loss decisions.
- **Organizer**: asks support for a refund; can see the resulting contribution state.
- **Contributor (guest)**: paid the original transaction; the refund returns to the original payer.
- **CODEOWNER (`ledger/`, `payments/`)**: reviews and signs off money movements.
- **Support**: triages refund requests and gathers evidence.

## User stories

| Priority | Story |
| --- | --- |
| P1 | As an authenticated operator, I can refund a confirmed contribution before any payout, so a mistaken or disputed payment is returned once with a traceable ledger reversal. |
| P1 | As an operator, I can see the reconciliation queue for late/closed-goal contributions and resolve each item by refund, reclassification to the goal pool, or miscellaneous income with a reason. |
| P1 | As a CODEOWNER, I can audit every refund and reconciliation action, its actor, reason, provider result and ledger effect, so no money moves silently. |
| P2 | As an operator, I can open a post-payout recovery request and record beneficiary recovery or a loss allocation when recovery fails. |
| P2 | As an operator, I can ingest a settlement report and resolve unmatched provider lines from the same queue. |
| P2 | As an operator, I can review payout reports, stuck payouts and failed notifications from the operator surface. |

## Scope

**In scope (P1)**

- Operator-authenticated refund request for a **confirmed contribution before payout**.
- A refund state machine, idempotency key, reservation of the refund amount, provider refund call
  outside the transaction, and one `REVERSAL` ledger set on confirmed provider success.
- `REFUNDED` contribution state and exclusion from payout availability/settled eligibility.
- Operator reconciliation queue for `requires_reconciliation = true` / `SUSPENSE` contributions:
  refund, reclassify to the goal pool, or record miscellaneous income after the configured timeout.
- Immutable operator audit events, reason, actor, approval (where required), metrics and alerts.
- OpenAPI operator endpoints and a minimal operator surface (API first; no public refund endpoint).

**Out of scope**

- Post-payout refunds/recovery and loss allocation: P2 (ADR 0013 workflow).
- Settlement CSV ingestion, chargeback ingestion and unmatched-settlement actions: P2.
- Contributor self-service refund requests and organizer-initiated refunds: P2/support-assisted.
- Partial refunds: P2 (P1 is full refund of the eligible amount only).
- Refunds to a different destination: prohibited; Paystack returns to the original payer.
- Automated provider polling, retries and bulk refunds.

## Rules

1. **Eligibility.** A refund is allowed only for a `CONFIRMED` contribution with at least one
   successful ledger posting, no active refund, and **no payout in `REQUESTED`, `APPROVED`, `HOLD`,
   `READY` or `EXECUTING` for the same goal**. A `FAILED` or `CANCELLED` payout does not block a
   refund. Any `COMPLETED` payout makes the refund a post-payout recovery (P2), refused here with
   `REFUND_AFTER_PAYOUT`; this applies to every contribution on the goal, including money still in
   the pool after a partial payout. An in-flight payout returns `PAYOUT_IN_FLIGHT` naming the
   conflicting payout id/state. The operator retries after it reaches a terminal state; a stuck
   `EXECUTING` payout is resolved through the payout operations runbook (and the P2 operator
   action), never by forcing a refund.
2. **Operator-only.** Every refund and reconciliation action requires an authenticated operator with
   the relevant role. The operator supplies a reason; actions are scoped to the contribution and
   cannot name a different destination or amount than the policy computes.
3. **One active refund.** A contribution has at most one active (`PENDING`, `PROVIDER_PENDING`,
   `SUCCEEDED`) refund, enforced by a partial unique index. Concurrent requests return the original
   or `409 REFUND_IN_PROGRESS`.
4. **Reserve before provider.** A normal pre-payout refund reserves the goal amount `A` — not the
   fee components — against the goal's available balance before any provider call, so a concurrent
   payout cannot spend it. A suspense refund reserves the suspense item and does not reduce goal
   availability (that money was never in the pool). The reservation is released on a definitive
   provider failure.
5. **No ledger before provider success.** The provider refund is called after the refund row commits,
   outside the goal lock. Only a confirmed provider success posts the one `REVERSAL` set and, when
   Paystack retains the processing fee, the `LOSS_ALLOCATION` set in the same transaction, and moves
   the contribution `CONFIRMED → REFUNDED`. A pending/unknown provider result leaves the refund
   `PROVIDER_PENDING` with the reservation held and raises an alert; it is never posted twice.
   `POST /operator/refunds/{id}/verify` is a `REFUND_OPERATOR` action: it requires a reason, is
   audited and idempotent, and enters the same confirmation path because it can post the ledger. It
   also recovers a refund left `PENDING` by a process stop: if no provider attempt was recorded it
   submits the refund, otherwise it verifies the attempted call instead of resubmitting.
   A scheduled job also re-checks due `PROVIDER_PENDING` refunds with bounded exponential backoff.
   Exhaustion is an escalation, not a failure: an unknown outcome does not prove the provider did
   not refund, so the reservation stays held and automatic attempts stop until an operator verifies.
6. **Exact ledger.** The policy is a **full refund of `A + P + F`** (goal amount, platform fee,
   processing fee). On confirmed success, one `REVERSAL` set debits `GOAL_POOL` (`A`) or `SUSPENSE`
   (`A`) for a suspense item, `PLATFORM_FEE` (`P`) and `FEE` (`F`), and credits `PARTNER_HELD` the
   gross amount Paystack refunds (`A + P + F`). When Paystack retains `F`, the `LOSS_ALLOCATION` set
   debits `PLATFORM_LOSS` (`F`) and credits `PARTNER_HELD` (`F`) in the same transaction; the
   `PARTNER_HELD` credit is the fee the platform owes the partner, which funds the gross refund
   through the partner and remains until a settlement-posting ADR clears it (ADR 0018). No `BANK`
   entry posts. When Paystack returns `F`, no loss set posts. Every set balances, uses integer minor
   units and GHS, and no account goes negative; the `PARTNER_HELD` credit balance of `F` on the
   retained-fee path is the allowed obligation to the partner (ADR 0018). On success the reversal
   replaces the reservation, so goal availability drops once — not once for the reservation and
   again for the posting.
7. **Idempotency.** `Idempotency-Key` is required, unique per contribution. The same key and body
   returns the original refund; a different body — including a different reason — returns
   `409 IDEMPOTENCY_CONFLICT`. Provider duplicates are resolved by the provider refund reference,
   never by a second refund call.
8. **Suspense resolution.** A reconciliation item is resolved exactly once by refund, reclassification
   or miscellaneous income. Reclassification debits `SUSPENSE` and credits `GOAL_POOL`; income debits
   `SUSPENSE` and credits the dedicated platform-revenue account defined by the suspense-slice ADR;
   both require an operator reason and audit. A refund from suspense debits `SUSPENSE` (not
   `GOAL_POOL`) and does not post the goal amount a second time.
9. **Audit.** Every request, provider result, state transition, reason and resolution is appended to
   an immutable audit/event table. Operator responses and logs never contain phone numbers, and a
   free-text reason that contains a phone number is rejected before anything is written.
10. **Configuration.** The misc-income timeout, refund provider timeout and operator role source are
    configuration, defaulting conservatively; changing a fee or timeout requires an amendment here.
    `collections.refunds.enabled=false` rejects new refund requests with `409 REFUNDS_DISABLED` but
    keeps read, verify, completion and the scheduled verification job available so pending refunds
    can drain.
    The automatic verification window defaults to `initial-delay=PT15M`, `max-delay=PT12H` and
    `max-attempts=24`, which spans 9.17 days. It must outlast the provider's refund settlement
    window, because exhaustion is an escalation and not an expected end state: a refund that
    exhausts while the provider is still legitimately processing raises a false alert, holds the
    reservation and pushes operators into unnecessary manual checks. ADR 0020 derives the window from
    the 11-day `expected_at` recorded in the T401 sandbox spike; re-derive it when that observation
    changes rather than raising the ceiling speculatively. Exhaustion keeps the reservation and
    alerts, and an operator verify that is still pending re-arms the backoff instead of leaving the
    refund permanently unverified.
11. **Post-payout requests.** P1 returns `REFUND_AFTER_PAYOUT`; support records the request out of
    band and follows ADR 0013's manual recovery. No ledger or provider refund automation runs until
    the P2 recovery slice.

12. **No `GOAL_POOL` overdraw.** A refund does not carry its own balance check. Two reasons, and
    they differ in strength:

    **Sequential paths are covered by ordering.** A refund is refused while any payout for the goal
    is in flight and after one has completed (AC-REFUND-005), and a payout's available balance is
    the pool minus everything reserved, which includes pending refunds. A refund and a payout
    therefore never claim the same funds in sequence.

    **Concurrent paths are covered by the same goal lock, for every writer that can *debit* the
    pool.** A refund completion (`REVERSAL`), a payout request and a payout completion each take the
    goal row first, and `PayoutService.request` holds it while computing available from several
    reads, so a completing refund cannot land between them (T512, fixed 2026-11-30). A cancelled
    payout takes it too. The writers that skip it can only *credit* the pool or *free* a reservation —
    suspense reclassification and a failed payout — which is safe in that direction: they can
    understate a concurrent available balance but never overdraw it.

    **There is no database backstop.** `assert_posting_set_balanced` enforces only that each set nets
    to zero and uses one currency; nothing constrains a per-goal `GOAL_POOL` balance to be
    non-negative. An overdraw posts silently.

    **Amended 2026-11-30 (T510):** the earlier failure-table row required the refund posting to
    refuse an overdraw itself. That check was never implemented and would run *after* the provider
    had already refunded, so refusing there would hide a money movement rather than prevent one.
    Any real check belongs on the request path.

## Acceptance criteria

| ID | Priority | Given / When / Then | Test level |
| --- | --- | --- | --- |
| AC-REFUND-001 | P1 | Given an eligible confirmed contribution and an authorized operator, when a full pre-payout refund is requested, then a refund is created in `PENDING` with the goal amount `A` reserved (nothing reserved against the goal for a suspense item) and no ledger/provider call has happened inside the transaction. | Integration |
| AC-REFUND-002 | P1 | Given a pending refund, when the provider confirms success, then exactly one balanced `REVERSAL` set posts, plus the `LOSS_ALLOCATION` set only when Paystack retains `F`, the contribution becomes `REFUNDED`, the reservation is released and payout availability excludes it. | Integration |
| AC-REFUND-003 | P1 | Given a provider definitive failure, when the refund result is processed, then no ledger entry posts, the contribution stays `CONFIRMED`, the reservation is released and the refund is `FAILED` with an alert. | Integration |
| AC-REFUND-004 | P1 | Given a provider timeout/unknown, when the refund is recorded, then it stays `PROVIDER_PENDING`, the reservation remains held, an alert is raised and no ledger posts until verification. | Integration |
| AC-REFUND-011 | P1 | Given a provider-pending refund that stays unresolved, when the scheduled verification runs, then it re-verifies only due refunds with bounded exponential backoff and records each attempt, and after the configured maximum it marks verification exhausted with one alert; no ledger posts, the reservation stays held and a later manual verify still posts exactly once. | Integration |
| AC-REFUND-005 | P1 | Given an active payout, a completed payout, or a `FAILED`/`CANCELLED` payout for the goal, when a refund is requested, then active returns `409 PAYOUT_IN_FLIGHT` (naming the payout id and state), completed returns `REFUND_AFTER_PAYOUT` for every contribution including money left after a partial payout, failed/cancelled allow the refund, and a blocked request creates no refund or provider call. | Integration |
| AC-REFUND-006 | P1 | Given concurrent refund requests for one contribution, when they race, then exactly one active refund/provider call exists and the other returns the original or `REFUND_IN_PROGRESS`. | Integration |
| AC-REFUND-007 | P1 | Given the accepted full-refund policy, when a refund succeeds, then one `REVERSAL` set debits `A` from `GOAL_POOL` or `SUSPENSE`, `P` from `PLATFORM_FEE` and `F` from `FEE`, credits `PARTNER_HELD` the gross `A + P + F` Paystack refunds, and — only when Paystack retains `F` — a `LOSS_ALLOCATION` set in the same transaction debits `PLATFORM_LOSS` and credits `PARTNER_HELD` for `F`; every set nets to zero and no account goes negative except the allowed `PARTNER_HELD` `F` obligation (this criterion governs the refund's own posting set; for a later payout driving `GOAL_POOL` negative under concurrency, see rule 12 and T512). | Integration |
| AC-REFUND-008 | P1 | Given a non-operator, foreign contribution or phone in the audit payload, when the action is attempted, then it is unauthorized/not found and no phone is stored or returned. | Integration |
| AC-REFUND-009 | P2 | Given a completed payout, when the operator opens a post-payout recovery request, then the request and recovery outcome are audited without changing the goal pool until a loss is approved. | Integration |
| AC-REFUND-010 | P2 | Given an unrecoverable post-payout shortfall, when an authorized operator approves a loss, then one `LOSS_ALLOCATION` posting moves the shortfall to `PLATFORM_LOSS` with a reason; no negative pool. | Integration |
| AC-OPS-001 | P1 | Given suspended/late contributions, when an operator lists the reconciliation queue, then each item shows its amount, age, goal and reference without phone numbers. | Integration |
| AC-OPS-002 | P1 | Given a suspense item, when an operator reclassifies it to the goal pool with a reason, then a balanced `SUSPENSE → GOAL_POOL` posting and immutable audit event are written exactly once. | Integration |
| AC-OPS-003 | P1 | Given a suspense item, when an operator refunds it, then the suspense amount is reversed/refunded once, the contribution becomes `REFUNDED` and no goal pool credit is left behind. | Integration |
| AC-OPS-004 | P1 | Given an aged suspense item past the configured timeout, when an operator records miscellaneous income with a reason, then `SUSPENSE` is debited, the dedicated platform-revenue account (defined by the suspense-slice ADR) is credited and the item cannot be resolved again. | Integration |
| AC-OPS-005 | P1 | Given any operator action, when it is requested without an operator role, a reason, or an idempotency key, then it is rejected and no state/ledger change occurs. | Integration |
| AC-OPS-006 | P1 | Given two operators resolving the same item or a retry, when they race, then one resolution wins, the other is rejected, and the aging/count metrics and alerts reflect the remaining queue. | Integration |
| AC-OPS-007 | P2 | Given a settlement report file, when an operator uploads it, then batches/items are created idempotently, unmatched lines raise alerts and no duplicate contribution settlement is accepted. | Integration |
| AC-OPS-008 | P2 | Given a reported/stuck payout or failed notification, when an operator reviews it, then the evidence and retry/completion action are audited without re-executing a transfer or double-posting. | Integration |
| AC-OPS-009 | P1 | Given a proposed miscellaneous income, when the same operator tries to approve it or a distinct second approver is missing, then `409 DUAL_CONTROL_REQUIRED` is returned and no posting occurs. | Integration |
| AC-OPS-010 | P1 | Given a sensitive operator action (miscellaneous income approval, loss allocation, or role change), when the operator's last TOTP verification is older than five minutes, then `403 STEP_UP_REQUIRED` is returned and no state/ledger change occurs. | Integration |

## Failure modes and edge cases

| Situation | Expected behavior | Criterion |
| --- | --- | --- |
| Contribution not confirmed | 409 `REFUND_NOT_ELIGIBLE`; no refund | AC-REFUND-001 |
| Any active payout for the goal | 409 `PAYOUT_IN_FLIGHT`; no refund | AC-REFUND-005 |
| Payout already completed (including after a partial payout) | 409 `REFUND_AFTER_PAYOUT` for every contribution on the goal; recovery path P2 | AC-REFUND-005 |
| Duplicate request key, same body | Return the original refund | AC-REFUND-006 |
| Duplicate key, different body (including reason) | 409 `IDEMPOTENCY_CONFLICT` | AC-REFUND-006 |
| Failed or cancelled payout for the goal | Refund allowed; no block | AC-REFUND-005 |
| Provider refund fails | No ledger; release reservation; alert; retry with a new key | AC-REFUND-003 |
| Provider timeout/unknown | Hold reservation; `PROVIDER_PENDING`; verify; no blind retry | AC-REFUND-004 |
| Process stops after the refund row commits but before the provider call | `PENDING`; verify submits if no attempt was recorded, otherwise verifies, never resubmits blindly | AC-REFUND-004 |
| Provider stays unknown after the maximum automatic checks | Mark verification exhausted; one alert; reservation held; manual verify still allowed | AC-REFUND-011 |
| New refund while refunds are disabled | `409 REFUNDS_DISABLED`; no refund/provider call; read, verify and completion still work | Rule 10 |
| Provider reports success twice | One ledger set, one `REFUNDED` transition | AC-REFUND-002 |
| Refund would overdraw `GOAL_POOL` | Prevented in sequence by AC-REFUND-005 and the reservation, and under concurrency by the goal row lock taken by every pool writer (T512). No database backstop, so the lock is the guarantee. See rule 12. | AC-REFUND-005, rule 12, T512 |
| Suspense item resolved twice | One winner; second 409; audit unchanged | AC-OPS-006 |
| Misc-income before timeout | 409 `SUSPENSE_NOT_AGED`; no posting | AC-OPS-004 |
| Same operator proposes and approves income | 409 `DUAL_CONTROL_REQUIRED`; no posting | AC-OPS-009 |
| Suspense item on the normal refund path | 409 `SUSPENSE_REQUIRES_RECONCILIATION`; use the queue action | AC-OPS-003 |
| Verify by a non-`REFUND_OPERATOR` | 403; no provider/ledger call | AC-REFUND-008/AC-OPS-005 |
| Income/loss/role change with TOTP older than five minutes | 403 `STEP_UP_REQUIRED`; no action | AC-OPS-010 |
| Unauthorized operator | 401/403; no data/phone | AC-REFUND-008/AC-OPS-005 |
| Chargeback after refund | Alert; no second refund; settlement/P2 handling | gap: AC-OPS-007/P2 |

## Data and ledger impact

- New `refunds` table: contribution, policy amounts, state (`PENDING`, `PROVIDER_PENDING`, `SUCCEEDED`,
  `FAILED`), provider reference, deterministic client reference sent to the provider before the call,
  idempotency key, operator, reason, timestamps; partial unique index
  for one active refund per contribution. Bounded verification adds the attempt count, the next
  attempt time and the exhaustion time; no stored balance.
- `refunds.client_reference` (V19) is the deterministic reference sent to the provider before the
  call. Verification and reconciliation use it when no provider reference exists, because the
  provider only resolves `GET /refund?reference=` for an outcome that is still unknown.
- New append-only `refund_events` and `operator_actions` audit tables.
- `contributions.state` uses the existing `REFUNDED`; no new contribution state is required while a
  refund is pending; availability subtracts active refunds.
- Ledger: one `REVERSAL` set on confirmed provider success for the full-refund policy. It debits
  `GOAL_POOL` (`A`) for a normal contribution or `SUSPENSE` (`A`) for a suspended/late contribution,
  `PLATFORM_FEE` (`P`) and `FEE` (`F`), and credits `PARTNER_HELD` the gross `A + P + F` Paystack
  refunds. When Paystack retains `F`, a `LOSS_ALLOCATION` set in the same transaction debits
  `PLATFORM_LOSS` (`F`) and credits `PARTNER_HELD` (`F`) with the refund reason; the credit is the
  fee owed to the partner (ADR 0018), not a cash posting. Every set nets to zero and no account goes
  negative except the allowed `PARTNER_HELD` `F` obligation.
- On success the ledger reversal replaces the refund reservation: availability falls once, not twice.
  Suspense reclassification: debit `SUSPENSE`, credit `GOAL_POOL`. Misc income: debit `SUSPENSE`,
  credit the platform revenue account. No set may leave `GOAL_POOL` or `SUSPENSE` negative.
- Payout eligibility excludes `REFUNDED` contributions and active refund reservations.
- Invariants touched: INV-LEDGER-001/002/003/004/007, INV-STATE-001/002/003, INV-SETTLE-001/002/004.

## API impact

- `POST /operator/auth/login`, `POST /operator/auth/mfa`, `POST /operator/auth/recovery`,
  `POST /operator/auth/logout` (separate operator session; password + TOTP, or one single-use
  recovery code)
- `POST /operator/auth/enroll`, `POST /operator/auth/enroll/confirm` (one-time admin-issued
  enrollment: password, TOTP secret and recovery codes issued once)
- `POST/GET /operator/operators`, `GET /operator/operators/{id}`,
  `PUT /operator/operators/{id}/roles`, `POST /operator/operators/{id}/disable|enable` (admin-only;
  role/status changes require a fresh TOTP or one recovery code)
- `POST /operator/contributions/{id}/refund` (operator auth, `Idempotency-Key`, reason)
- `GET /operator/refunds/{id}` and a queue/list
- `POST /operator/refunds/{id}/verify` (requires `REFUND_OPERATOR` and a reason; can post the
  ledger, so it is audited and idempotent; no automated polling in P1)
- `GET /operator/reconciliation/pending`
- `POST /operator/reconciliation/{contributionId}/reclassify|refund|income`
- `POST /operator/reconciliation/{contributionId}/income/approve` (distinct `FINANCE_APPROVER`)
- New operator security scheme and schemas in `specs/api/openapi.yaml`
- Additive; no change to public/organizer payout endpoints. No public refund endpoint in P1.

## Security, privacy and fraud

- Operator identity, roles and MFA are defined by ADR 0017: a separate per-person operator account,
  password + TOTP, short-lived opaque session, and no shared bearer secret in client code. SSO is
  deferred.
- Refunds return only to the original payer; no refund destination is accepted.
- Reasons and evidence are stored; phone numbers are never in operator responses, events, logs or
  tickets. If evidence requires a phone, access is restricted and audited.
- Dual control is required for miscellaneous income (P1) and loss allocation (P2); recommended for
  reclassification. Income approval, loss allocation and role changes require a fresh TOTP check
  within the previous five minutes (`403 STEP_UP_REQUIRED` otherwise). One unused recovery code may
  satisfy a single step-up when TOTP is unavailable. Rate-limit operator and login attempts, lock
  accounts after repeated failures, and alert on unusual volume.
- A compromised operator session must not be able to create a payout or change a destination.

## Observability

- Events: operator login/MFA success and failure, refund requested, provider result, succeeded,
  failed, pending, reconciliation resolved, loss allocated.
- Metrics: refunds requested/succeeded/failed/pending, refund amount, reconciliation queue depth and
  age, operator actions by type, operator auth failures, loss amount.
- Alerts: refund pending beyond threshold, provider failure, suspense aging, unmatched settlement,
  repeated operator/login authorization failures.

## Non-functional requirements

- Refund request p95 < 800 ms excluding the provider; the provider call is after commit and never
  holds a goal/payout row lock.
- Operator queue p95 < 500 ms for the default page; no full-table scans without pagination.
- Provider timeouts are bounded; unknown results are verifiable and never retried blindly.
- All money arithmetic is integer minor units; tests are deterministic with an injected clock and
  provider fake.

## Resolved decisions

Recorded 2026-11-14:

1. **Refund fee policy — full refund.** A pre-payout refund returns `A + P + F` (goal amount,
   platform fee, processing fee) to the original payer, and the checkout/receipt discloses the full
   refund. The plan must verify in the Paystack sandbox whether Paystack returns its processing fee
   with the refund. If it retains `F`, the platform funds the difference so the contributor still
   receives the gross `A + P + F`, and a `LOSS_ALLOCATION` set in the same transaction books `F` to
   `PLATFORM_LOSS` and credits `PARTNER_HELD` `F` — the fee the platform owes the partner (ADR 0018).
   This verification is a plan prerequisite, not an open question.
2. **Operator identity — separate, per person, MFA.** Operators get their own identity with password
   + TOTP, not an organizer role or a shared token. SSO is deferred; see ADR 0017.
3. **Operator-only initiation in P1.** Contributors and organizers ask support; there is no public or
   organizer refund endpoint. Self-service refunds are P2.
4. **In-flight payouts block refunds.** Any payout in `REQUESTED`, `APPROVED`, `HOLD`, `READY` or
   `EXECUTING` returns `409 PAYOUT_IN_FLIGHT` naming the payout id and state. A stuck `EXECUTING`
   payout is cleared through `docs/runbooks/payout-operations.md` and the P2 operator action, never by
   forcing a refund. A completed payout returns `REFUND_AFTER_PAYOUT`.
5. **Post-payout recovery is P2.** P1 records the request through support and follows ADR 0013's
   manual recovery; no automated post-payout ledger or provider action.
6. **Dedicated platform-revenue account, deferred to the suspense slice.** Miscellaneous income
   debits `SUSPENSE` and credits a dedicated platform-revenue account; `PLATFORM_FEE` is not reused.
   The account and its ADR land in that slice before AC-OPS-004 is implemented.

## Definition of ready

- [x] Every P1 story has at least one criterion
- [x] No open question blocks a P1 story
- [x] Failure modes each map to a criterion or an explicit gap
- [x] API impact listed; OpenAPI changes land in the implementation PR
- [x] Constitution articles touched are named in the plan
- [x] Operator auth ADR accepted (ADR 0017)
- [x] Refund fee policy accepted (full `A + P + F`, `PLATFORM_LOSS` fallback)
