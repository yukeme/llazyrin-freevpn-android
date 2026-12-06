package ru.llazyrin.goblinvpn.nodes.routing;

/**
 * Tier 3 (Исполнитель): Enforces cooldowns, flap suppression, and shadow standby verification
 * before invoking SwitchDelegate callbacks for pre-warming or preemptive server cutover.
 */
public class SwitchExecutor {

    public interface SwitchDelegate {
        void onPreWarmStandby(DegradationPredictor.PredictionResult prediction, QualitySnapshot snapshot);

        /**
         * @return true if standby verification passed and preemptive switch was initiated.
         */
        boolean onRequestPreemptiveSwitch(DegradationPredictor.PredictionResult prediction, QualitySnapshot snapshot);

        /**
         * Shadow standby verification: confirms a verified hot-standby node is ready before cutover.
         */
        boolean isStandbyReady();
    }

    public enum ExecutionDecision {
        NO_ACTION,
        PRE_WARM_TRIGGERED,
        SWITCH_EXECUTED,
        DEFERRED_STANDBY_NOT_READY,
        SUPPRESSED_COOLDOWN,
        SUPPRESSED_FLAP
    }

    public static final long DEFAULT_BASE_COOLDOWN_MS = 30_000L;
    public static final long DEFAULT_MAX_COOLDOWN_MS = 300_000L;
    public static final long DEFAULT_PREWARM_COOLDOWN_MS = 15_000L;
    public static final long DEFAULT_FLAP_WINDOW_MS = 180_000L;
    public static final int DEFAULT_MAX_SWITCHES_IN_FLAP_WINDOW = 3;

    private final long baseCooldownMs;
    private final long maxCooldownMs;
    private final long preWarmCooldownMs;
    private final long flapWindowMs;
    private final long[] recentSwitchTimestamps;

    private volatile SwitchDelegate delegate;
    private long lastSwitchMs = -1L;
    private long lastPreWarmMs = -1L;
    private long currentCooldownMs;
    private int consecutiveUnhelpfulSwitches = 0;
    private int switchRingIdx = 0;
    private int switchRingCount = 0;

    public SwitchExecutor() {
        this(DEFAULT_BASE_COOLDOWN_MS, DEFAULT_MAX_COOLDOWN_MS, DEFAULT_PREWARM_COOLDOWN_MS,
                DEFAULT_FLAP_WINDOW_MS, DEFAULT_MAX_SWITCHES_IN_FLAP_WINDOW);
    }

    public SwitchExecutor(
            long baseCooldownMs,
            long maxCooldownMs,
            long preWarmCooldownMs,
            long flapWindowMs,
            int maxSwitchesInFlapWindow) {
        this.baseCooldownMs = Math.max(1000L, baseCooldownMs);
        this.maxCooldownMs = Math.max(this.baseCooldownMs, maxCooldownMs);
        this.preWarmCooldownMs = Math.max(1000L, preWarmCooldownMs);
        this.flapWindowMs = Math.max(10_000L, flapWindowMs);
        this.recentSwitchTimestamps = new long[Math.max(2, maxSwitchesInFlapWindow)];
        this.currentCooldownMs = this.baseCooldownMs;
    }

    public void setSwitchDelegate(SwitchDelegate delegate) {
        this.delegate = delegate;
    }

    public SwitchDelegate getSwitchDelegate() {
        return delegate;
    }

    public synchronized ExecutionDecision execute(
            DegradationPredictor.PredictionResult prediction,
            QualitySnapshot snapshot,
            long nowMs) {
        if (prediction == null) {
            return ExecutionDecision.NO_ACTION;
        }
        SwitchDelegate cb = this.delegate;

        if (prediction.shouldPreemptiveSwitch) {
            if (isInCooldown(nowMs)) {
                return ExecutionDecision.SUPPRESSED_COOLDOWN;
            }
            if (isFlapping(nowMs)) {
                return ExecutionDecision.SUPPRESSED_FLAP;
            }
            if (cb != null && !cb.isStandbyReady()) {
                triggerPreWarmIfAllowed(cb, prediction, snapshot, nowMs);
                return ExecutionDecision.DEFERRED_STANDBY_NOT_READY;
            }

            boolean switched = (cb == null) || cb.onRequestPreemptiveSwitch(prediction, snapshot);
            if (switched) {
                recordSwitchTimestamp(nowMs);
                lastSwitchMs = nowMs;
                return ExecutionDecision.SWITCH_EXECUTED;
            }
            return ExecutionDecision.DEFERRED_STANDBY_NOT_READY;
        }

        if (prediction.shouldPreWarm) {
            if (triggerPreWarmIfAllowed(cb, prediction, snapshot, nowMs)) {
                return ExecutionDecision.PRE_WARM_TRIGGERED;
            }
        }

        return ExecutionDecision.NO_ACTION;
    }

    public synchronized void notifySwitchOutcome(boolean wasHelpful) {
        if (wasHelpful) {
            consecutiveUnhelpfulSwitches = 0;
            currentCooldownMs = baseCooldownMs;
        } else {
            consecutiveUnhelpfulSwitches++;
            long escalated = baseCooldownMs << Math.min(4, consecutiveUnhelpfulSwitches);
            currentCooldownMs = Math.min(maxCooldownMs, escalated);
        }
    }

    public synchronized void reset() {
        lastSwitchMs = -1L;
        lastPreWarmMs = -1L;
        currentCooldownMs = baseCooldownMs;
        consecutiveUnhelpfulSwitches = 0;
        switchRingIdx = 0;
        switchRingCount = 0;
        for (int i = 0; i < recentSwitchTimestamps.length; i++) {
            recentSwitchTimestamps[i] = 0L;
        }
    }

    public synchronized long getCurrentCooldownMs() {
        return currentCooldownMs;
    }

    public synchronized long getLastSwitchMs() {
        return lastSwitchMs;
    }

    private boolean isInCooldown(long nowMs) {
        return lastSwitchMs >= 0L && (nowMs - lastSwitchMs) < currentCooldownMs;
    }

    private boolean isFlapping(long nowMs) {
        if (switchRingCount < recentSwitchTimestamps.length) {
            return false;
        }
        int activeInWindow = 0;
        for (int i = 0; i < recentSwitchTimestamps.length; i++) {
            if ((nowMs - recentSwitchTimestamps[i]) <= flapWindowMs) {
                activeInWindow++;
            }
        }
        return activeInWindow >= recentSwitchTimestamps.length;
    }

    private void recordSwitchTimestamp(long nowMs) {
        recentSwitchTimestamps[switchRingIdx] = nowMs;
        switchRingIdx = (switchRingIdx + 1) % recentSwitchTimestamps.length;
        if (switchRingCount < recentSwitchTimestamps.length) {
            switchRingCount++;
        }
    }

    private boolean triggerPreWarmIfAllowed(
            SwitchDelegate cb,
            DegradationPredictor.PredictionResult prediction,
            QualitySnapshot snapshot,
            long nowMs) {
        if (lastPreWarmMs >= 0L && (nowMs - lastPreWarmMs) < preWarmCooldownMs) {
            return false;
        }
        lastPreWarmMs = nowMs;
        if (cb != null) {
            cb.onPreWarmStandby(prediction, snapshot);
        }
        return true;
    }
}
