package ru.llazyrin.goblinvpn.nodes.routing;

/**
 * Tier 2 (Предиктор): Evaluates QualitySnapshot using TFLiteDegradationModel INT8 inference,
 * applies dual-threshold hysteresis + steady-high-RTT protection, and adapts the switch trigger
 * threshold (+0.04 on unhelpful switches) from on-device outcome feedback.
 */
public class DegradationPredictor {

    public enum RiskLevel {
        HEALTHY,
        ELEVATED,
        CRITICAL
    }

    public static final class PredictionResult {
        public final RiskLevel riskLevel;
        public final double riskScore;
        public final double rawRiskScore;
        public final String reason;
        public final boolean shouldPreWarm;
        public final boolean shouldPreemptiveSwitch;
        public final long inferenceTimeNanos;

        public PredictionResult(
                RiskLevel riskLevel,
                double riskScore,
                String reason,
                boolean shouldPreWarm,
                boolean shouldPreemptiveSwitch,
                long inferenceTimeNanos) {
            this(riskLevel, riskScore, riskScore, reason, shouldPreWarm, shouldPreemptiveSwitch, inferenceTimeNanos);
        }

        public PredictionResult(
                RiskLevel riskLevel,
                double riskScore,
                double rawRiskScore,
                String reason,
                boolean shouldPreWarm,
                boolean shouldPreemptiveSwitch,
                long inferenceTimeNanos) {
            this.riskLevel = riskLevel;
            this.riskScore = riskScore;
            this.rawRiskScore = rawRiskScore;
            this.reason = reason != null ? reason : "NOMINAL";
            this.shouldPreWarm = shouldPreWarm;
            this.shouldPreemptiveSwitch = shouldPreemptiveSwitch;
            this.inferenceTimeNanos = inferenceTimeNanos;
        }

        @Override
        public String toString() {
            return "PredictionResult{riskLevel=" + riskLevel
                    + ", riskScore=" + String.format(java.util.Locale.US, "%.4f", riskScore)
                    + ", rawRiskScore=" + String.format(java.util.Locale.US, "%.4f", rawRiskScore)
                    + ", reason='" + reason + '\''
                    + ", preWarm=" + shouldPreWarm
                    + ", switch=" + shouldPreemptiveSwitch + '}';
        }
    }

    public static final double DEFAULT_PREWARM_THRESHOLD = 0.50;
    public static final double DEFAULT_SWITCH_THRESHOLD = 0.75;
    public static final double DEFAULT_RECOVERY_THRESHOLD = 0.35;
    public static final double UNHELPFUL_SWITCH_PENALTY = 0.04;
    public static final double HELPFUL_SWITCH_RECOVERY = 0.01;
    public static final double MAX_SWITCH_THRESHOLD = 0.94;

    private final TFLiteDegradationModel model;
    private final OnlineCalibrationLayer calibrationLayer;
    private volatile double preWarmThreshold = DEFAULT_PREWARM_THRESHOLD;
    private volatile double switchThreshold = DEFAULT_SWITCH_THRESHOLD;
    private volatile double recoveryThreshold = DEFAULT_RECOVERY_THRESHOLD;

    private RiskLevel lastRiskLevel = RiskLevel.HEALTHY;
    private int consecutiveBorderlineCritical = 0;

    public DegradationPredictor(TFLiteDegradationModel model) {
        this(model, new OnlineCalibrationLayer());
    }

    public DegradationPredictor(TFLiteDegradationModel model, OnlineCalibrationLayer calibrationLayer) {
        if (model == null) {
            throw new IllegalArgumentException("model must not be null");
        }
        this.model = model;
        this.calibrationLayer = calibrationLayer != null ? calibrationLayer : new OnlineCalibrationLayer();
    }

    public void initCalibration(Object androidContext) {
        calibrationLayer.init(androidContext);
    }

    public OnlineCalibrationLayer getCalibrationLayer() {
        return calibrationLayer;
    }

    public synchronized PredictionResult predict(QualitySnapshot snapshot) {
        if (snapshot == null) {
            return new PredictionResult(RiskLevel.HEALTHY, 0.0, 0.0, "NULL_SNAPSHOT", false, false, 0L);
        }
        if (!snapshot.windowReady) {
            return new PredictionResult(RiskLevel.HEALTHY, 0.0, 0.0, "WARMING_WINDOW(" + snapshot.sampleCount + ")", false, false, 0L);
        }

        double rawScore = model.predict(snapshot.quantizedWindow);
        long inferNs = model.getLastInferenceTimeNanos();

        // Guard against false alarms on steady high-RTT links (e.g. stable 320ms LTE with no stall/loss/surge)
        boolean looksSteadyHighRtt = snapshot.consecutiveTxNoRxStalls == 0
                && snapshot.recentLossRate < 0.05
                && Math.abs(snapshot.rttSlopeMsPerStep) < Math.max(10.0, snapshot.baselineRttMs * 0.08)
                && snapshot.madJitterMs < Math.max(45.0, snapshot.baselineRttMs * 0.22);
        if (looksSteadyHighRtt && rawScore > 0.35) {
            rawScore = Math.min(rawScore, 0.30);
        }

        String calibrationKey = resolveCalibrationNetworkKey(snapshot);
        double calibratedScore = calibrationLayer.calibrateProbability(
                calibrationKey, (float) rawScore, snapshot.latestFeatures);

        RiskLevel nextLevel;
        boolean shouldPreWarm = false;
        boolean shouldSwitch = false;
        String reason = snapshot.dominantSignalSummary;

        if (calibratedScore >= switchThreshold) {
            boolean sustainedInWindow = (snapshot.consecutiveTxNoRxStalls >= 2) || (calibratedScore >= 0.85);
            consecutiveBorderlineCritical++;
            if (sustainedInWindow || consecutiveBorderlineCritical >= 2) {
                nextLevel = RiskLevel.CRITICAL;
                shouldPreWarm = true;
                shouldSwitch = true;
                if ("NOMINAL".equals(reason)) {
                    reason = "TCN_CRITICAL_DEGRADATION";
                }
            } else {
                // Single borderline spike: pre-warm standby without disruptive immediate cutover
                nextLevel = RiskLevel.ELEVATED;
                shouldPreWarm = true;
                shouldSwitch = false;
                reason = "PREWARM_CONFIRMATION_PENDING:" + reason;
            }
        } else if (calibratedScore >= preWarmThreshold) {
            consecutiveBorderlineCritical = 0;
            nextLevel = RiskLevel.ELEVATED;
            shouldPreWarm = true;
            if ("NOMINAL".equals(reason)) {
                reason = "TCN_ELEVATED_RISK";
            }
        } else if (lastRiskLevel != RiskLevel.HEALTHY && calibratedScore >= recoveryThreshold) {
            // Dual-threshold hysteresis: stay ELEVATED until score drops below recoveryThreshold
            consecutiveBorderlineCritical = 0;
            nextLevel = RiskLevel.ELEVATED;
            shouldPreWarm = true;
            reason = "HYSTERESIS_HOLD:" + reason;
        } else {
            consecutiveBorderlineCritical = 0;
            nextLevel = RiskLevel.HEALTHY;
            reason = "HEALTHY";
        }

        lastRiskLevel = nextLevel;
        return new PredictionResult(nextLevel, calibratedScore, rawScore, reason, shouldPreWarm, shouldSwitch, inferNs);
    }

    /**
     * Applies one online SGD calibration step for the given outcome and network key.
     */
    public synchronized float[] recordOnlineOutcome(
            OnlineCalibrationLayer.OutcomeType outcome,
            String networkKey,
            float[] features,
            float predictedProb) {
        if (outcome == null) {
            return calibrationLayer.getWeightsCopy(networkKey);
        }
        return calibrationLayer.recordOutcome(outcome, networkKey, features, predictedProb);
    }

    private static String resolveCalibrationNetworkKey(QualitySnapshot snapshot) {
        if (snapshot == null) {
            return OnlineCalibrationLayer.NETWORK_CELLULAR;
        }
        if (QualitySample.TRANSPORT_WIFI.equalsIgnoreCase(snapshot.transportType)) {
            return OnlineCalibrationLayer.NETWORK_WIFI;
        }
        return OnlineCalibrationLayer.normalizeNetworkKey(snapshot.networkKey);
    }

    /**
     * Adjusts the preemptive switch threshold on-device based on switch outcome feedback.
     * Unhelpful switches raise the trigger threshold by +0.04 to eliminate false positives.
     */
    public synchronized double recordSwitchOutcome(boolean wasHelpful) {
        if (!wasHelpful) {
            switchThreshold = Math.min(MAX_SWITCH_THRESHOLD, switchThreshold + UNHELPFUL_SWITCH_PENALTY);
        } else {
            switchThreshold = Math.max(DEFAULT_SWITCH_THRESHOLD, switchThreshold - HELPFUL_SWITCH_RECOVERY);
        }
        return switchThreshold;
    }

    public synchronized void resetState() {
        lastRiskLevel = RiskLevel.HEALTHY;
        consecutiveBorderlineCritical = 0;
    }

    public double getPreWarmThreshold() {
        return preWarmThreshold;
    }

    public double getSwitchThreshold() {
        return switchThreshold;
    }

    public synchronized void setSwitchThreshold(double threshold) {
        if (threshold < DEFAULT_PREWARM_THRESHOLD + 0.05) {
            threshold = DEFAULT_PREWARM_THRESHOLD + 0.05;
        } else if (threshold > MAX_SWITCH_THRESHOLD) {
            threshold = MAX_SWITCH_THRESHOLD;
        }
        this.switchThreshold = threshold;
    }

    public double getRecoveryThreshold() {
        return recoveryThreshold;
    }

    public RiskLevel getLastRiskLevel() {
        return lastRiskLevel;
    }
}
