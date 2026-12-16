package ru.llazyrin.goblinvpn.net;

import ru.llazyrin.goblinvpn.MainActivity;

import android.content.Context;
import android.content.SharedPreferences;
import org.json.JSONArray;
import org.json.JSONObject;
import ru.llazyrin.goblinvpn.security.MobileProvenConfigStorage;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkInfo;
import android.os.Build;
import android.os.SystemClock;
import android.telephony.TelephonyManager;
import android.util.Log;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import ru.llazyrin.goblinvpn.model.VpnServer;
import ru.llazyrin.goblinvpn.nodes.NodeId;
import ru.llazyrin.goblinvpn.nodes.NodeRegistry;
import ru.llazyrin.goblinvpn.nodes.config.CascadeConfigFailoverNode;
import ru.llazyrin.goblinvpn.nodes.config.CascadeSource;
import ru.llazyrin.goblinvpn.service.AppLogger;
import ru.llazyrin.goblinvpn.service.GoblinVpnService;

/**
 * WhitelistPoolManager — Менеджер пула разрешенных IP-диапазонов и доменов для сотовых сетей.
 *
 * Загружает и кэширует whitelist_url.txt с GitHub:
 * https://raw.githubusercontent.com/d010b/custom_geoip/refs/heads/main/whitelist_url.txt
 *
 * Обеспечивает:
 * 1. Проверку принадлежности IP/домена белому списку: isWhitelistedForMobile(hostOrIp).
 * 2. Определение работы на мобильной сети (Cellular/LTE/3G).
 * 3. Приоритезацию VPN-узлов для мобильного интернета.
 */
public class WhitelistPoolManager {
    private static final String TAG = "WhitelistPoolManager";
    public static final String WHITELIST_URL = "https://raw.githubusercontent.com/d010b/custom_geoip/refs/heads/main/whitelist_url.txt";
    public static final String WHITELIST_MIRROR_URL = "https://llazyrin.online/cellular_whitelist.txt";
    public static final String ZIENG2_VLESS_URL = "https://raw.githubusercontent.com/zieng2/wl/main/vless_universal.txt";
    public static final String ZIENG2_LITE_URL = "https://raw.githubusercontent.com/zieng2/wl/main/vless_lite.txt";
    public static final String IGARECK_MOBILE_URL = "https://raw.githubusercontent.com/igareck/vpn-configs-for-russia/main/Vless-Reality-White-Lists-Rus-Mobile.txt";
    public static final String SPLATEDK_WHITELIST_URL = "https://raw.githubusercontent.com/splatedk-web/vless-splate-configs-country/main/subscriptions/whitelist.txt";
    public static final String VOID_BYPASS_URL = "https://raw.githubusercontent.com/VOID-Anonymity/V.O.I.D-VPN_Bypass/main/url_work.txt";
    public static final String KORT0881_RU_SNI_URL = "https://raw.githubusercontent.com/kort0881/vpn-vless-configs-russia/main/data/githubmirror/ru-sni-local/vless.txt";
    public static final String IGARECK_WHITE_CIDR_URL = "https://raw.githubusercontent.com/igareck/vpn-configs-for-russia/main/WHITE-CIDR-RU-all.txt";
    public static final String SOLISPIRIT_RUSSIA_URL = "https://raw.githubusercontent.com/SoliSpirit/v2ray-configs/main/Countries/Russia.txt";
    public static final String GRISHA_RUSSIA_URL = "https://raw.githubusercontent.com/grisha-seleznev/free-vless-keys-russia/main/sub.txt";
    public static final String KORT0881_CIDR_WHITELIST_URL = "https://raw.githubusercontent.com/kort0881/russia-whitelist/main/data/upstream/cidrwhitelist.txt";
    public static final String CACHE_FILE_NAME = "cellular_whitelist.txt";
    public static final String ASSET_WHITELIST_FILE = "cellular_whitelist.txt";

    public static final String MOBILE_CONFIGS_API_URL = "https://llazyrin.online/api/app/mobile-configs";
    public static final String MOBILE_CONFIGS_FALLBACK_URL = "https://llazyrin.online/mobile_whitelist_configs.txt";
    public static final String MOBILE_CONFIGS_CACHE_FILE = "mobile_whitelist_configs.txt";
    public static final String PREFS_NAME = "goblin_whitelist_prefs";
    public static final String KEY_LAST_MOBILE_SYNC = "last_mobile_configs_sync_ms";

    // 6 часов — оптимальный расчетный интервал ротации резервного пула обхода глушилок
    public static final long PERIODIC_MOBILE_SYNC_MS = 6L * 3600L * 1000L;
    // 2 часа — оппортунистическое обновление при наличии активного Wi-Fi
    public static final long OPPORTUNISTIC_WIFI_SYNC_MS = 2L * 3600L * 1000L;

    private static volatile WhitelistPoolManager instance = null;

    private final Context appContext;
    private final ExecutorService executor = Executors.newSingleThreadExecutor();

    // Fast bitwise IPv4 CIDR matching
    public static class CidrRange {
        public final int network;
        public final int mask;
        public final String original;

        public CidrRange(int network, int mask, String original) {
            this.network = network;
            this.mask = mask;
            this.original = original;
        }

        public boolean matches(int ip) {
            return (ip & mask) == (network & mask);
        }
    }

    private final List<CidrRange> cidrRanges = new CopyOnWriteArrayList<>();
    private final Set<String> domainSet = Collections.synchronizedSet(new HashSet<String>());
    private volatile boolean isLoaded = false;

    private static class CachedPing {
        final int pingMs;
        final long timestampMs;

        CachedPing(int pingMs, long timestampMs) {
            this.pingMs = pingMs;
            this.timestampMs = timestampMs;
        }
    }

    // In-memory latency caches: Wi-Fi and Cellular RTTs are strictly isolated
    private static final Map<String, Integer> serverPingCache = new ConcurrentHashMap<>();
    private static final Map<String, Long> serverPingTimestampCache = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, CachedPing> cellularPingCache = new ConcurrentHashMap<>();
    public static final long PING_CACHE_FRESHNESS_MS = 10L * 60L * 1000L; // 10 minutes
    private static volatile boolean lastKnownCellular = false;

    public static void setLastKnownCellular(boolean cellular) {
        lastKnownCellular = cellular;
    }

    public static boolean isLastKnownCellular() {
        return lastKnownCellular;
    }

    public static void recordServerPing(String serverKey, int pingMs) {
        recordServerPing(serverKey, pingMs, isLastKnownCellular());
    }

    public static void recordServerPing(String serverKey, int pingMs, boolean isCellular) {
        if (serverKey != null && pingMs > 0) {
            String k = serverKey.toLowerCase(Locale.ROOT);
            long now = SystemClock.elapsedRealtime();
            if (isCellular) {
                cellularPingCache.put(k, new CachedPing(pingMs, now));
            } else {
                serverPingCache.put(k, pingMs);
                serverPingTimestampCache.put(k, now);
            }
        }
    }

    public static int getCachedPing(String serverKey) {
        if (serverKey == null) return -1;
        Integer p = serverPingCache.get(serverKey.toLowerCase(Locale.ROOT));
        return p != null ? p : -1;
    }

    public static int getFreshCachedPing(String serverKey, long maxAgeMs) {
        if (serverKey == null) return -1;
        String k = serverKey.toLowerCase(Locale.ROOT);
        Integer p = serverPingCache.get(k);
        Long ts = serverPingTimestampCache.get(k);
        if (p == null || p <= 0 || ts == null) return -1;
        if ((SystemClock.elapsedRealtime() - ts) > maxAgeMs) return -1;
        return p;
    }

    public static int getFreshCachedCellularPing(String serverKey, long maxAgeMs) {
        if (serverKey == null) return -1;
        String k = serverKey.toLowerCase(Locale.ROOT);
        CachedPing cp = cellularPingCache.get(k);
        if (cp == null || cp.pingMs <= 0) return -1;
        if ((SystemClock.elapsedRealtime() - cp.timestampMs) > maxAgeMs) return -1;
        return cp.pingMs;
    }

    public static WhitelistPoolManager getInstance(Context context) {
        if (instance == null) {
            synchronized (WhitelistPoolManager.class) {
                if (instance == null) {
                    instance = new WhitelistPoolManager(context.getApplicationContext());
                }
            }
        }
        return instance;
    }

    private WhitelistPoolManager(Context context) {
        this.appContext = context;
        loadFromCacheOrDefaults();
        refreshWhitelistAsync(null);
        refreshMobileBypassConfigsAsync(false);
    }

    /**
     * Загрузка из локального кэш-файла во внутренней памяти приложения.
     */
    private void loadFromCacheOrDefaults() {
        File cacheFile = new File(appContext.getFilesDir(), CACHE_FILE_NAME);
        if (cacheFile.exists() && cacheFile.length() > 0) {
            try (FileInputStream fis = new FileInputStream(cacheFile);
                 BufferedReader reader = new BufferedReader(new InputStreamReader(fis, StandardCharsets.UTF_8))) {
                parseLines(reader);
                isLoaded = true;
                AppLogger.i(TAG, "Loaded " + cidrRanges.size() + " CIDR ranges and " + domainSet.size() + " domains from cache.");
                return;
            } catch (Exception e) {
                Log.w(TAG, "Failed to load cached whitelist: " + e.getMessage());
            }
        }

        // Load bundled full cellular whitelist from assets (869 CIDR subnets from d010b)
        try (InputStream is = appContext.getAssets().open(ASSET_WHITELIST_FILE);
             BufferedReader reader = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
            parseLines(reader);
            isLoaded = true;
            AppLogger.i(TAG, "Loaded " + cidrRanges.size() + " CIDR ranges and " + domainSet.size() + " domains from bundled assets.");
            return;
        } catch (Exception e) {
            Log.w(TAG, "Failed to load assets cellular_whitelist.txt: " + e.getMessage());
        }

        // Built-in initial seeds in case of first launch without internet
        loadInitialSeeds();
    }

    private void loadInitialSeeds() {
        String[] seeds = new String[]{
                "2.60.247.0/24", "2.62.118.0/24", "2.62.127.128/26", "2.63.239.0/24",
                "5.101.40.0/21", "5.101.85.0/24", "5.129.202.0/24", "5.141.28.0/24",
                "5.143.229.0/23", "5.178.85.0/24", "5.181.62.0/24", "5.188.112.0/22",
                "5.255.192.0/18", "77.88.0.0/18", "87.250.250.0/24", "93.158.134.0/24",
                "telegram.org", "t.me", "telegram.me", "telegra.ph"
        };
        for (String seed : seeds) {
            parseAndAddLine(seed);
        }
        isLoaded = true;
    }

    /**
     * Асинхронное обновление списка с удаленного репозитория.
     */
    public void refreshWhitelistAsync(final Runnable onComplete) {
        executor.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    NodeRegistry registry = NodeRegistry.getInstance(appContext);
                    if (registry != null && registry.isEnabled(NodeId.CASCADE_CONFIG_FAILOVER)) {
                        CascadeConfigFailoverNode cascade = registry.getNode(
                                NodeId.CASCADE_CONFIG_FAILOVER, CascadeConfigFailoverNode.class);
                        if (cascade != null) {
                            List<CascadeSource> sources = new ArrayList<>();
                            sources.add(new CascadeSource(WHITELIST_URL, CascadeSource.Tier.GITHUB, 8000, false, 10));
                            sources.add(new CascadeSource(KORT0881_CIDR_WHITELIST_URL, CascadeSource.Tier.GITHUB, 8000, false, 20));
                            sources.add(new CascadeSource("https://cdn.llazyrin.online/cellular_whitelist.txt", CascadeSource.Tier.PROXY_CDN, 7000, false, 10));
                            sources.add(new CascadeSource(WHITELIST_MIRROR_URL, CascadeSource.Tier.PROXY_CDN, 7000, true, 20));
                            sources.add(new CascadeSource("https://vpn.llazyrin.ru/cellular_whitelist.txt", CascadeSource.Tier.BACKUP, 7000, false, 10));

                            CascadeConfigFailoverNode.CascadeResult result = cascade.fetchCascade(
                                    sources,
                                    new CascadeConfigFailoverNode.ContentValidator() {
                                        @Override
                                        public boolean isValid(String body) {
                                            return hasValidWhitelistContent(body);
                                        }
                                    }
                            );
                            if (result != null && applyWhitelistBody(result.body)) {
                                return;
                            }
                            AppLogger.w(TAG, "Cascade whitelist refresh exhausted all tiers; keeping existing cache.");
                            return;
                        }
                    }

                    // Legacy fallback when CASCADE_CONFIG_FAILOVER is disabled in NodeRegistry
                    String legacyBody = downloadWhitelistLegacy(WHITELIST_URL);
                    if (!hasValidWhitelistContent(legacyBody)) {
                        AppLogger.w(TAG, "Primary whitelist URL failed, trying backup CIDR source: " + KORT0881_CIDR_WHITELIST_URL);
                        legacyBody = downloadWhitelistLegacy(KORT0881_CIDR_WHITELIST_URL);
                    }
                    if (!hasValidWhitelistContent(legacyBody)) {
                        AppLogger.w(TAG, "Backup CIDR source failed, falling back to mirror: " + WHITELIST_MIRROR_URL);
                        legacyBody = downloadWhitelistLegacy(WHITELIST_MIRROR_URL);
                    }
                    if (hasValidWhitelistContent(legacyBody)) {
                        applyWhitelistBody(legacyBody);
                    }
                } catch (Exception e) {
                    Log.w(TAG, "Failed to refresh whitelist from URL: " + e.getMessage());
                } finally {
                    if (onComplete != null) {
                        onComplete.run();
                    }
                }
            }
        });
    }

    private static boolean hasValidWhitelistContent(String body) {
        if (body == null || body.trim().isEmpty()) {
            return false;
        }
        String[] lines = body.split("\\r?\\n");
        for (String raw : lines) {
            String line = raw.trim();
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            if (parseCidr(line) != null || line.contains(".")) {
                return true;
            }
        }
        return false;
    }

    private boolean applyWhitelistBody(String body) {
        if (body == null || body.trim().isEmpty()) {
            return false;
        }
        try {
            File cacheFile = new File(appContext.getFilesDir(), CACHE_FILE_NAME);
            File tempFile = new File(appContext.getFilesDir(), CACHE_FILE_NAME + ".tmp");
            try (FileOutputStream out = new FileOutputStream(tempFile)) {
                out.write(body.getBytes(StandardCharsets.UTF_8));
                out.flush();
            }
            if (tempFile.length() > 0) {
                if (cacheFile.exists()) {
                    cacheFile.delete();
                }
                tempFile.renameTo(cacheFile);
                try (FileInputStream fis = new FileInputStream(cacheFile);
                     BufferedReader reader = new BufferedReader(new InputStreamReader(fis, StandardCharsets.UTF_8))) {
                    cidrRanges.clear();
                    domainSet.clear();
                    parseLines(reader);
                    isLoaded = true;
                    AppLogger.i(TAG, "Successfully updated whitelist pool: "
                            + cidrRanges.size() + " CIDRs, " + domainSet.size() + " domains.");
                    return true;
                }
            }
        } catch (Exception e) {
            AppLogger.w(TAG, "Failed to apply downloaded whitelist: " + e.getMessage());
        }
        return false;
    }

    private String downloadWhitelistLegacy(String targetUrl) {
        return fetchUrlPayloadHardened(targetUrl, 8000, false);
    }

    private String fetchUrlPayloadHardened(String targetUrl, int timeoutMs, boolean acceptJson) {
        if (GoblinVpnService.isTunnelActuallyAlive(appContext)) {
            java.net.Proxy localProxy = new java.net.Proxy(
                    java.net.Proxy.Type.HTTP,
                    new java.net.InetSocketAddress("127.0.0.1", 10809)
            );
            String proxied = fetchUrlPayloadInternal(targetUrl, timeoutMs, acceptJson, localProxy);
            if (proxied != null) {
                return proxied;
            }
        }
        return fetchUrlPayloadInternal(targetUrl, timeoutMs, acceptJson, null);
    }

    private String fetchUrlPayloadInternal(String targetUrl, int timeoutMs, boolean acceptJson, java.net.Proxy proxy) {
        String currentUrl = targetUrl;
        for (int redirect = 0; redirect < 4; redirect++) {
            HttpURLConnection conn = null;
            try {
                URL url = new URL(currentUrl);
                if (!"https".equalsIgnoreCase(url.getProtocol())) {
                    AppLogger.w(TAG, "Rejected non-HTTPS URL: " + currentUrl);
                    return null;
                }
                if (proxy != null) {
                    conn = (HttpURLConnection) url.openConnection(proxy);
                    String proxyAuth = GoblinVpnService.getLocalProxyAuthHeader();
                    if (proxyAuth != null && !proxyAuth.isEmpty()) {
                        conn.setRequestProperty("Proxy-Authorization", proxyAuth);
                    }
                } else {
                    conn = (HttpURLConnection) url.openConnection();
                }
                conn.setRequestMethod("GET");
                conn.setConnectTimeout(timeoutMs);
                conn.setReadTimeout(timeoutMs);
                conn.setInstanceFollowRedirects(false);
                conn.setRequestProperty("User-Agent", "llazyrinVPN/3.1.7 (Android Mobile)");
                if (acceptJson) {
                    conn.setRequestProperty("Accept", "application/json");
                }
                if (conn instanceof javax.net.ssl.HttpsURLConnection) {
                    javax.net.ssl.HttpsURLConnection httpsConn = (javax.net.ssl.HttpsURLConnection) conn;
                    httpsConn.setHostnameVerifier(javax.net.ssl.HttpsURLConnection.getDefaultHostnameVerifier());
                    String host = url.getHost();
                    if ("llazyrin.online".equalsIgnoreCase(host)) {
                        httpsConn.setSSLSocketFactory(AppUpdateManager.getPinnedSSLSocketFactory());
                    } else {
                        httpsConn.setSSLSocketFactory(AppUpdateManager.getProtectedSystemSSLSocketFactory());
                    }
                }

                int responseCode = conn.getResponseCode();
                if (responseCode == HttpURLConnection.HTTP_MOVED_PERM
                        || responseCode == HttpURLConnection.HTTP_MOVED_TEMP
                        || responseCode == HttpURLConnection.HTTP_SEE_OTHER
                        || responseCode == 307
                        || responseCode == 308) {
                    String location = conn.getHeaderField("Location");
                    if (location == null || location.trim().isEmpty()) {
                        return null;
                    }
                    URL nextUrl = new URL(url, location.trim());
                    if (!"https".equalsIgnoreCase(nextUrl.getProtocol())) {
                        AppLogger.w(TAG, "Rejected insecure redirect protocol: " + nextUrl);
                        return null;
                    }
                    String nextHost = nextUrl.getHost() != null ? nextUrl.getHost().toLowerCase(Locale.ROOT) : "";
                    if (!"llazyrin.online".equals(nextHost)
                            && !"cdn.llazyrin.online".equals(nextHost)
                            && !"vpn.llazyrin.ru".equals(nextHost)
                            && !"raw.githubusercontent.com".equals(nextHost)
                            && !"objects.githubusercontent.com".equals(nextHost)) {
                        AppLogger.w(TAG, "Rejected untrusted redirect host: " + nextHost);
                        return null;
                    }
                    currentUrl = nextUrl.toString();
                    continue;
                }
                if (responseCode != HttpURLConnection.HTTP_OK) {
                    AppLogger.w(TAG, "HTTP " + responseCode + " for " + currentUrl);
                    return null;
                }
                try (BufferedReader reader = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                    StringBuilder sb = new StringBuilder();
                    String line;
                    while ((line = reader.readLine()) != null) {
                        sb.append(line).append("\n");
                    }
                    return sb.toString();
                }
            } catch (Exception e) {
                AppLogger.w(TAG, "Fetch error (" + currentUrl + "): " + e.getMessage());
                return null;
            } finally {
                if (conn != null) {
                    try {
                        conn.disconnect();
                    } catch (Exception ignored) {}
                }
            }
        }
        return null;
    }

    private void parseLines(BufferedReader reader) throws Exception {
        String line;
        while ((line = reader.readLine()) != null) {
            parseAndAddLine(line.trim());
        }
    }

    private void parseAndAddLine(String line) {
        if (line == null || line.isEmpty() || line.startsWith("#")) {
            return;
        }

        if (line.contains("/") || isLikelyIpv4(line)) {
            CidrRange cidr = parseCidr(line);
            if (cidr != null) {
                cidrRanges.add(cidr);
                return;
            }
        }

        // Otherwise domain rule
        domainSet.add(line.toLowerCase(Locale.ROOT));
    }

    private static boolean isLikelyIpv4(String s) {
        if (s == null || s.isEmpty()) return false;
        char c0 = s.charAt(0);
        return (c0 >= '0' && c0 <= '9') && s.contains(".");
    }

    public static CidrRange parseCidr(String cidrStr) {
        if (cidrStr == null || cidrStr.isEmpty()) return null;
        int slash = cidrStr.indexOf('/');
        if (slash != -1) {
            String ipPart = cidrStr.substring(0, slash).trim();
            String prefixPart = cidrStr.substring(slash + 1).trim();
            Integer ip = parseIpv4(ipPart);
            if (ip == null) return null;
            try {
                int prefix = Integer.parseInt(prefixPart);
                if (prefix < 0 || prefix > 32) return null;
                int mask = prefix == 0 ? 0 : (0xFFFFFFFF << (32 - prefix));
                return new CidrRange(ip & mask, mask, cidrStr);
            } catch (Exception e) {
                return null;
            }
        } else {
            Integer ip = parseIpv4(cidrStr.trim());
            if (ip != null) {
                return new CidrRange(ip, 0xFFFFFFFF, cidrStr);
            }
        }
        return null;
    }

    public static Integer parseIpv4(String ipStr) {
        if (ipStr == null) return null;
        String[] parts = ipStr.trim().split("\\.");
        if (parts.length != 4) return null;
        try {
            int a = Integer.parseInt(parts[0]);
            int b = Integer.parseInt(parts[1]);
            int c = Integer.parseInt(parts[2]);
            int d = Integer.parseInt(parts[3]);
            if (a < 0 || a > 255 || b < 0 || b > 255 || c < 0 || c > 255 || d < 0 || d > 255) {
                return null;
            }
            return (a << 24) | (b << 16) | (c << 8) | d;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Checks if given host or IP address is whitelisted for mobile network bypass/priority.
     */
    public boolean isWhitelistedForMobile(String hostOrIp) {
        if (hostOrIp == null || hostOrIp.trim().isEmpty()) {
            return false;
        }
        String clean = hostOrIp.trim().toLowerCase(Locale.ROOT);

        // Strip port if present
        int colon = clean.indexOf(':');
        if (colon != -1 && !clean.contains("]")) {
            clean = clean.substring(0, colon);
        }

        // Check if IPv4
        Integer ip = parseIpv4(clean);
        if (ip != null) {
            int ipVal = ip.intValue();
            for (CidrRange range : cidrRanges) {
                if (range.matches(ipVal)) {
                    return true;
                }
            }
            return false;
        }

        // Domain matching
        if (domainSet.contains(clean)) {
            return true;
        }
        for (String d : domainSet) {
            if (clean.endsWith("." + d)) {
                return true;
            }
        }

        return false;
    }

    /**
     * Checks if a given SNI is known to be blocked by Russian mobile operators / TSPU.
     */
    public static boolean isBlockedMobileSni(String sni) {
        if (sni == null) return false;
        String s = sni.trim().toLowerCase(Locale.ROOT);
        return s.contains("cloudflare.com") || s.contains("yt3.ggpht.com")
                || s.contains("discord.com") || s.contains("instagram.com")
                || s.contains("icloud.com") || s.contains("apple.com");
    }

    public static boolean isBlockedMobileHost(String host) {
        if (host == null) return false;
        String h = host.trim();
        return "193.233.199.233".equals(h);
    }

    /**
     * Checks if a given SNI belongs to global BigTech / Western CDN services that
     * consistently fail (0% TCP-OK) under Russian mobile operator TSPU filtering.
     */
    public static boolean isBigTechGlobalSni(String sni) {
        if (sni == null || sni.trim().isEmpty()) return false;
        String s = sni.trim().toLowerCase(Locale.ROOT);
        int colon = s.indexOf(':');
        if (colon != -1 && !s.contains("]")) {
            s = s.substring(0, colon);
        }
        return s.contains("google") || s.contains("gstatic") || s.contains("googleapis")
                || s.contains("googlevideo") || s.contains("youtube") || matchesDomainSuffix(s, "youtu.be")
                || s.contains("yt3.ggpht.com")
                || s.contains("apple") || s.contains("icloud") || s.contains("mzstatic")
                || s.contains("microsoft") || s.contains("msftconnecttest") || s.contains("msedge")
                || s.contains("bing.com") || matchesDomainSuffix(s, "live.com")
                || matchesDomainSuffix(s, "office.com") || s.contains("office365") || s.contains("azure")
                || s.contains("yahoo") || s.contains("yimg")
                || s.contains("github") || s.contains("githubusercontent")
                || s.contains("cloudflare") || matchesDomainSuffix(s, "workers.dev") || matchesDomainSuffix(s, "pages.dev")
                || s.contains("amazon") || s.contains("amazonaws") || s.contains("cloudfront")
                || s.contains("facebook") || s.contains("fbcdn") || s.contains("instagram")
                || s.contains("whatsapp") || matchesDomainSuffix(s, "meta.com")
                || s.contains("discord") || s.contains("openai") || s.contains("chatgpt")
                || s.contains("netflix") || s.contains("spotify") || s.contains("twitch")
                || s.contains("reddit") || s.contains("tiktok") || s.contains("snapchat")
                || s.contains("twitter") || matchesDomainSuffix(s, "x.com") || matchesDomainSuffix(s, "t.co")
                || s.contains("akamai") || s.contains("fastly");
    }

    private static boolean matchesDomainSuffix(String host, String domain) {
        return host.equals(domain) || host.endsWith("." + domain);
    }

    /**
     * Evaluates SNI resilience and compatibility with Russian mobile TSPU whitelists.
     * Russian telecom operators prioritize ya.ru, vk.com, ok.ru, gosuslugi.ru, sberbank.ru,
     * raw IPv4 SNIs, and verified custom cellular SNIs.
     */
    public static int getSniMobileScore(String sni, int port) {
        if (sni == null || sni.trim().isEmpty()) {
            return 10;
        }
        String s = sni.trim().toLowerCase(Locale.ROOT);
        int colon = s.indexOf(':');
        if (colon != -1 && !s.contains("]")) {
            s = s.substring(0, colon);
        }
        if (isBlockedMobileSni(s)) {
            return -100;
        }
        if (isBigTechGlobalSni(s)) {
            return -90;
        }

        // =========================================================================
        // TOP PRIORITY: Verified fast cellular egress nodes from device telemetry
        // =========================================================================
        if (s.contains("smartcdn.top") || s.contains("polarladder.com")) {
            return 100; // Top verified 67-78ms cellular TLS+HTTP nodes
        }
        if (s.contains("max.ru") || s.contains("api.vk.me")
                || s.contains("hexdey.com") || s.contains("144.hexdey")
                || s.contains("hat.yachts") || s.contains("easystatic.org")) {
            return 99; // Verified cellular Reality winners
        }
        if (s.contains("cdnwh.icu") || s.contains("starsov.pro")
                || s.contains("telemetryapi.org") || s.contains("opendns.stream")) {
            return 98; // Verified 88-143ms cellular egress nodes
        }
        if (s.equals("1.4.8.8") || s.contains("1.4.8.8")) {
            return 96; // Verified 113ms cellular egress node (raw IPv4 SNI)
        }
        if (s.contains("maxleshax") || s.contains("fosonmine")) {
            return 93; // Secondary European egress
        }
        if (VpnServer.isIpv4Literal(s)) {
            return 92; // Raw IPv4 SNI bypasses domain-based SNI filtering
        }

        // Russian domestic services: excellent handshake on mobile towers
        if (s.contains("ya.ru") || s.contains("yandex") || s.contains("yastatic.net")) {
            return 90;
        }
        if (s.contains("plaindune.com")) {
            return 85;
        }
        if (s.contains("olvento.space") || s.contains("cadrin.wtf") || s.contains("flintstack.dev") || s.contains("emberworks.cloud")) {
            return 84;
        }
        if (s.contains("paruscamp") || s.contains("quick-frost") || s.contains("gearmonster")) {
            return 82;
        }
        if (s.contains("vk.com") || s.contains("vk.me") || s.contains("userapi.com")) {
            return 80;
        }
        if (s.contains("wholebeam.com")) {
            return 75; // VK cluster in 185.86.144.0/22 (domestic intranet, captcha on foreign web)
        }
        if (s.contains("ok.ru") || s.contains("okcdn.ru")) {
            return 75;
        }
        if (s.contains("gosuslugi") || s.contains("sberbank") || s.contains("tinkoff")) {
            return 70;
        }
        if (s.endsWith(".ru")) {
            return 78; // Generic Russian domestic SNI
        }
        if (s.contains("neverspy") || s.contains("bachidze")
                || s.contains("tunnely") || s.contains("sslip.io")) {
            return 60;
        }
        return 50;
    }

    /**
     * Identifies structural transport/security/CDN/SNI patterns that consistently
     * fail (0% 204-OK) on Russian LTE/4G networks and must never enter Tier 1.
     */
    private static boolean isDisfavoredCellularPattern(VpnServer server) {
        if (server == null) return true;
        String host = server.getHost();
        if (VpnServer.isCloudflareCdnHost(host)) {
            return true;
        }
        String transport = server.getTransportType();
        if ("ws".equals(transport) || "xhttp".equals(transport)
                || "splithttp".equals(transport) || "httpupgrade".equals(transport)) {
            return true;
        }
        String protocol = server.getProtocol();
        if ("vmess".equals(protocol) || "trojan".equals(protocol)) {
            return true;
        }
        if (!server.isReality() && "tls".equalsIgnoreCase(server.getSecurity())) {
            return true;
        }
        String sni = server.getSni();
        return isBlockedMobileSni(sni) || isBigTechGlobalSni(sni);
    }

    /**
     * Computes a comprehensive cellular pattern score combining SNI quality,
     * protocol/transport/security/flow signals, whitelist CIDR match, IPv4 literal host,
     * and heavy demotion penalties for known cellular traps (Cloudflare CDN, ws/xhttp,
     * plain TLS, vmess/trojan, bigtech_global SNIs, non-whitelisted domain hosts).
     */
    public static int getCellularPatternScore(VpnServer server) {
        if (server == null) return -1000;
        WhitelistPoolManager inst = instance;
        boolean whitelistReady = (inst != null && inst.isLoaded);
        boolean isWhitelisted = (inst != null && server.getHost() != null
                && inst.isWhitelistedForMobile(server.getHost()));
        return computeCellularPatternScore(server, whitelistReady, isWhitelisted);
    }

    private static int computeCellularPatternScore(VpnServer server, boolean whitelistReady, boolean isWhitelisted) {
        if (server == null) return -1000;

        String host = server.getHost();
        int port = server.getPort();
        String sni = server.getSni();
        String protocol = server.getProtocol();
        String transport = server.getTransportType();
        String security = server.getSecurity() != null
                ? server.getSecurity().trim().toLowerCase(Locale.ROOT)
                : "none";
        boolean isReality = server.isReality();
        String flow = server.getFlow();
        boolean isIpv4 = server.isIpv4Host();

        int score = getSniMobileScore(sni, port);

        // Positive structural signals
        if (isReality) {
            score += 45;
        }
        if ("vless".equals(protocol)) {
            score += 15;
        }
        if (isReality && ("tcp".equals(transport) || "raw".equals(transport))) {
            score += 35;
        } else if ("grpc".equals(transport)) {
            score += 5;
        }
        if (flow.contains("xtls-rprx-vision")) {
            score += 15;
        }
        if (isWhitelisted) {
            score += 40;
        }
        if (isIpv4) {
            score += 15;
        }
        if (port == 443 || port == 445 || port == 8445 || port == 8446) {
            score += 10;
        }

        // Demotion signals (push traps to Tier 3 tail without hard-deleting for Wi-Fi/fallback)
        if (VpnServer.isCloudflareCdnHost(host)) {
            score -= 140;
        }
        if ("ws".equals(transport) || "xhttp".equals(transport)
                || "splithttp".equals(transport) || "httpupgrade".equals(transport)) {
            score -= 125;
        }
        if (!isReality && "tls".equals(security)) {
            score -= 115;
        }
        if ("vmess".equals(protocol) || "trojan".equals(protocol)) {
            score -= 115;
        }
        if (isBlockedMobileSni(sni) || isBigTechGlobalSni(sni)) {
            score -= 85;
        }
        if (!isIpv4 && whitelistReady && !isWhitelisted) {
            score -= 80;
        }

        return score;
    }

    /**
     * Checks whether server is tagged for mobile or matches whitelist pool.
     */
    public boolean isServerWhitelistedOrTagged(VpnServer server) {
        if (server == null) return false;
        if (isBlockedMobileSni(server.getSni())) {
            return false;
        }
        if (server.getPort() == 8445 || server.getPort() == 8446) {
            return true; // Dedicated Yandex & VK Reality bypass ports
        }
        if (isWhitelistedForMobile(server.getHost())) {
            return true;
        }
        String sni = server.getSni();
        if (sni != null) {
            if (getSniMobileScore(sni, server.getPort()) >= 90) {
                return true;
            }
        }
        String remark = server.getRemark();
        if (remark != null) {
            String r = remark.toLowerCase(Locale.ROOT);
            if (r.contains("mobile") || r.contains("cellular") || r.contains("lte")
                    || r.contains("4g") || r.contains("bypass") || r.contains("whitelist")
                    || r.contains("глушилок") || r.contains("яндекс") || r.contains("yandex") || r.contains("vk")) {
                return true;
            }
        }
        return false;
    }

    /**
     * Checks if device is currently running on cellular network.
     * Accurately inspects underlying physical network interfaces even when a VPN is connected.
     * Ignores the VPN overlay itself and requires Wi-Fi to have active internet and not be suspended.
     */
    public static boolean isRunningOnCellular(Context context) {
        if (context == null) return false;
        try {
            ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return false;

            boolean wifiValidated = false;
            boolean wifiUnvalidated = false;
            boolean cellularConnected = false;
            boolean activeDefaultIsWifi = false;
            boolean activeDefaultIsCellular = false;

            // 1. Direct check of active default physical network (Android 6.0+) when not masked by VPN
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                Network activeNet = cm.getActiveNetwork();
                if (activeNet != null) {
                    NetworkCapabilities activeCaps = cm.getNetworkCapabilities(activeNet);
                    if (activeCaps != null) {
                        boolean hasNet = activeCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
                        boolean notSusp = activeCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED);
                        boolean validated = activeCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
                        boolean isVpnOverlay = activeCaps.hasTransport(NetworkCapabilities.TRANSPORT_VPN);
                        if (activeCaps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
                                && !activeCaps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                                && !activeCaps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
                                && (hasNet || notSusp)) {
                            activeDefaultIsCellular = true;
                            if (!isVpnOverlay) {
                                lastKnownCellular = true;
                                return true;
                            }
                        }
                        if ((activeCaps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                                || activeCaps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))
                                && hasNet && notSusp) {
                            activeDefaultIsWifi = true;
                            if (validated || !isVpnOverlay) {
                                lastKnownCellular = false;
                                return false;
                            }
                        }
                    }
                }
            }

            // 2. Inspect underlying physical network interfaces (skipping VPN overlay)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                Network[] allNetworks = cm.getAllNetworks();
                if (allNetworks != null) {
                    for (Network net : allNetworks) {
                        if (net == null) continue;
                        NetworkCapabilities caps = cm.getNetworkCapabilities(net);
                        if (caps == null) continue;
                        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                            continue;
                        }

                        boolean hasInternet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
                        boolean notSuspended = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED);
                        boolean isValidated = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M)
                                ? caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                                : true;

                        NetworkInfo info = cm.getNetworkInfo(net);
                        boolean isConn = (info != null && info.isConnected());

                        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                                || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) {
                            if (isConn && hasInternet && notSuspended) {
                                if (isValidated) {
                                    wifiValidated = true;
                                } else {
                                    wifiUnvalidated = true;
                                }
                            }
                        } else if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) {
                            if (isConn || (hasInternet && notSuspended)) {
                                cellularConnected = true;
                            }
                        }
                    }
                }
            }

            // Validated Wi-Fi, active default Wi-Fi, or Wi-Fi in data-stall re-evaluation without active default cellular takes priority over lingering OplusSLA cellular
            if (wifiValidated || activeDefaultIsWifi || (wifiUnvalidated && !activeDefaultIsCellular)) {
                lastKnownCellular = false;
                return false;
            }
            if (cellularConnected) {
                lastKnownCellular = true;
                return true;
            }

            // 3. Fallback for active default network (Android 6.0+)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                Network activeNet = cm.getActiveNetwork();
                if (activeNet != null) {
                    NetworkCapabilities caps = cm.getNetworkCapabilities(activeNet);
                    if (caps != null) {
                        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) {
                            lastKnownCellular = true;
                            return true;
                        }
                        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                                && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                            lastKnownCellular = false;
                            return false;
                        }
                    }
                }
            }

            // 3. TelephonyManager check: DATA_CONNECTED indicates active mobile data subscription
            try {
                TelephonyManager tm = (TelephonyManager) context.getSystemService(Context.TELEPHONY_SERVICE);
                if (tm != null && tm.getDataState() == TelephonyManager.DATA_CONNECTED) {
                    lastKnownCellular = true;
                    return true;
                }
            } catch (Throwable ignored) {}

            // 4. Fallback for legacy Android versions
            NetworkInfo activeInfo = cm.getActiveNetworkInfo();
            if (activeInfo != null && activeInfo.isConnected()) {
                boolean res = (activeInfo.getType() == ConnectivityManager.TYPE_MOBILE);
                lastKnownCellular = res;
                return res;
            }
        } catch (Exception e) {
            Log.w(TAG, "Error checking cellular network state: " + e.getMessage());
        }
        lastKnownCellular = false;
        return false;
    }

    /**
     * When running on cellular network, gives priority to servers matching whitelisted ranges
     * or tagged for mobile bypass.
     */
    public List<VpnServer> prioritizeServersForNetwork(Context context, List<VpnServer> servers) {
        if (servers == null || servers.isEmpty()) {
            return servers;
        }
        if (!isRunningOnCellular(context)) {
            return servers;
        }

        List<VpnServer> mobilePriority = new ArrayList<>();
        List<VpnServer> standardList = new ArrayList<>();

        for (VpnServer server : servers) {
            if (server == null) continue;
            if (isServerWhitelistedOrTagged(server)) {
                mobilePriority.add(server);
            } else {
                standardList.add(server);
            }
        }

        if (mobilePriority.isEmpty()) {
            return servers;
        }

        List<VpnServer> result = new ArrayList<>(servers.size());
        result.addAll(mobilePriority);
        result.addAll(standardList);
        AppLogger.i(TAG, "Prioritized " + mobilePriority.size() + " mobile-whitelisted servers on Cellular network.");
        return result;
    }

    private final List<VpnServer> cachedBypassConfigs = new CopyOnWriteArrayList<>();
    private volatile long cachedBypassFileLength = -1L;
    private volatile long cachedBypassFileMtime = -1L;
    private final List<VpnServer> cachedAssetBypassConfigs = new CopyOnWriteArrayList<>();
    private volatile boolean assetBypassLoaded = false;
    private final java.util.concurrent.atomic.AtomicBoolean isMobileRefreshing = new java.util.concurrent.atomic.AtomicBoolean(false);

    /**
     * Экстренный принудительный запуск обновления резервного пула обхода глушилок.
     */
    public void triggerEmergencyRefresh() {
        refreshMobileBypassConfigsAsync(true);
    }

    /**
     * Фоновое обновление специализированного пула серверов для обхода глушилок сотовых сетей.
     * Расчетный интервал:
     * - 6 часов при нахождении на мобильной сети (защита от устаревания и разряда аккумулятора)
     * - 2 часа при подключении к Wi-Fi (оппортунистическая предзагрузка актуальных конфигов)
     * - 0 сек при экстренной отбраковке (force=true)
     */
    public void refreshMobileBypassConfigsAsync(final boolean force) {
        if (!isMobileRefreshing.compareAndSet(false, true)) {
            return;
        }

        executor.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    SharedPreferences prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
                    long lastSync = prefs.getLong(KEY_LAST_MOBILE_SYNC, 0L);
                    long now = System.currentTimeMillis();
                    boolean isWifi = !isRunningOnCellular(appContext);
                    long requiredInterval = isWifi ? OPPORTUNISTIC_WIFI_SYNC_MS : PERIODIC_MOBILE_SYNC_MS;

                    if (!force && (now - lastSync < requiredInterval)) {
                        return;
                    }

                    AppLogger.i(TAG, "Starting background refresh of mobile anti-jamming configs (force=" + force + ")...");
                    final int maxCachedConfigs = 220;
                    List<String> whitelistedConfigs = new ArrayList<>();
                    List<String> secondaryConfigs = new ArrayList<>();
                    Set<String> seenRawLines = new HashSet<>();

                    final String[] tierAGithubFeeds = new String[] {
                            ZIENG2_VLESS_URL,
                            IGARECK_MOBILE_URL,
                            ZIENG2_LITE_URL,
                            SPLATEDK_WHITELIST_URL,
                            VOID_BYPASS_URL,
                            KORT0881_RU_SNI_URL,
                            IGARECK_WHITE_CIDR_URL,
                            SOLISPIRIT_RUSSIA_URL,
                            GRISHA_RUSSIA_URL
                    };

                    boolean cascadeHandled = false;
                    NodeRegistry registry = NodeRegistry.getInstance(appContext);
                    if (registry != null && registry.isEnabled(NodeId.CASCADE_CONFIG_FAILOVER)) {
                        CascadeConfigFailoverNode cascade = registry.getNode(
                                NodeId.CASCADE_CONFIG_FAILOVER, CascadeConfigFailoverNode.class);
                        if (cascade != null) {
                            cascadeHandled = true;
                            List<CascadeSource> sources = new ArrayList<>();
                            sources.add(new CascadeSource("https://cdn.llazyrin.online/mobile_whitelist_configs.txt", CascadeSource.Tier.PROXY_CDN, 7000, false, 10));
                            sources.add(new CascadeSource(MOBILE_CONFIGS_API_URL, CascadeSource.Tier.PROXY_CDN, 7000, true, 20));
                            sources.add(new CascadeSource(MOBILE_CONFIGS_FALLBACK_URL, CascadeSource.Tier.PROXY_CDN, 7000, true, 30));
                            sources.add(new CascadeSource("https://vpn.llazyrin.ru/mobile_whitelist_configs.txt", CascadeSource.Tier.BACKUP, 7000, false, 10));
                            for (int i = 0; i < tierAGithubFeeds.length; i++) {
                                sources.add(new CascadeSource(tierAGithubFeeds[i], CascadeSource.Tier.GITHUB, 6500, false, (i + 1) * 10));
                            }

                            CascadeConfigFailoverNode.CascadeResult result = cascade.fetchCascade(
                                    sources,
                                    new CascadeConfigFailoverNode.ContentValidator() {
                                        @Override
                                        public boolean isValid(String body) {
                                            return hasValidMobileBypassPayload(body);
                                        }
                                    }
                            );
                            if (result != null && result.body != null) {
                                collectMobileBypassConfigsFromPayload(
                                        result.body,
                                        maxCachedConfigs,
                                        seenRawLines,
                                        whitelistedConfigs,
                                        secondaryConfigs
                                );
                            }
                            if (whitelistedConfigs.size() + secondaryConfigs.size() < 15) {
                                AppLogger.i(TAG, "Primary cascade returned "
                                        + (whitelistedConfigs.size() + secondaryConfigs.size())
                                        + " (< 15) valid mobile configs; merging Tier A GitHub feeds...");
                                for (String feedUrl : tierAGithubFeeds) {
                                    if (whitelistedConfigs.size() >= maxCachedConfigs) break;
                                    String feedBody = fetchUrlPayloadHardened(feedUrl, 6500, false);
                                    if (feedBody != null) {
                                        collectMobileBypassConfigsFromPayload(
                                                feedBody,
                                                maxCachedConfigs,
                                                seenRawLines,
                                                whitelistedConfigs,
                                                secondaryConfigs
                                        );
                                    }
                                }
                            }
                        }
                    }

                    // Legacy fallback when CASCADE_CONFIG_FAILOVER is disabled in NodeRegistry
                    // 1. Попытка загрузки через REST API backend
                    if (!cascadeHandled) {
                        String apiBody = fetchUrlPayloadHardened(MOBILE_CONFIGS_API_URL, 7000, true);
                        if (apiBody != null) {
                            collectMobileBypassConfigsFromPayload(
                                    apiBody,
                                    maxCachedConfigs,
                                    seenRawLines,
                                    whitelistedConfigs,
                                    secondaryConfigs
                            );
                        }

                        // 2. Резервный источник: прямой текстовый файл на CDN
                        if (whitelistedConfigs.size() + secondaryConfigs.size() < 15) {
                            String cdnBody = fetchUrlPayloadHardened(MOBILE_CONFIGS_FALLBACK_URL, 7000, false);
                            if (cdnBody != null) {
                                collectMobileBypassConfigsFromPayload(
                                        cdnBody,
                                        maxCachedConfigs,
                                        seenRawLines,
                                        whitelistedConfigs,
                                        secondaryConfigs
                                );
                            }
                        }

                        // 3. Прямые источники с GitHub (zieng2, igareck, splatedk-web, VOID, kort0881, SoliSpirit, grisha-seleznev)
                        if (whitelistedConfigs.size() + secondaryConfigs.size() < 15) {
                            for (String feedUrl : tierAGithubFeeds) {
                                if (whitelistedConfigs.size() >= maxCachedConfigs) break;
                                String feedBody = fetchUrlPayloadHardened(feedUrl, 6500, false);
                                if (feedBody != null) {
                                    collectMobileBypassConfigsFromPayload(
                                            feedBody,
                                            maxCachedConfigs,
                                            seenRawLines,
                                            whitelistedConfigs,
                                            secondaryConfigs
                                    );
                                }
                            }
                        }
                    }

                    // Priority-ordered merge: whitelisted CIDR nodes first, then non-whitelisted .ru-SNI Reality nodes up to cap 220
                    List<String> rawConfigs = new ArrayList<>(maxCachedConfigs);
                    for (String wc : whitelistedConfigs) {
                        if (rawConfigs.size() >= maxCachedConfigs) break;
                        rawConfigs.add(wc);
                    }
                    for (String sc : secondaryConfigs) {
                        if (rawConfigs.size() >= maxCachedConfigs) break;
                        rawConfigs.add(sc);
                    }

                    // Сохранение во внутренний кэш
                    if (!rawConfigs.isEmpty()) {
                        File cacheFile = new File(appContext.getFilesDir(), MOBILE_CONFIGS_CACHE_FILE);
                        File tempFile = new File(appContext.getFilesDir(), MOBILE_CONFIGS_CACHE_FILE + ".tmp");
                        try (FileOutputStream fos = new FileOutputStream(tempFile)) {
                            for (String c : rawConfigs) {
                                fos.write((c + "\n").getBytes(StandardCharsets.UTF_8));
                            }
                            fos.flush();
                        }
                        if (cacheFile.exists()) {
                            cacheFile.delete();
                        }
                        tempFile.renameTo(cacheFile);

                        prefs.edit().putLong(KEY_LAST_MOBILE_SYNC, now).apply();
                        synchronized (cachedBypassConfigs) {
                            cachedBypassConfigs.clear();
                            cachedBypassFileLength = -1L;
                            cachedBypassFileMtime = -1L;
                        }
                        AppLogger.i(TAG, "✅ Mobile anti-jamming bypass configs successfully refreshed ("
                                + rawConfigs.size() + " nodes). Cache timestamp updated.");
                    }
                } catch (Throwable t) {
                    AppLogger.w(TAG, "Failed to refresh mobile bypass configs: " + t.getMessage());
                } finally {
                    isMobileRefreshing.set(false);
                }
            }
        });
    }

    private boolean hasValidMobileBypassPayload(String body) {
        if (body == null || body.trim().isEmpty()) {
            return false;
        }
        String trimmed = body.trim();
        if (trimmed.startsWith("{")) {
            try {
                JSONObject obj = new JSONObject(trimmed);
                JSONArray arr = obj.optJSONArray("configs");
                if (arr != null) {
                    for (int i = 0; i < arr.length(); i++) {
                        String c = arr.optString(i, "").trim();
                        if (c.startsWith("vless://") && VpnSubscriptionClient.parseVlessLine(c) != null) {
                            return true;
                        }
                    }
                }
            } catch (Throwable ignored) {}
            return false;
        }
        String decoded = tryDecodeBase64Subscription(trimmed);
        String sourceText = (decoded != null) ? decoded : trimmed;
        String[] lines = sourceText.split("\\r?\\n");
        for (String raw : lines) {
            String line = raw.trim();
            if (line.startsWith("vless://") && VpnSubscriptionClient.parseVlessLine(line) != null) {
                return true;
            }
        }
        return false;
    }

    private static String tryDecodeBase64Subscription(String trimmed) {
        if (trimmed == null || trimmed.isEmpty() || trimmed.contains("vless://")) {
            return null;
        }
        try {
            byte[] bytes = android.util.Base64.decode(trimmed, android.util.Base64.DEFAULT);
            String dec = new String(bytes, StandardCharsets.UTF_8).trim();
            if (dec.contains("vless://")) {
                return dec;
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private void collectMobileBypassConfigsFromPayload(
            String body,
            int maxCachedConfigs,
            Set<String> seenRawLines,
            List<String> whitelistedConfigs,
            List<String> secondaryConfigs) {
        if (body == null || body.trim().isEmpty()) {
            return;
        }
        String trimmed = body.trim();
        if (trimmed.startsWith("{")) {
            try {
                JSONObject obj = new JSONObject(trimmed);
                JSONArray arr = obj.optJSONArray("configs");
                if (arr != null) {
                    for (int i = 0; i < arr.length(); i++) {
                        String c = arr.optString(i, "").trim();
                        if (!c.startsWith("vless://") || !seenRawLines.add(c)) continue;
                        VpnServer cand = VpnSubscriptionClient.parseVlessLine(c);
                        if (cand != null && cand.getHost() != null && !isBlockedMobileSni(cand.getSni())) {
                            if (isWhitelistedForMobile(cand.getHost())) {
                                if (whitelistedConfigs.size() < maxCachedConfigs) whitelistedConfigs.add(c);
                            } else if (secondaryConfigs.size() < maxCachedConfigs) {
                                secondaryConfigs.add(c);
                            }
                        }
                    }
                }
            } catch (Throwable t) {
                Log.w(TAG, "Failed parsing JSON mobile bypass payload: " + t.getMessage());
            }
            return;
        }
        String decoded = tryDecodeBase64Subscription(trimmed);
        String sourceText = (decoded != null) ? decoded : trimmed;
        String[] lines = sourceText.split("\\r?\\n");
        for (String raw : lines) {
            String line = raw.trim();
            if (!line.startsWith("vless://") || seenRawLines.contains(line)) continue;
            VpnServer cand = VpnSubscriptionClient.parseVlessLine(line);
            if (cand != null && cand.getHost() != null && !isBlockedMobileSni(cand.getSni())) {
                if (isWhitelistedForMobile(cand.getHost())) {
                    seenRawLines.add(line);
                    whitelistedConfigs.add(line);
                    if (whitelistedConfigs.size() >= maxCachedConfigs) break;
                } else if (secondaryConfigs.size() < maxCachedConfigs
                        && !isDisfavoredCellularPattern(cand) && cand.isReality()
                        && getSniMobileScore(cand.getSni(), cand.getPort()) >= 75) {
                    seenRawLines.add(line);
                    secondaryConfigs.add(line);
                }
            }
        }
    }

    /**
     * Возвращает 3-уровневый интеллектуальный резервный пул серверов (VLESS Reality)
     * для сотовых сетей РФ (обход ТСПУ и белые списки базовых станций):
     *
     * Пул 1 (Высокая вероятность, ~15 конфигов):
     *   - Доказанно работавшие на этом телефоне (MobileProvenConfigStorage)
     *   - Выделенные порты VPS 8445 (Yandex Reality) и 8446 (VK Reality)
     *   - Проверенные российские белые SNI (ya.ru, vk.com, 144.hexdey.com, okcdn.ru, ok.ru)
     *   - Белые IP/CIDR из базы Роскомнадзора / операторов РФ
     *
     * Пул 2 (Средняя вероятность, ~10 конфигов):
     *   - Чистые Reality-ноды зарубежных партнеров (gateway.icloud.com, neverspy, bachidze, tunnely, sslip.io, cdn)
     *   - Топ сообщества с положительным рейтингом
     *
     * Пул 3 (Резервная вероятность, ~5-8 конфигов):
     *   - Аварийные семена безопасности (GoblinSecurityVault)
     *   - Локальный зашифрованный тайник (EmergencyConfigStorage)
     */
    private static boolean addPoolCandidate(VpnServer s, List<VpnServer> combined, Set<String> seenIdentities, Map<String, Integer> hostPortCounts) {
        if (s == null || s.getHost() == null) return false;
        String idKey = s.getConfigIdentityKey();
        if (!seenIdentities.add(idKey)) return false;
        String hpKey = s.getServerKey().toLowerCase(Locale.ROOT);
        Integer cnt = hostPortCounts.get(hpKey);
        int c = (cnt != null) ? cnt : 0;
        if (c >= 2) return false;
        hostPortCounts.put(hpKey, c + 1);
        combined.add(s);
        return true;
    }

    public List<VpnServer> getMobileBypassServerPool(Context context) {
        Context ctx = (context != null) ? context.getApplicationContext() : appContext;
        List<VpnServer> combined = new ArrayList<>();
        Set<String> seenIdentities = new HashSet<>();
        Map<String, Integer> hostPortCounts = new java.util.HashMap<>();

        // 1. Доказанно работающие на сотовой связи узлы данного устройства (строго в пределах белых списков РФ)
        try {
            List<VpnServer> proven = MobileProvenConfigStorage.getInstance(ctx).getProvenMobileServers();
            if (proven != null && !proven.isEmpty()) {
                for (VpnServer s : proven) {
                    if (s != null && s.getHost() != null && !s.getHost().equals("193.233.199.233")
                            && !MainActivity.isKnownDeadHost(s.getHost()) && !isBlockedMobileSni(s.getSni())) {
                        if (isWhitelistedForMobile(s.getHost())) {
                            addPoolCandidate(s, combined, seenIdentities, hostPortCounts);
                        }
                    }
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "Error querying MobileProvenConfigStorage: " + t.getMessage());
        }

        // 2. Высокоустойчивые серверы сообщества (строго в пределах белых CIDR подсетей, зарубежные серверы исключены)
        try {
            List<VpnServer> comm = CommunityPoolManager.getInstance(ctx).getTopCommunityServers();
            if (comm != null && !comm.isEmpty()) {
                for (VpnServer s : comm) {
                    if (s != null && s.getHost() != null && !s.getHost().equals("193.233.199.233")
                            && !MainActivity.isKnownDeadHost(s.getHost()) && !isBlockedMobileSni(s.getSni())) {
                        if (isWhitelistedForMobile(s.getHost())) {
                            addPoolCandidate(s, combined, seenIdentities, hostPortCounts);
                        }
                    }
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "Error querying CommunityPoolManager: " + t.getMessage());
        }

        // 3. Динамически обновленные ноды из локального кэша (zieng2/api) — с кэшированием в памяти
        File cacheFile = new File(ctx.getFilesDir(), MOBILE_CONFIGS_CACHE_FILE);
        if (cacheFile.exists() && cacheFile.length() > 0) {
            long fileLen = cacheFile.length();
            long fileMtime = cacheFile.lastModified();
            List<VpnServer> cachedNodes;
            synchronized (cachedBypassConfigs) {
                if (cachedBypassConfigs.isEmpty() || cachedBypassFileLength != fileLen || cachedBypassFileMtime != fileMtime) {
                    cachedBypassConfigs.clear();
                    try (FileInputStream fis = new FileInputStream(cacheFile);
                         BufferedReader reader = new BufferedReader(new InputStreamReader(fis, StandardCharsets.UTF_8))) {
                        List<VpnServer> parsed = new ArrayList<>();
                        parseBypassConfigLines(reader, parsed);
                        cachedBypassConfigs.addAll(parsed);
                        cachedBypassFileLength = fileLen;
                        cachedBypassFileMtime = fileMtime;
                    } catch (Throwable ignored) {}
                }
                cachedNodes = new ArrayList<>(cachedBypassConfigs);
            }
            for (VpnServer cn : cachedNodes) {
                if (cn != null && cn.getHost() != null && !cn.getHost().equals("193.233.199.233")
                        && !MainActivity.isKnownDeadHost(cn.getHost()) && !isBlockedMobileSni(cn.getSni())) {
                    boolean eligible = isWhitelistedForMobile(cn.getHost())
                            || (!isDisfavoredCellularPattern(cn) && cn.isReality()
                            && getSniMobileScore(cn.getSni(), cn.getPort()) >= 75);
                    if (eligible) {
                        int cachedPing = getFreshCachedCellularPing(cn.getServerKey(), PING_CACHE_FRESHNESS_MS);
                        if (cachedPing > 0) {
                            cn.setPingMs(cachedPing);
                            cn.setAlive(true);
                        }
                        addPoolCandidate(cn, combined, seenIdentities, hostPortCounts);
                    }
                }
            }
        }

        // 4. Эталонные встроенные ноды из assets (все проверенные конфиги) — парсится один раз
        List<VpnServer> assetNodes;
        synchronized (cachedAssetBypassConfigs) {
            if (!assetBypassLoaded) {
                try (InputStream is = ctx.getAssets().open("mobile_whitelist_configs.txt");
                     BufferedReader reader = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
                    List<VpnServer> parsedAssets = new ArrayList<>();
                    parseBypassConfigLines(reader, parsedAssets);
                    cachedAssetBypassConfigs.clear();
                    cachedAssetBypassConfigs.addAll(parsedAssets);
                    assetBypassLoaded = true;
                } catch (Throwable ignored) {}
            }
            assetNodes = new ArrayList<>(cachedAssetBypassConfigs);
        }
        for (VpnServer an : assetNodes) {
            if (an != null && an.getHost() != null && !an.getHost().equals("193.233.199.233")
                    && !MainActivity.isKnownDeadHost(an.getHost()) && !isBlockedMobileSni(an.getSni())) {
                boolean eligible = isWhitelistedForMobile(an.getHost())
                        || (!isDisfavoredCellularPattern(an) && an.isReality()
                        && getSniMobileScore(an.getSni(), an.getPort()) >= 75);
                if (eligible) {
                    int cachedPing = getFreshCachedCellularPing(an.getServerKey(), PING_CACHE_FRESHNESS_MS);
                    if (cachedPing > 0) {
                        an.setPingMs(cachedPing);
                        an.setAlive(true);
                    }
                    addPoolCandidate(an, combined, seenIdentities, hostPortCounts);
                }
            }
        }

        // 5. Резервные семена безопасности (строго с проверкой белого списка, без нашего зарубежного VPS)
        List<VpnServer> emergencyReserve = ru.llazyrin.goblinvpn.security.EmergencyConfigStorage.loadEmergencyReserve(ctx);
        if (emergencyReserve != null) {
            for (VpnServer rn : emergencyReserve) {
                if (rn != null && rn.getHost() != null && !rn.getHost().equals("193.233.199.233")
                        && !MainActivity.isKnownDeadHost(rn.getHost()) && !isBlockedMobileSni(rn.getSni())) {
                    if (isWhitelistedForMobile(rn.getHost())) {
                        addPoolCandidate(rn, combined, seenIdentities, hostPortCounts);
                    }
                }
            }
        }

        // =========================================================================
        // РАСПРЕДЕЛЕНИЕ ПО 3 ПУЛАМ ВЕРОЯТНОСТИ ПОДКЛЮЧЕНИЯ
        // =========================================================================
        final MobileProvenConfigStorage provenStorage = MobileProvenConfigStorage.getInstance(ctx);
        final ServerPenaltyManager penaltyMgr = ServerPenaltyManager.getInstance(ctx);
        final boolean whitelistReady = this.isLoaded;

        List<VpnServer> tier1 = new ArrayList<>(); // Высшая вероятность: VLESS+Reality+(tcp/raw) на белом CIDR (или 8445/8446 / healthy proven)
        List<VpnServer> tier2 = new ArrayList<>(); // Средняя вероятность: grpc/reality на белом CIDR или проверенные без свежих сбоев
        List<VpnServer> tier3 = new ArrayList<>(); // Резерв и заведомо слабые/непроверенные паттерны (ws/xhttp/plain-tls/non-CIDR)

        for (VpnServer s : combined) {
            if (s == null) continue;
            String t = s.getTransportType();
            int port = s.getPort();
            boolean isProven = provenStorage.isProven(s.getServerKey());
            boolean hasRecentFailure = provenStorage.hasRecentFailure(s.getServerKey())
                    || penaltyMgr.isPenalized(s.getServerKey());
            boolean isInWhitelist = isWhitelistedForMobile(s.getHost());
            boolean disfavored = isDisfavoredCellularPattern(s);
            boolean isTcpOrRawReality = s.isReality() && ("tcp".equalsIgnoreCase(t) || "raw".equalsIgnoreCase(t));

            if (!disfavored && ((isTcpOrRawReality && (isInWhitelist || port == 8445 || port == 8446))
                    || (isProven && !hasRecentFailure && isInWhitelist))) {
                s.setMobileTier(1);
                tier1.add(s);
            } else if (!disfavored && (isInWhitelist || (isProven && !hasRecentFailure))) {
                s.setMobileTier(2);
                tier2.add(s);
            } else {
                s.setMobileTier(3);
                tier3.add(s);
            }
        }

        // Сортировка внутри пулов: не-штрафные -> свежий быстрый сотовый пинг (<400мс) -> проверенные -> pattern-score desc -> ping asc
        Comparator<VpnServer> tierComparator = new Comparator<VpnServer>() {
            @Override
            public int compare(VpnServer a, VpnServer b) {
                boolean penA = penaltyMgr.isPenalized(a.getServerKey()) || provenStorage.hasRecentFailure(a.getServerKey());
                boolean penB = penaltyMgr.isPenalized(b.getServerKey()) || provenStorage.hasRecentFailure(b.getServerKey());
                if (penA != penB) return penA ? 1 : -1;

                int freshA = getFreshCachedCellularPing(a.getServerKey(), PING_CACHE_FRESHNESS_MS);
                int freshB = getFreshCachedCellularPing(b.getServerKey(), PING_CACHE_FRESHNESS_MS);
                boolean fastA = (freshA > 0 && freshA < 400);
                boolean fastB = (freshB > 0 && freshB < 400);
                if (fastA != fastB) return fastA ? -1 : 1;
                if (fastA && fastB && freshA != freshB) {
                    return Integer.compare(freshA, freshB);
                }

                boolean provA = provenStorage.isProven(a.getServerKey());
                boolean provB = provenStorage.isProven(b.getServerKey());
                if (provA != provB) return provB ? 1 : -1;

                int sA = computeCellularPatternScore(a, whitelistReady, isWhitelistedForMobile(a.getHost()));
                int sB = computeCellularPatternScore(b, whitelistReady, isWhitelistedForMobile(b.getHost()));
                if (sA != sB) return Integer.compare(sB, sA);

                int pA = (freshA > 0) ? freshA : ((a.getPingMs() > 0 && a.getPingMs() != 45) ? a.getPingMs() : 9999);
                int pB = (freshB > 0) ? freshB : ((b.getPingMs() > 0 && b.getPingMs() != 45) ? b.getPingMs() : 9999);
                return Integer.compare(pA, pB);
            }
        };

        Collections.sort(tier1, tierComparator);
        Collections.sort(tier2, tierComparator);
        Collections.sort(tier3, tierComparator);

        // Round-robin диверсификация по /24 подсетям для Tier 1 и Tier 2 (без произвольной обрезки Tier 1 до 20)
        tier1 = diversifyBySubnet24(tier1);
        tier2 = diversifyBySubnet24(tier2);

        List<VpnServer> sortedPool = new ArrayList<>(tier1.size() + tier2.size() + tier3.size());
        sortedPool.addAll(tier1);
        sortedPool.addAll(tier2);
        sortedPool.addAll(tier3);

        StringBuilder roster = new StringBuilder();
        for (int i = 0; i < Math.min(tier1.size(), 6); i++) {
            VpnServer t = tier1.get(i);
            roster.append(t.getHost()).append(":").append(t.getPort())
                    .append("(").append(t.getSni())
                    .append(",s=").append(computeCellularPatternScore(t, whitelistReady, isWhitelistedForMobile(t.getHost())))
                    .append(") ");
        }

        AppLogger.i(TAG, "📊 Assembled 3-Tier Mobile Bypass Pools: Tier 1 (High)=" + tier1.size()
                + ", Tier 2 (Medium)=" + tier2.size()
                + ", Tier 3 (Reserve)=" + tier3.size()
                + " [Total=" + sortedPool.size() + " nodes]. Top Tier 1: " + roster.toString());

        return sortedPool;
    }

    /**
     * Interleaves servers in round-robin order across /24 subnet buckets while
     * preserving the pre-sorted score order within each bucket (and ordering buckets
     * by each subnet's top-scoring node).
     */
    public static List<VpnServer> diversifyBySubnet24(List<VpnServer> input) {
        if (input == null || input.size() <= 1) {
            return input != null ? new ArrayList<>(input) : new ArrayList<VpnServer>();
        }
        Map<String, List<VpnServer>> buckets = new LinkedHashMap<>();
        int unknownIdx = 0;
        for (VpnServer s : input) {
            if (s == null) continue;
            String subnet = s.getSubnet24();
            if (subnet == null || subnet.isEmpty()) {
                subnet = "__unknown_" + (unknownIdx++);
            }
            List<VpnServer> bucket = buckets.get(subnet);
            if (bucket == null) {
                bucket = new ArrayList<>();
                buckets.put(subnet, bucket);
            }
            bucket.add(s);
        }

        List<VpnServer> result = new ArrayList<>(input.size());
        int round = 0;
        boolean added;
        do {
            added = false;
            for (List<VpnServer> bucket : buckets.values()) {
                if (round < bucket.size()) {
                    result.add(bucket.get(round));
                    added = true;
                }
            }
            round++;
        } while (added);
        return result;
    }

    private static void parseBypassConfigLines(BufferedReader reader, List<VpnServer> out) throws Exception {
        String line;
        int idx = 1;
        while ((line = reader.readLine()) != null) {
            line = line.trim();
            if (line.isEmpty() || !line.startsWith("vless://")) continue;
            VpnServer s = VpnSubscriptionClient.parseVlessLine(line);
            if (s != null && s.getHost() != null && !s.getHost().equals("0.0.0.0") && !s.getHost().equals("127.0.0.1") && !ru.llazyrin.goblinvpn.MainActivity.isKnownDeadHost(s.getHost())) {
                if (s.getRemark() == null || s.getRemark().isEmpty() || s.getRemark().equalsIgnoreCase(s.getHost())) {
                    s.setRemark("🇷🇺 Обход глушилок #" + idx);
                }
                int cachedPing = getFreshCachedCellularPing(s.getServerKey(), PING_CACHE_FRESHNESS_MS);
                if (cachedPing > 0) {
                    s.setPingMs(cachedPing);
                    s.setAlive(true);
                }
                out.add(s);
                idx++;
            }
        }
    }

    public int getCachedCidrCount() {
        return cidrRanges.size();
    }

    public int getCachedDomainCount() {
        return domainSet.size();
    }
}
