package ru.llazyrin.goblinvpn.nodes.routing;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Tier 1 (Монитор): Zero-overhead telemetry collector, lock-free/low-contention 12-step ring buffer,
 * per-network EWMA baseline tracker (WIFI/LTE/SSID/MCC-MNC), MAD jitter & OLS slope calculator,
 * TX-without-RX stall detector, and INT8 tensor normalizer for [1, 12, 8] TFLite inference.
 */
public class NetworkQualityMonitor {

    public static final int WINDOW_SIZE = QualitySnapshot.WINDOW_STEPS; // 12
    public static final int FEATURE_COUNT = QualitySnapshot.FEATURE_COUNT; // 8
    public static final int MIN_SAMPLES_FOR_INFERENCE = 4;

    private static final double RTT_EWMA_ALPHA = 0.08;
    private static final double RX_EWMA_ALPHA = 0.12;
    private static final double DEFAULT_WIFI_RTT_MS = 45.0;
    private static final double DEFAULT_LTE_RTT_MS = 110.0;
    private static final double DEFAULT_3G_RTT_MS = 260.0;
    private static final double DEFAULT_RX_BPS = 65536.0; // 64 KB/s baseline floor

    private static final long TX_STALL_MIN_BYTES = 1024L;
    private static final long RX_SILENCE_MAX_BYTES = 128L;
    private static final long TX_ASYMMETRY_MIN_BYTES = 8192L;
    private static final int MAX_BASELINES = 16;

    public static final class NetworkBaseline {
        public volatile double rttMs;
        public volatile double rxBps;
        public volatile boolean rttInitialized;
        public volatile long lastUpdatedMs;

        NetworkBaseline(double defaultRttMs, double defaultRxBps) {
            this.rttMs = defaultRttMs;
            this.rxBps = defaultRxBps;
            this.rttInitialized = false;
            this.lastUpdatedMs = 0L;
        }
    }

    private final QualitySample[] sampleRing = new QualitySample[WINDOW_SIZE];
    private final float[][] featureRing = new float[WINDOW_SIZE][FEATURE_COUNT];
    private final double[] scratchRtts = new double[WINDOW_SIZE];
    private final double[] scratchDevs = new double[WINDOW_SIZE];
    private final double[] scratchRecentRtts = new double[6];

    private final Map<String, NetworkBaseline> baselines = new ConcurrentHashMap<String, NetworkBaseline>();

    private int headIndex = 0;
    private int count = 0;
    private int consecutiveTxNoRxStalls = 0;
    private int handoffDecayTicks = 0;
    private String lastNetworkKey = null;
    private String lastTransportType = null;

    public NetworkQualityMonitor() {
    }

    /**
     * Records a new telemetry sample into the 12-step ring buffer and returns an immutable
     * normalized/quantized QualitySnapshot for Tier 2 (DegradationPredictor).
     */
    public synchronized QualitySnapshot recordAndSnapshot(QualitySample sample) {
        if (sample == null) {
            throw new IllegalArgumentException("sample must not be null");
        }

        boolean networkChanged = (lastNetworkKey != null && !lastNetworkKey.equals(sample.networkKey))
                || (lastTransportType != null && !lastTransportType.equals(sample.transportType));
        if (sample.handoffEvent || networkChanged) {
            handoffDecayTicks = 5;
            if (networkChanged) {
                consecutiveTxNoRxStalls = 0;
            }
        }
        lastNetworkKey = sample.networkKey;
        lastTransportType = sample.transportType;

        NetworkBaseline baseline = getOrCreateBaseline(sample.networkKey, sample.transportType, sample.timestampMs);

        // 1. Detect TX-without-RX silent drop / blackhole
        boolean txNoRxStall = (sample.txBytesDelta >= TX_STALL_MIN_BYTES && sample.rxBytesDelta <= RX_SILENCE_MAX_BYTES)
                || (sample.txBytesDelta >= TX_ASYMMETRY_MIN_BYTES && sample.rxBytesDelta * 25L < sample.txBytesDelta);
        if (txNoRxStall) {
            consecutiveTxNoRxStalls++;
        } else {
            consecutiveTxNoRxStalls = 0;
        }

        // 2. Update EWMA baseline ONLY during healthy ticks so surges do not mask themselves
        if (sample.probeSuccess && sample.rttMs > 0) {
            double clampedRtt = clamp(sample.rttMs, 20.0, 2000.0);
            if (!baseline.rttInitialized) {
                baseline.rttMs = clampedRtt;
                baseline.rttInitialized = true;
            } else if (!txNoRxStall && clampedRtt <= baseline.rttMs * 1.45) {
                baseline.rttMs = (1.0 - RTT_EWMA_ALPHA) * baseline.rttMs + RTT_EWMA_ALPHA * clampedRtt;
            }
        }
        double curRxBps = sample.getRxBytesPerSecond();
        if (sample.rxBytesDelta >= 1024L && !txNoRxStall) {
            baseline.rxBps = (1.0 - RX_EWMA_ALPHA) * baseline.rxBps + RX_EWMA_ALPHA * Math.max(curRxBps, 4096.0);
        }
        baseline.lastUpdatedMs = sample.timestampMs;

        // 3. Push sample into ring buffer before computing window stats (MAD & OLS slope)
        sampleRing[headIndex] = sample;
        int insertedSlot = headIndex;
        headIndex = (headIndex + 1) % WINDOW_SIZE;
        if (count < WINDOW_SIZE) {
            count++;
        }

        double madJitterMs = computeMadJitterMs();
        double slopeMsPerStep = computeRecentRttSlope();
        double recentLossRate = computeWeightedLossRate();

        // 4. Compute 8 normalized features in [-1.0, 1.0]
        double baseRtt = Math.max(baseline.rttMs, 35.0);
        double rttRatio;
        if (!sample.probeSuccess || sample.rttMs <= 0) {
            rttRatio = 1.0;
        } else {
            rttRatio = clamp((sample.rttMs - baseRtt) / baseRtt, -0.5, 1.0);
        }

        double jitterNorm = clamp(madJitterMs / Math.max(0.5 * baseRtt, 60.0), 0.0, 1.0);
        double slopeNorm = clamp(slopeMsPerStep / Math.max(0.25 * baseRtt, 25.0), -1.0, 1.0);
        double lossNorm = !sample.probeSuccess ? Math.max(recentLossRate, 0.50) : recentLossRate;
        lossNorm = clamp(lossNorm, 0.0, 1.0);

        double txNoRxScore = txNoRxStall
                ? clamp(0.42 + 0.22 * (consecutiveTxNoRxStalls - 1), 0.0, 1.0)
                : 0.0;

        double throughputDrop;
        if (sample.txBytesDelta < 256L && sample.rxBytesDelta < 256L) {
            // Idle link must NOT appear as throughput collapse
            throughputDrop = 0.0;
        } else if (txNoRxStall) {
            throughputDrop = clamp(1.0 - (curRxBps / Math.max(baseline.rxBps, 16384.0)), 0.55, 1.0);
        } else if (baseline.rxBps > 4096.0 && sample.txBytesDelta >= 1024L) {
            throughputDrop = clamp(1.0 - (curRxBps / baseline.rxBps), 0.0, 0.85);
        } else {
            throughputDrop = 0.0;
        }

        double signalWeakness = sample.signalQuality >= 0
                ? clamp(1.0 - (sample.signalQuality / 100.0), 0.0, 1.0)
                : 0.25;

        double handoffStress;
        if (handoffDecayTicks > 0) {
            handoffStress = clamp(handoffDecayTicks * 0.20, 0.0, 1.0);
            handoffDecayTicks--;
        } else if (QualitySample.TRANSPORT_3G.equals(sample.transportType)) {
            handoffStress = 0.15;
        } else {
            handoffStress = 0.0;
        }

        float[] slotFeatures = featureRing[insertedSlot];
        slotFeatures[0] = (float) rttRatio;
        slotFeatures[1] = (float) jitterNorm;
        slotFeatures[2] = (float) slopeNorm;
        slotFeatures[3] = (float) lossNorm;
        slotFeatures[4] = (float) txNoRxScore;
        slotFeatures[5] = (float) throughputDrop;
        slotFeatures[6] = (float) signalWeakness;
        slotFeatures[7] = (float) handoffStress;

        // 5. Build chronological [12 x 8] window (oldest -> newest at step 11)
        float[] flatFeatures = new float[QualitySnapshot.TENSOR_SIZE];
        byte[] quantized = new byte[QualitySnapshot.TENSOR_SIZE];

        int padSteps = WINDOW_SIZE - count;
        int oldestSlot = (count < WINDOW_SIZE) ? 0 : headIndex;
        float[] padSource = featureRing[oldestSlot];

        for (int t = 0; t < WINDOW_SIZE; t++) {
            float[] src;
            if (t < padSteps) {
                src = padSource;
            } else {
                int ringIdx = (oldestSlot + (t - padSteps)) % WINDOW_SIZE;
                src = featureRing[ringIdx];
            }
            int offset = t * FEATURE_COUNT;
            for (int f = 0; f < FEATURE_COUNT; f++) {
                float val = src[f];
                flatFeatures[offset + f] = val;
                int q = Math.round(val * 127.0f);
                if (q > 127) q = 127;
                else if (q < -127) q = -127;
                quantized[offset + f] = (byte) q;
            }
        }

        boolean ready = (count >= MIN_SAMPLES_FOR_INFERENCE) || (consecutiveTxNoRxStalls >= 2);
        String summary = buildDominantSummary(sample, rttRatio, jitterNorm, slopeNorm, lossNorm, txNoRxScore, handoffStress);

        return new QualitySnapshot(
                sample.timestampMs,
                sample.networkKey,
                sample.transportType,
                count,
                ready,
                quantized,
                flatFeatures,
                baseline.rttMs,
                sample.probeSuccess ? sample.rttMs : -1.0,
                madJitterMs,
                slopeMsPerStep,
                recentLossRate,
                consecutiveTxNoRxStalls,
                curRxBps,
                baseline.rxBps,
                handoffStress > 0.0,
                summary
        );
    }

    public synchronized void resetWindow() {
        headIndex = 0;
        count = 0;
        consecutiveTxNoRxStalls = 0;
        handoffDecayTicks = 0;
        for (int i = 0; i < WINDOW_SIZE; i++) {
            sampleRing[i] = null;
            for (int f = 0; f < FEATURE_COUNT; f++) {
                featureRing[i][f] = 0.0f;
            }
        }
    }

    public void resetAll() {
        resetWindow();
        baselines.clear();
        lastNetworkKey = null;
        lastTransportType = null;
    }

    public double getBaselineRttMs(String networkKey) {
        if (networkKey == null) return DEFAULT_LTE_RTT_MS;
        NetworkBaseline b = baselines.get(networkKey);
        return b != null ? b.rttMs : DEFAULT_LTE_RTT_MS;
    }

    public synchronized int getSampleCount() {
        return count;
    }

    private NetworkBaseline getOrCreateBaseline(String networkKey, String transportType, long nowMs) {
        NetworkBaseline b = baselines.get(networkKey);
        if (b != null) {
            return b;
        }
        if (baselines.size() >= MAX_BASELINES) {
            evictOldestBaseline();
        }
        double initRtt = DEFAULT_LTE_RTT_MS;
        if (QualitySample.TRANSPORT_WIFI.equals(transportType)) {
            initRtt = DEFAULT_WIFI_RTT_MS;
        } else if (QualitySample.TRANSPORT_3G.equals(transportType)) {
            initRtt = DEFAULT_3G_RTT_MS;
        }
        NetworkBaseline created = new NetworkBaseline(initRtt, DEFAULT_RX_BPS);
        created.lastUpdatedMs = nowMs;
        NetworkBaseline prev = baselines.putIfAbsent(networkKey, created);
        return prev != null ? prev : created;
    }

    private void evictOldestBaseline() {
        String oldestKey = null;
        long oldestTs = Long.MAX_VALUE;
        for (Map.Entry<String, NetworkBaseline> e : baselines.entrySet()) {
            if (e.getValue().lastUpdatedMs < oldestTs) {
                oldestTs = e.getValue().lastUpdatedMs;
                oldestKey = e.getKey();
            }
        }
        if (oldestKey != null) {
            baselines.remove(oldestKey);
        }
    }

    private double computeMadJitterMs() {
        int valid = 0;
        int oldestSlot = (count < WINDOW_SIZE) ? 0 : headIndex;
        for (int i = 0; i < count; i++) {
            QualitySample s = sampleRing[(oldestSlot + i) % WINDOW_SIZE];
            if (s != null && s.probeSuccess && s.rttMs > 0) {
                scratchRtts[valid++] = s.rttMs;
            }
        }
        if (valid < 2) {
            return 0.0;
        }
        insertionSort(scratchRtts, valid);
        double median = medianOfSorted(scratchRtts, valid);
        for (int i = 0; i < valid; i++) {
            scratchDevs[i] = Math.abs(scratchRtts[i] - median);
        }
        insertionSort(scratchDevs, valid);
        return medianOfSorted(scratchDevs, valid);
    }

    private double computeRecentRttSlope() {
        int recentN = 0;
        int oldestSlot = (count < WINDOW_SIZE) ? 0 : headIndex;
        int start = Math.max(0, count - 6);
        for (int i = start; i < count; i++) {
            QualitySample s = sampleRing[(oldestSlot + i) % WINDOW_SIZE];
            if (s != null && s.probeSuccess && s.rttMs > 0) {
                scratchRecentRtts[recentN++] = s.rttMs;
            }
        }
        if (recentN < 2) {
            return 0.0;
        }
        double sumX = 0.0;
        double sumY = 0.0;
        for (int i = 0; i < recentN; i++) {
            sumX += i;
            sumY += scratchRecentRtts[i];
        }
        double meanX = sumX / recentN;
        double meanY = sumY / recentN;
        double num = 0.0;
        double den = 0.0;
        for (int i = 0; i < recentN; i++) {
            double dx = i - meanX;
            num += dx * (scratchRecentRtts[i] - meanY);
            den += dx * dx;
        }
        return den > 1e-9 ? (num / den) : 0.0;
    }

    private double computeWeightedLossRate() {
        if (count == 0) return 0.0;
        int oldestSlot = (count < WINDOW_SIZE) ? 0 : headIndex;
        double weightedMiss = 0.0;
        double totalWeight = 0.0;
        for (int i = 0; i < count; i++) {
            QualitySample s = sampleRing[(oldestSlot + i) % WINDOW_SIZE];
            if (s == null) continue;
            // Weight the newest 4 samples 2x to react promptly without overreacting to old misses
            double w = (i >= count - 4) ? 2.0 : 1.0;
            totalWeight += w;
            if (!s.probeSuccess || s.rttMs <= 0) {
                weightedMiss += w;
            }
        }
        return totalWeight > 0.0 ? (weightedMiss / totalWeight) : 0.0;
    }

    private static String buildDominantSummary(
            QualitySample sample,
            double rttRatio,
            double jitterNorm,
            double slopeNorm,
            double lossNorm,
            double txNoRxScore,
            double handoffStress) {
        if (txNoRxScore >= 0.40) {
            return "TX_WITHOUT_RX_STALL";
        }
        if (lossNorm >= 0.35 && rttRatio >= 0.35) {
            return "PROBE_LOSS_AND_RTT_SURGE";
        }
        if (rttRatio >= 0.50 && slopeNorm >= 0.30) {
            return "RTT_SURGE";
        }
        if (jitterNorm >= 0.45) {
            return "HIGH_JITTER_MAD";
        }
        if (handoffStress >= 0.60 && sample.signalQuality >= 0 && sample.signalQuality < 30) {
            return "HANDOFF_WEAK_RADIO";
        }
        if (lossNorm >= 0.30) {
            return "PROBE_MISS";
        }
        return "NOMINAL";
    }

    private static void insertionSort(double[] arr, int len) {
        for (int i = 1; i < len; i++) {
            double key = arr[i];
            int j = i - 1;
            while (j >= 0 && arr[j] > key) {
                arr[j + 1] = arr[j];
                j--;
            }
            arr[j + 1] = key;
        }
    }

    private static double medianOfSorted(double[] arr, int len) {
        if ((len & 1) == 1) {
            return arr[len >>> 1];
        }
        int hi = len >>> 1;
        return 0.5 * (arr[hi - 1] + arr[hi]);
    }

    private static double clamp(double v, double lo, double hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }
}
