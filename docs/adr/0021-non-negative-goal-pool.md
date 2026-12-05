# ADR 0021: A negative goal pool is unrepresentable in the database

- Status: Accepted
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

The trigger resolves the affected goal from the new row — **raising if that resolves to zero or more
than one goal** — recomputes that goal's `GOAL_POOL` total from all entries, and raises if it is
negative. It does not use a bare `coalesce`; see "Ambiguity must fail, not pass". It is deferred so that the two halves of a posting set —
and any multi-statement posting — are visible together, exactly as the balance trigger already
requires.

We will add a partial index on `GOAL_POOL` entries to make the recompute a range scan rather than a
full table scan.

Crucially, the trigger **raises rather than skips** when a `GOAL_POOL` entry cannot be attributed to
exactly one goal, and it takes a per-goal advisory lock so that two concurrent writers cannot each
pass the check against a snapshot that excludes the other. See below for why that lock is the
mechanism rather than an optimisation.

## Why the trigger takes a per-goal advisory lock

The hazard is **not** a deadlock. A plain `SELECT` aggregate under `READ COMMITTED` never waits on
another transaction: per the PostgreSQL manual it "sees only data committed before the query began;
it never sees either uncommitted data or changes committed by concurrent transactions during the
query's execution". A scanning read therefore cannot cycle with anything, and a lock-free aggregate
cannot deadlock. An earlier draft of this ADR claimed it could; that was wrong.

The real hazard is worse, because it is silent. A deferred constraint trigger evaluates at commit
against the transaction's own snapshot, which **cannot see another in-flight transaction's posting**.
Two writers posting to the same goal concurrently each evaluate a total that excludes the other's
rows, both see a non-negative balance, and both commit. The result is a permanently negative
`GOAL_POOL` — precisely the state `INV-LEDGER-003` forbids — reached without any error at all. The
existing `ledger_entries_balanced` trigger has the same shape but is not exposed to it, because a
single posting set is written by one transaction.

Serialising the evaluation per goal removes the window. A transaction that holds the goal's advisory
lock knows every earlier same-goal writer has committed, so its snapshot includes them; the next
writer blocks until this one commits, then reads the up-to-date total. That is what the advisory lock
buys, and it is not optional machinery — it is the mechanism, not belt-and-braces.

The lock is `pg_advisory_xact_lock`, taken at the start of the trigger, released at commit.

**This depends on `READ COMMITTED` and would silently stop working under `REPEATABLE READ`.** Under
READ COMMITTED each statement takes a fresh snapshot, so a writer that waited on the lock re-evaluates
against a view including the predecessor's just-committed rows. Under REPEATABLE READ the
transaction's snapshot predates the wait, the aggregate would still exclude those rows, and the guard
would pass when it should fail. The application uses the default isolation level; if that ever
changes, this trigger must be revisited rather than assumed to still hold. It must be
**namespaced**: the codebase already uses advisory locks for OTP challenges
(`OtpChallengeRepository`) and operator guards (`OperatorRepository`), so a bare hash of the goal id
could collide across domains. A distinct literal prefix per use avoids that.

One assumption this rests on, and which the implementation should assert rather than trust: **no
posting set touches more than one goal's `GOAL_POOL`**. A transaction that acquired two goal locks
could form a cycle with another doing the same in the opposite order. Today no set does, but the
trigger should reject a set whose `GOAL_POOL` entries resolve to more than one goal, so the assumption
cannot be broken silently.

## Ambiguity must fail, not pass

`coalesce` would silently do the wrong thing in two cases, and either would reintroduce the
forgetful-writer class this ADR exists to close:

- an entry that resolves to **no** goal — the guard would skip it entirely;
- an entry that resolves to **more than one** goal — the guard would pick one and ignore the other.

Both must **raise**, turning an unattributable posting into a failed transaction rather than a
silently unguarded one. No current writer hits either case (verified: `contributions.goal_id` and
`payouts.goal_id` are both `NOT NULL`, and no writer sets both linkage columns). Integration-test
fixtures do insert raw `ledger_entries` rows, and one helper writes `GOAL_POOL` entries with neither
linkage column — `LedgerPostingIT.insertBalanced`, which will need a goal when the trigger lands.
Every other raw insert in the suite is attributed. Note also that
`LedgerPostingIT.aPostingSetRowAppearsAtMostOnce` asserts a `DataIntegrityViolationException` that
today comes from the unique constraint; once the raise exists the same insert could trip the
ambiguity rule instead, so that test should assert on the specific constraint rather than the
exception type.

The derivation must also match the one the application already uses in
`PayoutRepository.goalPoolBalance` (`c.goal_id = ? or p.goal_id = ?`). The two agree **only while the
ambiguity raise is in force**: `or` would double-count an entry carrying both linkage columns, while
resolution picks one, and only the raise guarantees the both-set case never occurs. A test should
assert the trigger's total equals `goalPoolBalance` for the same goal.

## Consequences

**Good**

- The **non-negative half** of `INV-LEDGER-003` becomes structural rather than a property of
  application discipline. A future writer that forgets the goal lock gets a failed transaction
  instead of a silent negative balance. (The other half — "payouts cannot exceed the settled
  available balance" — is the ADR 0014 eligibility rule and stays application-enforced; this ADR
  does not make it structural.)
- It closes the class T512 belongs to, not just the instance. Once T513's regression test exists it
  becomes defence-in-depth rather than the only thing standing between the code and an overdraw;
  today neither the test nor the trigger is in place.
- It matches how the other ledger invariants are enforced, so the ledger's guarantees are uniform.

**Costs and risks**

- **Every `GOAL_POOL` posting pays an aggregate.** The partial index keeps it bounded to one goal's
  history, but a long-lived goal accumulates entries. On the current volumes this is microseconds;
  it is the reason for measuring before assuming.
- **Advisory locks introduce a lock key space.** Two goals could hash to the same key and serialize
  needlessly. Harmless (a rare wait), and reproducible only under load. The key must be namespaced
  against the advisory locks already used for OTP challenges and operator guards.
- **The concurrency window must be tested to be believed.** The commit-time snapshot race that
  justifies the advisory lock cannot be shown by a single-threaded test. The implementation needs two
  concurrent transactions posting to one goal that must not both commit; the existing integration
  harness caps its pool at 2, which starves exactly that test (T513 records the same obstacle), so the
  harness has to be lifted first.

  **Discharged 2026-12-05.** T515 lifted the harness cap, and `GoalPoolCommitRaceProbeIT` has now
  measured the race against a real database rather than leaving it reasoned. Two concurrent
  transactions each posted a `GOAL_POOL` debit of `1000` against a pool holding `1000`; both
  committed and the pool settled at `-1000`, reproducibly across four runs, with no error raised.
  `ledger_entries_balanced` does not catch it: it checks per-set zero-sum, not the per-goal floor.
  The question is settled and the design below stands as written — the advisory lock is the
  mechanism, not an optimisation.

  **Implemented in `V20__goal_pool_non_negative.sql`** as `ledger_entries_goal_pool_non_negative`.
  With the trigger in place the same race leaves one commit and a pool of `0`. Neutering only the
  `balance < 0` raise turns that test red, so the guard is load-bearing rather than decorative.
- **The aggregate cost must be measured, not assumed.** The partial index is proposed to keep it
  bounded to one goal's history; if it still proves material on a long-lived goal, the `goal_id`
  column becomes the better trade.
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
| Add a `NOT NULL goal_id` column to `ledger_entries` and index it | The stronger option: it fixes the ergonomics **and** structurally removes the both/neither attribution ambiguity, at the cost of a schema change on the immutability-critical table plus a backfill. Worth serious consideration if the aggregate proves expensive, or if attribution ambiguity turns out to be a real risk rather than a theoretical one. |
| Enforce in the application only, with a shared helper every writer must call | Centralises the logic but remains forgettable; the failing writer is the one that doesn't call the helper. |
| Deferred trigger with a lock-free aggregate | Silently allows a permanent negative pool: two same-goal writers each evaluate against a snapshot excluding the other, and both commit. It is only safe for writers that already hold the application goal lock — which is exactly the class of writer this ADR exists to catch. |
| Enforce at `SERIALIZABLE` isolation instead | Would prevent the anomaly without application awareness, but imposes retry logic across the whole application and turns every write path into a potential serialization failure. Far larger blast radius than one advisory lock. |
