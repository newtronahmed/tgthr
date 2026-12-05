-- ADR 0021 / T514: make a negative per-goal GOAL_POOL balance unrepresentable.
--
-- INV-LEDGER-003 states that a goal pool is never negative. Before this migration that was a
-- property of application lock ordering, which T512 showed is forgettable: the refund completion
-- path posted a REVERSAL without the goal row lock a payout relies on. `assert_posting_set_balanced`
-- cannot help, because it asserts that a posting set nets to zero and says nothing about a per-goal
-- floor.
--
-- `GoalPoolCommitRaceProbeIT` measured the gap the deferred evaluation leaves open: two concurrent
-- transactions each debited a pool holding exactly one debit's worth, both committed, and the pool
-- settled at -1000 with no error raised. Each trigger invocation evaluated against a snapshot that
-- excluded the other transaction's row. The per-goal advisory lock below is what closes that window;
-- it is the mechanism, not an optimisation.
--
-- This depends on READ COMMITTED. Each statement takes a fresh snapshot, so a writer that waited on
-- the lock re-reads against a view that includes the predecessor's committed rows. Under REPEATABLE
-- READ the snapshot predates the wait and the guard would pass when it should fail. The application
-- uses the default isolation level; revisit this trigger if that ever changes.

-- Keeps the per-goal aggregate a bounded scan of that goal's GOAL_POOL history rather than a walk
-- over every ledger row. ADR 0021 flags this cost as the main ongoing price of the guard.
CREATE INDEX idx_ledger_entries_goal_pool
    ON ledger_entries (contribution_id, payout_id)
    WHERE account = 'GOAL_POOL';

CREATE FUNCTION assert_goal_pool_non_negative() RETURNS trigger
LANGUAGE plpgsql
AS $$
DECLARE
    resolved_goal UUID;
    goal_count INTEGER;
    balance BIGINT;
BEGIN
    -- Only GOAL_POOL entries are constrained. Every other account may legitimately be negative
    -- (PLATFORM_LOSS, the PARTNER_HELD obligation in ADR 0018) or carry no goal at all (settlement
    -- postings), so the guard must not touch them.
    IF NEW.account <> 'GOAL_POOL' THEN
        RETURN NULL;
    END IF;

    -- Attribute the entry to exactly one goal. ADR 0021 requires ambiguity to fail rather than
    -- pass: a COALESCE would silently pick one goal when an entry carries both linkage columns, and
    -- skip the guard entirely when it carries neither. Either would reintroduce the forgetful-writer
    -- class this trigger exists to close.
    SELECT count(*)
    INTO goal_count
    FROM (
        SELECT c.goal_id
        FROM contributions c
        WHERE NEW.contribution_id IS NOT NULL AND c.id = NEW.contribution_id
        UNION
        SELECT p.goal_id
        FROM payouts p
        WHERE NEW.payout_id IS NOT NULL AND p.id = NEW.payout_id
    ) attributed;

    IF goal_count IS DISTINCT FROM 1 THEN
        RAISE EXCEPTION
            'GOAL_POOL entry cannot be attributed to exactly one goal (resolved %); an '
            'unattributable posting would bypass the non-negative goal pool guard',
            coalesce(goal_count, 0)
            USING ERRCODE = 'check_violation';
    END IF;

    SELECT c.goal_id
    INTO resolved_goal
    FROM contributions c
    WHERE NEW.contribution_id IS NOT NULL AND c.id = NEW.contribution_id;

    IF resolved_goal IS NULL THEN
        SELECT p.goal_id
        INTO resolved_goal
        FROM payouts p
        WHERE NEW.payout_id IS NOT NULL AND p.id = NEW.payout_id;
    END IF;

    -- Serialise same-goal evaluation so the aggregate below includes every committed predecessor.
    -- Namespaced to avoid colliding with the advisory locks already used for OTP challenges
    -- (hashtext of the phone hash) and operator guards (hashtext of a literal).
    PERFORM pg_advisory_xact_lock(hashtext('goal-pool:' || resolved_goal::text));

    -- Mirrors PayoutRepository.goalPoolBalance: a contribution OR a payout attributes an entry. The
    -- two agree only while the ambiguity raise above is in force, because that `or` would
    -- double-count an entry carrying both linkage columns.
    SELECT coalesce(
               sum(CASE WHEN le.direction = 'CREDIT' THEN le.amount_minor_units
                        ELSE -le.amount_minor_units END), 0)
    INTO balance
    FROM ledger_entries le
    LEFT JOIN contributions c ON c.id = le.contribution_id
    LEFT JOIN payouts p ON p.id = le.payout_id
    WHERE le.account = 'GOAL_POOL'
      AND (c.goal_id = resolved_goal OR p.goal_id = resolved_goal);

    IF balance < 0 THEN
        RAISE EXCEPTION
            'goal % pool would go negative (% minor units); INV-LEDGER-003 forbids it',
            resolved_goal, balance
            USING ERRCODE = 'check_violation';
    END IF;

    RETURN NULL;
END;
$$;

CREATE CONSTRAINT TRIGGER ledger_entries_goal_pool_non_negative
AFTER INSERT ON ledger_entries
DEFERRABLE INITIALLY DEFERRED
FOR EACH ROW EXECUTE FUNCTION assert_goal_pool_non_negative();
