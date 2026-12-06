package ru.llazyrin.goblinvpn.nodes.routing;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import ru.llazyrin.goblinvpn.model.VpnServer;

/**
 * Contextual UCB1 + EWMA latency/stability scorer for VPN server selection.
 *
 * Strictly isolates "cellular" vs "wifi" telemetry buckets in SharedPreferences("goblin_cellular_scorer")
 * so nodes proven fast and stable on LTE/4G try first in Wave 1, untested nodes preserve
 * Upper Confidence Bound (UCB1) exploration priority over failing nodes, and recent failures
 * receive exponentially decaying penalties.
 *
 * Pure Java 8 / minSdk 21 compatible (zero AndroidX or Java 9+ dependencies).
 */
public class CellularConfigScorer {

    public static final String PREFS_NAME = "goblin_cellular_scorer";
    public static final String BUCKET_CELLULAR = "cellular";
    public static final String BUCKET_WIFI = "wifi";

    private static final String KEY_ENTRIES_JSON = "scorer_entries_v1";
    private static final int MAX_PERSISTED_ENTRIES = 256;

    private static final double EWMA_LATENCY_ALPHA = 0.30;
    private static final double EWMA_STABILITY_ALPHA = 0.25;
    private static final double UCB_EXPLORATION_C = 0.35;
    private static final double UNTESTED_PRIOR_SCORE = 0.72;
    private static final long HARD_FAILURE_COOLDOWN_MS = 120_000L;      // 2 minutes
    private static final double FAILURE_DECAY_TAU_MS = 900_000.0;       // 15-minute decay constant

    public static final class NodeStats {
        public final String networkBucket;
        public final String serverIdentityKey;
        public int attempts;
        public int successes;
        public double avgHandshakeMs;
        public double avgSessionDurMs;
        public long lastFailMs;
        public int consecutiveFailures;
        public long lastUpdatedMs;

        NodeStats(String networkBucket, String serverIdentityKey) {
            this.networkBucket = networkBucket;
            this.serverIdentityKey = serverIdentityKey;
        }

        JSONObject toJson() {
            try {
                JSONObject obj = new JSONObject();
                obj.put("bucket", networkBucket);
                obj.put("key", serverIdentityKey);
                obj.put("attempts", attempts);
                obj.put("successes", successes);
                obj.put("avgHandshakeMs", avgHandshakeMs);
                obj.put("avgSessionDurMs", avgSessionDurMs);
                obj.put("lastFailMs", lastFailMs);
                obj.put("consecutiveFailures", consecutiveFailures);
                obj.put("lastUpdatedMs", lastUpdatedMs);
                return obj;
            } catch (Throwable ignored) {
                return null;
            }
        }

        static NodeStats fromJson(JSONObject obj) {
            if (obj == null) return null;
            String bucket = obj.optString("bucket", "");
            String key = obj.optString("key", "");
            if (bucket.isEmpty() || key.isEmpty()) return null;
            NodeStats ns = new NodeStats(bucket, key);
            ns.attempts = Math.max(0, obj.optInt("attempts", 0));
            ns.successes = Math.max(0, obj.optInt("successes", 0));
            ns.avgHandshakeMs = Math.max(0.0, obj.optDouble("avgHandshakeMs", 0.0));
            ns.avgSessionDurMs = Math.max(0.0, obj.optDouble("avgSessionDurMs", 0.0));
            ns.lastFailMs = Math.max(0L, obj.optLong("lastFailMs", 0L));
            ns.consecutiveFailures = Math.max(0, obj.optInt("consecutiveFailures", 0));
            ns.lastUpdatedMs = Math.max(0L, obj.optLong("lastUpdatedMs", 0L));
            return ns;
        }
    }

    private static final class ScoredCandidate {
        final VpnServer server;
        final int originalIndex;
        final double score;

        ScoredCandidate(VpnServer server, int originalIndex, double score) {
            this.server = server;
            this.originalIndex = originalIndex;
            this.score = score;
        }
    }

    private static final Map<String, NodeStats> statsCache = new ConcurrentHashMap<String, NodeStats>();
    private static volatile boolean loadedFromPrefs = false;
    private static final Object LOCK = new Object();

    private CellularConfigScorer() {
    }

    public static String bucketFor(boolean isCellular) {
        return isCellular ? BUCKET_CELLULAR : BUCKET_WIFI;
    }

    public static String getIdentityKey(VpnServer server) {
        if (server == null) return "";
        String id = server.getConfigIdentityKey();
        if (id != null && !id.trim().isEmpty()) {
            return id.trim().toLowerCase(Locale.ROOT);
        }
        String sk = server.getServerKey();
        return sk != null ? sk.trim().toLowerCase(Locale.ROOT) : "";
    }

    /**
     * Ranks candidate VPN servers using Contextual UCB1 + EWMA latency/stability + failure recency penalty.
     * Proven fast and reliable nodes on the active network bucket are placed first for Wave 1,
     * untested nodes keep UCB exploration priority over recent failures, and original order is
     * preserved as a deterministic tie-breaker.
     */
    public static List<VpnServer> rankCandidates(Context ctx, List<VpnServer> candidates, boolean isCellular) {
        if (candidates == null || candidates.isEmpty()) {
            return new ArrayList<VpnServer>();
        }
        ensureLoaded(ctx);

        final String bucket = bucketFor(isCellular);
        final long nowMs = System.currentTimeMillis();
        final int totalBucketAttempts = getTotalBucketAttempts(bucket);

        List<ScoredCandidate> scored = new ArrayList<ScoredCandidate>(candidates.size());
        for (int i = 0; i < candidates.size(); i++) {
            VpnServer server = candidates.get(i);
            if (server == null) continue;
            NodeStats stats = lookupStats(bucket, server);
            double s = computeScore(server, stats, totalBucketAttempts, isCellular, nowMs);
            scored.add(new ScoredCandidate(server, i, s));
        }

        Collections.sort(scored, new Comparator<ScoredCandidate>() {
            @Override
            public int compare(ScoredCandidate a, ScoredCandidate b) {
                int cmp = Double.compare(b.score, a.score);
                if (cmp != 0) return cmp;
                return Integer.compare(a.originalIndex, b.originalIndex);
            }
        });

        List<VpnServer> ranked = new ArrayList<VpnServer>(scored.size());
        for (int i = 0; i < scored.size(); i++) {
            ranked.add(scored.get(i).server);
        }
        return ranked;
    }

    /**
     * Records a handshake attempt outcome and updates EWMA handshake latency for (bucket, serverKey).
     */
    public static void recordHandshakeAttempt(
            Context ctx,
            String serverKey,
            boolean isCellular,
            boolean success,
            long handshakeMs) {
        String normKey = normalizeKey(serverKey);
        if (normKey.isEmpty()) return;

        ensureLoaded(ctx);
        String bucket = bucketFor(isCellular);
        String mapKey = compositeKey(bucket, normKey);
        long nowMs = System.currentTimeMillis();

        synchronized (LOCK) {
            NodeStats stats = statsCache.get(mapKey);
            if (stats == null) {
                stats = new NodeStats(bucket, normKey);
                statsCache.put(mapKey, stats);
            }
            stats.attempts++;
            stats.lastUpdatedMs = nowMs;

            if (success) {
                stats.successes++;
                stats.consecutiveFailures = 0;
                if (handshakeMs > 0L) {
                    double sampleMs = clampDouble((double) handshakeMs, 5.0, 30_000.0);
                    if (stats.avgHandshakeMs <= 0.0) {
                        stats.avgHandshakeMs = sampleMs;
                    } else {
                        stats.avgHandshakeMs = (1.0 - EWMA_LATENCY_ALPHA) * stats.avgHandshakeMs
                                + EWMA_LATENCY_ALPHA * sampleMs;
                    }
                }
            } else {
                stats.consecutiveFailures++;
                stats.lastFailMs = nowMs;
            }

            evictIfNeededLocked();
            persistLocked(ctx);
        }
    }

    /**
     * Records sustained tunnel stability duration (EWMA) after a connection stays healthy or closes cleanly.
     */
    public static void recordSessionStability(
            Context ctx,
            String serverKey,
            boolean isCellular,
            long stableDurationMs) {
        String normKey = normalizeKey(serverKey);
        if (normKey.isEmpty() || stableDurationMs <= 0L) return;

        ensureLoaded(ctx);
        String bucket = bucketFor(isCellular);
        String mapKey = compositeKey(bucket, normKey);
        long nowMs = System.currentTimeMillis();

        synchronized (LOCK) {
            NodeStats stats = statsCache.get(mapKey);
            if (stats == null) {
                stats = new NodeStats(bucket, normKey);
                stats.attempts = 1;
                stats.successes = 1;
                statsCache.put(mapKey, stats);
            }
            double dur = clampDouble((double) stableDurationMs, 0.0, 3_600_000.0);
            if (stats.avgSessionDurMs <= 0.0) {
                stats.avgSessionDurMs = dur;
            } else {
                stats.avgSessionDurMs = (1.0 - EWMA_STABILITY_ALPHA) * stats.avgSessionDurMs
                        + EWMA_STABILITY_ALPHA * dur;
            }
            stats.lastUpdatedMs = nowMs;

            evictIfNeededLocked();
            persistLocked(ctx);
        }
    }

    /**
     * Returns a copy of persisted stats for diagnostics or unit tests, or null if absent.
     */
    public static NodeStats getStats(Context ctx, String serverKey, boolean isCellular) {
        String normKey = normalizeKey(serverKey);
        if (normKey.isEmpty()) return null;
        ensureLoaded(ctx);
        NodeStats s = statsCache.get(compositeKey(bucketFor(isCellular), normKey));
        if (s == null) return null;
        NodeStats copy = new NodeStats(s.networkBucket, s.serverIdentityKey);
        copy.attempts = s.attempts;
        copy.successes = s.successes;
        copy.avgHandshakeMs = s.avgHandshakeMs;
        copy.avgSessionDurMs = s.avgSessionDurMs;
        copy.lastFailMs = s.lastFailMs;
        copy.consecutiveFailures = s.consecutiveFailures;
        copy.lastUpdatedMs = s.lastUpdatedMs;
        return copy;
    }

    public static void resetAll(Context ctx) {
        synchronized (LOCK) {
            statsCache.clear();
            loadedFromPrefs = true;
            if (ctx != null) {
                try {
                    ctx.getApplicationContext()
                            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                            .edit()
                            .remove(KEY_ENTRIES_JSON)
                            .apply();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static double computeScore(
            VpnServer server,
            NodeStats stats,
            int totalBucketAttempts,
            boolean isCellular,
            long nowMs) {
        if (stats == null || stats.attempts <= 0) {
            double prior = UNTESTED_PRIOR_SCORE;
            if (isCellular) {
                if (server.isReality()) {
                    prior += 0.03;
                }
                int tier = server.getMobileTier();
                if (tier == 1) prior += 0.03;
                else if (tier == 2) prior += 0.015;
            }
            if (server.isPingMeasured() && server.getPingMs() > 0 && server.getPingMs() < 9999) {
                prior += 0.02 / (1.0 + server.getPingMs() / 300.0);
            }
            return prior;
        }

        // Empirical Laplace-smoothed success rate
        double successRate = (stats.successes + 0.5) / (stats.attempts + 1.0);

        // EWMA handshake latency quality (lower latency -> higher score in [0, 1])
        double refMs = stats.avgHandshakeMs > 0.0
                ? stats.avgHandshakeMs
                : (server.isPingMeasured() && server.getPingMs() > 0 ? server.getPingMs() : 350.0);
        double latencyScore = 1.0 / (1.0 + (refMs / 400.0));

        // EWMA session durability bonus (up to +0.25 for >= 5-minute stable sessions)
        double stabilityBonus = 0.25 * Math.min(1.0, stats.avgSessionDurMs / 300_000.0);

        // UCB1 exploration bonus
        double logTotal = Math.log(Math.max(2, totalBucketAttempts));
        double ucbBonus = UCB_EXPLORATION_C * Math.sqrt(logTotal / Math.max(1, stats.attempts));

        // Exponentially decaying recent-failure penalty + hard cooldown for immediate failures
        double failurePenalty = 0.0;
        if (stats.lastFailMs > 0L && nowMs >= stats.lastFailMs) {
            long ageMs = nowMs - stats.lastFailMs;
            if (stats.consecutiveFailures > 0) {
                if (ageMs < HARD_FAILURE_COOLDOWN_MS) {
                    failurePenalty = 0.80 + Math.min(0.60, 0.15 * stats.consecutiveFailures);
                } else {
                    double decay = Math.exp(-((double) ageMs) / FAILURE_DECAY_TAU_MS);
                    failurePenalty = (0.45 + Math.min(0.40, 0.10 * stats.consecutiveFailures)) * decay;
                }
            } else {
                // Historical failure already followed by a success: tiny residual caution
                double decay = Math.exp(-((double) ageMs) / FAILURE_DECAY_TAU_MS);
                failurePenalty = 0.05 * decay;
            }
        }

        // Penalize nodes with 0 successes after repeated attempts
        if (stats.successes == 0 && stats.attempts >= 2) {
            failurePenalty += 0.30;
        }

        return (0.55 * successRate) + (0.30 * latencyScore) + stabilityBonus + ucbBonus - failurePenalty;
    }

    private static NodeStats lookupStats(String bucket, VpnServer server) {
        String idKey = getIdentityKey(server);
        if (!idKey.isEmpty()) {
            NodeStats s = statsCache.get(compositeKey(bucket, idKey));
            if (s != null) return s;
        }
        String sk = normalizeKey(server.getServerKey());
        if (!sk.isEmpty()) {
            return statsCache.get(compositeKey(bucket, sk));
        }
        return null;
    }

    private static int getTotalBucketAttempts(String bucket) {
        int sum = 0;
        for (NodeStats s : statsCache.values()) {
            if (s != null && bucket.equals(s.networkBucket)) {
                sum += s.attempts;
            }
        }
        return Math.max(2, sum);
    }

    private static void ensureLoaded(Context ctx) {
        if (loadedFromPrefs || ctx == null) {
            return;
        }
        synchronized (LOCK) {
            if (loadedFromPrefs) return;
            loadedFromPrefs = true;
            try {
                SharedPreferences prefs = ctx.getApplicationContext()
                        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
                String raw = prefs.getString(KEY_ENTRIES_JSON, null);
                if (raw == null || !raw.startsWith("[")) {
                    return;
                }
                JSONArray arr = new JSONArray(raw);
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject obj = arr.optJSONObject(i);
                    NodeStats ns = NodeStats.fromJson(obj);
                    if (ns != null) {
                        statsCache.put(compositeKey(ns.networkBucket, ns.serverIdentityKey), ns);
                    }
                }
            } catch (Throwable ignored) {
            }
        }
    }

    private static void persistLocked(Context ctx) {
        if (ctx == null) return;
        try {
            JSONArray arr = new JSONArray();
            for (NodeStats ns : statsCache.values()) {
                if (ns != null) {
                    JSONObject obj = ns.toJson();
                    if (obj != null) {
                        arr.put(obj);
                    }
                }
            }
            ctx.getApplicationContext()
                    .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .putString(KEY_ENTRIES_JSON, arr.toString())
                    .apply();
        } catch (Throwable ignored) {
        }
    }

    private static void evictIfNeededLocked() {
        while (statsCache.size() > MAX_PERSISTED_ENTRIES) {
            String oldestKey = null;
            long oldestTs = Long.MAX_VALUE;
            Iterator<Map.Entry<String, NodeStats>> it = statsCache.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<String, NodeStats> e = it.next();
                long ts = e.getValue() != null ? e.getValue().lastUpdatedMs : 0L;
                if (ts < oldestTs) {
                    oldestTs = ts;
                    oldestKey = e.getKey();
                }
            }
            if (oldestKey != null) {
                statsCache.remove(oldestKey);
            } else {
                break;
            }
        }
    }

    private static String normalizeKey(String key) {
        return key == null ? "" : key.trim().toLowerCase(Locale.ROOT);
    }

    private static String compositeKey(String bucket, String normKey) {
        return bucket + "|" + normKey;
    }

    private static double clampDouble(double v, double lo, double hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }
}
