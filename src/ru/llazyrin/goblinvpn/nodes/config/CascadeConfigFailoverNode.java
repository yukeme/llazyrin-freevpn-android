package ru.llazyrin.goblinvpn.nodes.config;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkRequest;
import android.os.Build;
import android.util.Log;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.cert.Certificate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.SSLSocketFactory;

import ru.llazyrin.goblinvpn.nodes.AppNode;
import ru.llazyrin.goblinvpn.nodes.NodeId;
import ru.llazyrin.goblinvpn.security.GoblinSecurityVault;
import ru.llazyrin.goblinvpn.service.AppLogger;
import ru.llazyrin.goblinvpn.service.GoblinVpnService;

/**
 * Deterministic 3-stage config failover node: PROXY_CDN -> BACKUP -> GITHUB.
 * Rejects HTML captive portals/error pages and enforces per-tier 300s circuit-breaker cooldowns
 * that automatically reset on network handover.
 */
public class CascadeConfigFailoverNode implements AppNode {

    private static final String TAG = "CascadeConfigFailover";
    public static final long DEFAULT_TIER_COOLDOWN_MS = 300_000L;
    private static final int MAX_REDIRECTS = 4;
    private static final int MAX_BODY_CHARS = 4 * 1024 * 1024;

    public static final String CDN_SUB_URL = "https://cdn.llazyrin.online/api/app/servers?raw=1";
    public static final String PRIMARY_DOMAIN_SUB_URL = "https://llazyrin.online/api/app/servers?raw=1";
    public static final String RU_SUB_URL = "https://vpn.llazyrin.ru/sub";

    private static final String[] PINNED_CERT_SHA256 = new String[] {
            // Current leaf & intermediate CA for origin llazyrin.online (YE1 + Let's Encrypt)
            "216b6ef20f3e364c5cd27bb99556a30ced41254d8c8f8c70d7177a3f5d65acec",
            "a2372d06431e9716365eeed47ec020351497d182fcc038e457e58168a03cac07",
            // Backup leaf & Let's Encrypt intermediate/root CAs
            "08a1edd35587578975f3a8a31b5881c9b368722c1bddd21ea114672db9816892",
            "97658de8c68dfa98ace1e5028a63d54a1aae911b3e21471076c6850cd08cbab4",
            "0fc0901cca2bae9e9fdbb02d50d02f1094f7b36672086991b9e897626dc485f0",
            "ee5f7abd6981bb0255632cd8f49283451b4b18844d12040b44ee00f07b8fe2c6",
            // Let's Encrypt ISRG Root X1 (valid through 2035)
            "96bcec06264976f37460779acf28c5a7cfe8a3c0aae11a8ffcee05c0bddf08c6"
    };

    public interface ContentValidator {
        boolean isValid(String body);
    }

    public static class CascadeResult {
        public final String body;
        public final CascadeSource source;
        public final long elapsedMs;

        public CascadeResult(String body, CascadeSource source, long elapsedMs) {
            this.body = body;
            this.source = source;
            this.elapsedMs = elapsedMs;
        }
    }

    private final Map<CascadeSource.Tier, Long> tierCooldownUntilMs =
            new ConcurrentHashMap<CascadeSource.Tier, Long>();

    private volatile Context appContext;
    private volatile long tierCooldownMs = DEFAULT_TIER_COOLDOWN_MS;
    private ConnectivityManager.NetworkCallback networkCallback;

    @Override
    public NodeId getNodeId() {
        return NodeId.CASCADE_CONFIG_FAILOVER;
    }

    @Override
    public String getDisplayName() {
        return NodeId.CASCADE_CONFIG_FAILOVER.getTitleRu();
    }

    @Override
    public boolean isDefaultEnabled() {
        return NodeId.CASCADE_CONFIG_FAILOVER.isDefaultEnabled();
    }

    @Override
    public synchronized void init(Context context) {
        if (context != null) {
            this.appContext = context.getApplicationContext();
            registerNetworkHandoverMonitor(this.appContext);
        }
    }

    @Override
    public void onEnabledChanged(boolean enabled) {
        logInfo("Node state changed: enabled=" + enabled);
        if (enabled) {
            resetCircuitBreakers("node re-enabled");
        }
    }

    @Override
    public void onRemoteConfigUpdated(JSONObject config) {
        if (config == null) {
            return;
        }
        long remoteCooldown = config.optLong("cooldown_ms", -1L);
        if (remoteCooldown >= 5_000L && remoteCooldown <= 3_600_000L) {
            this.tierCooldownMs = remoteCooldown;
            logInfo("Updated tier circuit-breaker cooldown to " + remoteCooldown + "ms");
        }
    }

    @Override
    public synchronized void shutdown() {
        if (appContext != null && networkCallback != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            try {
                ConnectivityManager cm = (ConnectivityManager) appContext.getSystemService(Context.CONNECTIVITY_SERVICE);
                if (cm != null) {
                    cm.unregisterNetworkCallback(networkCallback);
                }
            } catch (Throwable ignored) {}
            networkCallback = null;
        }
        tierCooldownUntilMs.clear();
    }

    public void onNetworkHandover() {
        resetCircuitBreakers("network handover");
    }

    public void resetCircuitBreakers() {
        resetCircuitBreakers("manual reset");
    }

    public void resetCircuitBreakers(String reason) {
        if (!tierCooldownUntilMs.isEmpty()) {
            tierCooldownUntilMs.clear();
            logInfo("Circuit-breaker cooldowns reset (" + reason + ")");
        }
    }

    public boolean isTierInCooldown(CascadeSource.Tier tier) {
        if (tier == null) {
            return false;
        }
        Long until = tierCooldownUntilMs.get(tier);
        if (until == null) {
            return false;
        }
        long now = monotonicNowMs();
        if (now >= until.longValue()) {
            tierCooldownUntilMs.remove(tier, until);
            return false;
        }
        return true;
    }

    public long getRemainingCooldownMs(CascadeSource.Tier tier) {
        if (tier == null) {
            return 0L;
        }
        Long until = tierCooldownUntilMs.get(tier);
        if (until == null) {
            return 0L;
        }
        long rem = until.longValue() - monotonicNowMs();
        return rem > 0L ? rem : 0L;
    }

    public List<CascadeSource> buildDefaultSubscriptionSources() {
        List<CascadeSource> sources = new ArrayList<CascadeSource>();
        // Stage 1: PROXY_CDN first-party endpoints
        sources.add(new CascadeSource(CDN_SUB_URL, CascadeSource.Tier.PROXY_CDN, 3000, false, 10));
        sources.add(new CascadeSource(RU_SUB_URL, CascadeSource.Tier.PROXY_CDN, 3000, false, 20));
        sources.add(new CascadeSource(PRIMARY_DOMAIN_SUB_URL, CascadeSource.Tier.PROXY_CDN, 3000, true, 30));

        // Stage 2: BACKUP vault endpoint
        try {
            String vaultPrimary = GoblinSecurityVault.getPrimaryEndpoint();
            if (vaultPrimary != null && !vaultPrimary.trim().isEmpty()
                    && !RU_SUB_URL.equals(vaultPrimary.trim())) {
                sources.add(new CascadeSource(vaultPrimary, CascadeSource.Tier.BACKUP, 3200, false, 10));
            }
        } catch (Throwable t) {
            logWarn("Failed to resolve backup primary endpoint from vault: " + t.getMessage());
        }

        // Stage 3: GITHUB mirrors (fallback only if PROXY_CDN and BACKUP fail)
        try {
            String[] mirrors = GoblinSecurityVault.getMirrorEndpoints();
            if (mirrors != null) {
                for (int i = 0; i < mirrors.length; i++) {
                    String m = mirrors[i];
                    if (m != null && !m.trim().isEmpty()) {
                        sources.add(new CascadeSource(m, CascadeSource.Tier.GITHUB, 3200, false, (i + 1) * 10));
                    }
                }
            }
        } catch (Throwable t) {
            logWarn("Failed to resolve GitHub mirror endpoints from vault: " + t.getMessage());
        }
        return sources;
    }

    public CascadeResult fetchDefaultSubscription() {
        return fetchCascade(buildDefaultSubscriptionSources(), null);
    }

    public CascadeResult fetchCascade(List<CascadeSource> sources, ContentValidator validator) {
        if (sources == null || sources.isEmpty()) {
            return null;
        }

        Map<CascadeSource.Tier, List<CascadeSource>> grouped =
                new EnumMap<CascadeSource.Tier, List<CascadeSource>>(CascadeSource.Tier.class);
        for (CascadeSource.Tier tier : CascadeSource.Tier.values()) {
            grouped.put(tier, new ArrayList<CascadeSource>());
        }
        for (CascadeSource src : sources) {
            if (src != null && !src.getUrl().isEmpty()) {
                grouped.get(src.getTier()).add(src);
            }
        }

        Comparator<CascadeSource> priorityOrder = new Comparator<CascadeSource>() {
            @Override
            public int compare(CascadeSource a, CascadeSource b) {
                return Integer.compare(a.getPriority(), b.getPriority());
            }
        };

        CascadeSource.Tier[] tierOrder = new CascadeSource.Tier[] {
                CascadeSource.Tier.PROXY_CDN,
                CascadeSource.Tier.BACKUP,
                CascadeSource.Tier.GITHUB
        };
        for (CascadeSource.Tier tier : tierOrder) {
            List<CascadeSource> tierSources = grouped.get(tier);
            if (tierSources == null || tierSources.isEmpty()) {
                continue;
            }
            if (isTierInCooldown(tier)) {
                logWarn("Skipping tier " + tier + " (circuit-breaker cooldown "
                        + (getRemainingCooldownMs(tier) / 1000L) + "s remaining)");
                continue;
            }

            Collections.sort(tierSources, priorityOrder);

            for (CascadeSource src : tierSources) {
                long startedMs = monotonicNowMs();
                String body = downloadAndValidate(src, validator);
                if (body != null) {
                    tierCooldownUntilMs.remove(tier);
                    long elapsed = Math.max(1L, monotonicNowMs() - startedMs);
                    logInfo("Cascade success [" + tier + "] from " + src.getUrl() + " in " + elapsed + "ms");
                    return new CascadeResult(body, src, elapsed);
                }
            }

            long cooldown = tierCooldownMs;
            tierCooldownUntilMs.put(tier, Long.valueOf(monotonicNowMs() + cooldown));
            logWarn("Tier " + tier + " exhausted all " + tierSources.size()
                    + " source(s); tripping circuit-breaker for " + (cooldown / 1000L) + "s");
        }

        return null;
    }

    /**
     * Validates that downloaded text is not empty, not an HTML captive portal, and not an HTTP error page.
     */
    public static boolean isAcceptableContent(String body) {
        if (body == null) {
            return false;
        }
        String trimmed = body.trim();
        if (trimmed.isEmpty()) {
            return false;
        }

        String head = trimmed.length() > 1024 ? trimmed.substring(0, 1024) : trimmed;
        String lower = head.toLowerCase(Locale.ROOT);

        if (lower.startsWith("<")
                || lower.contains("<html")
                || lower.contains("<!doctype")
                || lower.contains("<head")
                || lower.contains("<body")
                || lower.contains("<title>")
                || lower.contains("<script")) {
            return false;
        }

        if (lower.contains("captive portal")
                || lower.contains("403 forbidden")
                || lower.contains("404 not found")
                || lower.contains("502 bad gateway")
                || lower.contains("503 service unavailable")
                || lower.contains("access denied")) {
            return false;
        }

        return true;
    }

    private String downloadAndValidate(CascadeSource source, ContentValidator validator) {
        boolean vpnAlive = false;
        try {
            vpnAlive = (appContext != null && GoblinVpnService.isTunnelActuallyAlive(appContext));
        } catch (Throwable ignored) {}

        if (vpnAlive) {
            java.net.Proxy localHttpProxy = new java.net.Proxy(
                    java.net.Proxy.Type.HTTP,
                    new java.net.InetSocketAddress("127.0.0.1", 10809)
            );
            String proxied = downloadAndValidateInternal(source, validator, localHttpProxy);
            if (proxied != null) {
                return proxied;
            }
        }
        return downloadAndValidateInternal(source, validator, null);
    }

    private String downloadAndValidateInternal(CascadeSource source, ContentValidator validator, java.net.Proxy proxy) {
        String currentUrl = source.getUrl();
        int timeoutMs = source.getTimeoutMs();
        int redirects = 0;
        boolean mustPinTls = source.isPinnedTls();

        while (redirects <= MAX_REDIRECTS) {
            HttpURLConnection conn = null;
            try {
                URL url = new URL(currentUrl);
                if (!"https".equalsIgnoreCase(url.getProtocol())) {
                    logWarn("Cascade [" + source.getTier() + "] rejected non-HTTPS URL: " + currentUrl);
                    return null;
                }
                conn = (proxy != null)
                        ? (HttpURLConnection) url.openConnection(proxy)
                        : (HttpURLConnection) url.openConnection();
                conn.setRequestMethod("GET");
                conn.setConnectTimeout(timeoutMs);
                conn.setReadTimeout(timeoutMs);
                conn.setInstanceFollowRedirects(false);
                conn.setRequestProperty("User-Agent", "llazyrinVPN/3.1.7 (Android Cascade)");
                conn.setRequestProperty("Accept", "*/*");
                if (proxy != null) {
                    String proxyAuth = GoblinVpnService.getLocalProxyAuthHeader();
                    if (proxyAuth != null && !proxyAuth.isEmpty()) {
                        conn.setRequestProperty("Proxy-Authorization", proxyAuth);
                    }
                }

                if (conn instanceof HttpsURLConnection) {
                    HttpsURLConnection httpsConn = (HttpsURLConnection) conn;
                    httpsConn.setHostnameVerifier(HttpsURLConnection.getDefaultHostnameVerifier());
                    try {
                        SSLSocketFactory base = HttpsURLConnection.getDefaultSSLSocketFactory();
                        httpsConn.setSSLSocketFactory(new ProtectedSslSocketFactory(base, timeoutMs));
                    } catch (Throwable ignored) {}
                }

                conn.connect();

                String currentHost = url.getHost() != null ? url.getHost() : "";
                if ((mustPinTls || "llazyrin.online".equalsIgnoreCase(currentHost)) && conn instanceof HttpsURLConnection) {
                    verifyPinnedCertificate((HttpsURLConnection) conn);
                }

                int code = conn.getResponseCode();
                if (code == HttpURLConnection.HTTP_MOVED_PERM
                        || code == HttpURLConnection.HTTP_MOVED_TEMP
                        || code == HttpURLConnection.HTTP_SEE_OTHER
                        || code == 307
                        || code == 308) {
                    String location = conn.getHeaderField("Location");
                    if (location == null || location.trim().isEmpty()) {
                        logWarn("Cascade [" + source.getTier() + "] redirect without Location from " + currentUrl);
                        return null;
                    }
                    URL nextUrl = new URL(url, location.trim());
                    if (!"https".equalsIgnoreCase(nextUrl.getProtocol())) {
                        logWarn("Cascade [" + source.getTier() + "] rejected insecure redirect protocol: " + nextUrl);
                        return null;
                    }
                    String curHost = currentHost.toLowerCase(Locale.ROOT);
                    String nextHost = nextUrl.getHost() != null ? nextUrl.getHost().toLowerCase(Locale.ROOT) : "";
                    if (!curHost.equals(nextHost) && !isTrustedRedirectHost(nextHost)) {
                        logWarn("Cascade [" + source.getTier() + "] rejected untrusted redirect host: " + nextHost);
                        return null;
                    }
                    if ("llazyrin.online".equals(nextHost)) {
                        mustPinTls = true;
                    }
                    currentUrl = nextUrl.toString();
                    redirects++;
                    continue;
                }

                if (code != HttpURLConnection.HTTP_OK) {
                    logWarn("Cascade [" + source.getTier() + "] HTTP " + code + " from " + currentUrl);
                    return null;
                }

                String contentType = conn.getContentType();
                if (contentType != null && contentType.toLowerCase(Locale.ROOT).contains("text/html")) {
                    logWarn("Cascade [" + source.getTier() + "] rejected text/html captive/error response from " + currentUrl);
                    return null;
                }

                StringBuilder sb = new StringBuilder();
                try (BufferedReader reader = new BufferedReader(
                        new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                    char[] buf = new char[4096];
                    int read;
                    while ((read = reader.read(buf)) != -1) {
                        if (sb.length() + read > MAX_BODY_CHARS) {
                            logWarn("Cascade [" + source.getTier() + "] response exceeded size cap from " + currentUrl);
                            return null;
                        }
                        sb.append(buf, 0, read);
                    }
                }

                String body = sb.toString();
                if (!isAcceptableContent(body)) {
                    logWarn("Cascade [" + source.getTier() + "] rejected HTML/captive/empty payload from " + currentUrl);
                    return null;
                }
                if (validator != null && !validator.isValid(body)) {
                    logWarn("Cascade [" + source.getTier() + "] custom validator rejected payload from " + currentUrl);
                    return null;
                }

                return body;
            } catch (Throwable t) {
                logWarn("Cascade [" + source.getTier() + "] failed for " + currentUrl + ": " + t.getMessage());
                return null;
            } finally {
                if (conn != null) {
                    try {
                        conn.disconnect();
                    } catch (Throwable ignored) {}
                }
            }
        }

        logWarn("Cascade [" + source.getTier() + "] exceeded max redirects for " + source.getUrl());
        return null;
    }

    private static boolean isTrustedRedirectHost(String host) {
        if (host == null) {
            return false;
        }
        String lower = host.toLowerCase(Locale.ROOT);
        return "llazyrin.online".equals(lower)
                || "cdn.llazyrin.online".equals(lower)
                || "vpn.llazyrin.ru".equals(lower)
                || "raw.githubusercontent.com".equals(lower)
                || "objects.githubusercontent.com".equals(lower);
    }

    private static void verifyPinnedCertificate(HttpsURLConnection conn) throws SSLPeerUnverifiedException {
        String host = conn.getURL() != null ? conn.getURL().getHost() : "";
        if (host == null || !"llazyrin.online".equalsIgnoreCase(host)) {
            return;
        }
        Certificate[] certs = conn.getServerCertificates();
        if (certs == null || certs.length == 0) {
            throw new SSLPeerUnverifiedException("Empty certificate chain for " + host);
        }
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            for (Certificate cert : certs) {
                byte[] digest = md.digest(cert.getEncoded());
                String hex = toHex(digest);
                for (String pin : PINNED_CERT_SHA256) {
                    if (pin.equalsIgnoreCase(hex)) {
                        return;
                    }
                }
                md.reset();
            }
        } catch (Exception e) {
            throw new SSLPeerUnverifiedException("TLS pin verification error: " + e.getMessage());
        }
        throw new SSLPeerUnverifiedException("TLS certificate pin mismatch for " + host);
    }

    private static String toHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(Character.forDigit((b >> 4) & 0xF, 16));
            sb.append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }

    private void registerNetworkHandoverMonitor(Context context) {
        if (context == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP || networkCallback != null) {
            return;
        }
        try {
            ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) {
                return;
            }
            ConnectivityManager.NetworkCallback cb = new ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(Network network) {
                    onNetworkHandover();
                }

                @Override
                public void onLost(Network network) {
                    onNetworkHandover();
                }
            };
            cm.registerNetworkCallback(new NetworkRequest.Builder().build(), cb);
            this.networkCallback = cb;
        } catch (Throwable t) {
            logWarn("Network handover callback registration skipped: " + t.getMessage());
        }
    }

    private static long monotonicNowMs() {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime());
    }

    private static void logInfo(String msg) {
        try {
            AppLogger.i(TAG, msg);
        } catch (Throwable ignored) {
            Log.i(TAG, msg);
        }
    }

    private static void logWarn(String msg) {
        try {
            AppLogger.w(TAG, msg);
        } catch (Throwable ignored) {
            Log.w(TAG, msg);
        }
    }

    private static final class ProtectedSslSocketFactory extends SSLSocketFactory {
        private final SSLSocketFactory delegate;
        private final int timeoutMs;

        ProtectedSslSocketFactory(SSLSocketFactory delegate, int timeoutMs) {
            this.delegate = delegate;
            this.timeoutMs = timeoutMs;
        }

        private Socket protect(Socket s) {
            if (s != null) {
                try {
                    GoblinVpnService.protectSocket(s);
                } catch (Throwable ignored) {}
            }
            return s;
        }

        @Override
        public Socket createSocket() throws IOException {
            return protect(delegate.createSocket());
        }

        @Override
        public Socket createSocket(Socket s, String host, int port, boolean autoClose) throws IOException {
            protect(s);
            return protect(delegate.createSocket(s, host, port, autoClose));
        }

        @Override
        public Socket createSocket(String host, int port) throws IOException {
            Socket plain = new Socket();
            protect(plain);
            plain.connect(new InetSocketAddress(host, port), timeoutMs);
            return delegate.createSocket(plain, host, port, true);
        }

        @Override
        public Socket createSocket(String host, int port, InetAddress localHost, int localPort) throws IOException {
            Socket plain = new Socket();
            protect(plain);
            plain.bind(new InetSocketAddress(localHost, localPort));
            plain.connect(new InetSocketAddress(host, port), timeoutMs);
            return delegate.createSocket(plain, host, port, true);
        }

        @Override
        public Socket createSocket(InetAddress host, int port) throws IOException {
            return createSocket(host.getHostAddress(), port);
        }

        @Override
        public Socket createSocket(InetAddress address, int port, InetAddress localAddress, int localPort) throws IOException {
            return createSocket(address.getHostAddress(), port, localAddress, localPort);
        }

        @Override
        public String[] getDefaultCipherSuites() {
            return delegate.getDefaultCipherSuites();
        }

        @Override
        public String[] getSupportedCipherSuites() {
            return delegate.getSupportedCipherSuites();
        }
    }
}
