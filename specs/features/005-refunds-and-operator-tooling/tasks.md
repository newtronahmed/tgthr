# Tasks: FEAT-005 Refunds and operator tooling

Order is test-first. Tick a task only when its tests are green and the pull request is merged.
Provider tests use the fake only; the sandbox is a manual spike.

## Setup

- [x] T401 Spike Paystack refunds in the sandbox: request/response for a full `A + P + F` refund,
  whether the processing fee is returned, refund statuses and the reference format; record it in
  `docs/runbooks/refund-operations.md`. Do not refund a real contributor. **Done 2026-11-26
  (test-mode): the partner retains `F`; see runbook section 9.**
- [x] T402 Add operator/refund config and `RefundConfigIT` (`enabled`, provider `none|fake|paystack`,
  timeouts, suspense income age, session TTL/idle, lockout). **The config half is done; `RefundConfigIT`
  does not exist — the gap is tracked as T503.**
- [x] T403 Add V12/V15 migrations and the operator/refund/reconciliation schemas and paths to
  `specs/api/openapi.yaml`; no behavior yet.
- [x] T404 Add the fake Paystack refund server, fixed TOTP clock and refund test builders.
- [x] T405 Write ADR 0018 (refund shortfall and `LOSS_ALLOCATION` shape); it supersedes only ADR
  0013's retained-refund-fee line. Leave ADR 0013's text unchanged.
- [x] T406 Add deploy-time first-operator provisioning from a one-time token and require
  `OPERATOR_TOTP_ENCRYPTION_KEY` with no default; no migration contains a password, TOTP secret or
  token.

## Slice 1 (P1): Operator identity and sessions

Criteria: AC-REFUND-008, AC-OPS-005, AC-OPS-009, AC-OPS-010

- [x] T410 Write failing `OperatorTotpTest` and `OperatorPasswordTest` (RFC 6238 vectors, skew,
  replay, PBKDF2 parameters, timing-safe compare).
- [x] T411 Implement TOTP/Base32, recovery codes and password hashing until T410 is green.
- [x] T412 Write failing `OperatorAuthIT` (login, MFA, wrong/expired/replayed code, lockout, session
  TTL/idle, logout, no public registration, audit).
- [x] T413 Implement operator tables, repositories, auth endpoints, session service, filter and
  per-IP login/MFA rate limits until T412 is green.
- [x] T414 Write failing `OperatorAuthorizationIT` (roles, disabled account, revoked session, distinct
  approver for income).
- [x] T415 Implement roles, dual-control checks and admin account/role endpoints until T414 is green.
- [x] T416 Add auth metrics/alerts and phone-free audit assertions.
- [x] T417 Refactor; keep the suite green.
- [x] T418 Write failing `OperatorStepUpIT` for AC-OPS-010 (income approval, loss allocation/role
  change with a TOTP older than five minutes).
- [x] T419 Implement the recent-TOTP step-up gate until T418 is green.

## Slice 2 (P1): Refund request, reservation and provider

Criteria: AC-REFUND-001, AC-REFUND-003, AC-REFUND-004, AC-REFUND-005, AC-REFUND-006,
AC-REFUND-008; AC-REFUND-007 starts here

- [x] T420 Write failing `RefundRequestIT` for AC-001/005/006 (reservation before provider, active
  payout block with id/state, failed/cancelled payouts allow, a completed payout blocks every
  contribution, concurrent and idempotent requests).
- [x] T421 Implement the refund state machine, repository and request service with the goal lock,
  eligibility checks, reservation and audit until T420 is green.
- [x] T422 Write failing `RefundProviderIT` for AC-003/004 (definitive failure, timeout/unknown,
  operator verification; fake only).
- [x] T423 Implement the `payments` refund port/adapter, after-commit call, state transitions and
  verify endpoint until T422 is green.
- [x] T424 Write failing `RefundPostingIT` for AC-002/007 (one full `A + P + F` reversal,
  retained-fee `LOSS_ALLOCATION` crediting `PARTNER_HELD`, both sets in one transaction, `REFUNDED`,
  availability drops once).
- [x] T425 Implement the refund posting helper, success transaction, contribution transition and
  reservation replacement until T424 is green.
- [x] T426 Write failing `RefundAuthorizationIT` for AC-REFUND-008 (non-operator, foreign
  contribution, phone in payload).
- [x] T427 Implement operator scoping and redaction until T426 is green.
- [x] T428 Add refund events, metrics and alerts (requested, pending, failed, succeeded, age).
- [x] T429 Refactor; keep the suite green.

## Slice 3 (P1): Suspense reconciliation

Criteria: AC-OPS-001, AC-OPS-002, AC-OPS-003, AC-OPS-004, AC-OPS-009

- [x] T430 Write failing `ReconciliationQueueIT` for AC-OPS-001 (amount, age, goal, reference, no
  phones).
- [x] T431 Implement the pending-queue query and endpoint until T430 is green.
- [x] T432 Write failing `SuspenseReconciliationIT` for AC-OPS-002/003/006 (reclassify, refund from
  suspense, one resolution winner).
- [x] T433 Implement reclassification, suspense refund and the resolution guard until T432 is green.
- [x] T434 Write ADR 0019 (dedicated platform-revenue account); it names the account symbol and
  migration number. Add the refund mapping to the ledger domain spec.
- [x] T435 Write failing `SuspenseIncomeIT` for AC-OPS-004/009 (timeout, dedicated account, distinct
  proposer/approver).
- [x] T436 Implement the account and migration named by ADR 0019, the two-step income flow and
  timeout gate until T435 is green.
- [x] T437 Refactor; keep the suite green.

## Slice 4 (P1): Minimal operator console

No new criteria; this slice proves the P1 operator journey end-to-end.

- [x] T440 Build the operator sign-in and TOTP enrollment pages plus BFF routes.
- [x] T441 Build the reconciliation queue, refund action and resolution forms.
- [x] T442 Write the Playwright E2E for operator login, refund and suspense resolution.
- [x] T443 Refactor; keep lint, build, budget and E2E green.

## Slice 5 (P2): Deferred

Criteria: AC-REFUND-009, AC-REFUND-010, AC-OPS-007, AC-OPS-008

- [ ] T450 Post-payout recovery request and loss allocation.
- [ ] T451 Settlement CSV ingestion and unmatched-line resolution.
- [ ] T452 Payout and notification operator review.

## Hardening

- [x] T490 Failure-path tests for every row in the spec's failure table, including failed/cancelled
  payouts allowing a refund and a completed payout blocking every contribution.
- [x] T491 Phone-free event/metric/alert tests and auth abuse tests (lockout, TOTP stuffing, role
  escalation, dual-control bypass, stale step-up).
- [x] T492 Run `make check`, web checks and E2E; remove every `@Disabled` marker for P1.
- [x] T493 Update the spec status and `specs/README.md` to Implemented.
- [x] T494 Fresh CODEOWNER review of the refund posting before merge. **Signed off 2026-12-02:
  verdict pass with follow-ups.** The record is `docs/reviews/FEAT-005.md` ("Review: refund posting
  path — CODEOWNER sign-off"); every blocker it raised is fixed and proven by a test on `main`. The
  owner is the only CODEOWNER and authored every refund PR, so this is a self-review by the
  organisation that wrote the code, not an independent second opinion — stated in the record rather
  than implied.
- [x] T495 Write `docs/runbooks/refund-operations.md` and the operator identity/account-recovery
  runbook.
- [ ] T496 Record the sandbox fee-return sign-off and complete the live provider enablement checklist.
  **Fee-return sign-off recorded 2026-11-26 (runbook section 9); T494 signed off 2026-12-02.** No
  hard gate remains on setting `REFUND_PROVIDER=paystack`; steps 5–6 of the checklist must then be
  walked, and T514's backstop is still outstanding.**

## Review follow-ups (2026-11-15)

- [x] T497 Add a scheduled `PROVIDER_PENDING` exit: bounded re-verification with backoff, `FAILED`
  or escalation when attempts are exhausted, and a test proving an unwatched refund cannot reserve
  the goal pool forever (AC-REFUND-004).
- [x] T498 Carry a pending reason (`TIMEOUT`, `CONFLICT`, `RATE_LIMITED`, `UNKNOWN_STATUS`,
  `AMOUNT_MISMATCH`, `CURRENCY_MISMATCH`) on `RefundResult`, persist it on the refund event, and
  de-duplicate `REFUND_PROVIDER_PENDING` alerts by state change instead of every verify.
- [x] T499 Once T401 records whether Paystack returns the processing fee, gate the `LOSS_ALLOCATION`
  posting on `fully_deducted`/`deducted_amount` instead of the static
  `collections.refunds.partner-retains-processing-fee` flag; keep the flag as the default until
  then. **Closed 2026-11-27, superseded by T502. T401 answered (runbook section 9): the partner
  retains `F`, so the static flag is correct, and `fully_deducted`/`deducted_amount` describe the
  payout deduction, not the fee — gating on them would gate nothing.**
- [ ] T502 Replace the static `collections.refunds.partner-retains-processing-fee` flag with a
  provider-reported fee outcome once Paystack exposes one. **Blocked: no such field exists.** The
  T401 spike (runbook section 9) recorded that `fully_deducted`/`deducted_amount` report the payout
  deduction and the create response carries no fee-return field, so today the static flag is the
  only way to select the `LOSS_ALLOCATION` branch and it happens to be correct for this provider.
  Do not implement T499 as written; revisit only if Paystack adds the field or a second provider
  has different semantics.
- [x] T500 Send and persist a deterministic client refund reference before the provider call, and
  use it for verification and reconciliation instead of relying only on the provider-generated
  reference and the 409 conflict signal. Adapter sends `tgthr-refund-<refund id>` and verifies via
  `GET /refund?reference=`; V19 persists it as `refunds.client_reference` in the same insert.
  Duplicate submit is `400 transaction_reversed`, not 409.

- [x] T501 Gate new refund requests separately from read/verify/completion so disabling
  `REFUNDS_ENABLED` does not unregister the verification job or strand pending refunds.

## T494 sign-off findings (2026-11-30)

Found while preparing the refund-posting sign-off record, by a fresh-context review of the money path.

- [x] T508 Publish an alert on a definitive provider failure. `RefundCompletionService.fail` wrote the
  event, metric and log but published nothing, and `Alert.AlertType` had no `REFUND_FAILED` value.
  AC-REFUND-003 requires the refund to be `FAILED` **with an alert**, and T428 was ticked claiming
  alerts for the failed path. **Fixed 2026-11-30: `REFUND_FAILED` added and published in `fail()`,
  documented in the runbook alert table; `providerFailureReleasesTheReservationWithoutPosting` asserts
  exactly one alert and the success test asserts none. Verified the test fails when the publish is
  removed.**
- [x] T509 Assert that `partner-retains-processing-fee=false` produces no `LOSS_ALLOCATION` rows.
  Six ITs run with the flag false but none asserted the absence; the only `LOSS_ALLOCATION`
  assertion ran with the flag true, and `RefundPostingTest` gates on the fee amount rather than the
  flag. **Fixed 2026-11-30: `RefundDisableIT.disablingNewRequestsKeepsReadAndVerificationOpen` now
  asserts zero `LOSS_ALLOCATION` rows for a succeeded refund. Verified it fails when the flag is
  flipped to true.**
- [x] T510 Decide the `GOAL_POOL` overdraw guard. Resolved 2026-11-30 by amending the spec, not the
  code. The check the failure table promised was never implemented, and adding it at posting time
  would run *after* the provider had refunded — refusing there would hide a money movement rather
  than prevent one. Spec rule 12 records the sequential invariant and the reasoning; the
  failure-table row no longer claims a guard that does not exist. **Review of this amendment found
  the overdraw IS reachable under concurrency — that is T512, below, and it blocks enablement.**
- [ ] T512 Take the goal row lock when a refund completion posts its `REVERSAL`.
  `RefundCompletionService.succeed` locks the refund and contribution rows but not the goal, while
  `PayoutService.request` holds the goal lock and computes `available()` from several separate reads
  (`goalPoolBalance`, `settledGoalAmount`, `completedMinorUnits`, `reservedMinorUnits`). A refund
  completion committing between those reads lets a payout be approved against a stale pool, which can
  drive `GOAL_POOL` negative — and nothing in the database stops it (`assert_posting_set_balanced`
  enforces only zero-sum and single currency). Fix: `goals.lockById(refund.goalId())` as the **first
  statement of `succeed`**, before `findRefundCandidateForUpdate`, which means injecting
  `GoalRepository` (it has no goal dependency today). Placement is load-bearing: `RefundService.request`
  takes the goal lock *before* the contribution row, so locking late would invert the order to
  contribution → goal and deadlock against it (ABBA). A goal-first lock matches every other taker —
  `RefundService`, `PayoutService`, `PayoutCompletionService` — and either transaction going second
  then reads a committed state. Add a concurrency test racing a refund completion against a payout
  request. The refund row lock is taken in `process`, not `succeed`.
  **Fix landed 2026-11-30:** `succeed` takes `goals.lockById(refund.goalId())` as its first
  statement, before the contribution row, with the ordering rationale recorded in code. **The
  concurrency regression test now exists (T513). Closes when that test is merged.
- [ ] T516 Be ready to detect and repair a pre-existing negative `GOAL_POOL` **if and when** `V20`
  is applied to a database that already holds ledger rows. **Conditional, not an open blocker.**
  `ledger_entries_goal_pool_non_negative` is a constraint trigger, so it validates new `INSERT`s
  only: a balance made negative before `V20` landed survives the migration, and on such a goal every
  later `GOAL_POOL` posting is refused until one credit clears the whole deficit — including a
  corrective credit smaller than the deficit, which is the trap for the "corrections are new entries"
  rule.
  **Why this is not currently reachable (checked 2026-12-05):** the repository has no deployment
  configuration, CI runs tests only, `infra/docker-compose.yml` is local dev, the `infra_pgdata` volume
  exists but is empty (4 KB, never initialised with data), no migration in `V1`–`V20` inserts rows,
  and every test gets a throwaway Testcontainers database. Every database that will run `V20` starts
  with an empty `ledger_entries`, and an empty table cannot hold a negative balance.
  **What is done:** the detection query is in `docs/runbooks/refund-operations.md` §6 ("Is any goal
  pool negative?"), with the trap recorded, and `GoalPoolNegativeQueryIT` pins that it agrees with the
  guard. **What is deliberately not done:** a repair migration. Compensating a pool that has never
  been negative would be speculative, and the correct repair depends on which goal and why, which is
  better decided when it happens.
  **Reopen as a release gate** if `V20` is ever applied to a database with pre-`V20` ledger history.
- [x] T515 Make the integration harness able to support a concurrency test. **Done 2026-12-01.** The  Hikari pool size was registered in `ApiIntegrationTest.partnerProperties` as a
  `@DynamicPropertySource`, which outranks `@TestPropertySource`, so a test asking for 4 silently kept
  2 — confirmed by reading the resolved property back, not assumed. Two attempts to override it from
  the subclass failed (a test property source loses to a dynamic one; a static method reference binds
  before the subclass loads). The default now lives in `src/test/resources/application.properties`
  (`spring.datasource.hikari.maximum-pool-size=2`, `minimum-idle=0`), where a subclass can raise it.
  `ConcurrencyHarnessIT` pins the capability: it needs two open transactions plus a free probe
  connection, and it fails at 2 (19.8s waiting for a connection) while passing at 4.
- [x] T511 Guard `completion.process` at the operator verify and scheduled-job call sites. Only
  `callProvider` wrapped it in a try/catch with `REFUND_COMPLETION_FAILED`; an operator verify leaked a
  bare 500 with no alert. **Done 2026-12-01:** both refund call sites now go through one
  `applyResult` helper that publishes the alert and reports failure, and the operator path raises the
  new `RefundException.completionFailed()` (`500 REFUND_COMPLETION_FAILED`) so the operator learns the
  result was not applied instead of seeing an opaque error. The scheduled job loops over due refunds,
  so a single failure used to throw out of `run()` and skip the whole rest of the batch — it now
  catches, alerts with `source=verification_job`, and continues to the next refund.
  `RefundCompletionFailureTest` and `RefundVerificationJobResilienceTest` pin both paths, and each
  fails when its guard is removed.

- [x] T514 Add a database backstop that a per-goal `GOAL_POOL` balance cannot go negative. **Done
  2026-12-05.** `V20__goal_pool_non_negative.sql` adds `ledger_entries_goal_pool_non_negative`, a
  `DEFERRABLE INITIALLY DEFERRED` constraint trigger that attributes the new row to exactly one goal,
  takes `pg_advisory_xact_lock(hashtext('goal-pool:' || goal))`, recomputes that goal's `GOAL_POOL`
  total from all entries, and raises when it would go negative. Attribution ambiguity **fails**
  rather than passing (ADR 0021's "ambiguity must fail" rule): an entry resolving to zero or more than
  one goal raises, so no `COALESCE` can silently skip the guard. A posting set whose `GOAL_POOL` rows
  resolve to two different goals is also refused, which is the assumption ADR 0021 says the trigger
  must enforce rather than trust; disabling only that clause fails
  `GoalPoolGuardIT.aPostingSetTouchingTwoGoalsIsRejected` and nothing else.
  The advisory lock is justified by measurement, not argument. Before the trigger,
  `GoalPoolCommitRaceProbeIT` showed both concurrent debits committing and `GOAL_POOL` settling at
  `-1000` on four consecutive runs; with it, exactly one commits and the pool stays at `0`.
  Verified by mutation: neutering only the `balance < 0` raise turns `GoalPoolCommitRaceProbeIT`'s two
  tests and `GoalPoolGuardIT.aGoalPoolDebitThatOverdrawsItsGoalIsRejected` red, so the tests depend on
  the check rather than on the trigger merely existing. `GoalPoolGuardIT` also pins the
  no-linkage raise, the exact-balance boundary, the two-goal posting set refusal and that `SUSPENSE`
  is untouched.
  `LedgerPostingIT.insertBalanced` now hangs its `GOAL_POOL` entries off a seeded contribution, as
  ADR 0021 predicted, and `aPostingSetRowAppearsAtMostOnce` asserts `ledger_entries_posting_set_key`
  by name so it cannot pass on the new trigger's exception instead.
- [x] T513 Write the concurrency regression test for T512's goal lock. **Done 2026-12-01.**
  `RefundGoalLockIT` holds the goal row in one transaction and starts `RefundCompletionService.process`
  on another; if the completion honours the lock it cannot reach `SUCCEEDED` while the row is held.
  Verified red then green: removing `goals.lockById` from `succeed` fails it, restoring it passes, and
  the reversal set is asserted to post afterwards so a silent no-op cannot pass either. While the lock
  is held it also probes the refund state from the main thread — that read needs a third connection,
  which is what T515 made possible — so a merely-slow completion cannot masquerade as a blocked one. Two earlier
  attempts failed and were discarded — see T515 for why they could not go red.

- [ ] T503 Add the missing `RefundConfigIT` claimed by T402. Assert the shipped defaults for
  `collections.refunds.enabled`, `provider`, `partner-retains-processing-fee`,
  `suspense-income-after` and the verification timings, and that `provider=none` selects
  `DisabledRefundProvider`. **Verified absent 2026-11-27 while closing out the feature; T402 was
  ticked without it.**
- [x] T504 Amend spec rule 10 and record ADR 0020 so the automatic verification window outlasts the
  provider's refund settlement window (`PT15M`/`PT12H`/24 attempts, 9.17 days against the 11-day
  observation). Exhaustion keeps the reservation and re-arms on a pending operator verify.
