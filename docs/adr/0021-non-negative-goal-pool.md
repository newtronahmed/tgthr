# ADR 0021: A negative goal pool is unrepresentable in the database

- Status: Proposed
- Date: 2026-12-01
- Deciders: repository owner (CODEOWNER `ledger/`, `payments/`)
- Constitution articles touched: Article I.1 (money movements are ledger entries), Article I.2
  (postings are double-entry), Article IV.1 (correctness is enforced by the database, not by locks or
  caches)

## Context

`INV-LEDGER-003` states: *"A goal pool balance is never negative; payouts cannot exceed the settled
available balance."*

Two of the three invariants around it are enforced structurally. `INV-LEDGER-001` (a posting set nets
to zero) and `INV-LEDGER-007` (no cross-currency arithmetic) are enforced by the deferred constraint
trigger `ledger_entries_balanced`. `INV-LEDGER-003` is not enforced by the database at all — it
depends entirely on application code taking the right row lock in the right order.

That dependency has already failed once. In 2026-11-30 the refund completion path posted a `REVERSAL`
without the goal row lock that payout requests rely on (T512), which allowed a payout to be approved
against a stale pool. The fix was to add the missing lock. The vulnerability class remains: **every
future writer of a `GOAL_POOL` debit must remember the lock**, and nothing catches the one that
forgets except a reviewer reading carefully.

Two facts constrain the solution:

1. **`ledger_entries` has no `goal_id`.** A goal is derived by joining `contributions.goal_id` or
   `payouts.goal_id`. There is no single column to index or group by, and an entry can legitimately
   reference neither (a settlement posting), or in principle both.
2. **Balance is derived on every read** (`INV-LEDGER-006`); no column stores it. A trigger must
   recompute from entries, not consult a stored figure.

Verified at drafting time, and load-bearing for the design: no writer sets both `contribution_id` and
`payout_id` on one entry. `post` sets only `contribution_id`, `postPayout` only `payout_id`, and
`postRefund` sets `contribution_id` **and** `refund_id`. So a `coalesce(contributions.goal_id,
payouts.goal_id)` derivation attributes every existing `GOAL_POOL` entry to exactly one goal. If a
future writer ever sets both, the coalesce would silently pick one and the guard would miss the other
— which is why the trigger must be accompanied by a test that every `GOAL_POOL` writer's entries
resolve to the expected goal, not just a test of the negative case.

Existing indexes cover `posting_set_id`, `contribution_id` and `payout_id`; none covers
`(account, …)` for a per-goal aggregate.

## Decision

We will make a negative per-goal `GOAL_POOL` balance unrepresentable with a **deferred constraint
trigger** over `ledger_entries`, evaluated at commit, in the same spirit as the existing balance
trigger.

The trigger derives the affected goal ids from the new row
(`coalesce(contributions.goal_id, payouts.goal_id)`), recomputes that goal's `GOAL_POOL` total from
all entries, and raises if any is negative. It is deferred so that the two halves of a posting set —
and any multi-statement posting — are visible together, exactly as the balance trigger already
requires.

We will add a partial index on `GOAL_POOL` entries to make the recompute a range scan rather than a
full table scan.

Crucially, the trigger **raises rather than waits**. See the deadlock analysis below; this is the
constraint that makes the design implementable.

## Deadlock analysis — the reason for "raise, not wait"

> **Status of this section: reasoned, not measured.** It is written from Postgres lock semantics, not
> from a reproduction — Docker's runtime was broken when this ADR was drafted, so no experiment was
> run. The implementation must include a concurrency test that reproduces the contended case and
> asserts no deadlock; if that test cannot be written, the advisory-lock variant is not justified by
> evidence and this ADR should be reopened rather than implemented on argument alone.

A naive per-goal aggregate is not an indexable query. It is a scan over `GOAL_POOL` entries, and under
`READ COMMITTED` that scan must re-read rows whose posting sets commit while it runs, so it can wait
on other transactions' locks. If two transactions each post new `GOAL_POOL` rows for different goals
and their scans begin at opposite ends of the heap, each waits on the other's uncommitted row — a
deadlock, and worse, one **created by the guard itself**.

This is not hypothetical: check the scan direction against the physical order. If a new entry is
appended at the end of the heap and the scan begins at the start, a transaction holding an early row
and waiting on a late one will cycle with its mirror image.

The design must therefore be one of:

- **(chosen)** the trigger reads with a snapshot that cannot block, and raises on a negative total.
  A false negative at the instant of commit is acceptable because the invariant is re-checked on the
  next posting to the same goal; a false positive (refusing a legitimate posting) is not, so the
  check must not be fooled by uncommitted rows. Implementable as a `SECURITY DEFINER` function that
  reads with `READ COMMITTED` but uses `FOR SHARE SKIP LOCKED`-style access, or by taking an
  **advisory lock keyed on the goal id** first, which serializes only writers to the same goal and
  eliminates the cross-goal cycle entirely.
- **(rejected)** a plain aggregate scan. Deadlock-prone, and it would deadlock the very writers it
  protects.

The advisory-lock variant is simpler to reason about and is the intended implementation: `pg_advisory_xact_lock`
on a hash of the goal id, taken at the start of the trigger, gives a total order per goal and is
released at commit. Cross-goal cycles cannot form because no transaction ever waits on a second goal.

## Consequences

**Good**

- `INV-LEDGER-003` becomes structural rather than a property of application discipline. A future
  writer that forgets the goal lock gets a failed transaction instead of a silent negative balance.
- It closes the class T512 belongs to, not just the instance. T513's regression test becomes
  defence-in-depth rather than the only thing standing between the code and an overdraw.
- It matches how the other ledger invariants are enforced, so the ledger's guarantees are uniform.

**Costs and risks**

- **Every `GOAL_POOL` posting pays an aggregate.** The partial index keeps it bounded to one goal's
  history, but a long-lived goal accumulates entries. On the current volumes this is microseconds;
  it is the reason for measuring before assuming.
- **Advisory locks introduce a lock key space.** Two goals could hash to the same key and serialize
  needlessly. Harmless (a rare wait), and reproducible only under load.
- **The deadlock analysis is reasoned, not measured.** If the implementation's concurrency test cannot
  reproduce a contended case, the advisory-lock variant is unjustified — fall back to the plain
  aggregate and see whether the deadlock is real before adding machinery for it. Do not implement on
  argument alone.
- **A trigger is harder to change than code.** Once accepted it is a schema migration to alter, and a
  bug in it blocks all ledger writes. It needs its own tests against a real database, including the
  negative case, which means a test that inserts a deliberately unbalanced-by-goal set and asserts
  the commit fails.
- **It does not remove the need for the application lock.** The lock keeps the *read-modify-write* of
  `available()` consistent; the trigger only refuses an impossible end state. Both belong.

## Alternatives considered

| Option | Why not |
| --- | --- |
| Keep relying on application locks (status quo) | Already failed once (T512); every new writer must remember, and a reviewer must notice. Article IV.1 says correctness is enforced by the database, not by locks. |
| Store a `goal_pool_balance` column and constrain it `>= 0` | Violates `INV-LEDGER-006` (no stored balances) and adds a second source of truth to keep in sync. |
| Add a `goal_id` column to `ledger_entries` and index it | Much better ergonomics and a trivially checkable constraint, but it is a schema change on the immutability-critical table and needs backfill for existing rows; the derived join is adequate. Worth revisiting if the aggregate ever becomes a performance problem. |
| Enforce in the application only, with a shared helper every writer must call | Centralises the logic but remains forgettable; the failing writer is the one that doesn't call the helper. |
| Deferred trigger with a plain aggregate scan | Deadlock-prone, as analysed above. |
