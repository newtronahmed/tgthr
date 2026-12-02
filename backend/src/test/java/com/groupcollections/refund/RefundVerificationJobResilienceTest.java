package com.groupcollections.refund;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.groupcollections.alerts.Alert;
import com.groupcollections.alerts.AlertPublisher;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * T511: one refund whose provider result cannot be applied must not abandon the rest of the
 * verification batch.
 *
 * <p>The job looped over due refunds and called `completion.process` unguarded. A single failure
 * threw out of `run()`, so every remaining due refund was skipped until the next scan — and the
 * exhaustion bookkeeping for the failing one never ran. The provider call was already guarded this
 * way; the completion was not.
 */
class RefundVerificationJobResilienceTest {

  private final RefundRepository refunds = mock(RefundRepository.class);
  private final RefundProvider provider = mock(RefundProvider.class);
  private final RefundCompletionService completion = mock(RefundCompletionService.class);
  private final AlertPublisher alerts = mock(AlertPublisher.class);
  private final Clock clock =
      Clock.fixed(Instant.parse("2026-12-01T00:00:00Z"), java.time.ZoneOffset.UTC);

  private final RefundVerificationJob job =
      new RefundVerificationJob(
          refunds,
          provider,
          completion,
          alerts,
          new SimpleMeterRegistry(),
          clock,
          "paystack",
          Duration.ofMinutes(15),
          Duration.ofHours(12),
          24,
          20);

  @Test
  void oneUnappliableRefundDoesNotAbandonTheRemainingBatch() {
    Refund first = refund();
    Refund second = refund();

    when(refunds.findDueForVerification(any(), any(Integer.class)))
        .thenReturn(
            List.of(
                new RefundRepository.RefundVerificationCandidate(first.id(), 0),
                new RefundRepository.RefundVerificationCandidate(second.id(), 0)));
    when(refunds.claimVerification(any(), any(Integer.class), any(), any())).thenReturn(1);
    when(provider.verify(any())).thenReturn(RefundProvider.RefundResult.success("ref"));
    when(refunds.findById(first.id())).thenReturn(Optional.of(first));
    when(refunds.findById(second.id())).thenReturn(Optional.of(second));

    // The first completion blows up; the second is fine.
    doThrow(new IllegalStateException("ledger refused"))
        .doNothing()
        .when(completion)
        .process(any(), any());

    job.run();

    // Both were attempted: the failure did not stop the loop.
    verify(completion, times(2)).process(any(), any());
    // And the failure was alerted rather than swallowed.
    verify(alerts)
        .publish(argThat(alert -> alert.type() == Alert.AlertType.REFUND_COMPLETION_FAILED));
  }

  @Test
  void aHealthyBatchRaisesNoCompletionFailureAlert() {
    Refund only = refund();
    when(refunds.findDueForVerification(any(), any(Integer.class)))
        .thenReturn(List.of(new RefundRepository.RefundVerificationCandidate(only.id(), 0)));
    when(refunds.claimVerification(any(), any(Integer.class), any(), any())).thenReturn(1);
    when(refunds.findById(only.id())).thenReturn(Optional.of(only));
    when(provider.verify(any())).thenReturn(RefundProvider.RefundResult.success("ref"));

    job.run();

    verify(alerts, never())
        .publish(argThat(alert -> alert.type() == Alert.AlertType.REFUND_COMPLETION_FAILED));
  }

  @Test
  void aRefundWhoseCompletionKeepsFailingStillReachesExhaustionEscalation() {
    Refund only = refund();
    when(refunds.findDueForVerification(any(), any(Integer.class)))
        .thenReturn(List.of(new RefundRepository.RefundVerificationCandidate(only.id(), 23)));
    when(refunds.claimVerification(any(), any(Integer.class), any(), any())).thenReturn(1);
    when(refunds.findById(only.id())).thenReturn(Optional.of(only));
    when(provider.verify(any())).thenReturn(RefundProvider.RefundResult.success("ref"));
    when(refunds.markVerificationExhausted(any(), any())).thenReturn(1);
    doThrow(new IllegalStateException("ledger keeps refusing"))
        .when(completion)
        .process(any(), any());

    job.run();

    // The rollback leaves it PROVIDER_PENDING with the attempt counted, so exhaustion is the
    // correct
    // escalation — and it must not be skipped just because the completion threw.
    verify(refunds).markVerificationExhausted(eq(only.id()), any());
    verify(alerts)
        .publish(argThat(alert -> alert.type() == Alert.AlertType.REFUND_VERIFICATION_EXHAUSTED));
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
        RefundState.PROVIDER_PENDING,
        "idem-" + UUID.randomUUID(),
        "txn-1",
        null,
        "tgthr-refund-test",
        UUID.randomUUID(),
        "duplicate charge",
        null,
        now,
        null,
        null,
        now,
        now);
  }
}
