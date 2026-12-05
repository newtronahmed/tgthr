package com.groupcollections.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import com.groupcollections.support.ApiIntegrationTest;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * ADR 0021's open question, measured rather than argued: can two concurrent transactions drive a
 * per-goal `GOAL_POOL` balance negative?
 *
 * <p>A deferred constraint trigger evaluates at commit against its own snapshot. If two writers
 * each insert a debit for the same goal and each evaluates before the other commits, neither sees
 * the other's row — both totals look non-negative and both commit, leaving the goal negative with
 * no error raised.
 *
 * <p><strong>Measured 2026-12-05: yes, it is reachable.</strong> Two transactions each debited
 * `1000` from a pool holding `1000`; both committed and the pool settled at `-1000`, reproducibly
 * across four runs. `ledger_entries_balanced` does not catch it because it asserts per-set
 * zero-sum, not a per-goal floor. ADR 0021's advisory lock is therefore justified by evidence, and
 * its unmeasured caveat is discharged.
 *
 * <p>The two tests below are a pair. `theCommitTimeSnapshotRaceIsReproducibleToday` asserts the
 * current, broken behaviour so the hole stays documented; it must be flipped in the same change
 * that lands T514's trigger. `oneOfTwoConcurrentDebitsIsRejectedOnceTheGuardExists` is that
 * change's acceptance test and is {@code @Disabled} until then. Leaving this test failing instead
 * would have been the worse option: a permanently red suite hides the next real failure.
 *
 * <p>It inserts raw ledger rows rather than posting through the services on purpose: the race is a
 * property of the deferred evaluation, and driving it through business logic would add locking that
 * hides the very thing being measured.
 */
@TestPropertySource(properties = {"spring.datasource.hikari.maximum-pool-size=4"})
class GoalPoolCommitRaceProbeIT extends ApiIntegrationTest {

  @Autowired private JdbcTemplate jdbc;
  @Autowired private PlatformTransactionManager transactionManager;

  @Test
  void theCommitTimeSnapshotRaceIsReproducibleToday() throws Exception {
    // Evidence for ADR 0021, measured 2026-12-05: both debits commit and the pool lands at -1000.
    // This test asserts the CURRENT behaviour so the hole is documented and cannot be forgotten.
    // It is expected to FAIL the day T514's trigger lands — at which point flip it to
    // `oneOfTwoConcurrentDebitsIsRejectedOnceTheGuardExists` and enable that one.
    RaceOutcome outcome = raceTwoDebits();

    assertThat(outcome.results()).containsExactly("committed", "committed");
    assertThat(outcome.poolBalance())
        .as(
            "GOAL_POOL ended at %d: the deferred trigger evaluated each transaction against a "
                + "snapshot that excluded the other, so neither saw a negative total and both "
                + "committed. INV-LEDGER-003 is violated with no error raised. ADR 0021's "
                + "advisory lock is justified by measurement, not argument.",
            outcome.poolBalance())
        .isEqualTo(-1_000L);
  }

  /**
   * T514's acceptance test, held pending until the goal-pool trigger exists. When the trigger
   * lands, remove {@code @Disabled}: the race must then produce exactly one commit and a
   * non-negative pool.
   */
  @Disabled("pending: T514 adds the per-goal GOAL_POOL floor; enable when the trigger is in place")
  @Test
  void oneOfTwoConcurrentDebitsIsRejectedOnceTheGuardExists() throws Exception {
    RaceOutcome outcome = raceTwoDebits();

    assertThat(outcome.poolBalance())
        .as("INV-LEDGER-003: GOAL_POOL is never negative")
        .isGreaterThanOrEqualTo(0);
    assertThat(outcome.results())
        .as("exactly one debit should win; both cannot")
        .containsExactlyInAnyOrder("committed", "rolled-back");
  }

  private RaceOutcome raceTwoDebits() throws Exception {
    // insertGoal returns the slug; the race needs the id the ledger attributes entries to.
    String slug = insertGoal("race-probe", "OPEN", null);
    UUID goalId = jdbc.queryForObject("select id from goals where slug = ?", UUID.class, slug);
    UUID contributionId = insertConfirmedContribution(goalId, 1_000);

    // The pool holds exactly one debit's worth.
    UUID creditSet = UUID.randomUUID();
    insertGoPoolCredit(contributionId, creditSet, 1_000);

    CountDownLatch bothInserted = new CountDownLatch(2);
    CountDownLatch release = new CountDownLatch(1);
    ExecutorService pool = Executors.newFixedThreadPool(2);
    TransactionTemplate first = new TransactionTemplate(transactionManager);
    TransactionTemplate second = new TransactionTemplate(transactionManager);
    try {
      Future<String> a =
          pool.submit(() -> debit(contributionId, 1_000, first, bothInserted, release));
      Future<String> b =
          pool.submit(() -> debit(contributionId, 1_000, second, bothInserted, release));

      boolean bothReady = bothInserted.await(10, TimeUnit.SECONDS);
      if (!bothReady) {
        release.countDown();
        // Without both transactions open there is no race to measure; report why rather than
        // letting a starved harness impersonate a passing guard.
        throw new AssertionError(
            "only "
                + (2 - bothInserted.getCount())
                + " of 2 transactions inserted its debit before commit; thread A: "
                + settled(a)
                + ", thread B: "
                + settled(b));
      }
      release.countDown();

      return new RaceOutcome(
          List.of(a.get(30, TimeUnit.SECONDS), b.get(30, TimeUnit.SECONDS)),
          goalPoolBalance(goalId));
    } finally {
      release.countDown();
      pool.shutdownNow();
    }
  }

  private record RaceOutcome(List<String> results, long poolBalance) {}

  /** Reads a future's outcome without throwing, so a stuck thread can be reported by name. */
  private static String settled(Future<String> future) {
    try {
      return future.get(5, TimeUnit.SECONDS);
    } catch (Exception failure) {
      return "not settled (" + failure.getClass().getSimpleName() + ")";
    }
  }

  private String debit(
      UUID contributionId,
      long amount,
      TransactionTemplate template,
      CountDownLatch bothInserted,
      CountDownLatch release) {
    UUID postingSetId = UUID.randomUUID();
    try {
      template.executeWithoutResult(
          status -> {
            // One complete posting set: GOAL_POOL debit against a PARTNER_HELD credit, so the set
            // nets to zero and the balance trigger is satisfied. Only the per-goal total is under
            // test. `ADJUSTMENT` so `ledger_entries_payout_link_check` does not demand a payout_id
            // (that constraint binds `PAYOUT` and `PAYOUT_FEE`).
            insertEntry(postingSetId, contributionId, "GOAL_POOL", "ADJUSTMENT", "DEBIT", amount);
            insertEntry(
                postingSetId, contributionId, "PARTNER_HELD", "ADJUSTMENT", "CREDIT", amount);
            bothInserted.countDown();
            awaitLatch(release);
          });
      return "committed";
    } catch (RuntimeException failure) {
      return "rolled-back:" + failure.getClass().getSimpleName();
    }
  }

  private UUID insertConfirmedContribution(UUID goalId, long amount) {
    return jdbc.queryForObject(
        """
        insert into contributions
            (id, goal_id, amount_minor_units, processing_fee_minor_units, platform_fee_minor_units,
             total_minor_units, currency_code, state, provider_reference, payer_phone_ciphertext,
             payer_phone_hash, idempotency_key, confirmed_at)
        values (gen_random_uuid(), ?, ?, 0, 0, ?, 'GHS', 'CONFIRMED', ?, ?, ?, ?, now())
        returning id
        """,
        UUID.class,
        goalId,
        amount,
        amount,
        "race-" + UUID.randomUUID(),
        new byte[32],
        new byte[32],
        "race-" + UUID.randomUUID());
  }

  /**
   * Seeds the pool with one balanced set. The two rows must commit together: {@code
   * ledger_entries_balanced} is a {@code DEFERRABLE INITIALLY DEFERRED} constraint trigger, so it
   * fires at the end of the enclosing transaction. Two auto-committed statements would each be its
   * own transaction, and the first would fail on its own.
   */
  private void insertGoPoolCredit(UUID contributionId, UUID postingSetId, long amount) {
    TransactionTemplate template = new TransactionTemplate(transactionManager);
    template.executeWithoutResult(
        status -> {
          insertEntry(postingSetId, contributionId, "GOAL_POOL", "CONTRIBUTION", "CREDIT", amount);
          insertEntry(
              postingSetId, contributionId, "PARTNER_HELD", "CONTRIBUTION", "DEBIT", amount);
        });
  }

  private void insertEntry(
      UUID postingSetId,
      UUID contributionId,
      String account,
      String entryType,
      String direction,
      long amount) {
    jdbc.update(
        """
        insert into ledger_entries
            (posting_set_id, contribution_id, account, entry_type, direction,
             amount_minor_units, currency_code)
        values (?, ?, ?, ?, ?, ?, 'GHS')
        """,
        postingSetId,
        contributionId,
        account,
        entryType,
        direction,
        amount);
  }

  private long goalPoolBalance(UUID goalId) {
    Long balance =
        jdbc.queryForObject(
            """
            select coalesce(sum(case when le.direction = 'CREDIT'
                                     then le.amount_minor_units
                                     else -le.amount_minor_units end), 0)
            from ledger_entries le
            join contributions c on c.id = le.contribution_id
            where le.account = 'GOAL_POOL' and c.goal_id = ?
            """,
            Long.class,
            goalId);
    return balance == null ? 0 : balance;
  }

  private static void awaitLatch(CountDownLatch latch) {
    try {
      latch.await(20, TimeUnit.SECONDS);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    }
  }
}
