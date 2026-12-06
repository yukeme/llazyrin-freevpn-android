package ru.llazyrin.goblinvpn.nodes.routing;

/**
 * Snapshot produced by NetworkQualityMonitor containing the normalized and INT8-quantized
 * [1, 12, 8] telemetry window along with aggregate diagnostic statistics for Tier 2 & Tier 3.
 */
public final class QualitySnapshot {

    public static final int WINDOW_STEPS = 12;
    public static final int FEATURE_COUNT = 8;
    public static final int TENSOR_SIZE = WINDOW_STEPS * FEATURE_COUNT; // 96

    public final long timestampMs;
    public final String networkKey;
    public final String transportType;
    public final int sampleCount;
    public final boolean windowReady;

    /**
     * Flattened [1, 12, 8] INT8 tensor quantized with scale = 1/127.0f, zeroPoint = 0.
     * Index = step * 8 + featureIndex, where step 11 is the most recent tick.
     */
    public final byte[] quantizedWindow;

    /**
     * Flattened [12 * 8] normalized float features in [-1.0f, 1.0f] for diagnostics/fallback.
     */
    public final float[] normalizedFeatures;

    /**
     * Latest tick's 8 normalized features (step 11 of the 12-step window) for online calibration.
     */
    public final float[] latestFeatures;

    public final double baselineRttMs;
    public final double currentRttMs;
    public final double madJitterMs;
    public final double rttSlopeMsPerStep;
    public final double recentLossRate;
    public final int consecutiveTxNoRxStalls;
    public final double currentThroughputBps;
    public final double baselineThroughputBps;
    public final boolean recentHandoff;
    public final String dominantSignalSummary;

    public QualitySnapshot(
            long timestampMs,
            String networkKey,
            String transportType,
            int sampleCount,
            boolean windowReady,
            byte[] quantizedWindow,
            float[] normalizedFeatures,
            double baselineRttMs,
            double currentRttMs,
            double madJitterMs,
            double rttSlopeMsPerStep,
            double recentLossRate,
            int consecutiveTxNoRxStalls,
            double currentThroughputBps,
            double baselineThroughputBps,
            boolean recentHandoff,
            String dominantSignalSummary) {
        this.timestampMs = timestampMs;
        this.networkKey = networkKey;
        this.transportType = transportType;
        this.sampleCount = sampleCount;
        this.windowReady = windowReady;
        this.quantizedWindow = quantizedWindow;
        this.normalizedFeatures = normalizedFeatures;
        this.latestFeatures = extractLatestFeatures(normalizedFeatures);
        this.baselineRttMs = baselineRttMs;
        this.currentRttMs = currentRttMs;
        this.madJitterMs = madJitterMs;
        this.rttSlopeMsPerStep = rttSlopeMsPerStep;
        this.recentLossRate = recentLossRate;
        this.consecutiveTxNoRxStalls = consecutiveTxNoRxStalls;
        this.currentThroughputBps = currentThroughputBps;
        this.baselineThroughputBps = baselineThroughputBps;
        this.recentHandoff = recentHandoff;
        this.dominantSignalSummary = dominantSignalSummary != null ? dominantSignalSummary : "NONE";
    }

    public float[] getLatestFeaturesCopy() {
        float[] copy = new float[FEATURE_COUNT];
        if (latestFeatures != null) {
            System.arraycopy(latestFeatures, 0, copy, 0, Math.min(FEATURE_COUNT, latestFeatures.length));
        }
        return copy;
    }

    /**
     * Returns a [12][8] copy of the INT8-quantized sample ring for telemetry and offline retraining.
     */
    public byte[][] getQuantizedWindow2D() {
        byte[][] ring = new byte[WINDOW_STEPS][FEATURE_COUNT];
        if (quantizedWindow != null && quantizedWindow.length >= TENSOR_SIZE) {
            for (int t = 0; t < WINDOW_STEPS; t++) {
                System.arraycopy(quantizedWindow, t * FEATURE_COUNT, ring[t], 0, FEATURE_COUNT);
            }
        }
        return ring;
    }

    private static float[] extractLatestFeatures(float[] flatFeatures) {
        float[] latest = new float[FEATURE_COUNT];
        if (flatFeatures != null && flatFeatures.length >= TENSOR_SIZE) {
            int offset = (WINDOW_STEPS - 1) * FEATURE_COUNT;
            System.arraycopy(flatFeatures, offset, latest, 0, FEATURE_COUNT);
        } else if (flatFeatures != null && flatFeatures.length >= FEATURE_COUNT) {
            System.arraycopy(flatFeatures, flatFeatures.length - FEATURE_COUNT, latest, 0, FEATURE_COUNT);
        }
        return latest;
    }
}
