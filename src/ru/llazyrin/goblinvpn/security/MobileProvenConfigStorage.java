package ru.llazyrin.goblinvpn.security;

import android.content.Context;
import android.os.Build;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import ru.llazyrin.goblinvpn.MainActivity;
import ru.llazyrin.goblinvpn.model.VpnServer;
import ru.llazyrin.goblinvpn.net.VpnSubscriptionClient;
import ru.llazyrin.goblinvpn.service.AppLogger;

/**
 * MobileProvenConfigStorage — Хранилище доказанно работающих конфигов на мобильных сетях.
 *
 * При успешном рукопожатии и передаче трафика на сотовой сети (LTE/5G/3G)
 * узел автоматически сохраняется в зашифрованный тайник устройства.
 *
 * При последующих запусках вне дома/офиса (на улице, при глушилках БС)
 * эти узлы получают наивысший приоритет (Tier 1), гарантируя моментальное
 * подключение без необходимости ручного перебора.
 *
 * Срок актуальности: 7 суток.
 * Ротация: автоматическое отбраковывание при 3 подряд сбоях рукопожатия.
 */
public class MobileProvenConfigStorage {
    private static final String TAG = "MobileProvenConfigStorage";
    private static final String STASH_FILE_NAME = ".mobile_proven.stash";
    private static final String STICKY_PREFS_NAME = "goblin_mobile_sticky";
    private static final String KEY_STICKY_CELLULAR_KEY = "sticky_cellular_server_key";
    private static final String WIFI_PREFS_NAME = "goblin_wifi_proven";
    private static final String KEY_WIFI_ENTRIES = "wifi_proven_entries_json";
    private static final String KEY_STICKY_WIFI_KEY = "sticky_wifi_server_key";
    private static final int MAX_WIFI_ENTRIES = 10;
    private static final long MAX_AGE_MS = 7L * 24L * 3600L * 1000L; // 7 суток

    private static volatile MobileProvenConfigStorage instance = null;

    private final Context appContext;
    private final List<ProvenEntry> entries = new CopyOnWriteArrayList<>();
    private boolean isLoaded = false;
    private final List<ProvenEntry> wifiEntries = new CopyOnWriteArrayList<>();
    private boolean isWifiLoaded = false;

    public static class ProvenServerRecord {
        public final VpnServer server;
        public final boolean workedOnWifi;
        public final boolean workedOnCellular;
        public final long lastSuccessMs;
        public final int successCount;
        public final int lastLatencyMs;

        public ProvenServerRecord(VpnServer server, boolean workedOnWifi, boolean workedOnCellular,
                                  long lastSuccessMs, int successCount, int lastLatencyMs) {
            this.server = server;
            this.workedOnWifi = workedOnWifi;
            this.workedOnCellular = workedOnCellular;
            this.lastSuccessMs = lastSuccessMs;
            this.successCount = successCount;
            this.lastLatencyMs = lastLatencyMs;
        }
    }

    public static class ProvenEntry {
        public String serverKey;
        public String rawUri;
        public String host;
        public int port;
        public String flag;
        public String country;
        public String remark;
        public String sni;
        public String security;
        public long lastSuccessMs;
        public long lastFailureMs;
        public int successCount;
        public int consecutiveFailures;
        public int lastLatencyMs;

        public ProvenEntry() {}

        public JSONObject toJson() {
            try {
                JSONObject obj = new JSONObject();
                obj.put("serverKey", serverKey != null ? serverKey : "");
                obj.put("rawUri", rawUri != null ? rawUri : "");
                obj.put("host", host != null ? host : "");
                obj.put("port", port);
                obj.put("flag", flag != null ? flag : "🌐");
                obj.put("country", country != null ? country : "Сервер");
                obj.put("remark", remark != null ? remark : "");
                obj.put("sni", sni != null ? sni : "");
                obj.put("security", security != null ? security : "reality");
                obj.put("lastSuccessMs", lastSuccessMs);
                obj.put("lastFailureMs", lastFailureMs);
                obj.put("successCount", successCount);
                obj.put("consecutiveFailures", consecutiveFailures);
                obj.put("lastLatencyMs", lastLatencyMs);
                return obj;
            } catch (Exception e) {
                return null;
            }
        }

        public static ProvenEntry fromJson(JSONObject obj) {
            if (obj == null) return null;
            ProvenEntry e = new ProvenEntry();
            e.serverKey = obj.optString("serverKey", "");
            e.rawUri = obj.optString("rawUri", "");
            e.host = obj.optString("host", "");
            e.port = obj.optInt("port", 443);
            e.flag = obj.optString("flag", "🌐");
            e.country = obj.optString("country", "Сервер");
            e.remark = obj.optString("remark", e.country);
            e.sni = obj.optString("sni", e.host);
            e.security = obj.optString("security", "reality");
            e.lastSuccessMs = obj.optLong("lastSuccessMs", 0L);
            e.lastFailureMs = obj.optLong("lastFailureMs", 0L);
            e.successCount = obj.optInt("successCount", 1);
            e.consecutiveFailures = obj.optInt("consecutiveFailures", 0);
            e.lastLatencyMs = obj.optInt("lastLatencyMs", 50);
            return e;
        }

        public int getMaxConsecutiveFailures() {
            if (successCount >= 10) return 8;
            if (successCount >= 5) return 6;
            if (successCount >= 2) return 4;
            return 3;
        }

        public void decayFailuresIfNeeded(long now) {
            if (consecutiveFailures > 0 && lastFailureMs > 0) {
                long elapsed = now - lastFailureMs;
                if (elapsed >= 3_600_000L) { // 1 hour without failures
                    int units = (int) (elapsed / 1_800_000L); // decay 1 failure per 30 min
                    consecutiveFailures = Math.max(0, consecutiveFailures - units);
                    if (consecutiveFailures == 0) {
                        lastFailureMs = 0L;
                    }
                }
            }
        }

        public boolean isCoolingDown(long now) {
            if (lastFailureMs <= 0) return false;
            long cooldownMs = (consecutiveFailures <= 1) ? 90_000L : 240_000L;
            return (now - lastFailureMs) < cooldownMs;
        }

        private static String cleanRemarkText(String raw) {
            if (raw == null) return "";
            String cleaned = raw.replace("⭐ Проверен на сотовой связи:", "")
                    .replace("Проверен на сотовой связи:", "")
                    .replace("⭐", "")
                    .trim();
            return cleaned;
        }

        public VpnServer toCleanVpnServer() {
            String cleanRemark = cleanRemarkText(remark);
            VpnServer s;
            if (rawUri != null && !rawUri.isEmpty()) {
                s = VpnSubscriptionClient.parseVlessLine(rawUri);
                if (s == null) {
                    s = new VpnServer(rawUri, host, port, flag, country, cleanRemark, lastLatencyMs, sni, security);
                }
            } else {
                s = new VpnServer("", host, port, flag, country, cleanRemark, lastLatencyMs, sni, security);
            }
            s.setAlive(true);
            if (lastLatencyMs > 0 && lastLatencyMs < 9999) {
                s.setPingMs(lastLatencyMs);
            } else {
                s.setPingMs(45);
                s.setPingMeasured(false);
            }
            if (!cleanRemark.isEmpty()) {
                s.setRemark(cleanRemark);
            }
            return s;
        }

        public VpnServer toVpnServer() {
            VpnServer s = toCleanVpnServer();
            s.setPingMs(lastLatencyMs > 0 ? lastLatencyMs : 45);
            return s;
        }

        public VpnServer toWifiVpnServer() {
            return toCleanVpnServer();
        }

        public double calculateScore() {
            long ageHours = (System.currentTimeMillis() - lastSuccessMs) / (3600L * 1000L);
            return (successCount * 300.0) - (consecutiveFailures * 120.0) - (lastLatencyMs * 0.3) - (ageHours * 5.0);
        }
    }

    public static MobileProvenConfigStorage getInstance(Context context) {
        if (instance == null) {
            synchronized (MobileProvenConfigStorage.class) {
                if (instance == null) {
                    instance = new MobileProvenConfigStorage(context.getApplicationContext());
                }
            }
        }
        return instance;
    }

    private MobileProvenConfigStorage(Context context) {
        this.appContext = context;
        loadFromStash();
        loadWifiFromPrefs();
    }

    /**
     * Загружает сохраненные доказанные узлы из зашифрованного тайника.
     */
    private synchronized void loadFromStash() {
        if (isLoaded) return;
        isLoaded = true;
        entries.clear();

        File file = new File(appContext.getFilesDir(), STASH_FILE_NAME);
        if (!file.exists() || file.length() == 0) {
            return;
        }

        try (FileInputStream fis = new FileInputStream(file)) {
            byte[] data = new byte[(int) file.length()];
            int read = fis.read(data);
            if (read > 0) {
                String decrypted = decryptWithDeviceSalt(appContext, data);
                if (decrypted != null && decrypted.startsWith("[")) {
                    JSONArray arr = new JSONArray(decrypted);
                    long now = System.currentTimeMillis();
                    for (int i = 0; i < arr.length(); i++) {
                        JSONObject obj = arr.getJSONObject(i);
                        ProvenEntry entry = ProvenEntry.fromJson(obj);
                        if (entry != null && entry.serverKey != null && !entry.serverKey.isEmpty()) {
                            // Sanitization: Evict blocked SNIs and blocked Sweden host from proven stash
                            if (ru.llazyrin.goblinvpn.net.WhitelistPoolManager.isBlockedMobileSni(entry.sni)
                                    || ru.llazyrin.goblinvpn.net.WhitelistPoolManager.isBlockedMobileHost(entry.host)) {
                                AppLogger.w(TAG, "Evicting blocked mobile node from proven stash: " + entry.serverKey + " (sni=" + entry.sni + ")");
                                continue;
                            }
                            // Проверка устаревания (7 суток)
                            if (now - entry.lastSuccessMs <= MAX_AGE_MS) {
                                entries.add(entry);
                            }
                        }
                    }
                    AppLogger.i(TAG, "Loaded " + entries.size() + " mobile-proven nodes from secure stash");
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "Failed to read mobile-proven stash: " + e.getMessage());
        }
    }

    /**
     * Фиксирует успешное подключение и подтвержденное рукопожатие на сотовой сети.
     */
    public synchronized boolean isProven(String serverKey) {
        if (serverKey == null || serverKey.isEmpty()) return false;
        loadFromStash();
        long now = System.currentTimeMillis();
        for (ProvenEntry e : entries) {
            if (e.serverKey.equalsIgnoreCase(serverKey)) {
                e.decayFailuresIfNeeded(now);
                if (e.consecutiveFailures < e.getMaxConsecutiveFailures()) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Returns true if the node has any un-decayed cellular failures or is currently cooling down.
     */
    public synchronized boolean hasRecentFailure(String serverKey) {
        if (serverKey == null || serverKey.isEmpty()) return false;
        loadFromStash();
        long now = System.currentTimeMillis();
        for (ProvenEntry e : entries) {
            if (e != null && serverKey.equalsIgnoreCase(e.serverKey)) {
                e.decayFailuresIfNeeded(now);
                return e.consecutiveFailures > 0 || e.isCoolingDown(now);
            }
        }
        return false;
    }

    public synchronized void recordSuccess(VpnServer server, int latencyMs) {
        if (server == null || server.getHost() == null || server.getHost().isEmpty()) {
            return;
        }
        if (ru.llazyrin.goblinvpn.net.WhitelistPoolManager.isBlockedMobileSni(server.getSni())
                || ru.llazyrin.goblinvpn.net.WhitelistPoolManager.isBlockedMobileHost(server.getHost())) {
            AppLogger.w(TAG, "Refusing to record blocked mobile node to proven stash: " + server.getServerKey());
            return;
        }

        loadFromStash();
        String key = server.getServerKey();
        ProvenEntry found = null;
        for (ProvenEntry e : entries) {
            if (e.serverKey.equalsIgnoreCase(key)) {
                found = e;
                break;
            }
        }

        long now = System.currentTimeMillis();
        if (found != null) {
            found.successCount++;
            found.consecutiveFailures = 0;
            found.lastFailureMs = 0L;
            found.lastSuccessMs = now;
            if (latencyMs > 0) {
                found.lastLatencyMs = latencyMs;
            }
            if (server.getRawUri() != null && !server.getRawUri().isEmpty()) {
                found.rawUri = server.getRawUri();
            }
        } else {
            found = new ProvenEntry();
            found.serverKey = key;
            found.rawUri = server.getRawUri();
            found.host = server.getHost();
            found.port = server.getPort();
            found.flag = server.getFlag();
            found.country = server.getCountry();
            found.remark = server.getRemark();
            found.sni = server.getSni();
            found.security = server.getSecurity();
            found.lastSuccessMs = now;
            found.lastFailureMs = 0L;
            found.successCount = 1;
            found.consecutiveFailures = 0;
            found.lastLatencyMs = latencyMs > 0 ? latencyMs : 50;
            entries.add(found);
        }

        AppLogger.i(TAG, "✅ [MobileProven] Stored sticky working cellular node: " + found.remark
                + " [" + found.serverKey + "] (successCount=" + found.successCount
                + ", RTT=" + found.lastLatencyMs + "ms)");

        setStickyServerKey(key);
        persistToStash();
    }

    /**
     * Фиксирует неудачу рукопожатия на сотовой сети для пенализации/отбраковки узла.
     */
    public synchronized void recordFailure(String serverKey) {
        if (serverKey == null || serverKey.isEmpty()) return;

        loadFromStash();
        long now = System.currentTimeMillis();
        boolean foundEntry = false;
        for (ProvenEntry e : entries) {
            if (e.serverKey.equalsIgnoreCase(serverKey)) {
                foundEntry = true;
                e.decayFailuresIfNeeded(now);
                e.consecutiveFailures++;
                e.lastFailureMs = now;
                int maxFails = e.getMaxConsecutiveFailures();
                AppLogger.w(TAG, "⚠️ [MobileProven] Node failed on cellular: " + e.serverKey
                        + " (fail #" + e.consecutiveFailures + "/" + maxFails + ", successCount=" + e.successCount + ")");
                // Clear sticky immediately on the 1st failure so dead/blocked nodes don't waste handover time
                if (e.consecutiveFailures >= 1 && serverKey.equalsIgnoreCase(getStickyServerKey())) {
                    clearStickyServerKey();
                }
                if (e.consecutiveFailures >= maxFails) {
                    AppLogger.w(TAG, "🛑 [MobileProven] Node " + e.serverKey
                            + " temporarily demoted due to " + e.consecutiveFailures + " consecutive cellular failures.");
                }
                persistToStash();
                break;
            }
        }
        if (!foundEntry && serverKey.equalsIgnoreCase(getStickyServerKey())) {
            clearStickyServerKey();
        }
    }

    /**
     * Возвращает отсортированный список доказанно работавших на сотовой связи серверов.
     * Не допускает перманентного исключения при временных сбоях радиоканала.
     */
    public synchronized List<VpnServer> getProvenMobileServers() {
        return getProvenMobileServers(false);
    }

    public synchronized List<VpnServer> getProvenMobileServers(boolean logAction) {
        loadFromStash();
        if (entries.isEmpty()) {
            return Collections.emptyList();
        }

        long now = System.currentTimeMillis();
        List<ProvenEntry> valid = new ArrayList<>();
        List<ProvenEntry> coolingDown = new ArrayList<>();
        List<ProvenEntry> highSuccessFallback = new ArrayList<>();

        for (ProvenEntry e : entries) {
            if (e == null || e.host == null || e.host.isEmpty()) continue;
            if (MainActivity.isKnownDeadHost(e.host)) continue;
            if (ru.llazyrin.goblinvpn.net.WhitelistPoolManager.isBlockedMobileHost(e.host)) continue;
            if (ru.llazyrin.goblinvpn.net.WhitelistPoolManager.isBlockedMobileSni(e.sni)) continue;
            if (now - e.lastSuccessMs > MAX_AGE_MS) continue;

            e.decayFailuresIfNeeded(now);

            if (e.consecutiveFailures < e.getMaxConsecutiveFailures()) {
                if (!e.isCoolingDown(now)) {
                    valid.add(e);
                } else {
                    coolingDown.add(e);
                }
            } else if (e.successCount >= 3) {
                // Сервер многократно доказывал свою надежность (например 15 успехов) — не теряем его
                highSuccessFallback.add(e);
            }
        }

        List<ProvenEntry> target = !valid.isEmpty() ? valid : (!coolingDown.isEmpty() ? coolingDown : highSuccessFallback);
        if (target.isEmpty()) {
            return Collections.emptyList();
        }

        Collections.sort(target, new Comparator<ProvenEntry>() {
            @Override
            public int compare(ProvenEntry a, ProvenEntry b) {
                return Double.compare(b.calculateScore(), a.calculateScore());
            }
        });

        List<VpnServer> result = new ArrayList<>();
        for (ProvenEntry pe : target) {
            result.add(pe.toVpnServer());
        }

        if (logAction) {
            AppLogger.i(TAG, "Returned " + result.size() + " proven mobile servers (Top: "
                    + result.get(0).getDisplayName() + ", mode=" + (!valid.isEmpty() ? "READY" : (!coolingDown.isEmpty() ? "COOLDOWN_FALLBACK" : "HISTORICAL_FALLBACK")) + ")");
        }
        return result;
    }

    /**
     * Возвращает топовый доказанно работавший сервер для моментального подключения на сотовой связи.
     */
    public synchronized VpnServer getBestProvenServer() {
        return getBestProvenServer(false);
    }

    public synchronized VpnServer getBestProvenServer(boolean logAction) {
        List<VpnServer> list = getProvenMobileServers(logAction);
        return (list != null && !list.isEmpty()) ? list.get(0) : null;
    }

    /**
     * Returns the last working sticky cellular server so mobile connections reuse
     * the same working config until it actually fails (avoiding redundant wave probes).
     */
    public synchronized VpnServer getStickyMobileServer() {
        return getStickyMobileServer(false);
    }

    private VpnServer getBestHealthyCellularStarter(long now, boolean logAction) {
        ProvenEntry best = null;
        double bestScore = Double.NEGATIVE_INFINITY;
        for (ProvenEntry e : entries) {
            if (e == null || e.host == null || e.host.isEmpty()) continue;
            if (MainActivity.isKnownDeadHost(e.host)) continue;
            if (ru.llazyrin.goblinvpn.net.WhitelistPoolManager.isBlockedMobileHost(e.host)) continue;
            if (ru.llazyrin.goblinvpn.net.WhitelistPoolManager.isBlockedMobileSni(e.sni)) continue;
            if (now - e.lastSuccessMs > MAX_AGE_MS) continue;

            e.decayFailuresIfNeeded(now);
            if (e.consecutiveFailures > 0 || e.isCoolingDown(now)) {
                continue;
            }
            double score = e.calculateScore();
            if (best == null || score > bestScore) {
                best = e;
                bestScore = score;
            }
        }
        if (best != null) {
            if (logAction) {
                AppLogger.i(TAG, "⚡ [StickyMobile] Selected healthy proven starter: " + best.serverKey);
            }
            return best.toVpnServer();
        }
        return null;
    }

    public synchronized VpnServer getStickyMobileServer(boolean logAction) {
        loadFromStash();
        String stickyKey = getStickyServerKey();
        long now = System.currentTimeMillis();
        if (stickyKey != null && !stickyKey.isEmpty()) {
            for (ProvenEntry e : entries) {
                if (e != null && stickyKey.equalsIgnoreCase(e.serverKey)) {
                    if (e.host != null && !e.host.isEmpty()
                            && !MainActivity.isKnownDeadHost(e.host)
                            && !ru.llazyrin.goblinvpn.net.WhitelistPoolManager.isBlockedMobileHost(e.host)
                            && !ru.llazyrin.goblinvpn.net.WhitelistPoolManager.isBlockedMobileSni(e.sni)
                            && (now - e.lastSuccessMs <= MAX_AGE_MS)) {
                        e.decayFailuresIfNeeded(now);
                        if (e.consecutiveFailures == 0 && !e.isCoolingDown(now)) {
                            if (logAction) {
                                AppLogger.d(TAG, "⚡ [StickyMobile] Reusing remembered working node: " + e.serverKey);
                            }
                            return e.toVpnServer();
                        }
                    }
                    break;
                }
            }
        }
        return getBestHealthyCellularStarter(now, logAction);
    }

    /**
     * For explicit user-initiated connect on cellular: returns the last used working config
     * if healthy (no active failures or cooldown), falling back to the best healthy proven config.
     */
    public synchronized VpnServer getStickyOrBestForUserConnect() {
        return getStickyOrBestForUserConnect(false);
    }

    public synchronized VpnServer getStickyOrBestForUserConnect(boolean logAction) {
        loadFromStash();
        String stickyKey = getStickyServerKey();
        long now = System.currentTimeMillis();
        if (stickyKey != null && !stickyKey.isEmpty()) {
            for (ProvenEntry e : entries) {
                if (e != null && stickyKey.equalsIgnoreCase(e.serverKey)
                        && e.host != null && !e.host.isEmpty()
                        && !MainActivity.isKnownDeadHost(e.host)
                        && !ru.llazyrin.goblinvpn.net.WhitelistPoolManager.isBlockedMobileHost(e.host)
                        && !ru.llazyrin.goblinvpn.net.WhitelistPoolManager.isBlockedMobileSni(e.sni)
                        && (now - e.lastSuccessMs <= MAX_AGE_MS)) {
                    e.decayFailuresIfNeeded(now);
                    if (e.consecutiveFailures == 0 && !e.isCoolingDown(now)) {
                        if (logAction) {
                            AppLogger.i(TAG, "⚡ [StickyMobile] Restoring previously used working node: " + e.serverKey);
                        }
                        return e.toVpnServer();
                    }
                    break;
                }
            }
        }
        return getBestHealthyCellularStarter(now, logAction);
    }

    public String getStickyServerKey() {
        try {
            return appContext.getSharedPreferences(STICKY_PREFS_NAME, Context.MODE_PRIVATE)
                    .getString(KEY_STICKY_CELLULAR_KEY, null);
        } catch (Throwable ignored) {
            return null;
        }
    }

    public void setStickyServerKey(String serverKey) {
        if (serverKey == null || serverKey.isEmpty()) return;
        try {
            appContext.getSharedPreferences(STICKY_PREFS_NAME, Context.MODE_PRIVATE)
                    .edit().putString(KEY_STICKY_CELLULAR_KEY, serverKey).apply();
        } catch (Throwable ignored) {}
    }

    public void clearStickyServerKey() {
        try {
            appContext.getSharedPreferences(STICKY_PREFS_NAME, Context.MODE_PRIVATE)
                    .edit().remove(KEY_STICKY_CELLULAR_KEY).apply();
        } catch (Throwable ignored) {}
    }

    // =========================================================================
    // Isolated Wi-Fi Proven & Sticky Config Storage (SharedPreferences: goblin_wifi_proven)
    // =========================================================================

    private synchronized void loadWifiFromPrefs() {
        if (isWifiLoaded) return;
        isWifiLoaded = true;
        wifiEntries.clear();

        try {
            String json = appContext.getSharedPreferences(WIFI_PREFS_NAME, Context.MODE_PRIVATE)
                    .getString(KEY_WIFI_ENTRIES, null);
            if (json == null || !json.startsWith("[")) {
                return;
            }
            JSONArray arr = new JSONArray(json);
            long now = System.currentTimeMillis();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject obj = arr.optJSONObject(i);
                ProvenEntry entry = ProvenEntry.fromJson(obj);
                if (entry != null && entry.serverKey != null && !entry.serverKey.isEmpty()
                        && entry.host != null && !entry.host.isEmpty()) {
                    if (now - entry.lastSuccessMs <= MAX_AGE_MS) {
                        wifiEntries.add(entry);
                    }
                }
            }
            AppLogger.i(TAG, "Loaded " + wifiEntries.size() + " Wi-Fi-proven nodes from " + WIFI_PREFS_NAME);
        } catch (Exception e) {
            Log.w(TAG, "Failed to read Wi-Fi proven prefs: " + e.getMessage());
        }
    }

    private synchronized void persistWifiToPrefs() {
        try {
            List<ProvenEntry> snapshot = new ArrayList<>();
            for (ProvenEntry e : wifiEntries) {
                if (e != null && e.serverKey != null && !e.serverKey.isEmpty()) {
                    snapshot.add(e);
                }
            }
            Collections.sort(snapshot, new Comparator<ProvenEntry>() {
                @Override
                public int compare(ProvenEntry a, ProvenEntry b) {
                    return Double.compare(b.calculateScore(), a.calculateScore());
                }
            });

            JSONArray arr = new JSONArray();
            int count = 0;
            for (ProvenEntry e : snapshot) {
                JSONObject obj = e.toJson();
                if (obj != null) {
                    arr.put(obj);
                    count++;
                    if (count >= MAX_WIFI_ENTRIES) break;
                }
            }

            if (wifiEntries.size() > MAX_WIFI_ENTRIES) {
                wifiEntries.clear();
                for (int i = 0; i < Math.min(snapshot.size(), MAX_WIFI_ENTRIES); i++) {
                    wifiEntries.add(snapshot.get(i));
                }
            }

            appContext.getSharedPreferences(WIFI_PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .putString(KEY_WIFI_ENTRIES, arr.toString())
                    .apply();
        } catch (Exception e) {
            Log.e(TAG, "Failed to persist Wi-Fi proven prefs: " + e.getMessage(), e);
        }
    }

    public synchronized void recordWifiSuccess(VpnServer server, int latencyMs) {
        if (server == null || server.getHost() == null || server.getHost().isEmpty()) {
            return;
        }
        loadWifiFromPrefs();
        String key = server.getServerKey();
        if (key == null || key.isEmpty()) return;

        ProvenEntry found = null;
        for (ProvenEntry e : wifiEntries) {
            if (e != null && key.equalsIgnoreCase(e.serverKey)) {
                found = e;
                break;
            }
        }

        long now = System.currentTimeMillis();
        if (found != null) {
            found.successCount++;
            found.consecutiveFailures = 0;
            found.lastFailureMs = 0L;
            found.lastSuccessMs = now;
            if (latencyMs > 0) {
                found.lastLatencyMs = latencyMs;
            }
            if (server.getRawUri() != null && !server.getRawUri().isEmpty()) {
                found.rawUri = server.getRawUri();
            }
            if (server.getFlag() != null && !server.getFlag().isEmpty()) {
                found.flag = server.getFlag();
            }
            if (server.getCountry() != null && !server.getCountry().isEmpty()) {
                found.country = server.getCountry();
            }
            if (server.getRemark() != null && !server.getRemark().isEmpty()) {
                found.remark = server.getRemark();
            }
            if (server.getSni() != null && !server.getSni().isEmpty()) {
                found.sni = server.getSni();
            }
            if (server.getSecurity() != null && !server.getSecurity().isEmpty()) {
                found.security = server.getSecurity();
            }
        } else {
            found = new ProvenEntry();
            found.serverKey = key;
            found.rawUri = server.getRawUri();
            found.host = server.getHost();
            found.port = server.getPort();
            found.flag = server.getFlag();
            found.country = server.getCountry();
            found.remark = server.getRemark();
            found.sni = server.getSni();
            found.security = server.getSecurity();
            found.lastSuccessMs = now;
            found.lastFailureMs = 0L;
            found.successCount = 1;
            found.consecutiveFailures = 0;
            found.lastLatencyMs = latencyMs > 0 ? latencyMs
                    : ((server.isPingMeasured() && server.getPingMs() > 0 && server.getPingMs() < 9999) ? server.getPingMs() : 50);
            wifiEntries.add(found);
        }

        AppLogger.i(TAG, "✅ [WifiProven] Stored sticky working Wi-Fi node: " + found.remark
                + " [" + found.serverKey + "] (successCount=" + found.successCount
                + ", RTT=" + found.lastLatencyMs + "ms)");

        setWifiStickyServerKey(key);
        persistWifiToPrefs();
    }

    public synchronized void recordWifiFailure(String serverKey) {
        if (serverKey == null || serverKey.isEmpty()) return;

        loadWifiFromPrefs();
        long now = System.currentTimeMillis();
        boolean foundEntry = false;
        for (ProvenEntry e : wifiEntries) {
            if (e != null && serverKey.equalsIgnoreCase(e.serverKey)) {
                foundEntry = true;
                e.decayFailuresIfNeeded(now);
                e.consecutiveFailures++;
                e.lastFailureMs = now;
                int maxFails = e.getMaxConsecutiveFailures();
                AppLogger.w(TAG, "⚠️ [WifiProven] Node failed on Wi-Fi: " + e.serverKey
                        + " (fail #" + e.consecutiveFailures + "/" + maxFails + ", successCount=" + e.successCount + ")");
                // Preserve sticky across a single transient blip; clear after >= 2 consecutive failures or known dead host
                if ((e.consecutiveFailures >= 2 || MainActivity.isKnownDeadHost(e.host))
                        && serverKey.equalsIgnoreCase(getWifiStickyServerKey())) {
                    clearWifiSticky();
                }
                persistWifiToPrefs();
                break;
            }
        }
        if (!foundEntry && serverKey.equalsIgnoreCase(getWifiStickyServerKey())) {
            clearWifiSticky();
        }
    }

    public synchronized boolean isProvenWifi(String serverKey) {
        if (serverKey == null || serverKey.trim().isEmpty()) {
            return false;
        }
        loadWifiFromPrefs();
        long now = System.currentTimeMillis();
        for (ProvenEntry e : wifiEntries) {
            if (e != null && serverKey.equalsIgnoreCase(e.serverKey)
                    && (now - e.lastSuccessMs <= MAX_AGE_MS)
                    && e.consecutiveFailures < e.getMaxConsecutiveFailures()) {
                return true;
            }
        }
        return false;
    }

    public synchronized VpnServer getStickyOrBestWifiServer() {
        return getStickyOrBestWifiServer(false);
    }

    public synchronized VpnServer getStickyOrBestWifiServer(boolean logAction) {
        loadWifiFromPrefs();
        String stickyKey = getWifiStickyServerKey();
        long now = System.currentTimeMillis();
        if (stickyKey != null && !stickyKey.isEmpty()) {
            for (ProvenEntry e : wifiEntries) {
                if (e != null && stickyKey.equalsIgnoreCase(e.serverKey)
                        && e.host != null && !e.host.isEmpty()
                        && !MainActivity.isKnownDeadHost(e.host)
                        && (now - e.lastSuccessMs <= MAX_AGE_MS)) {
                    e.decayFailuresIfNeeded(now);
                    boolean failedRecently = (e.lastFailureMs > 0 && (now - e.lastFailureMs) < 120_000L);
                    if (e.consecutiveFailures < 2 && !failedRecently && !e.isCoolingDown(now)) {
                        if (logAction) {
                            AppLogger.i(TAG, "⚡ [StickyWifi] Restoring sticky Wi-Fi node: " + e.serverKey);
                        }
                        return e.toWifiVpnServer();
                    }
                    break;
                }
            }
        }

        ProvenEntry best = null;
        double bestScore = Double.NEGATIVE_INFINITY;
        for (ProvenEntry e : wifiEntries) {
            if (e == null || e.host == null || e.host.isEmpty()) continue;
            if (MainActivity.isKnownDeadHost(e.host)) continue;
            if (now - e.lastSuccessMs > MAX_AGE_MS) continue;
            e.decayFailuresIfNeeded(now);
            boolean failedRecently = (e.lastFailureMs > 0 && (now - e.lastFailureMs) < 120_000L);
            if (e.consecutiveFailures == 0 && !failedRecently && !e.isCoolingDown(now)) {
                double score = e.calculateScore();
                if (best == null || score > bestScore) {
                    best = e;
                    bestScore = score;
                }
            }
        }
        if (best != null) {
            if (logAction) {
                AppLogger.i(TAG, "⚡ [StickyWifi] Selected best proven Wi-Fi node: " + best.serverKey);
            }
            return best.toWifiVpnServer();
        }
        return null;
    }

    public synchronized List<VpnServer> getProvenWifiServers() {
        loadWifiFromPrefs();
        if (wifiEntries.isEmpty()) {
            return Collections.emptyList();
        }

        long now = System.currentTimeMillis();
        List<ProvenEntry> valid = new ArrayList<>();
        List<ProvenEntry> coolingDown = new ArrayList<>();

        for (ProvenEntry e : wifiEntries) {
            if (e == null || e.host == null || e.host.isEmpty()) continue;
            if (MainActivity.isKnownDeadHost(e.host)) continue;
            if (now - e.lastSuccessMs > MAX_AGE_MS) continue;

            e.decayFailuresIfNeeded(now);
            boolean failedRecently = (e.lastFailureMs > 0 && (now - e.lastFailureMs) < 120_000L);

            if (e.consecutiveFailures < e.getMaxConsecutiveFailures()) {
                if (e.consecutiveFailures == 0 && !failedRecently) {
                    valid.add(e);
                } else {
                    coolingDown.add(e);
                }
            }
        }

        List<ProvenEntry> target = !valid.isEmpty() ? valid : coolingDown;
        if (target.isEmpty()) {
            return Collections.emptyList();
        }

        Collections.sort(target, new Comparator<ProvenEntry>() {
            @Override
            public int compare(ProvenEntry a, ProvenEntry b) {
                return Double.compare(b.calculateScore(), a.calculateScore());
            }
        });

        List<VpnServer> result = new ArrayList<>(target.size());
        for (ProvenEntry pe : target) {
            result.add(pe.toWifiVpnServer());
        }
        return result;
    }

    private String getWifiStickyServerKey() {
        try {
            return appContext.getSharedPreferences(WIFI_PREFS_NAME, Context.MODE_PRIVATE)
                    .getString(KEY_STICKY_WIFI_KEY, null);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private void setWifiStickyServerKey(String serverKey) {
        if (serverKey == null || serverKey.isEmpty()) return;
        try {
            appContext.getSharedPreferences(WIFI_PREFS_NAME, Context.MODE_PRIVATE)
                    .edit().putString(KEY_STICKY_WIFI_KEY, serverKey).apply();
        } catch (Throwable ignored) {}
    }

    public synchronized void clearWifiSticky() {
        try {
            appContext.getSharedPreferences(WIFI_PREFS_NAME, Context.MODE_PRIVATE)
                    .edit().remove(KEY_STICKY_WIFI_KEY).apply();
        } catch (Throwable ignored) {}
    }

    /**
     * Записывает текущие записи в зашифрованный тайник.
     */
    private synchronized void persistToStash() {
        try {
            JSONArray arr = new JSONArray();
            int count = 0;
            for (ProvenEntry e : entries) {
                if (e != null) {
                    JSONObject obj = e.toJson();
                    if (obj != null) {
                        arr.put(obj);
                        count++;
                        if (count >= 20) break; // Лимит до 20 лучших проверенных мобильных нод
                    }
                }
            }

            String jsonPayload = arr.toString();
            byte[] encrypted = encryptWithDeviceSalt(appContext, jsonPayload);

            File target = new File(appContext.getFilesDir(), STASH_FILE_NAME);
            File temp = new File(appContext.getFilesDir(), STASH_FILE_NAME + ".tmp");

            try (FileOutputStream fos = new FileOutputStream(temp)) {
                fos.write(encrypted);
                fos.flush();
            }

            if (!temp.renameTo(target)) {
                try (FileOutputStream fos = new FileOutputStream(target)) {
                    fos.write(encrypted);
                    fos.flush();
                }
                temp.delete();
            }
        } catch (Exception e) {
            Log.e(TAG, "Failed to persist mobile proven stash: " + e.getMessage(), e);
        }
    }

    public synchronized int getCount() {
        loadFromStash();
        return entries.size();
    }

    public synchronized boolean isWorkedOnWifi(String serverKey) {
        if (serverKey == null || serverKey.trim().isEmpty()) return false;
        loadWifiFromPrefs();
        long now = System.currentTimeMillis();
        for (ProvenEntry e : wifiEntries) {
            if (e != null && serverKey.equalsIgnoreCase(e.serverKey)
                    && !isDeadOrPrivateHost(e.host)
                    && (now - e.lastSuccessMs <= MAX_AGE_MS)) {
                return true;
            }
        }
        return false;
    }

    public synchronized boolean isWorkedOnCellular(String serverKey) {
        if (serverKey == null || serverKey.trim().isEmpty()) return false;
        loadFromStash();
        long now = System.currentTimeMillis();
        for (ProvenEntry e : entries) {
            if (e != null && serverKey.equalsIgnoreCase(e.serverKey)
                    && !isDeadOrPrivateHost(e.host)
                    && (now - e.lastSuccessMs <= MAX_AGE_MS)) {
                return true;
            }
        }
        return false;
    }

    public synchronized List<ProvenServerRecord> getAllProvenHistory() {
        loadFromStash();
        loadWifiFromPrefs();
        long now = System.currentTimeMillis();

        Map<String, ProvenEntry> cellMap = new LinkedHashMap<>();
        for (ProvenEntry e : entries) {
            if (isValidHistoryEntry(e, now)) {
                String k = normalizeServerKey(e);
                ProvenEntry prev = cellMap.get(k);
                if (prev == null || e.lastSuccessMs > prev.lastSuccessMs) {
                    cellMap.put(k, e);
                }
            }
        }

        Map<String, ProvenEntry> wifiMap = new LinkedHashMap<>();
        for (ProvenEntry e : wifiEntries) {
            if (isValidHistoryEntry(e, now)) {
                String k = normalizeServerKey(e);
                ProvenEntry prev = wifiMap.get(k);
                if (prev == null || e.lastSuccessMs > prev.lastSuccessMs) {
                    wifiMap.put(k, e);
                }
            }
        }

        Map<String, Boolean> allKeys = new LinkedHashMap<>();
        for (String k : cellMap.keySet()) allKeys.put(k, Boolean.TRUE);
        for (String k : wifiMap.keySet()) allKeys.put(k, Boolean.TRUE);

        List<ProvenServerRecord> records = new ArrayList<>(allKeys.size());
        for (String k : allKeys.keySet()) {
            ProvenEntry cell = cellMap.get(k);
            ProvenEntry wifi = wifiMap.get(k);
            boolean workedCell = (cell != null);
            boolean workedWifi = (wifi != null);

            ProvenEntry primary;
            if (cell != null && wifi != null) {
                primary = (cell.lastSuccessMs >= wifi.lastSuccessMs) ? cell : wifi;
            } else {
                primary = (cell != null) ? cell : wifi;
            }
            if (primary == null) continue;

            long lastSuccess = Math.max(
                    cell != null ? cell.lastSuccessMs : 0L,
                    wifi != null ? wifi.lastSuccessMs : 0L
            );
            int totalSuccess = (cell != null ? Math.max(1, cell.successCount) : 0)
                    + (wifi != null ? Math.max(1, wifi.successCount) : 0);
            int latency = primary.lastLatencyMs;
            if (latency <= 0 || latency >= 9999) {
                ProvenEntry secondary = (primary == cell) ? wifi : cell;
                if (secondary != null && secondary.lastLatencyMs > 0 && secondary.lastLatencyMs < 9999) {
                    latency = secondary.lastLatencyMs;
                }
            }

            VpnServer server = primary.toCleanVpnServer();
            if (latency > 0 && latency < 9999) {
                server.setPingMs(latency);
            }
            server.setProvenOnWifi(workedWifi);
            server.setProvenOnCellular(workedCell);
            server.setProvenLastSuccessMs(lastSuccess);
            records.add(new ProvenServerRecord(server, workedWifi, workedCell, lastSuccess, totalSuccess, latency));
        }

        Collections.sort(records, new Comparator<ProvenServerRecord>() {
            @Override
            public int compare(ProvenServerRecord a, ProvenServerRecord b) {
                int tsComp = Long.compare(b.lastSuccessMs, a.lastSuccessMs);
                if (tsComp != 0) return tsComp;
                return Integer.compare(b.successCount, a.successCount);
            }
        });

        return records;
    }

    private static String normalizeServerKey(ProvenEntry e) {
        if (e.serverKey != null && !e.serverKey.trim().isEmpty()) {
            return e.serverKey.trim().toLowerCase(Locale.ROOT);
        }
        String h = e.host != null ? e.host.trim().toLowerCase(Locale.ROOT) : "";
        return h + ":" + e.port;
    }

    private static boolean isValidHistoryEntry(ProvenEntry e, long now) {
        if (e == null || e.host == null || e.host.trim().isEmpty()) return false;
        if (now - e.lastSuccessMs > MAX_AGE_MS) return false;
        return !isDeadOrPrivateHost(e.host);
    }

    private static boolean isDeadOrPrivateHost(String host) {
        if (host == null || host.trim().isEmpty()) return true;
        if (MainActivity.isKnownDeadHost(host)) return true;
        return ru.llazyrin.goblinvpn.net.CommunityPoolManager.isPrivateOrReservedHost(host);
    }

    private static byte[] encryptWithDeviceSalt(Context context, String text) {
        byte[] raw = GoblinSecurityVault.encrypt(text);
        byte[] salt = getDeviceSalt(context);
        for (int i = 0; i < raw.length; i++) {
            raw[i] = (byte) (raw[i] ^ salt[i % salt.length]);
        }
        return raw;
    }

    private static String decryptWithDeviceSalt(Context context, byte[] data) {
        byte[] salt = getDeviceSalt(context);
        byte[] unSalted = new byte[data.length];
        for (int i = 0; i < data.length; i++) {
            unSalted[i] = (byte) (data[i] ^ salt[i % salt.length]);
        }
        return GoblinSecurityVault.decrypt(unSalted);
    }

    private static byte[] getDeviceSalt(Context context) {
        String base = Build.MODEL + ":" + Build.BRAND + ":" + context.getPackageName();
        return base.getBytes(StandardCharsets.UTF_8);
    }
}
