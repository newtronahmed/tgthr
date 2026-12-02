package com.groupcollections.refund;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.groupcollections.alerts.Alert;
import com.groupcollections.alerts.AlertPublisher;
import com.groupcollections.contribution.ContributionRepository;
import com.groupcollections.goal.GoalRepository;
import com.groupcollections.operator.OperatorRepository;
import com.groupcollections.payout.PayoutRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * T511: when a provider result cannot be applied, the caller must publish
 * `REFUND_COMPLETION_FAILED` and keep the refund actionable — not leak a bare exception.
 *
 * <p>Only `callProvider` guarded this. The operator verify called `completion.process` directly, so
 * a failure inside it escaped as an unhandled 500 with no alert: an operator saw an opaque error,
 * and nothing recorded that a refund may have succeeded at the provider but failed to post.
 *
 * <p>A unit test is the right shape here. The point is what the caller does when the completion
 * throws, and mocking that throw is deterministic; forcing the same failure through the database
 * would depend on a race or an illegal state that is hard to arrange and easy to arrange wrongly.
 */
class RefundCompletionFailureTest {

  private final RefundRepository refunds = mock(RefundRepository.class);
  private final RefundCompletionService completion = mock(RefundCompletionService.class);
  private final RefundProvider provider = mock(RefundProvider.class);
  private final AlertPublisher alerts = mock(AlertPublisher.class);
  private final OperatorRepository operators = mock(OperatorRepository.class);

  private final RefundService service =
      new RefundService(
          refunds,
          mock(ContributionRepository.class),
          mock(GoalRepository.class),
          mock(PayoutRepository.class),
          operators,
          provider,
          completion,
          alerts,
          new SimpleMeterRegistry(),
          Clock.systemUTC(),
          true,
          Duration.ofMinutes(15));

  @Test
  void aCompletionFailureInTheAfterCommitPathIsAlertedNotThrown() {
    Refund refund = refund();
    when(refunds.markProviderRequested(any(), any())).thenReturn(1);
    when(provider.refund(refund)).thenReturn(RefundProvider.RefundResult.success("provider-ref"));
    doThrow(new IllegalStateException("ledger refused the posting"))
        .when(completion)
        .process(any(), any());

    // Must not propagate: the provider call happens after commit, so throwing here would surface to
    // an operator who has no way to act on it.
    service.callProvider(refund);

    verify(alerts)
        .publish(
            org.mockito.ArgumentMatchers.argThat(
                alert -> alert.type() == Alert.AlertType.REFUND_COMPLETION_FAILED));
  }

  @Test
  void aCompletionThatThrowsDoesNotSkipTheAlertWhenTheProviderResultWasPending() {
    Refund refund = refund();
    when(refunds.markProviderRequested(any(), any())).thenReturn(1);
    when(provider.refund(refund))
        .thenReturn(
            RefundProvider.RefundResult.pending(
                null, RefundProvider.RefundResult.PendingReason.TIMEOUT));
    doThrow(new RuntimeException("completion blew up")).when(completion).process(any(), any());

    service.callProvider(refund);

    verify(alerts)
        .publish(
            org.mockito.ArgumentMatchers.argThat(
                alert -> alert.type() == Alert.AlertType.REFUND_COMPLETION_FAILED));
  }

  @Test
  void aSuccessfulCompletionPublishesNoCompletionFailureAlert() {
    Refund refund = refund();
    when(refunds.markProviderRequested(any(), any())).thenReturn(1);
    when(provider.refund(refund)).thenReturn(RefundProvider.RefundResult.success("provider-ref"));

    service.callProvider(refund);

    org.mockito.Mockito.verify(alerts, org.mockito.Mockito.never())
        .publish(
            org.mockito.ArgumentMatchers.argThat(
                alert -> alert.type() == Alert.AlertType.REFUND_COMPLETION_FAILED));
  }

  @Test
  void anOperatorVerifyWhoseCompletionThrowsGetsAProblemNotABareException() {
    Refund refund = refundIn(RefundState.PROVIDER_PENDING);
    when(refunds.findById(any())).thenReturn(Optional.of(refund));
    when(provider.verify(refund)).thenReturn(RefundProvider.RefundResult.success("provider-ref"));
    doThrow(new IllegalStateException("ledger refused the posting"))
        .when(completion)
        .process(any(), any());

    // The operator gets a typed problem carrying a code, not an unhandled IllegalStateException
    // that
    // surfaces as an opaque 500 and tells them nothing about whether the money moved.
    Throwable thrown =
        org.junit.jupiter.api.Assertions.assertThrows(
            RefundException.class, () -> service.verify(actor(), refund.id(), "operator verify"));
    RefundException failure = (RefundException) thrown;
    assertThat(failure.status()).isEqualTo(500);
    assertThat(failure.code()).isEqualTo("REFUND_COMPLETION_FAILED");

    // The attempt must be audited even though it failed: the provider call happened.
    verify(operators)
        .recordAction(
            any(),
            org.mockito.ArgumentMatchers.eq("REFUND_VERIFY_FAILED"),
            any(),
            any(),
            any(),
            any(),
            any(),
            any());

    verify(alerts)
        .publish(
            org.mockito.ArgumentMatchers.argThat(
                alert -> alert.type() == Alert.AlertType.REFUND_COMPLETION_FAILED));
  }

  private static com.groupcollections.operator.OperatorPrincipal actor() {
    return new com.groupcollections.operator.OperatorPrincipal(
        UUID.randomUUID(),
        "refund.operator",
        java.util.Set.of(com.groupcollections.operator.OperatorRole.REFUND_OPERATOR));
  }

  private static Refund refundIn(RefundState state) {
    Instant now = Instant.now();
    return new Refund(
        UUID.randomUUID(),
        UUID.randomUUID(),
        UUID.randomUUID(),
        "GOAL_POOL",
        10_000,
        300,
        200,
        10_500,
        "GHS",
        state,
        "idem-" + UUID.randomUUID(),
        "txn-1",
        null,
        "tgthr-refund-test",
        UUID.randomUUID(),
        "duplicate charge",
        null,
        null,
        null,
        null,
        now,
        now);
  }

  private static Refund refund() {
    Instant now = Instant.now();
    return new Refund(
        UUID.randomUUID(),
        UUID.randomUUID(),
        UUID.randomUUID(),
        "GOAL_POOL",
        10_000,
        300,
        200,
        10_500,
        "GHS",
        RefundState.PENDING,
        "idem-" + UUID.randomUUID(),
        "txn-1",
        null,
        "tgthr-refund-test",
        UUID.randomUUID(),
        "duplicate charge",
        null,
        null,
        null,
        null,
        now,
        now);
  }
}
