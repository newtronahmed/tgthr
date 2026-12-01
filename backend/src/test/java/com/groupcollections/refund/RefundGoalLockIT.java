package com.groupcollections.refund;

import static org.assertj.core.api.Assertions.assertThat;

import com.groupcollections.operator.Base32;
import com.groupcollections.support.ApiIntegrationTest;
import com.groupcollections.support.Criterion;
import java.security.SecureRandom;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * T513: a refund completion takes the goal row lock (T512), so it cannot post a `REVERSAL` while a
 * payout request is mid-computation of the goal's available balance.
 *
 * <p>Without the lock, `PayoutService.request` can read the pool before the reversal commits and
 * the reserved figure after, approve a payout for the full stale pool, and drive `GOAL_POOL`
 * negative. Nothing in the database prevents it: `assert_posting_set_balanced` enforces only that
 * each posting set nets to zero and uses one currency.
 *
 * <p>The test proves the lock directly instead of racing two threads and hoping. It holds the goal
 * row in one transaction and starts a completion on another. If the completion takes the goal lock
 * it blocks; if it does not, it reaches `SUCCEEDED` while the row is still held and the test fails.
 *
 * <p>Three connections are required — the holder, the completion, and a probe — which the harness
 * default of two cannot supply. That starvation is what made an earlier attempt at this test pass
 * without exercising anything (T515).
 */
@TestPropertySource(properties = "spring.datasource.hikari.maximum-pool-size=4")
class RefundGoalLockIT extends ApiIntegrationTest {

  @Autowired private RefundCompletionService completion;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private PlatformTransactionManager transactionManager;

  @Test
  @Criterion("AC-REFUND-007")
  void aRefundCompletionWaitsForTheGoalLock() throws Exception {
    UUID refundId = seedPendingRefund();
    UUID goalId =
        jdbc.queryForObject("select goal_id from refunds where id = ?", UUID.class, refundId);

    CountDownLatch lockHeld = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    ExecutorService executor = Executors.newFixedThreadPool(2);
    TransactionTemplate outer = new TransactionTemplate(transactionManager);
    try {
      Future<?> holder =
          executor.submit(
              () ->
                  outer.executeWithoutResult(
                      status -> {
                        jdbc.queryForObject(
                            "select id from goals where id = ? for update", UUID.class, goalId);
                        lockHeld.countDown();
                        awaitLatch(release);
                      }));
      assertThat(lockHeld.await(10, TimeUnit.SECONDS))
          .as("the holder must acquire the goal row lock")
          .isTrue();

      Future<?> completing =
          executor.submit(
              () ->
                  completion.process(
                      refundId, RefundProvider.RefundResult.success("refund-" + refundId)));

      // If the completion honours the goal lock it cannot finish while the holder has it. Give it
      // long enough to have started, then assert it is still running.
      boolean finishedWhileHeld;
      try {
        completing.get(3, TimeUnit.SECONDS);
        finishedWhileHeld = true;
      } catch (TimeoutException stillBlocked) {
        finishedWhileHeld = false;
      }

      assertThat(finishedWhileHeld)
          .as(
              "a refund completion must take the goal row lock (T512); it completed while another "
                  + "transaction held that row, so it can post against a stale goal pool")
          .isFalse();

      // Probe from the main thread while both transactions are still open. This needs a third
      // connection, which is exactly what the harness could not supply before T515 — and it
      // strengthens the assertion, because it shows the refund is genuinely still pending rather
      // than merely slow.
      assertThat(refundState(refundId))
          .as("the completion is blocked on the lock, so the refund has not advanced")
          .isEqualTo("PROVIDER_PENDING");

      release.countDown();
      completing.get(30, TimeUnit.SECONDS);
      holder.get(20, TimeUnit.SECONDS);

      assertThat(refundState(refundId)).isEqualTo("SUCCEEDED");
      assertThat(
              jdbc.queryForObject(
                  "select count(*) from ledger_entries where refund_id = ? and entry_type = 'REVERSAL'",
                  Long.class,
                  refundId))
          .as("the reversal set posts once the completion finally gets the lock")
          .isEqualTo(4L);
    } finally {
      release.countDown();
      executor.shutdownNow();
    }
  }

  /**
   * A `PENDING` refund whose provider call never happened, so `process` is what drives it to
   * success. A refund from the normal request path would already have been completed by its
   * after-commit provider call, and completing a terminal refund returns immediately without
   * touching the ledger.
   */
  private UUID seedPendingRefund() {
    String slug = insertGoal("refund-goal-lock", "OPEN", null);
    Map<String, Object> created = createContribution(slug, 10_000, "0240000081").getBody();
    String contributionId = (String) created.get("id");
    long total = ((Number) created.get("totalPesewas")).longValue();
    assertThat(PAYSTACK.sendSuccessCallback(webhookUrl(), contributionId, total)).isEqualTo(204);

    UUID operatorId = insertOperator();
    UUID refundId = UUID.randomUUID();
    jdbc.update(
        """
        insert into refunds
            (id, contribution_id, goal_id, source_account, amount_minor_units,
             platform_fee_minor_units, processing_fee_minor_units, total_minor_units,
             currency_code, state, idempotency_key, provider_transaction_reference,
             client_reference, operator_id, reason, provider_requested_at, created_at, updated_at)
        select ?, c.id, c.goal_id, 'GOAL_POOL', c.amount_minor_units, c.platform_fee_minor_units,
               c.processing_fee_minor_units, c.total_minor_units, c.currency_code,
               'PROVIDER_PENDING', ?, c.provider_reference, ?, ?, 'goal lock probe', now(),
               now(), now()
        from contributions c where c.id = ?
        """,
        refundId,
        "refund-goal-lock",
        "tgthr-refund-" + refundId,
        operatorId,
        UUID.fromString(contributionId));
    return refundId;
  }

  private UUID insertOperator() {
    UUID id = UUID.randomUUID();
    jdbc.update(
        """
        insert into operators
            (id, username, password_hash, totp_secret_ciphertext, status, created_at, updated_at)
        values (?, ?, ?, ?, 'ACTIVE', now(), now())
        """,
        id,
        "refund.goal.lock",
        "{noop}",
        Base32.encode(randomBytes()).getBytes(java.nio.charset.StandardCharsets.UTF_8));
    return id;
  }

  private static byte[] randomBytes() {
    byte[] bytes = new byte[20];
    new SecureRandom().nextBytes(bytes);
    return bytes;
  }

  private String refundState(UUID refundId) {
    return jdbc.queryForObject("select state from refunds where id = ?", String.class, refundId);
  }

  private static void awaitLatch(CountDownLatch latch) {
    try {
      latch.await(20, TimeUnit.SECONDS);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    }
  }
}
