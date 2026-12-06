package ru.llazyrin.goblinvpn.nodes.routing;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.Locale;

/**
 * On-device Online Logistic Calibration Layer (pure Java 8, minSdk 21).
 *
 * Maintains per-network ("cellular" | "wifi") compact float[9] calibration vectors
 * (8 normalized features from the latest tick + 1 bias weight), initialized to 0.0f
 * and persisted to SharedPreferences("goblin_predictive_online_weights") when an
 * Android Context is available.
 *
 * Uses reflection for SharedPreferences so pure JVM tests with null Context compile
 * and run identically without requiring android.jar on the test classpath.
 */
public class OnlineCalibrationLayer {

    public static final String PREFS_NAME = "goblin_predictive_online_weights";
    public static final String NETWORK_CELLULAR = "cellular";
    public static final String NETWORK_WIFI = "wifi";

    public static final int FEATURE_COUNT = QualitySnapshot.FEATURE_COUNT; // 8
    public static final int VECTOR_SIZE = FEATURE_COUNT + 1; // 8 weights + 1 bias

    public static final float DEFAULT_LEARNING_RATE = 0.08f;
    public static final float PASSIVE_LEARNING_RATE = 0.02f;
    public static final float L2_DECAY = 0.002f;
    public static final float WEIGHT_MIN = -1.5f;
    public static final float WEIGHT_MAX = 1.5f;

    private static final float PROB_EPS = 1e-5f;
    private static final double LOGIT_CLAMP = 20.0;
    private static final String KEY_WEIGHTS_CELLULAR = "weights_cellular_v1";
    private static final String KEY_WEIGHTS_WIFI = "weights_wifi_v1";

    public enum OutcomeType {
        HELPFUL_SWITCH(1.0f, DEFAULT_LEARNING_RATE),
        FALSE_POSITIVE_SWITCH(0.0f, DEFAULT_LEARNING_RATE),
        MISSED_DEGRADATION(1.0f, DEFAULT_LEARNING_RATE),
        HEALTHY_SURVIVAL(0.0f, PASSIVE_LEARNING_RATE);

        public final float targetLabel;
        public final float learningRate;

        OutcomeType(float targetLabel, float learningRate) {
            this.targetLabel = targetLabel;
            this.learningRate = learningRate;
        }
    }

    private final float[] cellularWeights = new float[VECTOR_SIZE];
    private final float[] wifiWeights = new float[VECTOR_SIZE];

    private volatile Object appContext = null;
    private long cellularUpdateCount = 0L;
    private long wifiUpdateCount = 0L;

    public OnlineCalibrationLayer() {
    }

    public OnlineCalibrationLayer(Object androidContext) {
        init(androidContext);
    }

    /**
     * Binds an Android Context (if available) and loads persisted calibration weights.
     * Safe to call with null in pure JVM tests.
     */
    public synchronized void init(Object androidContext) {
        if (androidContext == null) {
            return;
        }
        try {
            Method getAppCtx = androidContext.getClass().getMethod("getApplicationContext");
            Object resolved = getAppCtx.invoke(androidContext);
            this.appContext = resolved != null ? resolved : androidContext;
        } catch (Throwable ignored) {
            this.appContext = androidContext;
        }
        loadFromPrefsLocked();
    }

    /**
     * Normalizes arbitrary networkKey / transport names into "wifi" or "cellular".
     */
    public static String normalizeNetworkKey(String networkKey) {
        if (networkKey == null) {
            return NETWORK_CELLULAR;
        }
        String lower = networkKey.trim().toLowerCase(Locale.US);
        if (lower.equals(NETWORK_WIFI) || lower.startsWith("wifi:") || lower.contains("wifi")) {
            return NETWORK_WIFI;
        }
        return NETWORK_CELLULAR;
    }

    /**
     * Converts baseProb to logit log(p/(1-p)), adds dot(w, features) + bias, and applies sigmoid.
     */
    public synchronized float calibrateProbability(String networkKey, float baseProb, float[] lastTickFeatures) {
        float p = clampFloat(sanitizeFloat(baseProb, 0.0f), PROB_EPS, 1.0f - PROB_EPS);
        double logit = Math.log(p / (1.0 - p));

        float[] w = selectVectorLocked(networkKey);
        if (lastTickFeatures != null) {
            int n = Math.min(FEATURE_COUNT, lastTickFeatures.length);
            for (int i = 0; i < n; i++) {
                float x = sanitizeFloat(lastTickFeatures[i], 0.0f);
                logit += (double) w[i] * (double) x;
            }
        }
        logit += (double) w[FEATURE_COUNT]; // bias weight

        if (logit > LOGIT_CLAMP) {
            logit = LOGIT_CLAMP;
        } else if (logit < -LOGIT_CLAMP) {
            logit = -LOGIT_CLAMP;
        }
        double calibrated = 1.0 / (1.0 + Math.exp(-logit));
        return (float) calibrated;
    }

    /**
     * Executes 1 L2-regularized SGD update with default learning rate (lr = 0.08f, decay = 0.002f)
     * and clamps all weights + bias into [-1.5f, +1.5f].
     */
    public synchronized float[] trainStep(String networkKey, float[] features, float targetLabel, float predictedProb) {
        return trainStep(networkKey, features, targetLabel, predictedProb, DEFAULT_LEARNING_RATE);
    }

    /**
     * Executes 1 L2-regularized SGD update with explicit learning rate (e.g. 0.02f for HEALTHY_SURVIVAL).
     */
    public synchronized float[] trainStep(
            String networkKey,
            float[] features,
            float targetLabel,
            float predictedProb,
            float learningRate) {
        String bucket = normalizeNetworkKey(networkKey);
        float[] w = NETWORK_WIFI.equals(bucket) ? wifiWeights : cellularWeights;

        float lr = clampFloat(sanitizeFloat(learningRate, DEFAULT_LEARNING_RATE), 0.0f, 1.0f);
        float y = clampFloat(sanitizeFloat(targetLabel, 0.0f), 0.0f, 1.0f);
        float pHat = clampFloat(sanitizeFloat(predictedProb, 0.5f), 0.0f, 1.0f);
        float err = pHat - y; // d(BCE)/d(logit)

        for (int i = 0; i < FEATURE_COUNT; i++) {
            float x = (features != null && i < features.length)
                    ? clampFloat(sanitizeFloat(features[i], 0.0f), -2.0f, 2.0f)
                    : 0.0f;
            float grad = err * x + L2_DECAY * w[i];
            w[i] = clampFloat(w[i] - lr * grad, WEIGHT_MIN, WEIGHT_MAX);
        }

        float biasGrad = err + L2_DECAY * w[FEATURE_COUNT];
        w[FEATURE_COUNT] = clampFloat(w[FEATURE_COUNT] - lr * biasGrad, WEIGHT_MIN, WEIGHT_MAX);

        if (NETWORK_WIFI.equals(bucket)) {
            wifiUpdateCount++;
        } else {
            cellularUpdateCount++;
        }

        saveToPrefsLocked(bucket, w);
        return Arrays.copyOf(w, VECTOR_SIZE);
    }

    /**
     * Convenience entry point mapping OutcomeType -> (targetLabel, learningRate).
     */
    public synchronized float[] recordOutcome(
            OutcomeType outcome,
            String networkKey,
            float[] features,
            float predictedProb) {
        if (outcome == null) {
            return getWeightsCopy(networkKey);
        }
        return trainStep(networkKey, features, outcome.targetLabel, predictedProb, outcome.learningRate);
    }

    public synchronized float[] getWeightsCopy(String networkKey) {
        return Arrays.copyOf(selectVectorLocked(networkKey), VECTOR_SIZE);
    }

    public synchronized long getUpdateCount(String networkKey) {
        return NETWORK_WIFI.equals(normalizeNetworkKey(networkKey)) ? wifiUpdateCount : cellularUpdateCount;
    }

    public synchronized void resetWeights() {
        Arrays.fill(cellularWeights, 0.0f);
        Arrays.fill(wifiWeights, 0.0f);
        cellularUpdateCount = 0L;
        wifiUpdateCount = 0L;
        saveToPrefsLocked(NETWORK_CELLULAR, cellularWeights);
        saveToPrefsLocked(NETWORK_WIFI, wifiWeights);
    }

    private float[] selectVectorLocked(String networkKey) {
        return NETWORK_WIFI.equals(normalizeNetworkKey(networkKey)) ? wifiWeights : cellularWeights;
    }

    private void loadFromPrefsLocked() {
        Object prefs = openSharedPrefs();
        if (prefs == null) {
            return;
        }
        try {
            Class<?> spClass = Class.forName("android.content.SharedPreferences");
            Method getString = spClass.getMethod("getString", String.class, String.class);
            String cellRaw = (String) getString.invoke(prefs, KEY_WEIGHTS_CELLULAR, null);
            String wifiRaw = (String) getString.invoke(prefs, KEY_WEIGHTS_WIFI, null);
            decodeVector(cellRaw, cellularWeights);
            decodeVector(wifiRaw, wifiWeights);
        } catch (Throwable ignored) {
        }
    }

    private void saveToPrefsLocked(String bucket, float[] vec) {
        Object prefs = openSharedPrefs();
        if (prefs == null) {
            return;
        }
        try {
            Class<?> spClass = Class.forName("android.content.SharedPreferences");
            Class<?> editorClass = Class.forName("android.content.SharedPreferences$Editor");
            Object editor = spClass.getMethod("edit").invoke(prefs);
            String prefKey = NETWORK_WIFI.equals(bucket) ? KEY_WEIGHTS_WIFI : KEY_WEIGHTS_CELLULAR;
            editorClass.getMethod("putString", String.class, String.class).invoke(editor, prefKey, encodeVector(vec));
            editorClass.getMethod("apply").invoke(editor);
        } catch (Throwable ignored) {
        }
    }

    private Object openSharedPrefs() {
        Object ctx = this.appContext;
        if (ctx == null) {
            return null;
        }
        try {
            Method getPrefs = ctx.getClass().getMethod("getSharedPreferences", String.class, int.class);
            return getPrefs.invoke(ctx, PREFS_NAME, 0);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String encodeVector(float[] vec) {
        StringBuilder sb = new StringBuilder(96);
        for (int i = 0; i < VECTOR_SIZE; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(Float.toString(vec[i]));
        }
        return sb.toString();
    }

    private static void decodeVector(String raw, float[] dst) {
        if (raw == null || raw.isEmpty()) {
            return;
        }
        String[] parts = raw.split(",");
        if (parts.length != VECTOR_SIZE) {
            return;
        }
        float[] parsed = new float[VECTOR_SIZE];
        for (int i = 0; i < VECTOR_SIZE; i++) {
            try {
                float v = Float.parseFloat(parts[i].trim());
                parsed[i] = clampFloat(sanitizeFloat(v, 0.0f), WEIGHT_MIN, WEIGHT_MAX);
            } catch (NumberFormatException e) {
                return;
            }
        }
        System.arraycopy(parsed, 0, dst, 0, VECTOR_SIZE);
    }

    private static float sanitizeFloat(float v, float fallback) {
        return (Float.isNaN(v) || Float.isInfinite(v)) ? fallback : v;
    }

    private static float clampFloat(float v, float lo, float hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }
}
