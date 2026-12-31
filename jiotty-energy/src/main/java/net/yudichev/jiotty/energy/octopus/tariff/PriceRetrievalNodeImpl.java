package net.yudichev.jiotty.energy.octopus.tariff;

import net.yudichev.jiotty.common.graph.server.BaseServerNode;
import net.yudichev.jiotty.common.graph.server.GraphRunner;
import net.yudichev.jiotty.common.lang.Closeable;
import net.yudichev.jiotty.energy.octopus.tariff.RetrievalOutcome.Failed;
import net.yudichev.jiotty.energy.octopus.tariff.RetrievalOutcome.Retrieved;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.time.Instant;

import static com.google.common.base.Preconditions.checkNotNull;
import static net.yudichev.jiotty.common.lang.Closeable.closeIfNotNull;

/// A [PriceRetrievalNode] that calls a [TariffRetrieval] to fetch the prices and to plan what follows each retrieval. A retrieval that ends is stored until
/// the next wave, which plans what follows it. The first retrieval starts in the first wave.
final class PriceRetrievalNodeImpl extends BaseServerNode implements PriceRetrievalNode {
    private final TariffRetrieval retrieval;
    private final DailyRetrievalNode dailyRetrievalNode;

    /// The latest retrieval that has ended since the last wave; `null` when none has.
    private @Nullable RetrievalOutcome pendingOutcome;
    /// The attempt that fell due since the last wave; `null` when none has.
    private @Nullable RetrievalAttempt pendingAttempt;
    /// The [DailyRetrievalNode#nextDailyRetrieval()] of the last wave; `null` before the first wave.
    private @Nullable Instant nextDailyRetrieval;
    private @Nullable RetrievalOutcome outcome;
    private @Nullable RetrievalPlan plan;
    /// The timer of the attempt that is armed; `null` while none is.
    private @Nullable Closeable attemptTimer;

    public PriceRetrievalNodeImpl(GraphRunner runner, TariffRetrieval retrieval, DailyRetrievalNode dailyRetrievalNode) {
        super(runner);
        this.retrieval = checkNotNull(retrieval);
        this.dailyRetrievalNode = subscribeTo(checkNotNull(dailyRetrievalNode));
    }

    @Override
    public @Nullable RetrievalOutcome outcome() {
        return outcome;
    }

    @Override
    public @Nullable RetrievalPlan plan() {
        return plan;
    }

    @Override
    public void logState(String when) {
        logger.debug("{}: pendingOutcome={}, pendingAttempt={}, nextDailyRetrieval={}, outcome={}, plan={}, attemptTimerArmed={}",
                     when, pendingOutcome, pendingAttempt, nextDailyRetrieval, outcome, plan, attemptTimer != null);
    }

    @Override
    protected boolean doWave() {
        Instant newNextDailyRetrieval = dailyRetrievalNode.nextDailyRetrieval();
        if (newNextDailyRetrieval == null) {
            return false;
        }
        Instant now = waveTime();
        Instant previousNextDailyRetrieval = nextDailyRetrieval;
        nextDailyRetrieval = newNextDailyRetrieval;
        boolean changed = applyPendingOutcome(now);
        RetrievalAttempt pendingAttempt = this.pendingAttempt;
        this.pendingAttempt = null;
        if (!newNextDailyRetrieval.equals(previousNextDailyRetrieval)) {
            // Starts the first retrieval, or a new daily retrieval. A daily retrieval supersedes the attempt, whether it is armed or has fallen due in
            // this wave.
            cancelAttempt();
            startRetrieval(now);
        } else if (pendingAttempt != null) {
            startRetrieval(pendingAttempt.from().orElse(now));
        }
        return changed;
    }

    /// Stores the retrieval that has ended since the last wave as [#outcome()], and arms the attempt that its plan calls for in place of the armed one.
    ///
    /// @return `true` if a retrieval has ended since the last wave
    private boolean applyPendingOutcome(Instant now) {
        RetrievalOutcome pendingOutcome = this.pendingOutcome;
        if (pendingOutcome == null) {
            return false;
        }
        this.pendingOutcome = null;
        outcome = pendingOutcome;
        RetrievalPlan newPlan = retrieval.plan(pendingOutcome, now);
        plan = newPlan;
        cancelAttempt();
        newPlan.attempt().ifPresent(attempt -> armAttempt(attempt, now));
        return true;
    }

    private void armAttempt(RetrievalAttempt attempt, Instant now) {
        attemptTimer = scheduleAndCancelOnClose(Duration.between(now, attempt.at()), () -> {
            attemptTimer = null;
            pendingAttempt = attempt;
            triggerMeAndParentsInNewWave("retrieval attempt due");
        });
    }

    private void cancelAttempt() {
        closeIfNotNull(attemptTimer);
        attemptTimer = null;
    }

    /// Starts a retrieval from `from`, and stores its outcome for the next wave when it ends.
    private void startRetrieval(Instant from) {
        retrieval.fetch(from).whenComplete((prices, failure) -> runner.executor().tryExecute("onTariffPricesRetrieved", () -> {
            pendingOutcome = failure == null ? new Retrieved(prices, from) : new Failed(failure, from);
            triggerInNewWave("prices retrieved");
        }));
    }
}
