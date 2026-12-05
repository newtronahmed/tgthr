package com.groupcollections.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import com.groupcollections.support.ApiIntegrationTest;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * T516: the runbook's "is any goal pool negative?" query must agree with the guard.
 *
 * <p>The query in `docs/runbooks/refund-operations.md` §6 exists to answer, during an incident,
 * whether a per-goal `GOAL_POOL` balance is negative — the state `INV-LEDGER-003` forbids. It has
 * to use the same attribution as {@code ledger_entries_goal_pool_non_negative} and {@code
 * PayoutRepository.goalPoolBalance}, or a clean result would mean nothing.
 *
 * <p>The query text is duplicated in this class deliberately: a runbook query nobody executes
 * cannot be tested any other way, and drift between the two is the failure this test exists to
 * catch.
 *
 * <p>V20 makes a negative pool unreachable through normal writes, so the negative case disables the
 * trigger, seeds the bad row, and re-enables it. That is DDL and commits implicitly, so it is done
 * in a {@code try/finally} and by disabling rather than dropping: the exact shipped trigger
 * survives instead of being rebuilt from a string.
 */
class GoalPoolNegativeQueryIT extends ApiIntegrationTest {

  /** Keep in step with `docs/runbooks/refund-operations.md` §6. */
  private static final String NEGATIVE_GOAL_POOLS =
      """
      select coalesce(c.goal_id, p.goal_id) as goal_id,
             sum(case when le.direction = 'CREDIT' then le.amount_minor_units
                      else -le.amount_minor_units end) as balance_minor_units
      from ledger_entries le
      left join contributions c on c.id = le.contribution_id
      left join payouts p on p.id = le.payout_id
      where le.account = 'GOAL_POOL'
      group by coalesce(c.goal_id, p.goal_id)
      having sum(case when le.direction = 'CREDIT' then le.amount_minor_units
                      else -le.amount_minor_units end) < 0
      order by goal_id
      """;

  @Test
  void theIncidentQueryIsSilentOnAHealthyPool() {
    UUID contributionId = contributionWithPoolOf(1_000);
    UUID goalId = goalOf(contributionId);

    // Scoped to this goal because another test in the class seeds a genuinely negative one, and the
    // query is global by design.
    assertThat(negativeGoals()).noneMatch(goal -> goal.goalId().equals(goalId));

    // Spending the pool exactly still leaves nothing negative to report.
    postDebit(contributionId, 1_000);

    assertThat(negativeGoals()).noneMatch(goal -> goal.goalId().equals(goalId));
  }

  @Test
  void theIncidentQueryReportsTheGoalThatIsNegative() {
    UUID contributionId = contributionWithPoolOf(1_000);
    UUID goalId = goalOf(contributionId);

    withGuardDisabled(() -> postDebit(contributionId, 1_400));

    assertThat(negativeGoals()).contains(new NegativeGoal(goalId, -400L));
  }

  private void withGuardDisabled(Runnable seeding) {
    jdbc.execute(
        "alter table ledger_entries disable trigger ledger_entries_goal_pool_non_negative");
    try {
      seeding.run();
    } finally {
      jdbc.execute(
          "alter table ledger_entries enable trigger ledger_entries_goal_pool_non_negative");
    }
  }

  private List<NegativeGoal> negativeGoals() {
    return jdbc.query(
        NEGATIVE_GOAL_POOLS,
        (resultSet, rowNumber) ->
            new NegativeGoal(
                resultSet.getObject("goal_id", UUID.class),
                resultSet.getLong("balance_minor_units")));
  }

  private record NegativeGoal(UUID goalId, long balanceMinorUnits) {}

  private UUID goalOf(UUID contributionId) {
    return jdbc.queryForObject(
        "select goal_id from contributions where id = ?", UUID.class, contributionId);
  }

  private UUID contributionWithPoolOf(long amount) {
    String slug = insertGoal("negative-query", "OPEN", null);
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
            "negative-query-" + UUID.randomUUID(),
            new byte[32],
            new byte[32],
            "negative-query-" + UUID.randomUUID());
    UUID seedSet = UUID.randomUUID();
    jdbc.update(
        """
        insert into ledger_entries
            (posting_set_id, contribution_id, account, entry_type, direction, amount_minor_units,
             currency_code)
        values (?, ?, 'GOAL_POOL', 'CONTRIBUTION', 'CREDIT', ?, 'GHS'),
               (?, ?, 'PARTNER_HELD', 'CONTRIBUTION', 'DEBIT', ?, 'GHS')
        """,
        seedSet,
        contributionId,
        amount,
        seedSet,
        contributionId,
        amount);
    return contributionId;
  }

  private void postDebit(UUID contributionId, long amount) {
    UUID postingSet = UUID.randomUUID();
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
}
