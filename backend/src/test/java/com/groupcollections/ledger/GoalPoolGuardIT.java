package com.groupcollections.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.groupcollections.support.ApiIntegrationTest;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;

/**
 * T514 / ADR 0021: `ledger_entries_goal_pool_non_negative` must refuse an overdraw and must fail on
 * ambiguity rather than pass. `GoalPoolCommitRaceProbeIT` covers the concurrency window; this
 * covers the single-statement rules, including the two "ambiguity must fail" cases the ADR calls
 * out.
 */
class GoalPoolGuardIT extends ApiIntegrationTest {

  @Test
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
