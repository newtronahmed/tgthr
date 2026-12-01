package com.groupcollections.refund;

import com.groupcollections.alerts.Alert;
import com.groupcollections.alerts.AlertPublisher;
import com.groupcollections.contribution.ContributionEvent;
import com.groupcollections.contribution.ContributionRepository;
import com.groupcollections.goal.GoalRepository;
import com.groupcollections.ledger.LedgerRepository;
import com.groupcollections.ledger.PostingSet;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Applies one provider result to the refund, ledger and contribution in one transaction. */
@Service
public class RefundCompletionService {

  private static final Logger log = LoggerFactory.getLogger(RefundCompletionService.class);

  private final RefundRepository refunds;
  private final ContributionRepository contributions;
  private final ReconciliationRepository resolutions;
  private final LedgerRepository ledger;
  private final GoalRepository goals;
  private final AlertPublisher alerts;
  private final MeterRegistry meters;
  private final Clock clock;
  private final boolean feeRetained;
  private final Duration verificationInitialDelay;

  public RefundCompletionService(
      RefundRepository refunds,
      ContributionRepository contributions,
      ReconciliationRepository resolutions,
      LedgerRepository ledger,
      GoalRepository goals,
      AlertPublisher alerts,
      MeterRegistry meters,
      Clock clock,
      @Value("${collections.refunds.partner-retains-processing-fee:true}") boolean feeRetained,
      @Value("${collections.refunds.verification.initial-delay:PT15M}")
          Duration verificationInitialDelay) {
    this.refunds = refunds;
    this.contributions = contributions;
    this.resolutions = resolutions;
    this.ledger = ledger;
    this.goals = goals;
    this.alerts = alerts;
    this.meters = meters;
    this.clock = clock;
    this.feeRetained = feeRetained;
    this.verificationInitialDelay = verificationInitialDelay;
  }

  @Transactional
  public void process(java.util.UUID refundId, RefundProvider.RefundResult result) {
    Instant now = Instant.now(clock);
    Refund refund = refunds.findByIdForUpdate(refundId).orElseThrow(RefundException::notFound);
    if (refund.state() == RefundState.SUCCEEDED || refund.state() == RefundState.FAILED) {
      return;
    }
    switch (result.status()) {
      case SUCCESS -> succeed(refund, result, now);
      case FAILED -> fail(refund, result, now);
      case PENDING -> pending(refund, result, now);
    }
  }

  private void succeed(Refund refund, RefundProvider.RefundResult result, Instant now) {
    // The goal lock must come first, before the contribution row (T512). `PayoutService.request`
    // holds this lock while it computes `available()`, so a completion that posts the REVERSAL
    // without it can land between those reads and let a payout be approved against a stale pool,
    // which drives GOAL_POOL negative with no database constraint to stop it. Taking it before the
    // contribution row also keeps one global lock order over reachable paths: every other taker
    // (RefundService, PayoutService, PayoutCompletionService) locks the goal first, so a late lock
    // here would invert the order and deadlock against a refund request. A contribution
    // confirmation takes the contribution row before a shared goal lock, but a refund exists only
    // for a CONFIRMED contribution and CONFIRMED's only exit is the refund, so that shape is
    // unreachable today; re-check if a new CONFIRMED -> X transition is ever added.
    if (!goals.lockById(refund.goalId())) {
      throw new IllegalStateException("refund goal missing");
    }
    ContributionRepository.RefundCandidate candidate =
        contributions
            .findRefundCandidateForUpdate(refund.contributionId())
            .orElseThrow(RefundException::contributionNotFound);
    if (candidate.state() != com.groupcollections.contribution.ContributionState.CONFIRMED) {
      refunds.appendEvent(
          refund.id(),
          "SUCCESS_NOT_CONFIRMED",
          refund.state().name(),
          RefundState.PROVIDER_PENDING.name(),
          "contribution state " + candidate.state(),
          now);
      refunds.markProviderPending(
          refund.id(), result.providerReference(), now.plus(verificationInitialDelay), now);
      meters.counter("refunds.success_not_confirmed").increment();
      alerts.publish(
          new Alert(
              Alert.AlertType.REFUND_COMPLETION_FAILED,
              refund.id().toString(),
              "provider succeeded but contribution state is " + candidate.state()));
      log.warn(
          "event=refund_success_not_confirmed refundId={} contributionId={} state={}",
          refund.id(),
          refund.contributionId(),
          candidate.state());
      return;
    }
    RefundStateMachine.require(refund.state(), RefundState.SUCCEEDED);
    PostingSet reversal = RefundPosting.reversal(refund);
    ledger.postRefund(refund.id(), refund.contributionId(), reversal);
    if (feeRetained) {
      RefundPosting.loss(refund)
          .ifPresent(loss -> ledger.postRefund(refund.id(), refund.contributionId(), loss));
    }
    if (contributions.apply(refund.contributionId(), ContributionEvent.REFUND_APPROVED).isEmpty()) {
      throw new IllegalStateException("contribution could not move to REFUNDED");
    }
    if ("SUSPENSE".equals(refund.sourceAccount())) {
      resolutions.insert(
          UUID.randomUUID(),
          refund.contributionId(),
          "REFUND",
          "APPLIED",
          refund.operatorId(),
          null,
          refund.reason(),
          refund.idempotencyKey(),
          null,
          reversal.id(),
          now,
          now);
    }
    if (refunds.markSucceeded(refund.id(), result.providerReference(), now) == 0) {
      throw new IllegalStateException("refund could not move to SUCCEEDED");
    }
    refunds.appendEvent(
        refund.id(),
        "SUCCEEDED",
        refund.state().name(),
        RefundState.SUCCEEDED.name(),
        result.providerReference(),
        now);
    meters.counter("refunds.succeeded").increment();
    log.info(
        "event=refund_succeeded refundId={} contributionId={}",
        refund.id(),
        refund.contributionId());
  }

  private void fail(Refund refund, RefundProvider.RefundResult result, Instant now) {
    RefundStateMachine.require(refund.state(), RefundState.FAILED);
    if (refunds.markFailed(refund.id(), result.failureCode(), now) == 0) {
      return;
    }
    refunds.appendEvent(
        refund.id(),
        "FAILED",
        refund.state().name(),
        RefundState.FAILED.name(),
        result.failureCode(),
        now);
    meters.counter("refunds.failed").increment();
    // AC-REFUND-003 requires FAILED "with an alert": a definitive provider failure is a refund that
    // will not happen unless an operator acts, so it must not be log-only.
    alerts.publish(
        new Alert(
            Alert.AlertType.REFUND_FAILED,
            refund.id().toString(),
            "provider rejected the refund: " + result.failureCode()));
    log.warn(
        "event=refund_failed refundId={} contributionId={} failureCode={}",
        refund.id(),
        refund.contributionId(),
        result.failureCode());
  }

  private void pending(Refund refund, RefundProvider.RefundResult result, Instant now) {
    String reason =
        result.pendingReason() == null
            ? RefundProvider.RefundResult.PendingReason.UNKNOWN_STATUS.name()
            : result.pendingReason().name();
    refunds.markProviderPending(
        refund.id(), result.providerReference(), now.plus(verificationInitialDelay), now);
    refunds.appendEvent(
        refund.id(),
        "PROVIDER_PENDING",
        refund.state().name(),
        RefundState.PROVIDER_PENDING.name(),
        "reason=" + reason,
        now);
    meters.counter("refunds.provider_pending", "reason", reason).increment();
    if (refund.state() != RefundState.PROVIDER_PENDING) {
      alerts.publish(
          new Alert(
              Alert.AlertType.REFUND_PROVIDER_PENDING,
              refund.id().toString(),
              "provider result pending: " + reason));
    }
    log.warn(
        "event=refund_provider_pending refundId={} contributionId={} reason={}",
        refund.id(),
        refund.contributionId(),
        reason);
  }
}
