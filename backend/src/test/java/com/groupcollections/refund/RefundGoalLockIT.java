package com.groupcollections.refund;

import static org.assertj.core.api.Assertions.assertThat;

import com.groupcollections.operator.Base32;
import com.groupcollections.operator.OperatorRole;
import com.groupcollections.operator.OperatorSecretCipher;
import com.groupcollections.operator.OperatorSessionService;
import com.groupcollections.operator.PasswordHasher;
import com.groupcollections.operator.Totp;
import com.groupcollections.support.ApiIntegrationTest;
import com.groupcollections.support.Criterion;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * T512: a refund completion takes the goal row lock, so it serializes with payout requests.
 *
 * <p>Without the lock, `PayoutService.request` can read the pool before a refund's `REVERSAL`
 * commits and its reserved figure after, approve a payout for the full stale pool, and drive
 * `GOAL_POOL` negative. Nothing in the database prevents that: `assert_posting_set_balanced` checks
 * only that a set nets to zero and uses one currency.
 *
 * <p>This asserts the lock directly rather than racing two threads and hoping: a loser of a real
 * race is timing-dependent and would make a flaky test. Here the goal row is held by a separate
 * transaction, so a completion that takes the goal lock must block until it is released. That is
 * exactly the property the payout request depends on.
 */
@TestPropertySource(
    properties = {
      "collections.operator.enabled=true",
      "collections.operator.totp-secret-key=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=",
      "collections.operator.session-ttl=PT1H",
      "collections.refunds.enabled=true",
      "collections.refunds.provider=paystack",
      "collections.refunds.partner-retains-processing-fee=true"
    })
class RefundGoalLockIT extends ApiIntegrationTest {

  private static final String OPERATOR_PASSWORD = "correct horse battery staple";

  @Autowired private PasswordHasher hasher;
  @Autowired private OperatorSecretCipher cipher;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private PlatformTransactionManager transactionManager;

  @Test
  @Criterion("AC-REFUND-007")
  void aRefundCompletionWaitsForTheGoalLock() throws Exception {
    // A pending refund whose provider call has NOT happened yet, so an operator verify drives the
    // completion that must take the lock. A refund from the normal request path would already have
    // been completed by its after-commit provider call, and verifying a terminal refund returns
    // immediately without touching the ledger.
    PAYSTACK.refundScenario("PENDING");
    Contribution contribution = confirmedContribution();
    String token = signIn(operator("refund.goal.lock", OperatorRole.REFUND_OPERATOR));

    UUID refundId =
        UUID.fromString(
            (String)
                request(contribution.id(), "refund-goal-lock", "goal lock", token)
                    .getBody()
                    .get("id"));
    assertThat(PAYSTACK.refundBodies()).hasSize(1);
    assertThat(refundState(refundId)).isEqualTo("PROVIDER_PENDING");

    UUID lockedGoal = contribution.goalId();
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
                            "select id from goals where id = ? for update", UUID.class, lockedGoal);
                        lockHeld.countDown();
                        await(release);
                      }));
      assertThat(lockHeld.await(10, TimeUnit.SECONDS)).isTrue();

      // The verify drives completion against the now-successful provider. A completion that honours
      // the goal lock cannot finish while the holder still has it.
      PAYSTACK.refundScenario("SUCCESS");
      Future<?> completion = executor.submit(() -> completeRefund(refundId, token));
      boolean finishedWhileHeld;
      try {
        completion.get(2, TimeUnit.SECONDS);
        finishedWhileHeld = true;
      } catch (java.util.concurrent.TimeoutException stillWaiting) {
        finishedWhileHeld = false;
      }

      assertThat(finishedWhileHeld)
          .as(
              "a refund completion must take the goal row lock (T512); it finished while another "
                  + "transaction held it, so it can approve write against a stale goal pool")
          .isFalse();

      release.countDown();
      completion.get(20, TimeUnit.SECONDS);
      holder.get(20, TimeUnit.SECONDS);
      assertThat(refundState(refundId)).isEqualTo("SUCCEEDED");
    } finally {
      release.countDown();
      executor.shutdownNow();
    }
  }

  private Object completeRefund(UUID refundId, String token) {
    return rest.exchange(
            "/operator/refunds/{id}/verify",
            HttpMethod.POST,
            new HttpEntity<>(Map.of("reason", "goal lock probe"), jsonHeaders(token)),
            new ParameterizedTypeReference<Map<String, Object>>() {},
            refundId)
        .getStatusCode();
  }

  private static void await(CountDownLatch latch) {
    try {
      latch.await(20, TimeUnit.SECONDS);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    }
  }

  private Contribution confirmedContribution() {
    String slug = insertGoal("refund-goal-lock", "OPEN", null);
    Map<String, Object> created = createContribution(slug, 10_000, "0240000081").getBody();
    String contributionId = (String) created.get("id");
    long total = ((Number) created.get("totalPesewas")).longValue();
    assertThat(PAYSTACK.sendSuccessCallback(webhookUrl(), contributionId, total)).isEqualTo(204);
    UUID id = UUID.fromString(contributionId);
    UUID goalId =
        jdbc.queryForObject("select goal_id from contributions where id = ?", UUID.class, id);
    return new Contribution(
        id,
        goalId,
        ((Number) created.get("amountPesewas")).longValue(),
        ((Number) created.get("totalPesewas")).longValue());
  }

  private TestOperator operator(String username, OperatorRole... roles) {
    byte[] secret = new byte[20];
    new SecureRandom().nextBytes(secret);
    String encodedSecret = Base32.encode(secret);
    UUID id = UUID.randomUUID();
    jdbc.update(
        """
        insert into operators
            (id, username, password_hash, totp_secret_ciphertext, status, created_at, updated_at)
        values (?, ?, ?, ?, 'ACTIVE', now(), now())
        """,
        id,
        username,
        hasher.hash(OPERATOR_PASSWORD),
        cipher.encrypt(encodedSecret));
    for (OperatorRole role : roles) {
      jdbc.update(
          "insert into operator_roles (operator_id, role, granted_at) values (?, ?, now())",
          id,
          role.name());
    }
    return new TestOperator(id, username, encodedSecret);
  }

  private String signIn(TestOperator operator) {
    ResponseEntity<Map<String, Object>> login =
        rest.exchange(
            "/operator/auth/login",
            HttpMethod.POST,
            new HttpEntity<>(
                Map.of("username", operator.username(), "password", OPERATOR_PASSWORD),
                jsonHeaders(null)),
            new ParameterizedTypeReference<>() {});
    ResponseEntity<Map<String, Object>> mfa =
        rest.exchange(
            "/operator/auth/mfa",
            HttpMethod.POST,
            new HttpEntity<>(
                Map.of(
                    "challengeToken",
                    login.getBody().get("challengeToken"),
                    "code",
                    Totp.code(Base32.decode(operator.secretBase32()), Instant.now())),
                jsonHeaders(null)),
            new ParameterizedTypeReference<>() {});
    assertThat(mfa.getStatusCode()).isEqualTo(HttpStatus.OK);
    String setCookie = mfa.getHeaders().getFirst(HttpHeaders.SET_COOKIE);
    String prefix = OperatorSessionService.COOKIE_NAME + "=";
    int start = setCookie.indexOf(prefix);
    int end = setCookie.indexOf(';', start);
    return setCookie.substring(start + prefix.length(), end < 0 ? setCookie.length() : end);
  }

  private ResponseEntity<Map<String, Object>> request(
      UUID contributionId, String key, String reason, String token) {
    HttpHeaders headers = jsonHeaders(token);
    headers.set("Idempotency-Key", key);
    return rest.exchange(
        "/operator/contributions/{id}/refund",
        HttpMethod.POST,
        new HttpEntity<>(Map.of("reason", reason), headers),
        new ParameterizedTypeReference<>() {},
        contributionId);
  }

  private String refundState(UUID refundId) {
    return jdbc.queryForObject("select state from refunds where id = ?", String.class, refundId);
  }

  private static HttpHeaders jsonHeaders(String token) {
    HttpHeaders headers = new HttpHeaders();
    headers.setContentType(MediaType.APPLICATION_JSON);
    if (token != null) {
      headers.add(HttpHeaders.COOKIE, OperatorSessionService.COOKIE_NAME + "=" + token);
    }
    return headers;
  }

  private record TestOperator(UUID id, String username, String secretBase32) {}

  private record Contribution(UUID id, UUID goalId, long amount, long total) {}
}
