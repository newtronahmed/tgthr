package com.groupcollections.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.groupcollections.support.ApiIntegrationTest;
import com.groupcollections.support.Criterion;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;

/**
 * T514 / ADR 0021: `ledger_entries_goal_pool_non_negative` must refuse an overdraw and must fail on
 * ambiguity rather than pass. `GoalPoolCommitRaceProbeIT` covers the concurrency window; this
 * covers the single-statement rules, including the two "ambiguity must fail" cases the ADR calls
 * out.
 */
class GoalPoolGuardIT extends ApiIntegrationTest {

  @Autowired private com.groupcollections.payout.PayoutRepository payouts;

  @Test
  @Criterion("INV-LEDGER-003")
  void aGoalPoolDebitThatOverdrawsItsGoalIsRejected() {
    UUID contributionId = contributionWithPoolOf(1_000);

    assertThatThrownBy(() -> postDebit(contributionId, 1_001, "overdraw-check"))
        .isInstanceOf(DataIntegrityViolationException.class)
        .hasMessageContaining("pool would go negative");

    assertThat(goalPoolBalance(contributionId)).isEqualTo(1_000);
  }

  @Test
  void aGoalPoolDebitEqualToTheBalanceIsAllowed() {
    UUID contributionId = contributionWithPoolOf(1_000);

    postDebit(contributionId, 1_000, "exact-balance");

    assertThat(goalPoolBalance(contributionId)).isZero();
  }

  @Test
  void aGoalPoolEntryWithNoLinkageIsRejectedRatherThanSkipped() {
    // The ADR's first ambiguity case: an entry that resolves to no goal must raise, otherwise the
    // guard would simply not run for it and the forgetful-writer class would be back.
    UUID unattributed = UUID.randomUUID();
    assertThatThrownBy(
            () ->
                jdbc.update(
                    """
                    insert into ledger_entries
                        (posting_set_id, account, entry_type, direction, amount_minor_units,
                         currency_code)
                    values (?, 'GOAL_POOL', 'ADJUSTMENT', 'CREDIT', 500, 'GHS'),
                           (?, 'PARTNER_HELD', 'ADJUSTMENT', 'DEBIT', 500, 'GHS')
                    """,
                    unattributed,
                    unattributed))
        .isInstanceOf(DataIntegrityViolationException.class)
        .hasMessageContaining("cannot be attributed to exactly one goal");
  }

  @Test
  void aPostingSetTouchingTwoGoalsIsRejected() {
    // ADR 0021: a transaction holding two goal locks could cycle with another taking them in the
    // opposite order, so the set must be refused. `ledger_entries_payout_link_check` forces
    // entry_type PAYOUT when a payout_id is present, so the second row is a PAYOUT row that also
    // carries a contribution_id from the other goal.
    UUID firstContribution = contributionWithPoolOf(1_000);
    UUID secondContribution = contributionWithPoolOf(1_000);
    UUID secondGoalPayout = payoutFor(secondContribution);
    UUID postingSet = UUID.randomUUID();

    assertThatThrownBy(
            () ->
                jdbc.update(
                    """
                    insert into ledger_entries
                        (posting_set_id, contribution_id, payout_id, account, entry_type, direction,
                         amount_minor_units, currency_code)
                    values (?, ?, NULL, 'GOAL_POOL', 'ADJUSTMENT', 'CREDIT', 500, 'GHS'),
                           (?, ?, ?, 'GOAL_POOL', 'PAYOUT', 'DEBIT', 500, 'GHS')
                    """,
                    postingSet,
                    firstContribution,
                    postingSet,
                    secondContribution,
                    secondGoalPayout))
        .isInstanceOf(DataIntegrityViolationException.class)
        .hasMessageContaining("touches more than one goal");
  }

  @Test
  void theGuardAgreesWithTheReadModelForTheSameGoal() {
    // ADR 0021: the trigger's aggregate duplicates PayoutRepository.goalPoolBalance, so a drift
    // between the two would let the guard pass or fail on a number the application never sees.
    UUID contributionId = contributionWithPoolOf(1_000);
    UUID goalId =
        jdbc.queryForObject(
            "select goal_id from contributions where id = ?", UUID.class, contributionId);
    UUID debitSet = UUID.randomUUID();
    jdbc.update(
        """
        insert into ledger_entries
            (posting_set_id, contribution_id, account, entry_type, direction, amount_minor_units,
             currency_code)
        values (?, ?, 'GOAL_POOL', 'ADJUSTMENT', 'DEBIT', 400, 'GHS'),
               (?, ?, 'PARTNER_HELD', 'ADJUSTMENT', 'CREDIT', 400, 'GHS')
        """,
        debitSet,
        contributionId,
        debitSet,
        contributionId);

    assertThat(payouts.goalPoolBalance(goalId).minorUnits()).isEqualTo(600);
    assertThat(goalPoolBalance(contributionId)).isEqualTo(600);
  }

  @Test
  void aSuspenseEntryIsNotSubjectToTheGoalFloor() {
    // SUSPENSE is a different account and may legitimately be debited without a goal; the guard
    // must ignore it entirely or it would block the reconciliation path.
    UUID postingSet = UUID.randomUUID();
    jdbc.update(
        """
        insert into ledger_entries
            (posting_set_id, account, entry_type, direction, amount_minor_units, currency_code)
        values (?, 'SUSPENSE', 'ADJUSTMENT', 'DEBIT', 500, 'GHS'),
               (?, 'PARTNER_HELD', 'ADJUSTMENT', 'CREDIT', 500, 'GHS')
        """,
        postingSet,
        postingSet);

    assertThat(
            jdbc.queryForObject(
                "select count(*) from ledger_entries where posting_set_id = ?",
                Integer.class,
                postingSet))
        .isEqualTo(2);
  }

  private UUID contributionWithPoolOf(long amount) {
    String slug = insertGoal("goal-pool-guard", "OPEN", null);
    UUID goalId = jdbc.queryForObject("select id from goals where slug = ?", UUID.class, slug);
    UUID contributionId =
        jdbc.queryForObject(
            """
            insert into contributions
                (id, goal_id, amount_minor_units, processing_fee_minor_units,
                 platform_fee_minor_units, total_minor_units, currency_code, state,
                 provider_reference, payer_phone_ciphertext, payer_phone_hash, idempotency_key,
                 confirmed_at)
            values (gen_random_uuid(), ?, ?, 0, 0, ?, 'GHS', 'CONFIRMED', ?, ?, ?, ?, now())
            returning id
            """,
            UUID.class,
            goalId,
            amount,
            amount,
            "guard-" + UUID.randomUUID(),
            new byte[32],
            new byte[32],
            "guard-" + UUID.randomUUID());
    UUID seedGroup = UUID.randomUUID();
    jdbc.update(
        """
        insert into ledger_entries
            (posting_set_id, contribution_id, account, entry_type, direction, amount_minor_units,
             currency_code)
        values (?, ?, 'GOAL_POOL', 'CONTRIBUTION', 'CREDIT', ?, 'GHS'),
               (?, ?, 'PARTNER_HELD', 'CONTRIBUTION', 'DEBIT', ?, 'GHS')
        """,
        seedGroup,
        contributionId,
        amount,
        seedGroup,
        contributionId,
        amount);
    return contributionId;
  }

  private UUID payoutFor(UUID contributionId) {
    UUID goalId =
        jdbc.queryForObject(
            "select goal_id from contributions where id = ?", UUID.class, contributionId);
    UUID userId =
        jdbc.queryForObject(
            """
            insert into users (phone_ciphertext, phone_hash)
            values (?, ?)
            returning id
            """,
            UUID.class,
            new byte[32],
            new byte[32]);
    return jdbc.queryForObject(
        """
        insert into payouts
            (id, goal_id, requested_by, amount_minor_units, fee_minor_units, net_minor_units,
             state, idempotency_key, completed_at)
        values (gen_random_uuid(), ?, ?, 500, 0, 500, 'COMPLETED', ?, now())
        returning id
        """,
        UUID.class,
        goalId,
        userId,
        "guard-payout-" + UUID.randomUUID());
  }

  private void postDebit(UUID contributionId, long amount, String postingSetSeed) {
    UUID postingSet = UUID.nameUUIDFromBytes(postingSetSeed.getBytes());
    jdbc.update(
        """
        insert into ledger_entries
            (posting_set_id, contribution_id, account, entry_type, direction, amount_minor_units,
             currency_code)
        values (?, ?, 'GOAL_POOL', 'ADJUSTMENT', 'DEBIT', ?, 'GHS'),
               (?, ?, 'PARTNER_HELD', 'ADJUSTMENT', 'CREDIT', ?, 'GHS')
        """,
        postingSet,
        contributionId,
        amount,
        postingSet,
        contributionId,
        amount);
  }

  private long goalPoolBalance(UUID contributionId) {
    Long balance =
        jdbc.queryForObject(
            """
            select coalesce(sum(case when le.direction = 'CREDIT'
                                     then le.amount_minor_units
                                     else -le.amount_minor_units end), 0)
            from ledger_entries le
            join contributions c on c.id = le.contribution_id
            where le.account = 'GOAL_POOL' and c.id = ?
            """,
            Long.class,
            contributionId);
    return balance == null ? 0 : balance;
  }
}
