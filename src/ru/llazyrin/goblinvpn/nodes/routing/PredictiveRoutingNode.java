package ru.llazyrin.goblinvpn.nodes.routing;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.PowerManager;
import android.os.SystemClock;

import org.json.JSONArray;
import org.json.JSONObject;

import ru.llazyrin.goblinvpn.net.AppTelemetryClient;
import ru.llazyrin.goblinvpn.nodes.AppNode;
import ru.llazyrin.goblinvpn.nodes.NodeId;
import ru.llazyrin.goblinvpn.service.AppLogger;

/**
 * Standalone controller node orchestrating the 3-Tier Local Predictive Routing pipeline:
 *   Tier 1: NetworkQualityMonitor (12-step ring buffer + EWMA baselines + INT8 normalization)
 *   Tier 2: DegradationPredictor + TFLiteDegradationModel (1D Dilated TCN INT8 inference + hysteresis)
 *   Tier 3: SwitchExecutor (cooldown/flap suppression + standby verification + SwitchDelegate)
 *
 * Implements AppNode for seamless NodeRegistry lifecycle & fast enable/disable.
 */
public class PredictiveRoutingNode implements AppNode {

    private static final String TAG = "PredictiveRoutingNode";
    private static final String PREF_NAME = "goblin_predictive_routing_prefs";
    private static final String KEY_ENABLED = "predictive_routing_enabled";
    private static final String KEY_SWITCH_THRESHOLD = "adaptive_switch_threshold";
    private static final long ACTIVE_TX_GATING_MIN_BYTES = 512L;
    private static final long HEALTHY_SURVIVAL_INTERVAL_MS = 120_000L;

    private static volatile PredictiveRoutingNode instance;

    private final NetworkQualityMonitor monitor = new NetworkQualityMonitor();
    private final TFLiteDegradationModel model = new TFLiteDegradationModel();
    private final DegradationPredictor predictor = new DegradationPredictor(model);
    private final SwitchExecutor executor = new SwitchExecutor();

    private volatile Context appContext;
    private volatile boolean initialized = false;
    private volatile boolean enabled = true;
    private volatile long lastTickTimestampMs = 0L;
    private volatile long healthyStreakStartMs = -1L;
    private volatile QualitySnapshot lastSnapshot = null;
    private volatile float[] lastFeatureVector = new float[QualitySnapshot.FEATURE_COUNT];
    private volatile byte[][] lastQuantizedWindow = null;
    private volatile DegradationPredictor.PredictionResult lastPrediction = null;
    private volatile SwitchExecutor.ExecutionDecision lastDecision = SwitchExecutor.ExecutionDecision.NO_ACTION;

    public PredictiveRoutingNode() {
    }

    @Override
    public NodeId getNodeId() {
        return NodeId.PREDICTIVE_ROUTING;
    }

    @Override
    public String getDisplayName() {
        return NodeId.PREDICTIVE_ROUTING.getTitleRu();
    }

    @Override
    public boolean isDefaultEnabled() {
        return NodeId.PREDICTIVE_ROUTING.isDefaultEnabled();
    }

    @Override
    public void onEnabledChanged(boolean enabled) {
        setEnabled(enabled);
    }

    @Override
    public void onRemoteConfigUpdated(JSONObject config) {
        if (config != null && config.has("switch_threshold")) {
            double thr = config.optDouble("switch_threshold", -1.0);
            if (thr >= 0.55 && thr <= 0.92) {
                predictor.setSwitchThreshold(thr);
            }
        }
    }

    @Override
    public void shutdown() {
        release();
    }

    public static PredictiveRoutingNode getInstance() {
        if (instance == null) {
            synchronized (PredictiveRoutingNode.class) {
                if (instance == null) {
                    instance = new PredictiveRoutingNode();
                }
            }
        }
        return instance;
    }

    public synchronized void init(Context context) {
        if (context == null) {
            return;
        }
        this.appContext = context.getApplicationContext();

        SharedPreferences prefs = appContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        this.enabled = prefs.getBoolean(KEY_ENABLED, true);
        float savedThreshold = prefs.getFloat(KEY_SWITCH_THRESHOLD, (float) DegradationPredictor.DEFAULT_SWITCH_THRESHOLD);
        predictor.setSwitchThreshold(savedThreshold);
        predictor.initCalibration(appContext);

        boolean loaded = model.loadFromAsset(appContext, TFLiteDegradationModel.DEFAULT_ASSET_NAME);
        initialized = true;
        AppLogger.i(TAG, "Initialized predictive routing node: enabled=" + enabled
                + ", modelLoaded=" + loaded
                + ", status=" + model.getLoadStatus()
                + ", threshold=" + String.format(java.util.Locale.US, "%.2f", predictor.getSwitchThreshold()));
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
        if (!enabled) {
            monitor.resetWindow();
            predictor.resetState();
            executor.reset();
            healthyStreakStartMs = -1L;
            lastSnapshot = null;
            lastQuantizedWindow = null;
        }
        Context ctx = this.appContext;
        if (ctx != null) {
            ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .putBoolean(KEY_ENABLED, enabled)
                    .apply();
        }
    }

    public boolean isEnabled() {
        return enabled;
    }

    public boolean isInitialized() {
        return initialized;
    }

    public void setSwitchDelegate(SwitchExecutor.SwitchDelegate delegate) {
        executor.setSwitchDelegate(delegate);
    }

    /**
     * Convenience tick entry point using device screen state and monotonic elapsedRealtime().
     */
    public DegradationPredictor.PredictionResult onTick(
            String networkKey,
            String transportType,
            int rttMs,
            boolean probeSuccess,
            long txBytesDelta,
            long rxBytesDelta,
            int signalQuality,
            boolean handoffEvent) {
        long nowMs = SystemClock.elapsedRealtime();
        long intervalMs = (lastTickTimestampMs > 0L && nowMs > lastTickTimestampMs)
                ? (nowMs - lastTickTimestampMs)
                : 1500L;
        lastTickTimestampMs = nowMs;
        boolean screenOn = isScreenInteractive();

        QualitySample sample = new QualitySample(
                nowMs,
                networkKey,
                transportType,
                rttMs,
                probeSuccess,
                txBytesDelta,
                rxBytesDelta,
                intervalMs,
                signalQuality,
                handoffEvent,
                screenOn
        );
        return onTick(sample);
    }

    /**
     * Core 3-Tier evaluation tick: Monitor -> Predictor (INT8 TFLite) -> Executor.
     */
    public synchronized DegradationPredictor.PredictionResult onTick(QualitySample sample) {
        if (!enabled || sample == null) {
            lastDecision = SwitchExecutor.ExecutionDecision.NO_ACTION;
            return new DegradationPredictor.PredictionResult(
                    DegradationPredictor.RiskLevel.HEALTHY, 0.0, "DISABLED", false, false, 0L);
        }

        // Battery & zero-idle-probe gating: skip inference when screen is off and there is no active TX
        if (!sample.screenOn && sample.txBytesDelta < ACTIVE_TX_GATING_MIN_BYTES) {
            lastDecision = SwitchExecutor.ExecutionDecision.NO_ACTION;
            return new DegradationPredictor.PredictionResult(
                    DegradationPredictor.RiskLevel.HEALTHY, 0.0, "SCREEN_OFF_IDLE_SKIP", false, false, 0L);
        }

        QualitySnapshot snapshot = monitor.recordAndSnapshot(sample);
        DegradationPredictor.PredictionResult prediction = predictor.predict(snapshot);
        SwitchExecutor.ExecutionDecision decision = executor.execute(prediction, snapshot, sample.timestampMs);

        this.lastSnapshot = snapshot;
        this.lastFeatureVector = snapshot.getLatestFeaturesCopy();
        this.lastQuantizedWindow = snapshot.getQuantizedWindow2D();
        this.lastPrediction = prediction;
        this.lastDecision = decision;

        if (snapshot.windowReady && prediction.riskLevel == DegradationPredictor.RiskLevel.HEALTHY) {
            if (healthyStreakStartMs < 0L || sample.timestampMs < healthyStreakStartMs) {
                healthyStreakStartMs = sample.timestampMs;
            } else if ((sample.timestampMs - healthyStreakStartMs) >= HEALTHY_SURVIVAL_INTERVAL_MS) {
                healthyStreakStartMs = sample.timestampMs;
                recordOnlineOutcome(
                        OnlineCalibrationLayer.OutcomeType.HEALTHY_SURVIVAL,
                        resolveNetworkBucket(snapshot.transportType, snapshot.networkKey));
            }
        } else {
            healthyStreakStartMs = -1L;
        }

        if (decision == SwitchExecutor.ExecutionDecision.SWITCH_EXECUTED
                || decision == SwitchExecutor.ExecutionDecision.PRE_WARM_TRIGGERED) {
            AppLogger.i(TAG, "Decision=" + decision + " | " + prediction
                    + " | net=" + snapshot.networkKey
                    + " | baseRtt=" + Math.round(snapshot.baselineRttMs) + "ms");
        }
        return prediction;
    }

    /**
     * Feeds switch effectiveness back into Tier 2 (threshold adaptation +0.04 on unhelpful switch)
     * and Tier 3 (cooldown backoff), persisting the tuned threshold locally.
     */
    public synchronized void recordSwitchOutcome(boolean wasHelpful) {
        double updatedThreshold = predictor.recordSwitchOutcome(wasHelpful);
        executor.notifySwitchOutcome(wasHelpful);
        Context ctx = this.appContext;
        if (ctx != null) {
            ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .putFloat(KEY_SWITCH_THRESHOLD, (float) updatedThreshold)
                    .apply();
        }
        AppLogger.d(TAG, "Switch outcome=" + (wasHelpful ? "HELPFUL" : "UNHELPFUL")
                + ", adaptedThreshold=" + String.format(java.util.Locale.US, "%.2f", updatedThreshold));
    }

    /**
     * Applies on-device online calibration SGD for the observed outcome and dispatches
     * anonymous zero-PII window telemetry when user diagnostics logging is enabled.
     */
    public synchronized float[] recordOnlineOutcome(
            OnlineCalibrationLayer.OutcomeType outcome,
            String networkKey) {
        if (outcome == null) {
            return predictor.getCalibrationLayer().getWeightsCopy(networkKey);
        }

        QualitySnapshot snap = this.lastSnapshot;
        String effectiveNetKey = (networkKey != null && !networkKey.trim().isEmpty())
                ? OnlineCalibrationLayer.normalizeNetworkKey(networkKey)
                : (snap != null
                        ? resolveNetworkBucket(snap.transportType, snap.networkKey)
                        : OnlineCalibrationLayer.NETWORK_CELLULAR);

        float[] features = (snap != null)
                ? snap.latestFeatures
                : this.lastFeatureVector;

        DegradationPredictor.PredictionResult pred = this.lastPrediction;
        float calibratedRisk = (pred != null) ? (float) pred.riskScore : 0.5f;
        float rawPredictedRisk = (pred != null) ? (float) pred.rawRiskScore : calibratedRisk;

        float[] updatedWeights = predictor.recordOnlineOutcome(
                outcome, effectiveNetKey, features, calibratedRisk);

        if (outcome == OnlineCalibrationLayer.OutcomeType.HELPFUL_SWITCH) {
            recordSwitchOutcome(true);
        } else if (outcome == OnlineCalibrationLayer.OutcomeType.FALSE_POSITIVE_SWITCH) {
            recordSwitchOutcome(false);
        }

        Context ctx = this.appContext;
        if (ctx != null && AppTelemetryClient.isLoggingEnabled(ctx)) {
            JSONObject payload = buildAnonymousTelemetryPayload(
                    effectiveNetKey, outcome, rawPredictedRisk, calibratedRisk, snap, features, this.lastQuantizedWindow);
            if (payload != null) {
                AppTelemetryClient.sendRoutingFeedbackAsync(ctx, payload);
            }
        }

        AppLogger.d(TAG, "Online calibration update: outcome=" + outcome.name()
                + ", net=" + effectiveNetKey
                + ", calibratedRisk=" + String.format(java.util.Locale.US, "%.4f", calibratedRisk)
                + ", bias=" + String.format(java.util.Locale.US, "%.4f", updatedWeights[OnlineCalibrationLayer.FEATURE_COUNT]));
        return updatedWeights;
    }

    private static String resolveNetworkBucket(String transportType, String networkKey) {
        if (QualitySample.TRANSPORT_WIFI.equalsIgnoreCase(transportType)) {
            return OnlineCalibrationLayer.NETWORK_WIFI;
        }
        return OnlineCalibrationLayer.normalizeNetworkKey(networkKey);
    }

    private static JSONObject buildAnonymousTelemetryPayload(
            String networkType,
            OnlineCalibrationLayer.OutcomeType outcome,
            float predictedRisk,
            float calibratedRisk,
            QualitySnapshot snap,
            float[] features,
            byte[][] quantized2d) {
        try {
            JSONObject windowFeatures = new JSONObject();
            JSONArray latestArr = new JSONArray();
            if (features != null) {
                for (int i = 0; i < Math.min(QualitySnapshot.FEATURE_COUNT, features.length); i++) {
                    latestArr.put(Math.round(features[i] * 10000.0) / 10000.0);
                }
            }
            windowFeatures.put("latest", latestArr);

            if (quantized2d != null) {
                JSONArray ringArr = new JSONArray();
                for (int t = 0; t < quantized2d.length; t++) {
                    JSONArray stepArr = new JSONArray();
                    for (int f = 0; f < quantized2d[t].length; f++) {
                        stepArr.put((int) quantized2d[t][f]);
                    }
                    ringArr.put(stepArr);
                }
                windowFeatures.put("quantized_12x8", ringArr);
            }

            if (snap != null) {
                windowFeatures.put("baseline_rtt_ms", Math.round(snap.baselineRttMs * 10.0) / 10.0);
                windowFeatures.put("current_rtt_ms", Math.round(snap.currentRttMs * 10.0) / 10.0);
                windowFeatures.put("mad_jitter_ms", Math.round(snap.madJitterMs * 10.0) / 10.0);
                windowFeatures.put("rtt_slope", Math.round(snap.rttSlopeMsPerStep * 100.0) / 100.0);
                windowFeatures.put("loss_rate", Math.round(snap.recentLossRate * 1000.0) / 1000.0);
                windowFeatures.put("tx_no_rx_stalls", snap.consecutiveTxNoRxStalls);
                windowFeatures.put("signal_summary", snap.dominantSignalSummary);
            }

            JSONObject payload = new JSONObject();
            payload.put("network_type", OnlineCalibrationLayer.normalizeNetworkKey(networkType));
            payload.put("outcome", outcome.name());
            payload.put("predicted_risk", Math.round(predictedRisk * 10000.0) / 10000.0);
            payload.put("calibrated_risk", Math.round(calibratedRisk * 10000.0) / 10000.0);
            payload.put("window_features", windowFeatures);
            return payload;
        } catch (Throwable ignored) {
            return null;
        }
    }

    public NetworkQualityMonitor getMonitor() {
        return monitor;
    }

    public TFLiteDegradationModel getModel() {
        return model;
    }

    public DegradationPredictor getPredictor() {
        return predictor;
    }

    public SwitchExecutor getExecutor() {
        return executor;
    }

    public DegradationPredictor.PredictionResult getLastPrediction() {
        return lastPrediction;
    }

    public QualitySnapshot getLastSnapshot() {
        return lastSnapshot;
    }

    public float[] getLastFeatureVector() {
        return lastFeatureVector;
    }

    public byte[][] getLastQuantizedWindow() {
        return lastQuantizedWindow;
    }

    public OnlineCalibrationLayer getCalibrationLayer() {
        return predictor.getCalibrationLayer();
    }

    public SwitchExecutor.ExecutionDecision getLastDecision() {
        return lastDecision;
    }

    public synchronized void release() {
        monitor.resetAll();
        predictor.resetState();
        executor.reset();
        model.close();
        healthyStreakStartMs = -1L;
        lastSnapshot = null;
        lastQuantizedWindow = null;
        initialized = false;
    }

    @SuppressWarnings("deprecation")
    private boolean isScreenInteractive() {
        Context ctx = this.appContext;
        if (ctx == null) return true;
        try {
            PowerManager pm = (PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
            if (pm == null) return true;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT_WATCH) {
                return pm.isInteractive();
            }
            return pm.isScreenOn();
        } catch (Throwable ignored) {
            return true;
        }
    }
}
