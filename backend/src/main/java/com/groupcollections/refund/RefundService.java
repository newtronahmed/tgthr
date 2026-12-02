package com.groupcollections.refund;

import com.groupcollections.alerts.Alert;
import com.groupcollections.alerts.AlertPublisher;
import com.groupcollections.contribution.ContributionRepository;
import com.groupcollections.goal.GoalRepository;
import com.groupcollections.operator.OperatorPrincipal;
import com.groupcollections.operator.OperatorRepository;
import com.groupcollections.operator.OperatorRole;
import com.groupcollections.payout.PayoutRepository;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Operator-authenticated pre-payout refund request and provider verification. */
@Service
public class RefundService {

  private static final Logger log = LoggerFactory.getLogger(RefundService.class);
  private static final String SOURCE_GOAL_POOL = "GOAL_POOL";

  private final RefundRepository refunds;
  private final ContributionRepository contributions;
  private final GoalRepository goals;
  private final PayoutRepository payouts;
  private final OperatorRepository operators;
  private final RefundProvider provider;
  private final RefundCompletionService completion;
  private final AlertPublisher alerts;
  private final MeterRegistry meters;
  private final Clock clock;
  private final boolean enabled;
  private final Duration verificationInitialDelay;

  public RefundService(
      RefundRepository refunds,
      ContributionRepository contributions,
      GoalRepository goals,
      PayoutRepository payouts,
      OperatorRepository operators,
      RefundProvider provider,
      RefundCompletionService completion,
      AlertPublisher alerts,
      MeterRegistry meters,
      Clock clock,
      @Value("${collections.refunds.enabled:false}") boolean enabled,
      @Value("${collections.refunds.verification.initial-delay:PT15M}")
          Duration verificationInitialDelay) {
    this.refunds = refunds;
    this.contributions = contributions;
    this.goals = goals;
    this.payouts = payouts;
    this.operators = operators;
    this.provider = provider;
    this.completion = completion;
    this.alerts = alerts;
    this.meters = meters;
    this.clock = clock;
    this.enabled = enabled;
    this.verificationInitialDelay = verificationInitialDelay;
  }

  @Transactional
  public RefundView request(
      OperatorPrincipal actor, UUID contributionId, String idempotencyKey, String reason) {
    actor.requireRole(OperatorRole.REFUND_OPERATOR);
    String key = requireKey(idempotencyKey);
    String cleanReason = requireReason(reason);
    Instant now = Instant.now(clock);

    Optional<Refund> existing = refunds.findByContributionAndIdempotencyKey(contributionId, key);
    if (existing.isPresent()) {
      return replay(existing.get(), cleanReason);
    }
    if (!enabled) {
      throw RefundException.disabled();
    }

    ContributionRepository.RefundCandidate candidate =
        contributions
            .findRefundCandidate(contributionId)
            .orElseThrow(RefundException::contributionNotFound);
    if (!goals.lockById(candidate.goalId())) {
      throw RefundException.contributionNotFound();
    }
    candidate =
        contributions
            .findRefundCandidateForUpdate(contributionId)
            .orElseThrow(RefundException::contributionNotFound);

    existing = refunds.findByContributionAndIdempotencyKey(contributionId, key);
    if (existing.isPresent()) {
      return replay(existing.get(), cleanReason);
    }
    if (candidate.state() != com.groupcollections.contribution.ContributionState.CONFIRMED) {
      throw RefundException.notEligible();
    }
    if (candidate.requiresReconciliation()) {
      throw RefundException.suspenseRequiresReconciliation();
    }
    if (candidate.providerReference() == null || candidate.providerReference().isBlank()) {
      throw RefundException.notEligible();
    }
    if (refunds.findActiveForContribution(contributionId).isPresent()) {
      throw RefundException.inProgress();
    }
    Optional<PayoutRepository.PayoutBlock> block = payouts.findBlockingForGoal(candidate.goalId());
    if (block.isPresent()) {
      PayoutRepository.PayoutBlock payout = block.get();
      if ("COMPLETED".equals(payout.state())) {
        throw RefundException.afterPayout();
      }
      throw RefundException.payoutInFlight(payout.id().toString(), payout.state());
    }

    UUID refundId = UUID.randomUUID();
    try {
      refunds.insert(
          refundId,
          contributionId,
          candidate.goalId(),
          SOURCE_GOAL_POOL,
          candidate.amountMinorUnits(),
          candidate.platformFeeMinorUnits(),
          candidate.processingFeeMinorUnits(),
          candidate.totalMinorUnits(),
          candidate.currencyCode(),
          key,
          candidate.providerReference(),
          actor.id(),
          cleanReason,
          now);
    } catch (DuplicateKeyException failure) {
      Optional<Refund> raced = refunds.findByContributionAndIdempotencyKey(contributionId, key);
      if (raced.isPresent()) {
        return replay(raced.get(), cleanReason);
      }
      throw RefundException.inProgress();
    }
    refunds.appendEvent(refundId, "REQUESTED", null, RefundState.PENDING.name(), null, now);
    operators.recordAction(
        actor.id(),
        "REFUND_REQUESTED",
        "CONTRIBUTION",
        contributionId,
        cleanReason,
        null,
        RefundState.PENDING.name(),
        now);
    meters.counter("refunds.requested").increment();

    Refund refund = refunds.findById(refundId).orElseThrow(RefundException::notFound);
    afterCommit(() -> callProvider(refund));
    return RefundView.from(refund);
  }

  public RefundView get(OperatorPrincipal actor, UUID refundId) {
    actor.requireRole(OperatorRole.REFUND_OPERATOR);
    return refunds.findById(refundId).map(RefundView::from).orElseThrow(RefundException::notFound);
  }

  public List<RefundView> list(OperatorPrincipal actor, String state) {
    actor.requireRole(OperatorRole.REFUND_OPERATOR);
    RefundState filter = null;
    if (state != null && !state.isBlank()) {
      try {
        filter = RefundState.valueOf(state);
      } catch (IllegalArgumentException failure) {
        throw RefundException.invalid("Unknown refund state");
      }
    }
    return refunds.findRecent(filter, 50).stream().map(RefundView::from).toList();
  }

  public RefundView verify(OperatorPrincipal actor, UUID refundId, String reason) {
    actor.requireRole(OperatorRole.REFUND_OPERATOR);
    String cleanReason = requireReason(reason);
    // No row lock here on purpose: this method is not transactional, so `for update` would be
    // released as soon as the SELECT returned and would guarantee nothing. Correctness against the
    // scheduled job rests on the CAS guards on every write (claimVerification, markSucceeded,
    // markFailed, rearmVerification), which is where it belongs. Wrapping this method in a
    // transaction would be worse: the provider call below must not run inside a row lock.
    Refund refund = refunds.findById(refundId).orElseThrow(RefundException::notFound);
    RefundProvider.RefundResult result;
    String action;
    if (refund.state() == RefundState.PROVIDER_PENDING) {
      result = verifySafely(refund);
      action = "REFUND_VERIFIED";
    } else if (refund.state() == RefundState.PENDING) {
      if (refund.providerRequestedAt() == null) {
        if (refunds.markProviderRequested(refund.id(), Instant.now(clock)) == 0) {
          throw RefundException.notPending();
        }
        result = submitSafely(refund);
        action = "REFUND_SUBMITTED";
        meters.counter("refunds.recovered_submission").increment();
      } else {
        result = verifySafely(refund);
        action = "REFUND_VERIFIED";
      }
    } else {
      throw RefundException.notPending();
    }
    if (!applyResult(refundId, refund, result)) {
      // Record the attempt before raising: the provider call happened and its result was discarded,
      // and spec rule 9 requires every provider result to be auditable. Without this the operator's
      // verify leaves no trace of having run.
      operators.recordAction(
          actor.id(),
          "REFUND_VERIFY_FAILED",
          "REFUND",
          refundId,
          cleanReason,
          refund.state().name(),
          result.status().name(),
          Instant.now(clock));
      // The operator asked for this; tell them it failed rather than returning a refund view that
      // implies the result was applied.
      throw RefundException.completionFailed();
    }
    rearmExhaustedVerification(refundId, result);
    operators.recordAction(
        actor.id(),
        action,
        "REFUND",
        refundId,
        cleanReason,
        refund.state().name(),
        result.status().name(),
        Instant.now(clock));
    meters.counter("refunds.verified").increment();
    return refunds.findById(refundId).map(RefundView::from).orElseThrow(RefundException::notFound);
  }

  /**
   * Re-arms the scheduled job when an operator check came back pending on an exhausted refund (ADR
   * 0020). Exhaustion is an escalation, not a dead end: the provider may still answer, and without
   * this the reservation could only ever be released by hand.
   */
  private void rearmExhaustedVerification(UUID refundId, RefundProvider.RefundResult result) {
    if (result.status() != RefundProvider.RefundResult.Status.PENDING) {
      return;
    }
    Instant now = Instant.now(clock);
    if (refunds.rearmVerification(refundId, now.plus(verificationInitialDelay), now) == 0) {
      return;
    }
    // The rearm UPDATE only matches a PROVIDER_PENDING row, so the transition is that state by
    // construction; re-read only to keep the event honest if it has since moved.
    RefundState state =
        refunds.findById(refundId).map(Refund::state).orElse(RefundState.PROVIDER_PENDING);
    refunds.appendEvent(
        refundId,
        "VERIFICATION_REARMED",
        state.name(),
        state.name(),
        "reason=" + result.pendingReason(),
        now);
    meters.counter("refunds.verification.rearmed").increment();
    log.warn("event=refund_verification_rearmed refundId={}", refundId);
  }

  void callProvider(Refund refund) {
    if (refunds.markProviderRequested(refund.id(), Instant.now(clock)) == 0) {
      return;
    }
    applyResult(refund.id(), refund, submitSafely(refund));
  }

  /**
   * Applies a provider result, alerting on a failure inside the completion transaction.
   *
   * <p>The transaction rolls back, so the money stays consistent — but an operator who verifies and
   * sees a bare 500 cannot tell whether the refund posted. Both call sites go through here so they
   * cannot drift; previously only the after-commit path was guarded.
   *
   * @return true when the result was applied, false when it failed (already alerted)
   */
  private boolean applyResult(UUID refundId, Refund refund, RefundProvider.RefundResult result) {
    try {
      completion.process(refundId, result);
      return true;
    } catch (RuntimeException failure) {
      log.error(
          "event=refund_completion_failed refundId={} contributionId={}",
          refund.id(),
          refund.contributionId(),
          failure);
      meters.counter("refunds.completion.failed", "source", "request").increment();
      alerts.publish(
          new Alert(
              Alert.AlertType.REFUND_COMPLETION_FAILED,
              refund.id().toString(),
              "provider result could not be applied"));
      return false;
    }
  }

  private RefundProvider.RefundResult submitSafely(Refund refund) {
    try {
      return provider.refund(refund);
    } catch (RuntimeException failure) {
      return RefundProvider.RefundResult.pending(
          null, RefundProvider.RefundResult.PendingReason.UNKNOWN_STATUS);
    }
  }

  private RefundProvider.RefundResult verifySafely(Refund refund) {
    try {
      return provider.verify(refund);
    } catch (RuntimeException failure) {
      return RefundProvider.RefundResult.pending(
          null, RefundProvider.RefundResult.PendingReason.UNKNOWN_STATUS);
    }
  }

  private static RefundView replay(Refund existing, String reason) {
    if (!existing.reason().equals(reason)) {
      throw RefundException.idempotencyConflict();
    }
    return RefundView.from(existing);
  }

  private static String requireKey(String key) {
    if (key == null || key.isBlank()) {
      throw RefundException.invalid("Idempotency-Key is required");
    }
    return key.trim();
  }

  private static String requireReason(String reason) {
    if (reason == null || reason.isBlank()) {
      throw RefundException.invalid("A reason is required");
    }
    String cleaned = reason.trim();
    if (RefundReasons.containsPhone(cleaned)) {
      throw RefundException.invalid("A reason must not contain a phone number");
    }
    return cleaned;
  }

  private void afterCommit(Runnable action) {
    if (TransactionSynchronizationManager.isSynchronizationActive()) {
      TransactionSynchronizationManager.registerSynchronization(
          new TransactionSynchronization() {
            @Override
            public void afterCommit() {
              action.run();
            }
          });
    } else {
      action.run();
    }
  }
}
