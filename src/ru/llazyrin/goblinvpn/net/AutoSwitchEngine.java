package ru.llazyrin.goblinvpn.net;

import java.util.Set;
import java.util.HashSet;
import java.util.Locale;

import android.content.Context;
import android.content.Intent;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkInfo;
import android.net.TrafficStats;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.PowerManager;
import android.os.Process;
import android.os.SystemClock;
import android.telephony.TelephonyManager;
import android.util.Log;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import ru.llazyrin.goblinvpn.MainActivity;
import ru.llazyrin.goblinvpn.model.NetworkPreferences;
import ru.llazyrin.goblinvpn.model.VpnServer;
import ru.llazyrin.goblinvpn.nodes.NodeId;
import ru.llazyrin.goblinvpn.nodes.NodeRegistry;
import ru.llazyrin.goblinvpn.nodes.routing.CellularConfigScorer;
import ru.llazyrin.goblinvpn.nodes.routing.DegradationPredictor;
import ru.llazyrin.goblinvpn.nodes.routing.OnlineCalibrationLayer;
import ru.llazyrin.goblinvpn.nodes.routing.PredictiveRoutingNode;
import ru.llazyrin.goblinvpn.nodes.routing.QualitySnapshot;
import ru.llazyrin.goblinvpn.nodes.routing.SwitchExecutor;
import ru.llazyrin.goblinvpn.security.AppAuthManager;
import ru.llazyrin.goblinvpn.security.EmergencyConfigStorage;
import ru.llazyrin.goblinvpn.security.GoblinSecurityVault;
import ru.llazyrin.goblinvpn.security.MobileProvenConfigStorage;
import ru.llazyrin.goblinvpn.service.AppLogger;
import ru.llazyrin.goblinvpn.service.GoblinVpnService;
import ru.llazyrin.goblinvpn.service.VpnState;

/**
 * AutoSwitchEngine — Интеллектуальный движок фонового мониторинга, бесшовного автопереключения
 * и обхода сотовых блокировок (БС / ТСПУ / White IP).
 *
 * Архитектура v2.6.4:
 * 1. Мгновенная реакция на смену сети (Wi-Fi -> Сотовая связь):
 *    Слушает события ConnectivityManager.NetworkCallback. При переходе на сотовую сеть
 *    моментально сбрасывает европейский пул и переключает туннель на мобильный пул обхода глушилок.
 * 2. Ротационный перебор ВСЕХ 54+ конфигов обхода (Full-Pool Sliding Cursor):
 *    Перебирает конфиги скользящими батчами по 8 серверов с таймаутом 1500 мс.
 *    Не ограничивается первыми 16 серверами, а проходит весь список до нахождения рабочего.
 * 3. Кэш штрафов/cooldown для упавших узлов (Failed Server Cooldown, 4 минуты):
 *    Узлы, на которых вышка сбросила сессию, временно исключаются из подбора,
 *    давая шанс другим альтернативным серверам.
 * 4. Защита от 3-минутного сброса (Cellular NAT Keep-Alive):
 *    Каждые 20 секунд отправляет легковесный проверочный пинг через туннель для
 *    поддержания состояния NAT-таблицы у сотового оператора (GGSN/UPF).
 * 5. Непрерывное автоисцеление (Continuous Auto-Healing):
 *    При неожиданном падении туннеля или выходе Xray-core моментально подставляет
 *    предпроверенный сервер из горячего пула (Hot Standby) или запускает экстренный перебор.
 */
public class AutoSwitchEngine {
    private static final String TAG = "AutoSwitchEngine";

    public static final long BENCHMARK_INTERVAL_SECONDS = 300L; // 5 minutes
    private static final long HEALTH_CHECK_INTERVAL_SECONDS = 15L; // Check every 15 seconds
    private static final long KEEP_ALIVE_INTERVAL_SECONDS = 45L; // 45s cellular NAT keepalive
    private static final long WIFI_KEEPALIVE_INTERVAL_SEC = 60L; // 60s Wi-Fi NAT keepalive (screen-on only)
    private static final long BASE_SWITCH_COOLDOWN_MS = 30000L; // 30s base cooldown after switch
    private static final long MAX_SWITCH_COOLDOWN_MS = 300000L; // 5 min max backoff cap
    private static final long HEALTHY_STABILITY_WINDOW_MS = 120000L; // 2 min stable resets backoff
    private static final long DATA_FLOW_IMMUNITY_BYTES = 8192L; // 8 KB rx delta protects active connection
    private static final long FAILED_SERVER_COOLDOWN_MS = 240000L; // 4 minutes
    private static final int STANDBY_POOL_SIZE = 3;
    private static final long STANDBY_FRESHNESS_TTL_MS = 300_000L; // 5 minutes max cache validity
    private static final int BATCH_TEST_SIZE = 5;
    public static final int CELLULAR_WAVE_BATCH_SIZE = 8;
    public static final int CELLULAR_WAVE_TIMEOUT_MS = 3400;
    public static final int WIFI_WAVE_TIMEOUT_MS = 2400;
    public static final int CELLULAR_PRIMARY_WAVE_LIMIT = 32; // 4 waves of 8 servers = 32 candidates
    private static final int MAX_WAVE_SWEEPS_PER_CYCLE = 1;
    private static final int MAX_EMERGENCY_SWEEP_RETRIES = 2;
    private static final int MAX_PERSISTENT_RETRY_ROUNDS = 10;
    private static final long[] PERSISTENT_RETRY_BACKOFF_MS = new long[] {
            5_000L, 15_000L, 30_000L, 60_000L, 120_000L
    };
    private static final long COMMUNITY_REPORT_COOLDOWN_MS = 1_800_000L; // 30 minutes per server

    public enum NetworkProfile {
        WIFI("Wi-Fi", 250, 300),
        LTE_4G("4G/LTE", 280, 150),
        CELLULAR_3G("3G/2G", 450, 50),
        UNKNOWN("Default", 280, 150);

        public final String name;
        public final int maxPingMs;
        public final int minSpeedKbps;

        NetworkProfile(String name, int maxPingMs, int minSpeedKbps) {
            this.name = name;
            this.maxPingMs = maxPingMs;
            this.minSpeedKbps = minSpeedKbps;
        }
    }

    private static volatile AutoSwitchEngine instance = null;

    private final Context appContext;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Handler retryHandler;
    private final Object retryScheduleLock = new Object();
    private volatile Runnable pendingRetryRunnable = null;
    private final java.util.concurrent.atomic.AtomicInteger connectRetryRound = new java.util.concurrent.atomic.AtomicInteger(0);
    private final AtomicInteger cellularWaveCursor = new AtomicInteger(0);
    private volatile boolean pausedRetryWaitingForConditions = false;
    private volatile boolean pausedRetryIsCellular = false;
    private final ScheduledExecutorService scheduler = Executors.newScheduledThreadPool(4, new ThreadFactory() {
        private int count = 0;
        @Override
        public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "GoblinAutoSwitchWorker-" + (++count));
            t.setDaemon(true);
            return t;
        }
    });

    private final ScheduledExecutorService handoverExecutor = Executors.newSingleThreadScheduledExecutor(new ThreadFactory() {
        @Override
        public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "GoblinHandoverWorker");
            t.setDaemon(true);
            return t;
        }
    });

    private final java.util.concurrent.ExecutorService benchmarkWorkerPool = Executors.newFixedThreadPool(4, new ThreadFactory() {
        private int count = 0;
        @Override
        public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "GoblinBenchmarkWorker-" + (++count));
            t.setDaemon(true);
            return t;
        }
    });

    private final AtomicBoolean isWifiHandoverPending = new AtomicBoolean(false);

    private final List<VpnServer> candidateServers = new CopyOnWriteArrayList<>();

    public List<VpnServer> getCandidateServersSnapshot() {
        return new ArrayList<VpnServer>(candidateServers);
    }
    private final List<VpnServer> standbyPool = new CopyOnWriteArrayList<>();
    private final List<VpnServer> verifiedCellularQueue = new CopyOnWriteArrayList<>();
    private final ConcurrentLinkedQueue<VpnServer> verifiedWifiQueue = new ConcurrentLinkedQueue<>();
    private volatile long standbyPoolTimestampMs = 0L;
    private volatile long verifiedQueueTimestampMs = 0L;
    private volatile long verifiedWifiQueueTimestampMs = 0L;
    private volatile long lastWifiSubRefreshMs = 0L;
    private volatile long lastWifiSubAttemptMs = 0L;
    private final Object wifiSubRefreshLock = new Object();
    private volatile int standbyPoolCursor = 0;
    private final Map<String, Long> failedServerCooldowns = new ConcurrentHashMap<>();
    private final Map<String, Integer> serverFailureCounts = new ConcurrentHashMap<>();
    private final List<String> recentSwitchedServerKeys = Collections.synchronizedList(new ArrayList<String>());
    private static final int MAX_RECENT_HISTORY = 4;
    private final java.util.concurrent.atomic.AtomicInteger initialFailoverAttempts = new java.util.concurrent.atomic.AtomicInteger(0);
    private final java.util.concurrent.atomic.AtomicInteger waveSweepsInConnectCycle = new java.util.concurrent.atomic.AtomicInteger(0);
    private final java.util.concurrent.atomic.AtomicInteger emergencySweepRetries = new java.util.concurrent.atomic.AtomicInteger(0);
    private final Set<String> sessionHandshakeFailedKeys = Collections.synchronizedSet(new HashSet<String>());
    private final Set<String> sessionWaveFailedKeys = Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());
    private volatile boolean isAppInForeground = true;

    private static String cfgId(VpnServer s) {
        if (s == null) return "";
        String id = s.getConfigIdentityKey();
        if (id != null && !id.isEmpty()) return id;
        String sk = s.getServerKey();
        return sk != null ? sk.toLowerCase(Locale.ROOT) : "";
    }

    private boolean isSessionWaveOrHandshakeFailed(VpnServer s) {
        if (s == null) return false;
        String id = cfgId(s);
        if (!id.isEmpty() && (sessionHandshakeFailedKeys.contains(id) || sessionWaveFailedKeys.contains(id))) {
            return true;
        }
        String sk = s.getServerKey() != null ? s.getServerKey().toLowerCase(Locale.ROOT) : "";
        return !sk.isEmpty() && (sessionHandshakeFailedKeys.contains(sk) || sessionWaveFailedKeys.contains(sk));
    }

    public void setAppForeground(boolean foreground) {
        this.isAppInForeground = foreground;
    }

    public boolean isAppForeground() {
        return this.isAppInForeground;
    }

    private ScheduledFuture<?> benchmarkSchedule = null;
    private ScheduledFuture<?> healthSchedule = null;
    private ScheduledFuture<?> keepAliveSchedule = null;

    private volatile VpnServer currentConnectedServer = null;
    private volatile boolean isRunning = false;
    private final AtomicBoolean isBenchmarking = new AtomicBoolean(false);
    private final AtomicBoolean isEmergencySweeping = new AtomicBoolean(false);
    private final AtomicBoolean isWakeChecking = new AtomicBoolean(false);
    private final AtomicBoolean isKeepAliveInFlight = new AtomicBoolean(false);
    private volatile long lastWakeCheckMs = 0L;

    private long lastSwitchTimestampMs = 0;
    private int consecutiveSwitchCount = 0;
    private long currentSwitchCooldownMs = BASE_SWITCH_COOLDOWN_MS;
    private int consecutiveDegradationCount = 0;
    private int consecutiveDropCount = 0;

    private long lastTrafficRxBytes = 0;
    private long lastTrafficTxBytes = 0;
    private long lastTrafficTimestampMs = 0;
    private volatile long connectedSessionStartMs = 0L;
    private volatile long connectAttemptStartMs = 0L;
    private volatile boolean pendingPredictiveFeedback = false;
    private volatile long pendingPredictiveFeedbackMs = 0L;
    private volatile long lastKeepAliveRxBytes = 0L;
    private volatile long lastKeepAlivePingMs = 0L;
    private final Map<String, Long> lastCommunityReportMs = new ConcurrentHashMap<>();

    private int mobilePoolCursor = 0;
    private volatile boolean lastWasCellular = false;
    private long lastNetworkHandoverMs = 0;
    private ConnectivityManager.NetworkCallback networkCallback = null;
    private ConnectivityManager.NetworkCallback defaultNetworkCallback = null;

    public static AutoSwitchEngine getInstance(Context context) {
        if (instance == null) {
            synchronized (AutoSwitchEngine.class) {
                if (instance == null) {
                    instance = new AutoSwitchEngine(context.getApplicationContext());
                }
            }
        }
        return instance;
    }

    private AutoSwitchEngine(Context context) {
        this.appContext = context;
        HandlerThread retryThread = new HandlerThread("GoblinPersistentRetry", Process.THREAD_PRIORITY_BACKGROUND);
        retryThread.setDaemon(true);
        retryThread.start();
        this.retryHandler = new Handler(retryThread.getLooper());
        loadInitialCandidates();
        registerNetworkListener();
        initPredictiveRoutingNode();
    }

    private void initPredictiveRoutingNode() {
        try {
            NodeRegistry.getInstance(appContext);
            PredictiveRoutingNode prNode = PredictiveRoutingNode.getInstance();
            prNode.init(appContext);
            prNode.setSwitchDelegate(new SwitchExecutor.SwitchDelegate() {
                @Override
                public void onPreWarmStandby(DegradationPredictor.PredictionResult prediction, QualitySnapshot snapshot) {
                    triggerImmediateBenchmark();
                }

                @Override
                public boolean onRequestPreemptiveSwitch(DegradationPredictor.PredictionResult prediction, QualitySnapshot snapshot) {
                    pendingPredictiveFeedback = true;
                    pendingPredictiveFeedbackMs = SystemClock.elapsedRealtime();
                    triggerAutoSwitch("Предиктивная маршрутизация: " + (prediction != null ? prediction.reason : "DEGRADATION"));
                    return true;
                }

                @Override
                public boolean isStandbyReady() {
                    boolean cellular = WhitelistPoolManager.isRunningOnCellular(appContext);
                    if (cellular) {
                        return !verifiedCellularQueue.isEmpty() || !standbyPool.isEmpty();
                    }
                    return !verifiedWifiQueue.isEmpty() || !standbyPool.isEmpty();
                }
            });
        } catch (Throwable t) {
            AppLogger.w(TAG, "PredictiveRoutingNode init notice: " + t.getMessage());
        }
    }

    public void recordServerFailure(String serverKey) {
        if (serverKey == null || serverKey.trim().isEmpty()) return;
        int count = 1;
        Integer prev = serverFailureCounts.get(serverKey);
        if (prev != null) count = prev + 1;
        serverFailureCounts.put(serverKey, count);

        boolean isProven = MobileProvenConfigStorage.getInstance(appContext).isProven(serverKey);
        long duration;
        if (isProven) {
            // Proven cellular nodes get significantly shorter cooldown (20s on fail #1)
            duration = (count == 1) ? 20_000L : ((count == 2) ? 60_000L : 180_000L);
        } else {
            duration = FAILED_SERVER_COOLDOWN_MS;
            if (count == 2) duration = 600000L; // 10 min
            else if (count >= 3) duration = 1800000L; // 30 min
        }

        failedServerCooldowns.put(serverKey, SystemClock.elapsedRealtime() + duration);
        ServerPenaltyManager.getInstance(appContext).recordFailure(serverKey);
        AppLogger.i(TAG, "Node penalty: " + serverKey + " failure #" + count + ", cooldown=" + (duration / 1000) + "s (isProven=" + isProven + ")");
    }

    public boolean isServerInCooldown(String serverKey) {
        if (serverKey == null || serverKey.trim().isEmpty()) return false;
        if (ServerPenaltyManager.getInstance(appContext).isPenalized(serverKey)) {
            return true;
        }
        Long expireAt = failedServerCooldowns.get(serverKey);
        if (expireAt == null) return false;
        if (SystemClock.elapsedRealtime() < expireAt) {
            return true;
        }
        failedServerCooldowns.remove(serverKey);
        return false;
    }

    private void recordSwitchedServer(String serverKey) {
        if (serverKey == null) return;
        synchronized (recentSwitchedServerKeys) {
            recentSwitchedServerKeys.remove(serverKey);
            recentSwitchedServerKeys.add(0, serverKey);
            while (recentSwitchedServerKeys.size() > MAX_RECENT_HISTORY) {
                recentSwitchedServerKeys.remove(recentSwitchedServerKeys.size() - 1);
            }
        }
    }

    private boolean isRecentlySwitched(String serverKey) {
        if (serverKey == null) return false;
        synchronized (recentSwitchedServerKeys) {
            return recentSwitchedServerKeys.contains(serverKey);
        }
    }

    private VpnServer pickNextEligibleCandidate(VpnServer failedServer) {
        boolean isCellular = WhitelistPoolManager.isRunningOnCellular(appContext);
        List<VpnServer> pool = null;
        if (isCellular) {
            pool = WhitelistPoolManager.getInstance(appContext).getMobileBypassServerPool(appContext);
        } else {
            try {
                List<VpnServer> commTop = CommunityPoolManager.getInstance(appContext).getTopCommunityServers();
                if (commTop != null && !commTop.isEmpty()) {
                    pool = new ArrayList<>(commTop);
                }
            } catch (Throwable ignored) {}
        }
        if (pool == null || pool.isEmpty()) {
            pool = candidateServers;
        }
        if (pool == null || pool.isEmpty()) {
            return null;
        }

        String failedKey = failedServer != null ? failedServer.getServerKey() : "";

        // First pass: not in cooldown, not dead, not recently switched, not in sessionHandshakeFailedKeys
        VpnServer bestPass1 = null;
        for (VpnServer s : pool) {
            if (s == null) continue;
            if (isCellular && ("193.233.199.233".equals(s.getHost()) || !WhitelistPoolManager.getInstance(appContext).isWhitelistedForMobile(s.getHost()))) continue;
            String key = s.getServerKey();
            if (key.equalsIgnoreCase(failedKey)) continue;
            if (MainActivity.isKnownDeadHost(s.getHost())) continue;
            if (sessionHandshakeFailedKeys.contains(key.toLowerCase(Locale.ROOT))) continue;
            if (isServerInCooldown(key)) continue;
            if (isRecentlySwitched(key)) continue;

            if (s.getPingMs() > 0 && s.isAlive()) {
                if (bestPass1 == null || bestPass1.getPingMs() <= 0 || s.getPingMs() < bestPass1.getPingMs()) {
                    bestPass1 = s;
                }
            } else if (bestPass1 == null) {
                bestPass1 = s;
            }
        }
        if (bestPass1 != null) {
            AppLogger.i(TAG, "pickNextEligibleCandidate (Pass 1) -> " + bestPass1.getDisplayName()
                    + " [" + bestPass1.getHost() + ":" + bestPass1.getPort() + "] (SNI=" + bestPass1.getSni()
                    + ", Tier=" + bestPass1.getMobileTier() + ", ping=" + bestPass1.getPingMs() + "ms)");
            return bestPass1;
        }

        // Second pass: not in cooldown, not in sessionHandshakeFailedKeys, ignoring recent switch history
        for (VpnServer s : pool) {
            if (s == null) continue;
            if (isCellular && ("193.233.199.233".equals(s.getHost()) || !WhitelistPoolManager.getInstance(appContext).isWhitelistedForMobile(s.getHost()))) continue;
            String key = s.getServerKey();
            if (key.equalsIgnoreCase(failedKey)) continue;
            if (MainActivity.isKnownDeadHost(s.getHost())) continue;
            if (sessionHandshakeFailedKeys.contains(key.toLowerCase(Locale.ROOT))) continue;
            if (isServerInCooldown(key)) continue;
            AppLogger.i(TAG, "pickNextEligibleCandidate (Pass 2) -> " + s.getDisplayName()
                    + " [" + s.getHost() + ":" + s.getPort() + "] (SNI=" + s.getSni() + ", Tier=" + s.getMobileTier() + ")");
            return s;
        }

        // Third pass: not matching failed server, not in sessionHandshakeFailedKeys
        for (VpnServer s : pool) {
            if (s == null) continue;
            if (isCellular && ("193.233.199.233".equals(s.getHost()) || !WhitelistPoolManager.getInstance(appContext).isWhitelistedForMobile(s.getHost()))) continue;
            String key = s.getServerKey();
            if (key.equalsIgnoreCase(failedKey)) continue;
            if (MainActivity.isKnownDeadHost(s.getHost())) continue;
            if (sessionHandshakeFailedKeys.contains(key.toLowerCase(Locale.ROOT))) continue;
            AppLogger.i(TAG, "pickNextEligibleCandidate (Pass 3) -> " + s.getDisplayName()
                    + " [" + s.getHost() + ":" + s.getPort() + "] (SNI=" + s.getSni() + ", Tier=" + s.getMobileTier() + ")");
            return s;
        }

        // Extra fallback on cellular: untried emergency reserve servers (even outside strict CIDR list)
        if (isCellular) {
            try {
                List<VpnServer> emergency = EmergencyConfigStorage.loadEmergencyReserve(appContext);
                if (emergency != null) {
                    for (VpnServer s : emergency) {
                        if (s == null || s.getHost() == null || "193.233.199.233".equals(s.getHost())) continue;
                        if (WhitelistPoolManager.isBlockedMobileHost(s.getHost()) || WhitelistPoolManager.isBlockedMobileSni(s.getSni())) continue;
                        String key = s.getServerKey();
                        if (key.equalsIgnoreCase(failedKey) || MainActivity.isKnownDeadHost(s.getHost())) continue;
                        if (sessionHandshakeFailedKeys.contains(key.toLowerCase(Locale.ROOT))) continue;
                        AppLogger.i(TAG, "pickNextEligibleCandidate (Emergency Fallback) -> " + s.getDisplayName()
                                + " [" + s.getHost() + ":" + s.getPort() + "] (SNI=" + s.getSni() + ")");
                        return s;
                    }
                }
            } catch (Throwable ignored) {}
        }

        // Fourth pass: all candidates in pool have been tried this session. Reset session exclusions to restart fresh rotation!
        AppLogger.i(TAG, "⚡ All candidates in pool were tried this session. Resetting session history to restart fresh full-cycle rotation.");
        sessionHandshakeFailedKeys.clear();
        failedServerCooldowns.clear();
        for (VpnServer s : pool) {
            if (s == null) continue;
            if (isCellular && ("193.233.199.233".equals(s.getHost()) || !WhitelistPoolManager.getInstance(appContext).isWhitelistedForMobile(s.getHost()))) continue;
            String key = s.getServerKey();
            if (key.equalsIgnoreCase(failedKey)) continue;
            if (MainActivity.isKnownDeadHost(s.getHost())) continue;
            AppLogger.i(TAG, "pickNextEligibleCandidate (Restart Cycle) -> " + s.getDisplayName()
                    + " [" + s.getHost() + ":" + s.getPort() + "] (SNI=" + s.getSni() + ", Tier=" + s.getMobileTier() + ")");
            return s;
        }
        return null;
    }

    /**
     * Вызывается службой GoblinVpnService при неудаче первичного рукопожатия
     * (Initial Handshake Watchdog: 0 байт трафика или таймаут за 3.5 секунды).
     * Моментально выполняет авто-переход на следующий лучший узел без ожидания кулдауна.
     */
    /**
     * Вызывается службой GoblinVpnService при успешном подтверждении первичного рукопожатия.
     * Сбрасывает счетчики сбоев и историю неудавшихся попыток текущей сессии.
     */
    public synchronized void notifyHandshakeSucceeded(VpnServer server) {
        cancelPendingConnectRetry();
        connectRetryRound.set(0);
        cellularWaveCursor.set(0);
        initialFailoverAttempts.set(0);
        waveSweepsInConnectCycle.set(0);
        emergencySweepRetries.set(0);
        sessionHandshakeFailedKeys.clear();
        sessionWaveFailedKeys.clear();
        currentConnectedServer = server;
        if (server != null) {
            boolean cellular = WhitelistPoolManager.isRunningOnCellular(appContext);
            long hsMs = connectAttemptStartMs > 0L ? Math.max(100L, SystemClock.elapsedRealtime() - connectAttemptStartMs) : 600L;
            CellularConfigScorer.recordHandshakeAttempt(appContext, cfgId(server), cellular, true, hsMs);
            connectAttemptStartMs = 0L;
        }
        AppLogger.i(TAG, "✅ AutoSwitchEngine: Handshake verified on "
                + (server != null ? server.getDisplayName() : "node") + ". Failover attempts reset.");
    }

    /**
     * User-initiated connection: clears previous temporary failure states, session exclusions,
     * and server penalties so fresh connection attempt is never starved.
     */
    public interface WaveProgressListener {
        void onWaveProgress(int waveIndex, int totalWaves, int batchSize);
    }

    public interface ServerSelectCallback {
        void onServerSelected(VpnServer server);
    }

    private void cancelPendingConnectRetry() {
        pausedRetryWaitingForConditions = false;
        synchronized (retryScheduleLock) {
            if (pendingRetryRunnable != null) {
                retryHandler.removeCallbacks(pendingRetryRunnable);
                pendingRetryRunnable = null;
            }
        }
    }

    private boolean hasPendingConnectRetry() {
        synchronized (retryScheduleLock) {
            return pendingRetryRunnable != null;
        }
    }

    public boolean hasActivePersistentRetry() {
        return hasPendingConnectRetry() || pausedRetryWaitingForConditions;
    }

    public void onScreenOn() {
        resumePausedPersistentRetryIfReady();
    }

    private boolean hasPhysicalInternetCapability(Context ctx) {
        if (ctx == null) return false;
        try {
            ConnectivityManager cm = (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return false;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                Network[] networks = cm.getAllNetworks();
                if (networks != null) {
                    for (Network net : networks) {
                        if (net == null) continue;
                        NetworkCapabilities caps = cm.getNetworkCapabilities(net);
                        if (caps == null || caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue;
                        if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                                && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED)) {
                            return true;
                        }
                    }
                }
                return false;
            }
            NetworkInfo activeInfo = cm.getActiveNetworkInfo();
            return activeInfo != null && activeInfo.isConnected();
        } catch (Throwable ignored) {
            return false;
        }
    }

    private void resumePausedPersistentRetryIfReady() {
        if (GoblinVpnService.isExplicitUserDisconnect) {
            cancelPendingConnectRetry();
            connectRetryRound.set(0);
            return;
        }
        if (!pausedRetryWaitingForConditions) {
            return;
        }
        if (!isScreenOn() || !hasPhysicalInternetCapability(appContext)) {
            return;
        }
        pausedRetryWaitingForConditions = false;
        final int round = Math.max(1, connectRetryRound.get());
        if (round > MAX_PERSISTENT_RETRY_ROUNDS) {
            return;
        }
        final boolean cellularNow = WhitelistPoolManager.isRunningOnCellular(appContext);
        AppLogger.i(TAG, "⚡ Conditions restored (screenOn & internet available); resuming persistent retry round #" + round + " immediately.");
        GoblinVpnService.setConnectionStageHint("Поиск рабочего узла (раунд " + round + "/" + MAX_PERSISTENT_RETRY_ROUNDS + ")…");
        scheduleNextConnectRoundWithDelay(round, cellularNow, 150L);
    }

    private void clearTransientRetryState(int round) {
        synchronized (recentSwitchedServerKeys) {
            recentSwitchedServerKeys.clear();
        }
        failedServerCooldowns.clear();
        serverFailureCounts.clear();
        try {
            ServerPenaltyManager spm = ServerPenaltyManager.getInstance(appContext);
            if (round >= 2) {
                spm.resetAll();
            } else {
                spm.pruneExpiredAndDecay();
            }
        } catch (Throwable ignored) {}
    }

    private void ensureEmergencyReserveInCandidateMix() {
        try {
            List<VpnServer> reserve = EmergencyConfigStorage.loadEmergencyReserve(appContext);
            if (reserve == null || reserve.isEmpty()) return;
            Set<String> existingKeys = new HashSet<>();
            for (VpnServer cs : candidateServers) {
                if (cs != null && cs.getServerKey() != null) {
                    existingKeys.add(cs.getServerKey().toLowerCase(Locale.ROOT));
                }
            }
            for (VpnServer rs : reserve) {
                if (rs != null && rs.getHost() != null && !rs.getHost().trim().isEmpty()) {
                    String k = rs.getServerKey().toLowerCase(Locale.ROOT);
                    if (existingKeys.add(k)) {
                        candidateServers.add(rs);
                    }
                }
            }
        } catch (Throwable ignored) {}
    }

    private void triggerPersistentRetryRound(final VpnServer failedServer, final boolean isCellular) {
        if (GoblinVpnService.isExplicitUserDisconnect) {
            cancelPendingConnectRetry();
            connectRetryRound.set(0);
            return;
        }
        final NetworkPreferences prefs = NetworkPreferences.getInstance(appContext);
        if (!prefs.isAutoServerMode() && !prefs.isAutoSwitchServerEnabled()) {
            GoblinVpnService.onPinnedConnectionFailed(failedServer,
                    "Сервер " + (failedServer != null ? failedServer.getDisplayName() : "") + " не отвечает (автопереключение выключено)");
            return;
        }
        if (hasActivePersistentRetry()) {
            AppLogger.d(TAG, "Persistent retry round already scheduled; skipping duplicate trigger.");
            return;
        }

        final int round = connectRetryRound.incrementAndGet();
        if (round > MAX_PERSISTENT_RETRY_ROUNDS) {
            AppLogger.w(TAG, "🛑 Persistent retry reached cap of " + MAX_PERSISTENT_RETRY_ROUNDS + " rounds; stopping.");
            cancelPendingConnectRetry();
            connectRetryRound.set(0);
            GoblinVpnService.onPinnedConnectionFailed(failedServer,
                    "Не удалось найти рабочий узел после " + MAX_PERSISTENT_RETRY_ROUNDS + " попыток");
            return;
        }

        initialFailoverAttempts.set(0);
        waveSweepsInConnectCycle.set(0);
        emergencySweepRetries.set(0);
        clearTransientRetryState(round);

        if (isCellular) {
            try {
                WhitelistPoolManager.getInstance(appContext).triggerEmergencyRefresh();
            } catch (Throwable ignored) {}
        } else {
            refreshWifiSubscriptionCandidatesAsync();
            try {
                CommunityPoolManager.getInstance(appContext).fetchTopServersAsync(null);
            } catch (Throwable ignored) {}
        }
        ensureEmergencyReserveInCandidateMix();

        GoblinVpnService.setConnectionStageHint("Поиск рабочего узла (раунд " + round + "/" + MAX_PERSISTENT_RETRY_ROUNDS + ")…");
        scheduleNextConnectRound(round, isCellular);
    }

    private void scheduleNextConnectRound(final int round, final boolean isCellular) {
        if (GoblinVpnService.isExplicitUserDisconnect) {
            cancelPendingConnectRetry();
            connectRetryRound.set(0);
            return;
        }
        if (!isScreenOn() || !hasPhysicalInternetCapability(appContext)) {
            pausedRetryWaitingForConditions = true;
            pausedRetryIsCellular = isCellular;
            GoblinVpnService.setConnectionStageHint(!hasPhysicalInternetCapability(appContext)
                    ? "Ожидание подключения к сети…"
                    : "Поиск рабочего узла…");
            AppLogger.i(TAG, "⏸️ [Persistent Retry #" + round + "] Paused waiting for screen-on & NET_CAPABILITY_INTERNET.");
            return;
        }
        long baseMs = PERSISTENT_RETRY_BACKOFF_MS[Math.min(Math.max(0, round - 1), PERSISTENT_RETRY_BACKOFF_MS.length - 1)];
        long jitterMs = ThreadLocalRandom.current().nextLong(500L);
        scheduleNextConnectRoundWithDelay(round, isCellular, baseMs + jitterMs);
    }

    private void scheduleNextConnectRoundWithDelay(final int round, final boolean isCellular, final long delayMs) {
        if (GoblinVpnService.isExplicitUserDisconnect) {
            cancelPendingConnectRetry();
            connectRetryRound.set(0);
            return;
        }

        final Runnable retryTask = new Runnable() {
            @Override
            public void run() {
                synchronized (retryScheduleLock) {
                    if (pendingRetryRunnable != this) {
                        return;
                    }
                    pendingRetryRunnable = null;
                }
                if (GoblinVpnService.isExplicitUserDisconnect) {
                    connectRetryRound.set(0);
                    return;
                }
                if (!isScreenOn() || !hasPhysicalInternetCapability(appContext)) {
                    pausedRetryWaitingForConditions = true;
                    pausedRetryIsCellular = isCellular;
                    GoblinVpnService.setConnectionStageHint(!hasPhysicalInternetCapability(appContext)
                            ? "Ожидание подключения к сети…"
                            : "Поиск рабочего узла…");
                    AppLogger.i(TAG, "⏸️ [Persistent Retry #" + round + "] Paused on wake because screen is off or no internet capability.");
                    return;
                }
                final NetworkPreferences prefs = NetworkPreferences.getInstance(appContext);
                if (!prefs.isAutoServerMode() && !prefs.isAutoSwitchServerEnabled()) {
                    return;
                }
                boolean cellularNow = WhitelistPoolManager.isRunningOnCellular(appContext);
                AppLogger.i(TAG, "🔄 [Persistent Retry #" + round + "/" + MAX_PERSISTENT_RETRY_ROUNDS + "] Launching fresh "
                        + (cellularNow ? "cellular wave" : "Wi-Fi fast-race") + " reconnect round (cursor=" + cellularWaveCursor.get() + ")...");
                if (cellularNow) {
                    seamlessConnectToWaveSearch("Поиск рабочего узла (раунд " + round + ")");
                } else {
                    selectWifiServerFast(new ServerSelectCallback() {
                        @Override
                        public void onServerSelected(VpnServer selected) {
                            if (GoblinVpnService.isExplicitUserDisconnect) return;
                            if (selected != null) {
                                AppLogger.i(TAG, "⚡ [Persistent Retry #" + round + "] Wi-Fi fast-race selected "
                                        + selected.getDisplayName() + " [" + selected.getHost() + "]");
                                seamlessConnectToServer(selected, "Поиск рабочего узла Wi-Fi (раунд " + round + ")");
                            } else {
                                AppLogger.w(TAG, "⚠️ [Persistent Retry #" + round + "] Wi-Fi fast-race yielded null; scheduling next round...");
                                triggerPersistentRetryRound(null, false);
                            }
                        }
                    });
                }
            }
        };

        synchronized (retryScheduleLock) {
            if (pendingRetryRunnable != null) {
                retryHandler.removeCallbacks(pendingRetryRunnable);
            }
            pendingRetryRunnable = retryTask;
            retryHandler.postDelayed(retryTask, delayMs);
        }
        AppLogger.i(TAG, "⏳ [Persistent Retry #" + round + "/" + MAX_PERSISTENT_RETRY_ROUNDS + "] Scheduled next "
                + (isCellular ? "cellular" : "Wi-Fi") + " reconnect round in " + delayMs + "ms.");
    }

    public synchronized void clearServerCooldownAndPenalty(String serverKey) {
        if (serverKey == null || serverKey.trim().isEmpty()) return;
        failedServerCooldowns.remove(serverKey);
        serverFailureCounts.remove(serverKey);
        String keyLower = serverKey.toLowerCase(Locale.ROOT);
        sessionHandshakeFailedKeys.remove(keyLower);
        sessionWaveFailedKeys.remove(keyLower);
        try {
            ServerPenaltyManager.getInstance(appContext).clearServerPenalty(serverKey);
        } catch (Throwable ignored) {}
    }

    public synchronized void notifyUserInitiatedConnect() {
        cancelPendingConnectRetry();
        connectRetryRound.set(0);
        cellularWaveCursor.set(0);
        initialFailoverAttempts.set(0);
        waveSweepsInConnectCycle.set(0);
        emergencySweepRetries.set(0);
        sessionHandshakeFailedKeys.clear();
        sessionWaveFailedKeys.clear();
        recentSwitchedServerKeys.clear();
        long now = SystemClock.elapsedRealtime();
        if ((now - verifiedQueueTimestampMs) > STANDBY_FRESHNESS_TTL_MS) {
            verifiedCellularQueue.clear();
        }
        if ((now - verifiedWifiQueueTimestampMs) > STANDBY_FRESHNESS_TTL_MS) {
            verifiedWifiQueue.clear();
        }
        if ((now - standbyPoolTimestampMs) > STANDBY_FRESHNESS_TTL_MS) {
            standbyPool.clear();
        }
        boolean isCellular = WhitelistPoolManager.isRunningOnCellular(appContext);
        if (!isCellular) {
            failedServerCooldowns.clear();
            serverFailureCounts.clear();
            try {
                ServerPenaltyManager.getInstance(appContext).resetAll();
            } catch (Throwable ignored) {}
        } else {
            WhitelistPoolManager wpm = WhitelistPoolManager.getInstance(appContext);
            java.util.Iterator<Map.Entry<String, Long>> it = failedServerCooldowns.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<String, Long> entry = it.next();
                String key = entry.getKey();
                String hostOnly = key;
                int colonIdx = key.lastIndexOf(':');
                if (colonIdx > 0) {
                    hostOnly = key.substring(0, colonIdx);
                }
                long rem = entry.getValue() - now;
                if (rem <= 0L || !wpm.isWhitelistedForMobile(hostOnly)) {
                    it.remove();
                    serverFailureCounts.remove(key);
                    try {
                        ServerPenaltyManager.getInstance(appContext).clearServerPenalty(key);
                    } catch (Throwable ignored) {}
                } else {
                    entry.setValue(now + Math.max(15_000L, rem / 2L));
                }
            }
            try {
                ServerPenaltyManager.getInstance(appContext).pruneExpiredAndDecay();
            } catch (Throwable ignored) {}
        }
        AppLogger.i(TAG, "⚡ User initiated connect: reset failover counters/queue and cleared stale penalties (cellular=" + isCellular + ").");
    }

    /**
     * Checks whether a verified working server is already queued from an earlier 5-server wave.
     * Non-blocking; returns null if wave discovery should run.
     */
    /**
     * Pops and returns the next pre-verified Wi-Fi node if fresh (< STANDBY_FRESHNESS_TTL_MS)
     * and neither cooled down nor penalized.
     */
    public VpnServer popVerifiedWifiServer() {
        if ((SystemClock.elapsedRealtime() - verifiedWifiQueueTimestampMs) > STANDBY_FRESHNESS_TTL_MS) {
            verifiedWifiQueue.clear();
            return null;
        }
        VpnServer s;
        while ((s = verifiedWifiQueue.poll()) != null) {
            if (s.getHost() == null) continue;
            String k = s.getServerKey().toLowerCase(Locale.ROOT);
            if (sessionHandshakeFailedKeys.contains(k)
                    || MainActivity.isKnownDeadHost(s.getHost())
                    || isServerInCooldown(s.getServerKey())
                    || ServerPenaltyManager.getInstance(appContext).isPenalized(s.getServerKey())) {
                continue;
            }
            AppLogger.i(TAG, "⚡ [Wi-Fi Queue] Instant pre-verified node: " + s.getDisplayName()
                    + " [" + s.getHost() + ":" + s.getPort() + "] (ping=" + s.getPingMs() + "ms)");
            return s;
        }
        return null;
    }

    private void addUniqueWifiCandidate(VpnServer s, List<VpnServer> dest, Set<String> seenKeys) {
        if (s == null || s.getHost() == null || s.getHost().trim().isEmpty()) return;
        if (MainActivity.isKnownDeadHost(s.getHost())) return;
        String keyLower = s.getServerKey().toLowerCase(Locale.ROOT);
        if (sessionHandshakeFailedKeys.contains(keyLower)) return;
        if (seenKeys.add(keyLower)) {
            dest.add(s);
        }
    }

    private void refreshWifiSubscriptionCandidatesIfNeeded() {
        int healthyForeignCount = 0;
        for (VpnServer cs : candidateServers) {
            if (cs == null || cs.getHost() == null || cs.getHost().trim().isEmpty()) continue;
            if (MainActivity.isKnownDeadHost(cs.getHost())) continue;
            String keyLower = cs.getServerKey().toLowerCase(Locale.ROOT);
            if (sessionHandshakeFailedKeys.contains(keyLower)) continue;
            if (isServerInCooldown(cs.getServerKey()) || ServerPenaltyManager.getInstance(appContext).isPenalized(cs.getServerKey())) {
                continue;
            }
            if (isCloudflareTrap(cs)) continue;
            if (cs.isForeign()) {
                healthyForeignCount++;
            }
        }
        long nowMs = SystemClock.elapsedRealtime();
        boolean needsRefresh = (lastWifiSubRefreshMs == 0L || healthyForeignCount < 3)
                && (lastWifiSubAttemptMs == 0L || (nowMs - lastWifiSubAttemptMs) > 30_000L);
        if (!needsRefresh || Looper.myLooper() == Looper.getMainLooper()) {
            return;
        }
        synchronized (wifiSubRefreshLock) {
            long lockedNow = SystemClock.elapsedRealtime();
            boolean stillNeeds = (lastWifiSubRefreshMs == 0L || healthyForeignCount < 3)
                    && (lastWifiSubAttemptMs == 0L || (lockedNow - lastWifiSubAttemptMs) > 30_000L);
            if (!stillNeeds) {
                return;
            }
            lastWifiSubAttemptMs = lockedNow;
            try {
                List<VpnServer> fresh = VpnSubscriptionClient.fetchServersSync();
                List<VpnServer> merged = new ArrayList<>();
                Set<String> seenKeys = new HashSet<>();
                if (fresh != null && !fresh.isEmpty()) {
                    for (VpnServer fs : fresh) {
                        if (fs != null && fs.getHost() != null && !fs.getHost().trim().isEmpty()) {
                            String k = fs.getServerKey().toLowerCase(Locale.ROOT);
                            if (seenKeys.add(k)) {
                                merged.add(fs);
                            }
                        }
                    }
                    lastWifiSubRefreshMs = SystemClock.elapsedRealtime();
                    AppLogger.i(TAG, "⚡ [Wi-Fi Pool] Refreshed " + merged.size() + " official subscription nodes.");
                }
                List<String> vaultSeeds = GoblinSecurityVault.getBuiltinEmergencySeeds();
                if (vaultSeeds != null) {
                    for (String seedUri : vaultSeeds) {
                        VpnServer vs = VpnSubscriptionClient.parseVlessLine(seedUri);
                        if (vs != null && vs.getHost() != null && !vs.getHost().trim().isEmpty()) {
                            String k = vs.getServerKey().toLowerCase(Locale.ROOT);
                            if (seenKeys.add(k)) {
                                merged.add(vs);
                            }
                        }
                    }
                }
                for (VpnServer existing : candidateServers) {
                    if (existing != null && existing.getHost() != null && !existing.getHost().trim().isEmpty()) {
                        String k = existing.getServerKey().toLowerCase(Locale.ROOT);
                        if (seenKeys.add(k)) {
                            merged.add(existing);
                        }
                    }
                }
                if (!merged.isEmpty()) {
                    candidateServers.clear();
                    candidateServers.addAll(merged);
                }
            } catch (Throwable t) {
                Log.w(TAG, "refreshWifiSubscriptionCandidatesIfNeeded failed: " + t.getMessage());
            }
        }
    }

    private void refreshWifiSubscriptionCandidatesAsync() {
        long nowMs = SystemClock.elapsedRealtime();
        if (lastWifiSubAttemptMs != 0L && (nowMs - lastWifiSubAttemptMs) <= 30_000L) {
            return;
        }
        scheduler.execute(new Runnable() {
            @Override
            public void run() {
                refreshWifiSubscriptionCandidatesIfNeeded();
            }
        });
    }

    private List<VpnServer> assembleWifiCandidateOrder(boolean includeMobileFallbackTail) {
        return assembleWifiCandidateOrder(includeMobileFallbackTail, true);
    }

    private List<VpnServer> assembleWifiCandidateOrder(boolean includeMobileFallbackTail, boolean allowBlockingRefresh) {
        if (allowBlockingRefresh) {
            refreshWifiSubscriptionCandidatesIfNeeded();
        }

        List<VpnServer> allRaw = new ArrayList<>();
        Set<String> seen = new HashSet<>();

        // 1. Official subscription / direct Wi-Fi candidateServers (fresh EU/Reality nodes at the top)
        if (candidateServers != null) {
            for (VpnServer cs : candidateServers) addUniqueWifiCandidate(cs, allRaw, seen);
        }

        // 2. Built-in GoblinSecurityVault seeds
        try {
            List<String> seeds = GoblinSecurityVault.getBuiltinEmergencySeeds();
            if (seeds != null) {
                for (String seedUri : seeds) {
                    VpnServer vs = VpnSubscriptionClient.parseVlessLine(seedUri);
                    if (vs != null) addUniqueWifiCandidate(vs, allRaw, seen);
                }
            }
        } catch (Throwable ignored) {}

        // 3. Proven Wi-Fi servers on this device
        try {
            List<VpnServer> provenWifi = MobileProvenConfigStorage.getInstance(appContext).getProvenWifiServers();
            if (provenWifi != null) {
                for (VpnServer ps : provenWifi) addUniqueWifiCandidate(ps, allRaw, seen);
            }
        } catch (Throwable ignored) {}

        // 4. Fresh standbyPool
        try {
            List<VpnServer> warm = getStandbyPool();
            if (warm != null) {
                for (VpnServer ws : warm) addUniqueWifiCandidate(ws, allRaw, seen);
            }
        } catch (Throwable ignored) {}

        // 5. Community top nodes
        try {
            List<VpnServer> comm = CommunityPoolManager.getInstance(appContext).getTopCommunityServers();
            if (comm != null) {
                for (VpnServer cs : comm) addUniqueWifiCandidate(cs, allRaw, seen);
            }
        } catch (Throwable ignored) {}

        // 5b. EmergencyConfigStorage reserve nodes
        try {
            List<VpnServer> emergency = EmergencyConfigStorage.loadEmergencyReserve(appContext);
            if (emergency != null) {
                for (VpnServer es : emergency) addUniqueWifiCandidate(es, allRaw, seen);
            }
        } catch (Throwable ignored) {}

        // 6. Mobile bypass pool only as trailing fallback if Wi-Fi pool has < 12 nodes
        if (allRaw.size() < 12 && (includeMobileFallbackTail || allRaw.isEmpty())) {
            try {
                List<VpnServer> mobileFallback = WhitelistPoolManager.getInstance(appContext).getMobileBypassServerPool(appContext);
                if (mobileFallback != null) {
                    for (VpnServer ms : mobileFallback) addUniqueWifiCandidate(ms, allRaw, seen);
                }
            } catch (Throwable ignored) {}
        }

        List<VpnServer> preferred = new ArrayList<>(allRaw.size());
        List<VpnServer> demoted = new ArrayList<>();
        List<VpnServer> penalizedTail = new ArrayList<>();
        for (VpnServer s : allRaw) {
            if (isServerInCooldown(s.getServerKey()) || ServerPenaltyManager.getInstance(appContext).isPenalized(s.getServerKey())) {
                penalizedTail.add(s);
            } else if (isCloudflareTrap(s) || isDemotedCellularProtocol(s)) {
                demoted.add(s);
            } else {
                preferred.add(s);
            }
        }
        List<VpnServer> diversified = roundRobinBySubnet24(preferred);
        diversified.addAll(roundRobinBySubnet24(demoted));
        diversified.addAll(roundRobinBySubnet24(penalizedTail));
        if (NodeRegistry.isNodeEnabled(NodeId.PREDICTIVE_ROUTING)) {
            diversified = CellularConfigScorer.rankCandidates(appContext, diversified, false);
        }
        return diversified;
    }

    private static boolean isPreferredWifiNode(VpnServer s, MobileProvenConfigStorage provenStorage) {
        if (s == null || isCloudflareTrap(s)) {
            return false;
        }
        String key = s.getServerKey();
        if (VpnSubscriptionClient.isFromRuPrimarySub(key)) {
            return true;
        }
        return provenStorage != null && provenStorage.isProvenWifi(key);
    }

    private static VpnServer pickBestWifiFallback(List<VpnServer> list, MobileProvenConfigStorage provenStorage) {
        if (list == null || list.isEmpty()) {
            return null;
        }
        for (VpnServer s : list) {
            if (isPreferredWifiNode(s, provenStorage)) {
                return s;
            }
        }
        for (VpnServer s : list) {
            if (s != null && !isCloudflareTrap(s)) {
                return s;
            }
        }
        return list.get(0);
    }

    /**
     * Nearly instant Wi-Fi fast race:
     * 1) Returns a fresh pre-warmed node from verifiedWifiQueue immediately (0ms) if available.
     * 2) Otherwise races top 48 Wi-Fi candidates with TCP preflight (950ms) -> top 8 TCP-alive
     *    (prioritizing vpn.llazyrin.ru / Proven / non-Cloudflare-trap nodes) through Xray HTTP 204
     *    benchmarkBatchSync (2400ms, skipTcpPreflight=true), with optional cancelToken abort.
     * 3) Queues #2/#3 survivors into verifiedWifiQueue + standbyPool and returns winner via callback.
     */
    public void selectWifiServerFast(final ServerSelectCallback callback) {
        selectWifiServerFast(callback, null);
    }

    public void selectWifiServerFast(final ServerSelectCallback callback, final AtomicBoolean cancelToken) {
        if (callback == null) return;
        if ((cancelToken != null && cancelToken.get()) || GoblinVpnService.isExplicitUserDisconnect) {
            callback.onServerSelected(null);
            return;
        }
        VpnServer cached = popVerifiedWifiServer();
        if (cached != null) {
            callback.onServerSelected(cached);
            return;
        }
        benchmarkWorkerPool.execute(new Runnable() {
            @Override
            public void run() {
                VpnServer winner = null;
                try {
                    if ((cancelToken != null && cancelToken.get()) || GoblinVpnService.isExplicitUserDisconnect) {
                        callback.onServerSelected(null);
                        return;
                    }
                    List<VpnServer> candidates = assembleWifiCandidateOrder(true, false);
                    if (candidates.size() >= 8) {
                        refreshWifiSubscriptionCandidatesAsync();
                    } else if ((cancelToken == null || !cancelToken.get()) && !GoblinVpnService.isExplicitUserDisconnect) {
                        refreshWifiSubscriptionCandidatesIfNeeded();
                        candidates = assembleWifiCandidateOrder(true, false);
                    }
                    if (candidates.isEmpty() || (cancelToken != null && cancelToken.get()) || GoblinVpnService.isExplicitUserDisconnect) {
                        callback.onServerSelected(null);
                        return;
                    }

                    MobileProvenConfigStorage provenStorage = null;
                    try {
                        provenStorage = MobileProvenConfigStorage.getInstance(appContext);
                    } catch (Throwable ignored) {}

                    int tcpLimit = Math.min(candidates.size(), 48);
                    List<VpnServer> top48 = new ArrayList<>(candidates.subList(0, tcpLimit));
                    List<VpnServer> tcpAlive = ServerPinger.preflightTcpBatch(top48, 950, cancelToken);

                    if ((cancelToken != null && cancelToken.get()) || GoblinVpnService.isExplicitUserDisconnect) {
                        callback.onServerSelected(null);
                        return;
                    }

                    List<VpnServer> alive = Collections.emptyList();
                    if (!tcpAlive.isEmpty()) {
                        // Prioritize vpn.llazyrin.ru / Proven / non-Cloudflare-trap nodes, mixing foreign EU Reality nodes ahead of local/CF relays
                        List<VpnServer> preferredAlive = new ArrayList<>();
                        List<VpnServer> foreignAlive = new ArrayList<>();
                        List<VpnServer> otherNonCfAlive = new ArrayList<>();
                        List<VpnServer> cfAlive = new ArrayList<>();
                        for (VpnServer s : tcpAlive) {
                            if (s == null) continue;
                            if (isCloudflareTrap(s)) {
                                cfAlive.add(s);
                            } else if (isPreferredWifiNode(s, provenStorage)) {
                                preferredAlive.add(s);
                            } else if (s.isForeign()) {
                                foreignAlive.add(s);
                            } else {
                                otherNonCfAlive.add(s);
                            }
                        }
                        List<VpnServer> prioritizedTcpAlive = new ArrayList<>(tcpAlive.size());
                        prioritizedTcpAlive.addAll(preferredAlive);
                        prioritizedTcpAlive.addAll(foreignAlive);
                        prioritizedTcpAlive.addAll(otherNonCfAlive);
                        prioritizedTcpAlive.addAll(cfAlive);

                        List<VpnServer> topRace = new ArrayList<>(8);
                        int pIdx = 0, fIdx = 0, oIdx = 0, cIdx = 0;
                        while (topRace.size() < 8 && (pIdx < preferredAlive.size() || fIdx < foreignAlive.size()
                                || oIdx < otherNonCfAlive.size() || cIdx < cfAlive.size())) {
                            if (pIdx < preferredAlive.size()) topRace.add(preferredAlive.get(pIdx++));
                            if (topRace.size() < 8 && pIdx < preferredAlive.size()) topRace.add(preferredAlive.get(pIdx++));
                            if (topRace.size() < 8 && fIdx < foreignAlive.size()) topRace.add(foreignAlive.get(fIdx++));
                            if (topRace.size() < 8 && oIdx < otherNonCfAlive.size()) topRace.add(otherNonCfAlive.get(oIdx++));
                            if (topRace.size() < 8 && pIdx >= preferredAlive.size() && fIdx >= foreignAlive.size()
                                    && oIdx >= otherNonCfAlive.size() && cIdx < cfAlive.size()) {
                                topRace.add(cfAlive.get(cIdx++));
                            }
                        }
                        alive = ServerPinger.benchmarkBatchSync(topRace, WIFI_WAVE_TIMEOUT_MS, true, cancelToken);
                        if ((cancelToken != null && cancelToken.get()) || GoblinVpnService.isExplicitUserDisconnect) {
                            callback.onServerSelected(null);
                            return;
                        }
                        if (alive.isEmpty() && prioritizedTcpAlive.size() > 8) {
                            Set<String> racedKeys = new HashSet<>();
                            Set<String> wave1Subnets = new HashSet<>();
                            for (VpnServer s : topRace) {
                                if (s != null) {
                                    racedKeys.add(s.getServerKey().toLowerCase(Locale.ROOT));
                                    String sub = s.getSubnet24();
                                    if (sub == null || sub.isEmpty()) sub = s.getServerKey();
                                    wave1Subnets.add(sub);
                                }
                            }
                            List<VpnServer> wave2 = new ArrayList<>(8);
                            Set<String> wave2Subnets = new HashSet<>();
                            for (VpnServer s : prioritizedTcpAlive) {
                                if (s == null) continue;
                                String key = s.getServerKey().toLowerCase(Locale.ROOT);
                                if (racedKeys.contains(key)) continue;
                                String sub = s.getSubnet24();
                                if (sub == null || sub.isEmpty()) sub = s.getServerKey();
                                if (!wave1Subnets.contains(sub) && wave2Subnets.add(sub)) {
                                    wave2.add(s);
                                    racedKeys.add(key);
                                    if (wave2.size() >= 8) break;
                                }
                            }
                            if (wave2.size() < 8) {
                                for (VpnServer s : prioritizedTcpAlive) {
                                    if (s == null) continue;
                                    String key = s.getServerKey().toLowerCase(Locale.ROOT);
                                    if (racedKeys.contains(key)) continue;
                                    String sub = s.getSubnet24();
                                    if (sub == null || sub.isEmpty()) sub = s.getServerKey();
                                    if (wave2Subnets.add(sub)) {
                                        wave2.add(s);
                                        racedKeys.add(key);
                                        if (wave2.size() >= 8) break;
                                    }
                                }
                            }
                            if (!wave2.isEmpty()) {
                                AppLogger.i(TAG, "⚡ [Wi-Fi Fast Race] Wave 1 yielded 0 HTTP 204; racing Wave 2 (" + wave2.size() + " distinct /24 nodes)...");
                                alive = ServerPinger.benchmarkBatchSync(wave2, WIFI_WAVE_TIMEOUT_MS, true, cancelToken);
                            }
                        }
                    }

                    if ((cancelToken != null && cancelToken.get()) || GoblinVpnService.isExplicitUserDisconnect) {
                        callback.onServerSelected(null);
                        return;
                    }

                    if (!alive.isEmpty()) {
                        winner = alive.get(0);
                        long nowTs = SystemClock.elapsedRealtime();
                        verifiedWifiQueue.clear();
                        standbyPool.clear();
                        verifiedWifiQueueTimestampMs = nowTs;
                        standbyPoolTimestampMs = nowTs;
                        for (int i = 1; i < alive.size(); i++) {
                            VpnServer backup = alive.get(i);
                            if (backup != null) {
                                verifiedWifiQueue.offer(backup);
                                if (standbyPool.size() < STANDBY_POOL_SIZE) {
                                    standbyPool.add(backup);
                                }
                            }
                        }
                        AppLogger.i(TAG, "⚡ [Wi-Fi Fast Race] Winner: " + winner.getDisplayName()
                                + " [" + winner.getHost() + "] (" + winner.getPingMs() + "ms, backups=" + verifiedWifiQueue.size() + ")");
                    } else if (!tcpAlive.isEmpty()) {
                        winner = pickBestWifiFallback(tcpAlive, provenStorage);
                        AppLogger.w(TAG, "⚠️ [Wi-Fi Fast Race] 0 passed HTTP 204; falling back to responsive TCP node: "
                                + winner.getDisplayName() + " [" + winner.getHost() + "]");
                    } else {
                        winner = pickBestWifiFallback(candidates, provenStorage);
                        AppLogger.w(TAG, "⚠️ [Wi-Fi Fast Race] All waves yielded 0 responsive nodes; preferring proven/RU fallback: "
                                + (winner != null ? winner.getDisplayName() + " [" + winner.getHost() + "]" : "null"));
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "selectWifiServerFast error: " + t.getMessage());
                }
                callback.onServerSelected(winner);
            }
        });
    }

    /**
     * Non-blocking fallback selector for non-cellular routes when intent had null EXTRA_SERVER.
     */
    public VpnServer selectFallbackNonCellularServer() {
        VpnServer queued = popVerifiedWifiServer();
        if (queued != null) {
            return queued;
        }
        try {
            VpnServer stickyWifi = MobileProvenConfigStorage.getInstance(appContext).getStickyOrBestWifiServer();
            if (stickyWifi != null && !MainActivity.isKnownDeadHost(stickyWifi.getHost())
                    && !isServerInCooldown(stickyWifi.getServerKey())
                    && !ServerPenaltyManager.getInstance(appContext).isPenalized(stickyWifi.getServerKey())) {
                return stickyWifi;
            }
        } catch (Throwable ignored) {}
        while (!standbyPool.isEmpty()) {
            VpnServer cand = standbyPool.remove(0);
            if (cand != null && !MainActivity.isKnownDeadHost(cand.getHost())) {
                return cand;
            }
        }
        try {
            List<VpnServer> comm = CommunityPoolManager.getInstance(appContext).getTopCommunityServers();
            if (comm != null && !comm.isEmpty()) {
                for (VpnServer s : comm) {
                    if (s != null && !MainActivity.isKnownDeadHost(s.getHost())) return s;
                }
            }
        } catch (Throwable ignored) {}
        return pickNextEligibleCandidate(null);
    }

    public VpnServer peekVerifiedCellularServer() {
        if ((SystemClock.elapsedRealtime() - verifiedQueueTimestampMs) > STANDBY_FRESHNESS_TTL_MS) {
            return null;
        }
        for (VpnServer s : verifiedCellularQueue) {
            if (s != null && s.getHost() != null
                    && !sessionHandshakeFailedKeys.contains(s.getServerKey().toLowerCase(Locale.ROOT))
                    && !MainActivity.isKnownDeadHost(s.getHost())
                    && !WhitelistPoolManager.isBlockedMobileHost(s.getHost())
                    && !WhitelistPoolManager.isBlockedMobileSni(s.getSni())
                    && !isServerInCooldown(s.getServerKey())
                    && !ServerPenaltyManager.getInstance(appContext).isPenalized(s.getServerKey())) {
                return s;
            }
        }
        return null;
    }

    /**
     * Pops and returns the next fastest pre-verified server (#2 -> #3 -> ...) from the queue.
     */
    public synchronized VpnServer popVerifiedCellularServer() {
        if ((SystemClock.elapsedRealtime() - verifiedQueueTimestampMs) > STANDBY_FRESHNESS_TTL_MS) {
            verifiedCellularQueue.clear();
            return null;
        }
        while (!verifiedCellularQueue.isEmpty()) {
            VpnServer s = verifiedCellularQueue.remove(0);
            if (s == null || s.getHost() == null) continue;
            if (isSessionWaveOrHandshakeFailed(s)
                    || MainActivity.isKnownDeadHost(s.getHost())
                    || WhitelistPoolManager.isBlockedMobileHost(s.getHost())
                    || WhitelistPoolManager.isBlockedMobileSni(s.getSni())
                    || isServerInCooldown(s.getServerKey())
                    || ServerPenaltyManager.getInstance(appContext).isPenalized(s.getServerKey())) {
                continue;
            }
            AppLogger.i(TAG, "⚡ [Wave Queue] Instant #next switch (0ms ping): " + s.getDisplayName()
                    + " [" + s.getHost() + ":" + s.getPort() + "] (SNI=" + s.getSni() + ", ping=" + s.getPingMs() + "ms)");
            return s;
        }
        return null;
    }

    private void addUniqueCellularCandidate(VpnServer s, List<VpnServer> dest, Set<String> seenKeys, Set<String> excludedLowerKeys) {
        if (s == null || s.getHost() == null) return;
        String host = s.getHost();
        if ("193.233.199.233".equals(host)
                || MainActivity.isKnownDeadHost(host)
                || WhitelistPoolManager.isBlockedMobileHost(host)
                || WhitelistPoolManager.isBlockedMobileSni(s.getSni())) {
            return;
        }
        if (!WhitelistPoolManager.getInstance(appContext).isServerWhitelistedOrTagged(s)) {
            return;
        }
        String idKey = cfgId(s);
        String keyLower = s.getServerKey().toLowerCase(Locale.ROOT);
        if (excludedLowerKeys != null && (excludedLowerKeys.contains(idKey) || excludedLowerKeys.contains(keyLower))) {
            return;
        }
        if (seenKeys.add(idKey)) {
            dest.add(s);
        }
    }

    /**
     * Assembles an ordered, deduplicated list of cellular bypass candidates:
     * 1) Proven cellular servers on this device
     * 2) Whitelisted community top servers
     * 3) Verified 3-tier mobile bypass pool
     * 4) Any whitelisted/high-score nodes in candidateServers
     */
    public List<VpnServer> assembleCellularCandidateOrder(Set<String> extraExcluded) {
        List<VpnServer> preferred = new ArrayList<>();
        List<VpnServer> penalizedTail = new ArrayList<>();
        List<VpnServer> allRaw = new ArrayList<>();
        Set<String> seen = new HashSet<>();

        Set<String> excluded = new HashSet<>();
        synchronized (sessionHandshakeFailedKeys) {
            excluded.addAll(sessionHandshakeFailedKeys);
        }
        if (extraExcluded != null) {
            for (String ek : extraExcluded) {
                if (ek != null) excluded.add(ek.toLowerCase(Locale.ROOT));
            }
        }

        // 1. MobileProvenConfigStorage (previously working on this device)
        try {
            List<VpnServer> proven = MobileProvenConfigStorage.getInstance(appContext).getProvenMobileServers();
            if (proven != null) {
                for (VpnServer ps : proven) addUniqueCellularCandidate(ps, allRaw, seen, excluded);
            }
        } catch (Throwable ignored) {}

        // 2. Community top servers matching mobile whitelist
        try {
            List<VpnServer> comm = CommunityPoolManager.getInstance(appContext).getTopCommunityServers();
            if (comm != null) {
                for (VpnServer cs : comm) addUniqueCellularCandidate(cs, allRaw, seen, excluded);
            }
        } catch (Throwable ignored) {}

        // 3. 3-Tier Mobile Bypass Pool
        try {
            List<VpnServer> bypass = WhitelistPoolManager.getInstance(appContext).getMobileBypassServerPool(appContext);
            if (bypass != null) {
                for (VpnServer bs : bypass) addUniqueCellularCandidate(bs, allRaw, seen, excluded);
            }
        } catch (Throwable ignored) {}

        // 4. Supplemental whitelisted/tagged subscription nodes
        try {
            for (VpnServer subS : candidateServers) {
                addUniqueCellularCandidate(subS, allRaw, seen, excluded);
            }
        } catch (Throwable ignored) {}

        // 4b. EmergencyConfigStorage reserve nodes
        try {
            List<VpnServer> emergency = EmergencyConfigStorage.loadEmergencyReserve(appContext);
            if (emergency != null) {
                for (VpnServer es : emergency) addUniqueCellularCandidate(es, allRaw, seen, excluded);
            }
        } catch (Throwable ignored) {}

        for (VpnServer s : allRaw) {
            if (!isServerInCooldown(s.getServerKey()) && !ServerPenaltyManager.getInstance(appContext).isPenalized(s.getServerKey())) {
                preferred.add(s);
            } else {
                penalizedTail.add(s);
            }
        }
        // Always keep penalized/cooldown candidates in the tail so 5-server waves never starve to 1 node
        if (!penalizedTail.isEmpty()) {
            preferred.addAll(penalizedTail);
        }
        return preferred;
    }

    private static boolean isCloudflareTrap(VpnServer s) {
        if (s == null || s.getHost() == null) return false;
        String host = s.getHost().trim();
        return VpnServer.isCloudflareCdnHost(host)
                || "spacex.com".equalsIgnoreCase(host)
                || "87.228.101.3".equals(host);
    }

    private static boolean isDemotedCellularProtocol(VpnServer s) {
        if (s == null) return true;
        if (isCloudflareTrap(s)) return true;
        String transport = s.getTransportType();
        if ("ws".equalsIgnoreCase(transport) || "xhttp".equalsIgnoreCase(transport)) {
            return true;
        }
        String security = s.getSecurity();
        return !s.isReality() && "tls".equalsIgnoreCase(security);
    }

    private static List<VpnServer> roundRobinBySubnet24(List<VpnServer> input) {
        if (input == null || input.size() <= 1) {
            return input == null ? new ArrayList<VpnServer>() : new ArrayList<>(input);
        }
        Map<String, List<VpnServer>> buckets = new LinkedHashMap<>();
        for (VpnServer s : input) {
            if (s == null) continue;
            String subnet = s.getSubnet24();
            if (subnet == null || subnet.isEmpty()) {
                subnet = s.getServerKey();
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
        boolean addedAny = true;
        while (addedAny) {
            addedAny = false;
            for (List<VpnServer> bucket : buckets.values()) {
                if (round < bucket.size()) {
                    result.add(bucket.get(round));
                    addedAny = true;
                }
            }
            round++;
        }
        return result;
    }

    /**
     * Round-robins candidates across /24 subnet buckets while demoting Cloudflare CDN hosts,
     * ws/xhttp transports, and non-Reality tls configs so they never occupy Wave 1 slots.
     */
    private List<VpnServer> diversifyBySubnet24(List<VpnServer> input) {
        List<VpnServer> result = new ArrayList<>();
        if (input == null || input.isEmpty()) {
            return result;
        }
        List<VpnServer> primary = new ArrayList<>();
        List<VpnServer> demotedNonCf = new ArrayList<>();
        List<VpnServer> demotedCf = new ArrayList<>();
        for (VpnServer s : input) {
            if (s == null) continue;
            if (isCloudflareTrap(s)) {
                demotedCf.add(s);
            } else if (isDemotedCellularProtocol(s)) {
                demotedNonCf.add(s);
            } else {
                primary.add(s);
            }
        }
        result.addAll(roundRobinBySubnet24(primary));
        result.addAll(roundRobinBySubnet24(demotedNonCf));
        result.addAll(roundRobinBySubnet24(demotedCf));
        return result;
    }

    /**
     * Selects the fastest working cellular bypass node using 1-Stage TCP Filter -> Priority-Preserved 8-Wide Xray Waves:
     * - First returns any pre-probed #2/#3 server waiting in verifiedCellularQueue (0 ms delay).
     * - Stage 1: TCP SYN-ACK preflight (850ms) across up to 90 /24-diverse candidates (sticky/proven first).
     * - Preserves MobileProven / Tier 1 / Score + /24 diversity order (never reorders by raw TCP RTT).
     * - Guarantees valid non-failing sticky node Slot #1 in Wave 1 if it passed TCP.
     * - Probes waves of 8 concurrently (up to 4 waves = 32 TCP-alive candidates) via Xray HTTP 204.
     */
    public VpnServer selectCellularServerByWaves(Set<String> extraExcluded, WaveProgressListener listener, AtomicBoolean cancelFlag) {
        WhitelistPoolManager.setLastKnownCellular(true);

        // 0. Check pre-verified queue from previous wave (#2 -> #3 -> ...)
        VpnServer queued = popVerifiedCellularServer();
        if (queued != null) {
            return queued;
        }

        int sweepNum = waveSweepsInConnectCycle.incrementAndGet();

        List<VpnServer> candidates = assembleCellularCandidateOrder(extraExcluded);
        if (candidates.isEmpty()) {
            // Also include Emergency Reserve / Builtin fallback before resetting failed keys
            try {
                List<VpnServer> emergency = EmergencyConfigStorage.loadEmergencyReserve(appContext);
                if (emergency != null) {
                    for (VpnServer es : emergency) {
                        if (es != null && es.getHost() != null
                                && !"193.233.199.233".equals(es.getHost())
                                && !MainActivity.isKnownDeadHost(es.getHost())
                                && !WhitelistPoolManager.isBlockedMobileHost(es.getHost())
                                && !WhitelistPoolManager.isBlockedMobileSni(es.getSni())
                                && !sessionHandshakeFailedKeys.contains(es.getServerKey().toLowerCase(Locale.ROOT))) {
                            candidates.add(es);
                        }
                    }
                }
            } catch (Throwable ignored) {}
        }
        if (candidates.isEmpty() && sweepNum <= 1) {
            AppLogger.i(TAG, "⚡ All cellular candidates excluded; resetting exclusions once for fresh wave sweep.");
            sessionHandshakeFailedKeys.clear();
            failedServerCooldowns.clear();
            candidates = assembleCellularCandidateOrder(extraExcluded);
        }
        if (candidates.isEmpty()) {
            return null;
        }

        // Diversify candidates by /24 and demote Cloudflare / ws / xhttp / non-Reality tls while preserving MobileProven/Tier-1 order
        List<VpnServer> healthyRaw = new ArrayList<>();
        List<VpnServer> penalizedRaw = new ArrayList<>();
        for (VpnServer c : candidates) {
            if (c == null) continue;
            if (!isServerInCooldown(c.getServerKey()) && !ServerPenaltyManager.getInstance(appContext).isPenalized(c.getServerKey())) {
                healthyRaw.add(c);
            } else {
                penalizedRaw.add(c);
            }
        }
        List<VpnServer> orderedCandidates = new ArrayList<>(candidates.size());
        orderedCandidates.addAll(diversifyBySubnet24(healthyRaw));
        orderedCandidates.addAll(diversifyBySubnet24(penalizedRaw));
        if (NodeRegistry.isNodeEnabled(NodeId.PREDICTIVE_ROUTING)) {
            orderedCandidates = CellularConfigScorer.rankCandidates(appContext, orderedCandidates, true);
        }
        connectAttemptStartMs = SystemClock.elapsedRealtime();

        // Identify valid non-failing sticky node so it is TCP-checked and placed at Slot #1 of Wave 1 if reachable
        VpnServer sticky = null;
        try {
            VpnServer candSticky = MobileProvenConfigStorage.getInstance(appContext).getStickyMobileServer();
            if (candSticky != null && candSticky.getHost() != null
                    && !"193.233.199.233".equals(candSticky.getHost())
                    && !MainActivity.isKnownDeadHost(candSticky.getHost())
                    && !WhitelistPoolManager.isBlockedMobileHost(candSticky.getHost())
                    && !WhitelistPoolManager.isBlockedMobileSni(candSticky.getSni())
                    && !isCloudflareTrap(candSticky)
                    && !isSessionWaveOrHandshakeFailed(candSticky)
                    && !isServerInCooldown(candSticky.getServerKey())
                    && !ServerPenaltyManager.getInstance(appContext).isPenalized(candSticky.getServerKey())
                    && (extraExcluded == null || (!extraExcluded.contains(cfgId(candSticky))
                        && !extraExcluded.contains(candSticky.getServerKey().toLowerCase(Locale.ROOT))))) {
                sticky = candSticky;
            }
        } catch (Throwable ignored) {}

        // Build preflightSlice in exact orderedCandidates order up to 160 nodes so sliding cursor can scan full pool:
        // Sticky/proven first, then Tier 1 raw/tcp+reality, then Tier 2, then Tier 3 non-Cloudflare
        final int preflightLimit = Math.max(160, orderedCandidates.size());
        List<VpnServer> preflightSlice = new ArrayList<>();
        Set<String> preflightKeys = new HashSet<>();
        if (sticky != null && preflightKeys.add(cfgId(sticky))) {
            preflightSlice.add(sticky);
        }
        for (VpnServer c : orderedCandidates) {
            if (c == null || isDemotedCellularProtocol(c)) continue;
            if (!isServerInCooldown(c.getServerKey()) && !ServerPenaltyManager.getInstance(appContext).isPenalized(c.getServerKey())) {
                if (preflightKeys.add(cfgId(c))) {
                    preflightSlice.add(c);
                    if (preflightSlice.size() >= preflightLimit) break;
                }
            }
        }
        if (preflightSlice.size() < preflightLimit) {
            for (VpnServer c : orderedCandidates) {
                if (c == null || isDemotedCellularProtocol(c)) continue;
                if (preflightKeys.add(cfgId(c))) {
                    preflightSlice.add(c);
                    if (preflightSlice.size() >= preflightLimit) break;
                }
            }
        }
        if (preflightSlice.size() < preflightLimit) {
            for (VpnServer c : orderedCandidates) {
                if (c == null || isCloudflareTrap(c)) continue;
                if (preflightKeys.add(cfgId(c))) {
                    preflightSlice.add(c);
                    if (preflightSlice.size() >= preflightLimit) break;
                }
            }
        }

        // 1-Stage parallel TCP preflight (850ms on 40-thread preflightPool)
        long tcpStartMs = SystemClock.elapsedRealtime();
        List<VpnServer> tcpAlive = ServerPinger.preflightTcpBatch(preflightSlice, 850, cancelFlag);
        long tcpElapsedMs = SystemClock.elapsedRealtime() - tcpStartMs;
        if ((cancelFlag != null && cancelFlag.get()) || GoblinVpnService.isExplicitUserDisconnect) {
            return null;
        }

        Set<String> tcpAliveKeys = new HashSet<>();
        for (VpnServer s : tcpAlive) {
            if (s == null || isCloudflareTrap(s)) continue;
            String id = cfgId(s);
            if (!id.isEmpty()) {
                tcpAliveKeys.add(id);
            }
            String sk = s.getServerKey();
            if (sk != null && !sk.isEmpty()) {
                tcpAliveKeys.add(sk.toLowerCase(Locale.ROOT));
            }
        }
        AppLogger.i(TAG, "⚡ [Cellular Preflight] TCP " + tcpAlive.size() + "/" + preflightSlice.size()
                + " alive in " + tcpElapsedMs + "ms");

        // Partition orderedCandidates filtered by tcpAliveKeys WITHOUT reordering by TCP RTT
        List<VpnServer> effectiveCandidates = new ArrayList<>();
        Set<String> assignedKeys = new HashSet<>();

        // Guarantee valid non-failing sticky node Slot #1 of Wave 1 if it passed TCP
        if (sticky != null) {
            String stickyId = cfgId(sticky);
            String stickyKey = sticky.getServerKey() != null ? sticky.getServerKey().toLowerCase(Locale.ROOT) : "";
            if (tcpAliveKeys.contains(stickyId) || (!stickyKey.isEmpty() && tcpAliveKeys.contains(stickyKey))) {
                if (assignedKeys.add(stickyId)) {
                    effectiveCandidates.add(sticky);
                }
            }
        }

        List<VpnServer> prio1 = new ArrayList<>();
        List<VpnServer> prio2 = new ArrayList<>();
        List<VpnServer> prio3 = new ArrayList<>();
        List<VpnServer> prio4 = new ArrayList<>();

        for (VpnServer s : orderedCandidates) {
            if (s == null || isCloudflareTrap(s)) continue;
            String id = cfgId(s);
            if (assignedKeys.contains(id)) continue;
            String skLower = s.getServerKey() != null ? s.getServerKey().toLowerCase(Locale.ROOT) : "";
            if (sessionHandshakeFailedKeys.contains(id) || (!skLower.isEmpty() && sessionHandshakeFailedKeys.contains(skLower))) {
                continue;
            }
            boolean isTcpAlive = tcpAliveKeys.contains(id) || (!skLower.isEmpty() && tcpAliveKeys.contains(skLower));
            if (!isTcpAlive) continue;

            boolean healthy = !isServerInCooldown(s.getServerKey())
                    && !ServerPenaltyManager.getInstance(appContext).isPenalized(s.getServerKey());
            String trans = s.getTransportType();
            boolean isRawTcp = "tcp".equalsIgnoreCase(trans) || "raw".equalsIgnoreCase(trans);
            boolean demoted = isDemotedCellularProtocol(s);

            if (!demoted && isRawTcp && healthy) {
                prio1.add(s);
            } else if (!demoted && healthy) {
                prio2.add(s);
            } else if (healthy) {
                prio3.add(s);
            } else {
                prio4.add(s);
            }
        }

        for (VpnServer s : prio1) {
            if (assignedKeys.add(cfgId(s))) effectiveCandidates.add(s);
        }
        for (VpnServer s : prio2) {
            if (assignedKeys.add(cfgId(s))) effectiveCandidates.add(s);
        }
        for (VpnServer s : prio3) {
            if (assignedKeys.add(cfgId(s))) effectiveCandidates.add(s);
        }
        if (effectiveCandidates.size() < CELLULAR_WAVE_BATCH_SIZE) {
            for (VpnServer s : prio4) {
                if (assignedKeys.add(cfgId(s))) effectiveCandidates.add(s);
            }
        }

        int totalEffective = effectiveCandidates.size();
        int startOffset = cellularWaveCursor.get();
        if (startOffset < 0 || startOffset >= totalEffective) {
            startOffset = 0;
            cellularWaveCursor.set(0);
            sessionWaveFailedKeys.clear();
        }
        int endOffset = Math.min(startOffset + CELLULAR_PRIMARY_WAVE_LIMIT, totalEffective);
        int windowLen = Math.max(0, endOffset - startOffset);
        int displayTotal = Math.max(1, (windowLen + CELLULAR_WAVE_BATCH_SIZE - 1) / CELLULAR_WAVE_BATCH_SIZE);
        for (int offset = startOffset; offset < endOffset; offset += CELLULAR_WAVE_BATCH_SIZE) {
            if ((cancelFlag != null && cancelFlag.get()) || GoblinVpnService.isExplicitUserDisconnect) {
                AppLogger.i(TAG, "⚡ Wave selection aborted (user disconnected or superseded).");
                return null;
            }

            int end = Math.min(offset + CELLULAR_WAVE_BATCH_SIZE, endOffset);
            List<VpnServer> wave = new ArrayList<>(effectiveCandidates.subList(offset, end));
            int waveIdx = ((offset - startOffset) / CELLULAR_WAVE_BATCH_SIZE) + 1;

            if (listener != null) {
                try {
                    listener.onWaveProgress(waveIdx, displayTotal, wave.size());
                } catch (Throwable ignored) {}
            }

            StringBuilder targetsDesc = new StringBuilder();
            for (int i = 0; i < wave.size(); i++) {
                VpnServer w = wave.get(i);
                if (i > 0) targetsDesc.append(", ");
                targetsDesc.append(w.getHost()).append(":").append(w.getPort()).append("(").append(w.getSni()).append(")");
            }
            AppLogger.i(TAG, "📡 [Wave " + waveIdx + "/" + displayTotal + ", slice=" + startOffset + ".." + endOffset
                    + "/" + totalEffective + "] Pinging batch of " + wave.size()
                    + " cellular nodes (HTTP 204): [" + targetsDesc.toString() + "]");

            List<VpnServer> waveAlive = ServerPinger.benchmarkBatchSync(wave, CELLULAR_WAVE_TIMEOUT_MS, true, cancelFlag);

            if ((cancelFlag != null && cancelFlag.get()) || GoblinVpnService.isExplicitUserDisconnect) {
                return null;
            }

            if (!waveAlive.isEmpty()) {
                cellularWaveCursor.set(0);
                VpnServer winner = waveAlive.get(0);
                // Enqueue #2, #3... in ascending speed order for instant 0ms failover
                verifiedCellularQueue.clear();
                standbyPool.clear();
                long nowWaveTs = SystemClock.elapsedRealtime();
                verifiedQueueTimestampMs = nowWaveTs;
                standbyPoolTimestampMs = nowWaveTs;
                for (int i = 1; i < waveAlive.size(); i++) {
                    VpnServer backup = waveAlive.get(i);
                    verifiedCellularQueue.add(backup);
                    if (standbyPool.size() < STANDBY_POOL_SIZE) {
                        standbyPool.add(backup);
                    }
                }
                StringBuilder winDesc = new StringBuilder();
                for (int i = 0; i < waveAlive.size(); i++) {
                    if (i > 0) winDesc.append(", ");
                    VpnServer a = waveAlive.get(i);
                    winDesc.append("#").append(i + 1).append(" ").append(a.getHost()).append("(").append(a.getPingMs()).append("ms)");
                }
                AppLogger.i(TAG, "✅ [Wave " + waveIdx + "/" + displayTotal + "] Alive: " + waveAlive.size() + "/" + wave.size()
                        + " -> Selected Winner: " + winner.getDisplayName() + " [" + winDesc.toString() + "]");
                return winner;
            }

            // Cool down dead wave nodes for 60s and advance persistent sliding cursor
            for (VpnServer dead : wave) {
                if (dead != null) {
                    failedServerCooldowns.put(dead.getServerKey(), SystemClock.elapsedRealtime() + 60_000L);
                    sessionWaveFailedKeys.add(cfgId(dead));
                }
            }
            if (end >= totalEffective) {
                cellularWaveCursor.set(0);
                sessionWaveFailedKeys.clear();
            } else {
                cellularWaveCursor.set(end);
            }
            AppLogger.w(TAG, "⚠️ [Wave " + waveIdx + "/" + displayTotal + "] 0/" + wave.size()
                    + " responded; advancing sliding cursor to " + cellularWaveCursor.get() + "/" + totalEffective + "...");
        }

        verifiedCellularQueue.clear();
        if (totalEffective > 0) {
            if (endOffset >= totalEffective) {
                cellularWaveCursor.set(0);
                sessionWaveFailedKeys.clear();
            } else {
                cellularWaveCursor.set(endOffset);
            }
        }

        // Only try at most 1 emergency backup when TCP preflight yielded 0 alive nodes;
        // never queue blind 9.5s traps after waves already scanned TCP-alive nodes via Xray.
        if (tcpAliveKeys.isEmpty()) {
            VpnServer emergencyOne = null;
            for (VpnServer c : orderedCandidates) {
                if (c != null && !isDemotedCellularProtocol(c) && !isSessionWaveOrHandshakeFailed(c)) {
                    emergencyOne = c;
                    break;
                }
            }
            if (emergencyOne == null) {
                try {
                    List<VpnServer> emergency = EmergencyConfigStorage.loadEmergencyReserve(appContext);
                    if (emergency != null) {
                        for (VpnServer es : emergency) {
                            if (es != null && es.getHost() != null
                                    && !"193.233.199.233".equals(es.getHost())
                                    && !MainActivity.isKnownDeadHost(es.getHost())
                                    && !WhitelistPoolManager.isBlockedMobileHost(es.getHost())
                                    && !WhitelistPoolManager.isBlockedMobileSni(es.getSni())
                                    && !isSessionWaveOrHandshakeFailed(es)) {
                                emergencyOne = es;
                                break;
                            }
                        }
                    }
                } catch (Throwable ignored) {}
            }
            if (emergencyOne == null && !orderedCandidates.isEmpty()) {
                emergencyOne = orderedCandidates.get(0);
            }
            if (emergencyOne != null) {
                AppLogger.w(TAG, "⚠️ TCP preflight returned 0 alive; trying single emergency backup: "
                        + emergencyOne.getDisplayName() + " [" + emergencyOne.getHost() + "]");
                return emergencyOne;
            }
        }

        AppLogger.w(TAG, "⚠️ Cellular waves scanned slice " + startOffset + ".." + endOffset + "/" + totalEffective
                + " with 0 HTTP-204 hits; triggering persistent retry round (next cursor=" + cellularWaveCursor.get() + ").");
        if (!GoblinVpnService.isExplicitUserDisconnect && (cancelFlag == null || !cancelFlag.get())) {
            final NetworkPreferences prefs = NetworkPreferences.getInstance(appContext);
            if (prefs.isAutoServerMode() || prefs.isAutoSwitchServerEnabled()) {
                triggerPersistentRetryRound(null, true);
            }
        }
        return null;
    }

    public synchronized void onInitialConnectFailed(final VpnServer failedServer) {
        final NetworkPreferences prefs = NetworkPreferences.getInstance(appContext);
        boolean isCellular = WhitelistPoolManager.isRunningOnCellular(appContext);

        // If user selected a specific manual server AND disabled auto-switch, NEVER change servers!
        if (!prefs.isAutoServerMode() && !prefs.isAutoSwitchServerEnabled()) {
            AppLogger.w(TAG, "🔒 Manual server [" + (failedServer != null ? failedServer.getDisplayName() : "unknown")
                    + "] failed handshake with Auto-Switch OFF. Respecting pinned selection (not switching).");
            GoblinVpnService.onPinnedConnectionFailed(failedServer,
                    "Сервер " + (failedServer != null ? failedServer.getDisplayName() : "") + " не отвечает (автопереключение выключено)");
            return;
        }

        final int attempt = initialFailoverAttempts.incrementAndGet();

        if (failedServer != null) {
            recordServerFailure(failedServer.getServerKey());
            recordSwitchedServer(failedServer.getServerKey());
            failedServer.setAlive(false);
            sessionHandshakeFailedKeys.add(isCellular ? cfgId(failedServer) : failedServer.getServerKey().toLowerCase(Locale.ROOT));
            CellularConfigScorer.recordHandshakeAttempt(appContext, cfgId(failedServer), isCellular, false, 0L);
            if (!isCellular) {
                MobileProvenConfigStorage.getInstance(appContext).recordWifiFailure(failedServer.getServerKey());
            }
            AppLogger.w(TAG, "⚡ Initial handshake failed on [" + failedServer.getDisplayName()
                    + " (" + failedServer.getHost() + ")]. Failure attempt #" + attempt);
        }
        if (pendingPredictiveFeedback && (SystemClock.elapsedRealtime() - pendingPredictiveFeedbackMs) < 35_000L) {
            pendingPredictiveFeedback = false;
            try {
                PredictiveRoutingNode pr = PredictiveRoutingNode.getInstance();
                if (pr.isInitialized()) {
                    pr.recordOnlineOutcome(OnlineCalibrationLayer.OutcomeType.FALSE_POSITIVE_SWITCH, isCellular ? "cellular" : "wifi");
                }
            } catch (Throwable ignored) {}
        }

        int maxAttempts = isCellular ? 4 : (prefs.isAutoSwitchServerEnabled() ? 8 : 4);
        if (attempt > maxAttempts) {
            AppLogger.w(TAG, "🔄 Failover cycle reached " + maxAttempts + " attempts without establishing tunnel. Entering persistent retry orchestrator...");
            triggerPersistentRetryRound(failedServer, isCellular);
            return;
        }

        // При 3-х сбоях на сотовой сети — экстренное фоновое обновление мобильных конфигов
        if (isCellular && attempt >= 3 && attempt % 3 == 0) {
            WhitelistPoolManager.getInstance(appContext).triggerEmergencyRefresh();
        }

        currentSwitchCooldownMs = BASE_SWITCH_COOLDOWN_MS;

        VpnServer next = null;

        if (isCellular) {
            // =========================================================================
            // НА СОТОВОЙ СВЯЗИ:
            // 1. Сначала мгновенно (0 мс) берем #2/#3 из очереди (verifiedCellularQueue)
            // 2. Волновой поиск запускается не более MAX_WAVE_SWEEPS_PER_CYCLE (1) раз за цикл
            // 3. Дальше — прямой перебор оставшихся кандидатов без циклического сброса волн
            // =========================================================================
            next = popVerifiedCellularServer();
            if (next != null) {
                AppLogger.i(TAG, "⚡ [Wave Failover #" + attempt + "] Switching immediately (0ms) to queued #next server: "
                        + next.getDisplayName() + " [" + next.getHost() + "] (" + next.getPingMs() + "ms)");
                seamlessConnectToServer(next, "Резервный узел из очереди (попытка " + attempt + ")");
                triggerImmediateBenchmark();
            } else if (waveSweepsInConnectCycle.get() < MAX_WAVE_SWEEPS_PER_CYCLE) {
                AppLogger.i(TAG, "⚡ [Wave Failover #" + attempt + "] Verified queue exhausted; launching wave sweep ("
                        + (waveSweepsInConnectCycle.get() + 1) + "/" + MAX_WAVE_SWEEPS_PER_CYCLE + ")...");
                seamlessConnectToWaveSearch("Подбор следующей волны серверов (попытка " + attempt + ")");
            } else {
                next = pickNextEligibleCandidate(failedServer);
                if (next != null) {
                    AppLogger.i(TAG, "⚡ [Direct Fallback #" + attempt + "] Wave budget spent; trying direct candidate: "
                            + next.getDisplayName() + " [" + next.getHost() + "]");
                    seamlessConnectToServer(next, "Прямой подбор узла (попытка " + attempt + ")");
                } else {
                    triggerPersistentRetryRound(failedServer, true);
                }
            }
            return;
        } else {
            // =========================================================================
            // НА WI-FI / ETHERNET: verifiedWifiQueue -> standbyPool -> fast race
            // =========================================================================
            next = popVerifiedWifiServer();

            while (next == null && !standbyPool.isEmpty()) {
                VpnServer cand = standbyPool.remove(0);
                if (cand != null && cand.getHost() != null) {
                    String k = cand.getServerKey().toLowerCase(Locale.ROOT);
                    if (!sessionHandshakeFailedKeys.contains(k)
                            && !isServerInCooldown(cand.getServerKey())
                            && !isRecentlySwitched(cand.getServerKey())
                            && !ServerPenaltyManager.getInstance(appContext).isPenalized(cand.getServerKey())
                            && !MainActivity.isKnownDeadHost(cand.getHost())) {
                        next = cand;
                        break;
                    }
                }
            }

            if (next != null) {
                AppLogger.i(TAG, "⚡ Instant Wi-Fi failover (#" + attempt + "): switching to "
                        + next.getDisplayName() + " [" + next.getHost() + "]");
                seamlessConnectToServer(next, "Первичное рукопожатие не удалось (попытка " + attempt + ")");
                triggerImmediateBenchmark();
            } else {
                AppLogger.i(TAG, "⚡ [Wi-Fi Failover #" + attempt + "] Standby empty; running selectWifiServerFast race...");
                selectWifiServerFast(new ServerSelectCallback() {
                    @Override
                    public void onServerSelected(VpnServer selected) {
                        if (GoblinVpnService.isExplicitUserDisconnect) return;
                        if (selected != null) {
                            AppLogger.i(TAG, "⚡ [Wi-Fi Fast Race Failover #" + attempt + "] Connecting to "
                                    + selected.getDisplayName() + " [" + selected.getHost() + "]");
                            seamlessConnectToServer(selected, "Быстрый автоподбор Wi-Fi (попытка " + attempt + ")");
                        } else {
                            triggerPersistentRetryRound(failedServer, false);
                        }
                    }
                });
            }
            return;
        }
    }

    private void loadInitialCandidates() {
        try {
            List<VpnServer> initial = EmergencyConfigStorage.loadEmergencyReserve(appContext);
            if (initial != null && !initial.isEmpty()) {
                candidateServers.addAll(initial);
            }
        } catch (Exception ignored) {}
    }

    /**
     * Регистрирует слушатель сетевых переходов (Wi-Fi <-> Сотовая связь).
     */
    private void registerNetworkListener() {
        try {
            final ConnectivityManager cm = (ConnectivityManager) appContext.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return;

            lastWasCellular = WhitelistPoolManager.isRunningOnCellular(appContext);

            // 1. Android 7.0+ (API 24+) / Android 9.0+ System Default Network Callback
            // Официальный механизм Android: срабатывает именно тогда, когда система переключает маршрут по умолчанию
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                try {
                    defaultNetworkCallback = new ConnectivityManager.NetworkCallback() {
                        @Override
                        public void onAvailable(Network network) {
                            handleDefaultNetworkEvent(network);
                        }

                        @Override
                        public void onCapabilitiesChanged(Network network, NetworkCapabilities caps) {
                            handleDefaultNetworkEvent(network);
                        }

                        @Override
                        public void onLost(Network network) {
                            Network underlyingNet = WhitelistPoolManager.isRunningOnCellular(appContext)
                                    ? findActiveCellularNetwork()
                                    : null;
                            GoblinVpnService.updateUnderlyingNetwork(underlyingNet);
                            handoverExecutor.schedule(new Runnable() {
                                @Override
                                public void run() {
                                    checkUnderlyingTransportChange();
                                }
                            }, 150, TimeUnit.MILLISECONDS);
                        }
                    };
                    cm.registerDefaultNetworkCallback(defaultNetworkCallback);
                    AppLogger.i(TAG, "Registered registerDefaultNetworkCallback for Android default route monitoring.");
                } catch (Throwable t) {
                    Log.w(TAG, "registerDefaultNetworkCallback failed: " + t.getMessage());
                }
            }

            // 2. Generic NetworkRequest fallback listener for physical network monitoring
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                android.net.NetworkRequest request = new android.net.NetworkRequest.Builder()
                        .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                        .build();

                    networkCallback = new ConnectivityManager.NetworkCallback() {
                    @Override
                    public void onAvailable(Network network) {
                        handoverExecutor.schedule(new Runnable() {
                            @Override
                            public void run() {
                                checkUnderlyingTransportChange();
                                resumePausedPersistentRetryIfReady();
                            }
                        }, 200, TimeUnit.MILLISECONDS);
                    }

                    @Override
                    public void onLost(Network network) {
                        Network underlyingNet = WhitelistPoolManager.isRunningOnCellular(appContext)
                                ? findActiveCellularNetwork()
                                : null;
                        GoblinVpnService.updateUnderlyingNetwork(underlyingNet);
                        handoverExecutor.schedule(new Runnable() {
                            @Override
                            public void run() {
                                checkUnderlyingTransportChange();
                            }
                        }, 150, TimeUnit.MILLISECONDS);
                    }

                    @Override
                    public void onCapabilitiesChanged(Network network, NetworkCapabilities caps) {
                        handoverExecutor.schedule(new Runnable() {
                            @Override
                            public void run() {
                                checkUnderlyingTransportChange();
                                resumePausedPersistentRetryIfReady();
                            }
                        }, 200, TimeUnit.MILLISECONDS);
                    }
                };

                cm.registerNetworkCallback(request, networkCallback);
                AppLogger.i(TAG, "Registered NetworkRequest callback for underlying physical network monitoring.");
            }
        } catch (Exception e) {
            Log.w(TAG, "Failed to register network callback: " + e.getMessage());
        }
    }

    private synchronized void handleDefaultNetworkEvent(Network network) {
        if (network == null) return;
        try {
            ConnectivityManager cm = (ConnectivityManager) appContext.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return;
            NetworkCapabilities caps = cm.getNetworkCapabilities(network);
            if (caps == null) return;

            // 1. ИГНОРИРУЕМ VPN-СЕТЬ! Android присылает события на созданную виртуальную сеть tun0
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return;

            boolean isWifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET);
            boolean isCellular = caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR);
            boolean hasInternet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);

            if (!hasInternet) return;

            resumePausedPersistentRetryIfReady();

            long now = SystemClock.elapsedRealtime();

            if (isWifi && lastWasCellular) {
                if (now - lastNetworkHandoverMs < 800L) return;
                lastNetworkHandoverMs = now;
                lastWasCellular = false;
                WhitelistPoolManager.setLastKnownCellular(false);
                GoblinVpnService.updateUnderlyingNetwork(null);
                AppLogger.i(TAG, "⚡ DEFAULT ROUTE HANDOVER: Cellular -> Wi-Fi (" + network + ")! Restoring VPN connection over Wi-Fi...");
                onNetworkSwitchedToWifi();
            } else if (isCellular && !lastWasCellular && !isWifi) {
                if (now - lastNetworkHandoverMs < 800L) return;
                lastNetworkHandoverMs = now;
                lastWasCellular = true;
                WhitelistPoolManager.setLastKnownCellular(true);
                Network cellNet = (network != null) ? network : findActiveCellularNetwork();
                GoblinVpnService.updateUnderlyingNetwork(cellNet);
                AppLogger.i(TAG, "⚡ DEFAULT ROUTE HANDOVER: Wi-Fi -> Cellular (" + cellNet + ")! Activating mobile bypass...");
                onNetworkSwitchedToCellular();
            } else if (isWifi && !lastWasCellular) {
                if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) {
                    GoblinVpnService.updateUnderlyingNetwork(network);
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "handleDefaultNetworkEvent error: " + t.getMessage());
        }
    }

    private synchronized void checkUnderlyingTransportChange() {
        if (GoblinVpnService.isWaveSelecting()) {
            return; // Avoid restarting an in-flight cellular wave sweep from spurious VPN/network callbacks
        }
        long now = SystemClock.elapsedRealtime();
        boolean nowCellular = WhitelistPoolManager.isRunningOnCellular(appContext);
        if (nowCellular && !lastWasCellular) {
            if (now - lastNetworkHandoverMs < 800L) return;
            lastNetworkHandoverMs = now;
            lastWasCellular = true;
            AppLogger.i(TAG, "⚡ PHYSICAL NETWORK SWITCH DETECTED: Wi-Fi -> Cellular! Initiating instant Mobile Bypass Handover.");
            onNetworkSwitchedToCellular();
        } else if (!nowCellular && lastWasCellular) {
            if (now - lastNetworkHandoverMs < 800L) return;
            lastNetworkHandoverMs = now;
            lastWasCellular = false;
            AppLogger.i(TAG, "⚡ PHYSICAL NETWORK SWITCH DETECTED: Cellular -> Wi-Fi! Initiating instant Wi-Fi Handover.");
            onNetworkSwitchedToWifi();
        }
    }

    private Network findActiveCellularNetwork() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M || appContext == null) {
            return null;
        }
        try {
            ConnectivityManager cm = (ConnectivityManager) appContext.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return null;
            Network best = null;
            Network[] all = cm.getAllNetworks();
            if (all != null) {
                for (Network net : all) {
                    if (net == null) continue;
                    NetworkCapabilities caps = cm.getNetworkCapabilities(net);
                    if (caps == null || !caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) continue;
                    if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) {
                        return net;
                    }
                    if (best == null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                        best = net;
                    }
                }
            }
            return best;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * Обработка мгновенного переключения с Wi-Fi на сотовую сеть.
     */
    public synchronized void onNetworkSwitchedToCellular() {
        AppLogger.i(TAG, "⚡ onNetworkSwitchedToCellular() invoked! Checking active VPN connection state...");
        WhitelistPoolManager.setLastKnownCellular(true);
        cellularWaveCursor.set(0);

        // 1. Очищаем резервный пул и очередь предыдущей сети
        standbyPool.clear();
        verifiedCellularQueue.clear();
        verifiedWifiQueue.clear();

        // 2. Привязываем underlying network к активному cellular Network (fallback null, если недоступно)
        GoblinVpnService.updateUnderlyingNetwork(findActiveCellularNetwork());

        if (AppAuthManager.isGuestMode(appContext)) {
            AppLogger.i(TAG, "Guest mode active: skipping runtime cellular auto-switch.");
            return;
        }

        // 3. Если VPN активен — переподключаем туннель на сотовую сеть
        VpnState state = GoblinVpnService.getCurrentState();
        if (state == VpnState.CONNECTING && GoblinVpnService.isWaveSelecting()) {
            AppLogger.i(TAG, "Cellular wave selection already active; skipping duplicate handover restart.");
            return;
        }
        if (state == VpnState.CONNECTED || state == VpnState.CONNECTING) {
            cancelPendingConnectRetry();
            connectRetryRound.set(0);
            handoverExecutor.execute(new Runnable() {
                @Override
                public void run() {
                    try {
                        // Give cellular modem 600ms grace period to initialize IP routing & cellular bearer
                        try {
                            Thread.sleep(600);
                        } catch (InterruptedException ignored) {}

                        if (GoblinVpnService.isExplicitUserDisconnect) return;

                        NetworkPreferences handoverPrefs = NetworkPreferences.getInstance(appContext);
                        VpnServer current = currentConnectedServer;

                        // Respect manual pinned server when Auto-Switch is OFF
                        if (!handoverPrefs.isAutoServerMode() && !handoverPrefs.isAutoSwitchServerEnabled() && current != null) {
                            AppLogger.i(TAG, "🔒 Network switched to Cellular, but manual server is pinned with Auto-Switch OFF. Reconnecting to same node: " + current.getDisplayName());
                            seamlessConnectToServer(current, "Переключение сети (выбранный узел закреплён)");
                            return;
                        }

                        boolean isAlreadyMobileProven = false;
                        int lastLatencyMs = (current != null) ? current.getPingMs() : -1;
                        if (current != null) {
                            MobileProvenConfigStorage provenStorage = MobileProvenConfigStorage.getInstance(appContext);
                            if (!"193.233.199.233".equals(current.getHost())
                                    && WhitelistPoolManager.getInstance(appContext).isWhitelistedForMobile(current.getHost())
                                    && WhitelistPoolManager.getInstance(appContext).isServerWhitelistedOrTagged(current)
                                    && provenStorage.isProven(current.getServerKey())) {
                                isAlreadyMobileProven = true;
                                try {
                                    List<VpnServer> provenList = provenStorage.getProvenMobileServers();
                                    if (provenList != null) {
                                        for (VpnServer ps : provenList) {
                                            if (ps != null && ps.getServerKey().equalsIgnoreCase(current.getServerKey())) {
                                                lastLatencyMs = ps.getPingMs();
                                                break;
                                            }
                                        }
                                    }
                                } catch (Throwable ignored) {}
                            }
                        }

                        if (isAlreadyMobileProven
                                && !isServerInCooldown(current.getServerKey())
                                && !ServerPenaltyManager.getInstance(appContext).isPenalized(current.getServerKey())
                                && lastLatencyMs > 0 && lastLatencyMs < 1500) {
                            AppLogger.i(TAG, "Active server is proven on cellular (lastLatency=" + lastLatencyMs
                                    + "ms). Connecting immediately with parallel warm-start verification...");
                            seamlessConnectToServer(current, "Переключение Wi-Fi -> Сотовая связь (мгновенно)", true);
                            return;
                        }

                        VpnServer sticky = null;
                        try {
                            sticky = MobileProvenConfigStorage.getInstance(appContext).getStickyMobileServer();
                        } catch (Throwable ignored) {}
                        if (sticky != null
                                && !isServerInCooldown(sticky.getServerKey())
                                && !ServerPenaltyManager.getInstance(appContext).isPenalized(sticky.getServerKey())) {
                            AppLogger.i(TAG, "⚡ [WarmHandover] Connecting immediately to remembered cellular node: "
                                    + sticky.getDisplayName() + " (parallel verification in progress)");
                            seamlessConnectToServer(sticky, "Переключение Wi-Fi -> Сотовая связь (сохранённый узел)", true);
                            return;
                        }

                        VpnServer queued = popVerifiedCellularServer();
                        if (queued != null) {
                            seamlessConnectToServer(queued, "Переключение Wi-Fi -> Сотовая связь (Queue)", false);
                        } else {
                            AppLogger.i(TAG, "Active server [" + (current != null ? current.getDisplayName() : "Unknown")
                                    + "] not verified on cellular; launching 8-server cellular wave handover...");
                            seamlessConnectToWaveSearch("Переключение Wi-Fi -> Сотовая связь (волновой подбор)");
                        }
                    } catch (Throwable t) {
                        Log.e(TAG, "Error in Cellular handover: " + t.getMessage(), t);
                    }
                }
            });
        }
    }

    /**
     * Обработка мгновенного переключения с сотовой сети на Wi-Fi.
     * Автоматически восстанавливает VPN-туннель на новом Wi-Fi интерфейсе.
     */
    public synchronized void onNetworkSwitchedToWifi() {
        AppLogger.i(TAG, "⚡ onNetworkSwitchedToWifi() invoked! Checking active VPN connection state...");

        VpnState state = GoblinVpnService.getCurrentState();
        if (state != VpnState.CONNECTED && state != VpnState.CONNECTING) {
            return;
        }

        if (!isWifiHandoverPending.compareAndSet(false, true)) {
            AppLogger.d(TAG, "Wi-Fi handover already in progress, debouncing duplicate request");
            return;
        }

        cancelPendingConnectRetry();
        connectRetryRound.set(0);
        standbyPool.clear();
        verifiedCellularQueue.clear();
        isEmergencySweeping.set(false);
        GoblinVpnService.updateUnderlyingNetwork(null);
        AppLogger.i(TAG, "⚡ Active VPN detected during Cellular -> Wi-Fi switch! Handover to Wi-Fi initiated...");
        WhitelistPoolManager.getInstance(appContext).refreshMobileBypassConfigsAsync(false);

        handoverExecutor.schedule(new Runnable() {
            @Override
            public void run() {
                boolean asyncHandoverDispatched = false;
                try {
                    VpnState st = GoblinVpnService.getCurrentState();
                    if (st != VpnState.CONNECTED && st != VpnState.CONNECTING) {
                        return;
                    }

                    final NetworkPreferences prefs = NetworkPreferences.getInstance(appContext);
                    String selectedHost = prefs.getSelectedServerHost();
                    boolean isCellular = WhitelistPoolManager.isRunningOnCellular(appContext);

                    VpnServer target = null;
                    VpnServer curActive = currentConnectedServer;

                    // 1. Strictly respect user's manual selected server (especially when Auto-Switch is OFF)
                    if (!prefs.isAutoServerMode()) {
                        if (curActive != null && (selectedHost == null || selectedHost.equalsIgnoreCase(curActive.getHost()))) {
                            target = curActive;
                        }
                        if (target == null && selectedHost != null && candidateServers != null) {
                            for (VpnServer s : candidateServers) {
                                if (s != null && selectedHost.equalsIgnoreCase(s.getHost()) && !MainActivity.isKnownDeadHost(s.getHost())) {
                                    target = s;
                                    break;
                                }
                            }
                        }
                        if (target == null && !prefs.isAutoSwitchServerEnabled()) {
                            return;
                        }
                    }

                    // 2. If Auto-Switch is OFF in Auto Mode and current server already works, keep it cleanly
                    if (target == null && !prefs.isAutoSwitchServerEnabled() && curActive != null) {
                        target = curActive;
                    }

                    // 3. On Cellular network: STRICTLY prioritize Sticky/Mobile Bypass Pool
                    if (target == null && isCellular) {
                        List<VpnServer> bypass = WhitelistPoolManager.getInstance(appContext).getMobileBypassServerPool(appContext);
                        List<VpnServer> candidates = new ArrayList<>();
                        if (bypass != null && !bypass.isEmpty()) {
                            for (VpnServer s : bypass) {
                                if (s != null && !"193.233.199.233".equals(s.getHost())
                                        && !MainActivity.isKnownDeadHost(s.getHost())
                                        && WhitelistPoolManager.getInstance(appContext).isWhitelistedForMobile(s.getHost())
                                        && !isServerInCooldown(s.getServerKey())
                                        && !ServerPenaltyManager.getInstance(appContext).isPenalized(s.getServerKey())) {
                                    candidates.add(s);
                                }
                            }
                        }
                        if (!candidates.isEmpty()) {
                            target = ServerPinger.preflightTelegramPingSync(candidates, CELLULAR_WAVE_TIMEOUT_MS);
                            if (target == null) target = candidates.get(0);
                        }
                        if (target == null && bypass != null && !bypass.isEmpty()) {
                            for (VpnServer bs : bypass) {
                                if (bs != null && !"193.233.199.233".equals(bs.getHost())
                                        && !MainActivity.isKnownDeadHost(bs.getHost())
                                        && WhitelistPoolManager.getInstance(appContext).isWhitelistedForMobile(bs.getHost())) {
                                    target = bs;
                                    break;
                                }
                            }
                        }
                    }

                    // 4. On Wi-Fi / Non-Cellular: popVerifiedWifiServer() -> selectWifiServerFast()
                    if (target == null && !isCellular) {
                        target = popVerifiedWifiServer();
                    }

                    if (target != null) {
                        AppLogger.i(TAG, "⚡ Reconnecting to verified node " + target.getDisplayName() + " [" + target.getHost() + "] on Wi-Fi interface...");
                        seamlessConnectToServer(target, "Переключение Сотовая связь -> Wi-Fi (Fast-Path)");
                        triggerImmediateBenchmark();
                    } else if (!isCellular) {
                        asyncHandoverDispatched = true;
                        AppLogger.i(TAG, "⚡ Verified Wi-Fi queue empty; running selectWifiServerFast()...");
                        selectWifiServerFast(new ServerSelectCallback() {
                            @Override
                            public void onServerSelected(VpnServer selected) {
                                try {
                                    if (GoblinVpnService.isExplicitUserDisconnect) return;
                                    VpnState nowSt = GoblinVpnService.getCurrentState();
                                    if (nowSt != VpnState.CONNECTED && nowSt != VpnState.CONNECTING) {
                                        return;
                                    }
                                    if (selected != null) {
                                        AppLogger.i(TAG, "⚡ [Wi-Fi Handover] Fast-race selected " + selected.getDisplayName() + " [" + selected.getHost() + "]");
                                        seamlessConnectToServer(selected, "Переключение Сотовая связь -> Wi-Fi (Fast-Race)");
                                    } else {
                                        triggerPersistentRetryRound(null, false);
                                    }
                                } finally {
                                    isWifiHandoverPending.set(false);
                                }
                            }
                        });
                    } else {
                        AppLogger.i(TAG, "⚡ No cached server, launching cellular wave search...");
                        seamlessConnectToWaveSearch("Переключение сети (волновой подбор)");
                    }
                } catch (Throwable t) {
                    Log.e(TAG, "Error in Wi-Fi handover: " + t.getMessage(), t);
                } finally {
                    if (!asyncHandoverDispatched) {
                        isWifiHandoverPending.set(false);
                    }
                }
            }
        }, 300, TimeUnit.MILLISECONDS);
    }

    public void setCandidateServers(List<VpnServer> servers) {
        if (servers == null || servers.isEmpty()) return;
        candidateServers.clear();
        candidateServers.addAll(servers);
        if (standbyPool.isEmpty()) {
            triggerImmediateBenchmark();
        }
    }

    public List<VpnServer> getStandbyPool() {
        if (standbyPool.isEmpty() || (SystemClock.elapsedRealtime() - standbyPoolTimestampMs) > STANDBY_FRESHNESS_TTL_MS) {
            return Collections.emptyList();
        }
        return Collections.unmodifiableList(new ArrayList<>(standbyPool));
    }

    public synchronized void onVpnConnected(VpnServer server) {
        cancelPendingConnectRetry();
        connectRetryRound.set(0);
        this.currentConnectedServer = server;
        this.lastSwitchTimestampMs = SystemClock.elapsedRealtime();
        this.connectedSessionStartMs = this.lastSwitchTimestampMs;
        this.consecutiveDegradationCount = 0;
        this.consecutiveDropCount = 0;
        this.lastTrafficRxBytes = TrafficStats.getUidRxBytes(Process.myUid());
        this.lastTrafficTimestampMs = SystemClock.elapsedRealtime();
        this.lastKeepAliveRxBytes = this.lastTrafficRxBytes;
        this.initialFailoverAttempts.set(0);
        this.emergencySweepRetries.set(0);

        if (server != null) {
            ServerPenaltyManager.getInstance(appContext).recordSuccess(server.getServerKey());
        }

        // Refill local mobile whitelist & bypass pool through the live 10810 tunnel after 2.5s
        scheduler.schedule(new Runnable() {
            @Override
            public void run() {
                try {
                    if (GoblinVpnService.getCurrentState() != VpnState.CONNECTED) {
                        return;
                    }
                    WhitelistPoolManager wpm = WhitelistPoolManager.getInstance(appContext);
                    wpm.refreshMobileBypassConfigsAsync(false);
                    wpm.refreshWhitelistAsync(null);
                } catch (Throwable ignored) {}
            }
        }, 2500L, TimeUnit.MILLISECONDS);

        startMonitoring();
    }

    public synchronized void onVpnDisconnected() {
        VpnServer prev = this.currentConnectedServer;
        if (prev != null && this.connectedSessionStartMs > 0L) {
            long durMs = Math.max(0L, SystemClock.elapsedRealtime() - this.connectedSessionStartMs);
            boolean cellular = WhitelistPoolManager.isRunningOnCellular(appContext);
            CellularConfigScorer.recordSessionStability(appContext, cfgId(prev), cellular, durMs);
        }
        this.connectedSessionStartMs = 0L;
        this.currentConnectedServer = null;
        this.consecutiveSwitchCount = 0;
        this.consecutiveDropCount = 0;
        this.consecutiveDegradationCount = 0;
        this.currentSwitchCooldownMs = BASE_SWITCH_COOLDOWN_MS;
        if (GoblinVpnService.isExplicitUserDisconnect || !hasPendingConnectRetry()) {
            cancelPendingConnectRetry();
            connectRetryRound.set(0);
        } else {
            AppLogger.i(TAG, "⏳ Preserving pending persistent retry round #" + connectRetryRound.get()
                    + " across non-explicit disconnect.");
        }
        stopMonitoring();
    }

    /**
     * Вызывается службой GoblinVpnService при неожиданном обрыве туннеля сотовой вышкой
     * или непредвиденном завершении цикла Xray.
     */
    public synchronized void onTunnelDroppedUnexpectedly(VpnServer failedServer, String reason) {
        final NetworkPreferences prefs = NetworkPreferences.getInstance(appContext);
        boolean isCellular = WhitelistPoolManager.isRunningOnCellular(appContext);

        // If Auto-Switch is OFF or user locked a manual server with Auto-Switch OFF, never switch servers!
        if (!prefs.isAutoSwitchServerEnabled()) {
            AppLogger.w(TAG, "🔒 Tunnel dropped with Auto-Switch OFF; not switching servers.");
            if (!prefs.isAutoServerMode() && failedServer != null) {
                GoblinVpnService.onPinnedConnectionFailed(failedServer,
                        "Соединение разорвано на " + failedServer.getDisplayName() + " (автопереключение выключено)");
            } else {
                GoblinVpnService.onPinnedConnectionFailed(failedServer,
                        "Соединение разорвано (автопереключение выключено)");
            }
            return;
        }
        if (failedServer != null) {
            recordServerFailure(failedServer.getServerKey());
            recordSwitchedServer(failedServer.getServerKey());
            if (connectedSessionStartMs > 0L) {
                long durMs = Math.max(0L, SystemClock.elapsedRealtime() - connectedSessionStartMs);
                CellularConfigScorer.recordSessionStability(appContext, cfgId(failedServer), isCellular, durMs);
            }
            if (isCellular) {
                MobileProvenConfigStorage.getInstance(appContext).recordFailure(failedServer.getServerKey());
            } else {
                MobileProvenConfigStorage.getInstance(appContext).recordWifiFailure(failedServer.getServerKey());
            }
        }
        if (NodeRegistry.isNodeEnabled(NodeId.PREDICTIVE_ROUTING)) {
            try {
                PredictiveRoutingNode pr = PredictiveRoutingNode.getInstance();
                if (pr.isInitialized()) {
                    long elapsedSinceSwitch = SystemClock.elapsedRealtime() - pendingPredictiveFeedbackMs;
                    if (pendingPredictiveFeedback && elapsedSinceSwitch < 25_000L) {
                        pendingPredictiveFeedback = false;
                        pr.recordOnlineOutcome(OnlineCalibrationLayer.OutcomeType.FALSE_POSITIVE_SWITCH, isCellular ? "cellular" : "wifi");
                    } else {
                        pr.recordOnlineOutcome(OnlineCalibrationLayer.OutcomeType.MISSED_DEGRADATION, isCellular ? "cellular" : "wifi");
                    }
                }
            } catch (Throwable ignored) {}
        }
        AppLogger.w(TAG, "⚡ Unexpected tunnel drop detected: " + reason);

        VpnServer next = null;

        // On Cellular: Instant 0ms failover to #2/#3 from wave queue, else launch 5-server Telegram wave probe
        if (isCellular) {
            if (failedServer != null) {
                sessionHandshakeFailedKeys.add(failedServer.getServerKey().toLowerCase(Locale.ROOT));
            }
            next = popVerifiedCellularServer();
            if (next != null) {
                AppLogger.i(TAG, "⚡ [Drop Failover] Switching immediately (0ms) to queued #next server: "
                        + next.getDisplayName() + " [" + next.getHost() + "] (" + next.getPingMs() + "ms)");
                seamlessConnectToServer(next, reason);
                triggerImmediateBenchmark();
            } else {
                AppLogger.i(TAG, "⚡ [Drop Failover] Queue empty on cellular; launching 5-server wave recovery...");
                seamlessConnectToWaveSearch(reason);
            }
            return;
        } else {
            // Wi-Fi: check verifiedWifiQueue first, then standbyPool
            next = popVerifiedWifiServer();
            while (next == null && !standbyPool.isEmpty()) {
                VpnServer cand = standbyPool.remove(0);
                if (cand != null && !isServerInCooldown(cand.getServerKey()) && !isRecentlySwitched(cand.getServerKey())
                        && !ServerPenaltyManager.getInstance(appContext).isPenalized(cand.getServerKey())
                        && !MainActivity.isKnownDeadHost(cand.getHost())) {
                    next = cand;
                    break;
                }
            }
        }

        // On Wi-Fi: check Community Top nodes
        if (next == null && !isCellular) {
            try {
                List<VpnServer> communityTop = CommunityPoolManager.getInstance(appContext).getTopCommunityServers();
                if (communityTop != null && !communityTop.isEmpty()) {
                    for (VpnServer c : communityTop) {
                        if (c != null && !isServerInCooldown(c.getServerKey()) && !isRecentlySwitched(c.getServerKey())
                                && !ServerPenaltyManager.getInstance(appContext).isPenalized(c.getServerKey())
                                && !MainActivity.isKnownDeadHost(c.getHost())) {
                            next = c;
                            AppLogger.i(TAG, "⚡ Initial failover selected Community Top node: " + c.getDisplayName());
                            break;
                        }
                    }
                }
            } catch (Throwable ignored) {}
        }

        if (next == null) {
            next = pickNextEligibleCandidate(failedServer);
        }

        if (next != null) {
            AppLogger.i(TAG, "⚡ Auto-recovery: switching to standby server " + next.getDisplayName() + " [" + next.getHost() + "]");
            seamlessConnectToServer(next, reason);
            triggerImmediateBenchmark();
        } else {
            AppLogger.i(TAG, "⚡ Auto-recovery: standby pool empty, launching emergency full-pool sweep across all 54 bypass nodes...");
            performEmergencyFullPoolSearchAndSwitch(reason);
        }
    }

    public synchronized void onAutoSwitchPreferenceChanged() {
        final NetworkPreferences prefs = NetworkPreferences.getInstance(appContext);
        if (prefs.isAutoSwitchServerEnabled()) {
            if (GoblinVpnService.getCurrentState() == VpnState.CONNECTED) {
                startMonitoring();
            }
        } else {
            cancelHealthCheck();
        }
    }

    private synchronized void startMonitoring() {
        if (isRunning) return;
        isRunning = true;
        AppLogger.i(TAG, "Starting AutoSwitchEngine monitoring...");

        triggerImmediateBenchmark();

        // 1. Двухминутный бенчмарк горячего пула
        benchmarkSchedule = scheduler.scheduleWithFixedDelay(new Runnable() {
            @Override
            public void run() {
                runStandbyBenchmark();
            }
        }, BENCHMARK_INTERVAL_SECONDS, BENCHMARK_INTERVAL_SECONDS, TimeUnit.SECONDS);

        // 2. Периодическая проверка качества соединения только при включённом автопереключении
        final NetworkPreferences prefs = NetworkPreferences.getInstance(appContext);
        if (prefs.isAutoSwitchServerEnabled()) {
            startHealthCheckSchedule();
        }

        // 3. Keepalive пинг каждые 20 секунд для сотовых операторов
        startKeepAliveSchedule();
    }

    private synchronized void startHealthCheckSchedule() {
        cancelHealthCheck();
        healthSchedule = scheduler.scheduleWithFixedDelay(new Runnable() {
            @Override
            public void run() {
                checkConnectionHealth();
            }
        }, 2, HEALTH_CHECK_INTERVAL_SECONDS, TimeUnit.SECONDS);
    }

    private synchronized void cancelHealthCheck() {
        if (healthSchedule != null) {
            healthSchedule.cancel(false);
            healthSchedule = null;
        }
    }

    private synchronized void startKeepAliveSchedule() {
        cancelKeepAliveSchedule();
        lastKeepAlivePingMs = SystemClock.elapsedRealtime();
        keepAliveSchedule = scheduler.scheduleWithFixedDelay(new Runnable() {
            @Override
            public void run() {
                try {
                    // Battery Guard: never send keepalive pings while screen stays OFF;
                    // instant onScreenWakeHealthCheck() recovers the millisecond the screen wakes.
                    if (!isScreenOn()) {
                        return;
                    }
                    if (GoblinVpnService.getCurrentState() != VpnState.CONNECTED) {
                        return;
                    }
                    boolean isCellular = (defaultNetworkCallback != null)
                            ? lastWasCellular
                            : WhitelistPoolManager.isRunningOnCellular(appContext);
                    long now = SystemClock.elapsedRealtime();
                    long intervalMs = isCellular
                            ? (KEEP_ALIVE_INTERVAL_SECONDS * 1000L)
                            : (WIFI_KEEPALIVE_INTERVAL_SEC * 1000L);
                    if (lastKeepAlivePingMs > 0L && (now - lastKeepAlivePingMs) < intervalMs) {
                        return;
                    }
                    long curRx = TrafficStats.getUidRxBytes(Process.myUid());
                    if (curRx == TrafficStats.UNSUPPORTED) {
                        curRx = TrafficStats.getTotalRxBytes();
                    }
                    long deltaBytes = (lastKeepAliveRxBytes > 0 && curRx >= lastKeepAliveRxBytes)
                            ? (curRx - lastKeepAliveRxBytes) : 0L;
                    lastKeepAliveRxBytes = curRx;
                    lastKeepAlivePingMs = now;
                    if (deltaBytes > 1024L) {
                        return; // Recent traffic already kept NAT alive
                    }
                    if (isKeepAliveInFlight.compareAndSet(false, true)) {
                        try {
                            int kaDelay = GoblinVpnService.measureActiveTunnelDelay(ServerPinger.HTTPS_204_CLOUDFLARE, 3500);
                            if (kaDelay <= 0) {
                                GoblinVpnService.measureActiveTunnelDelay(ServerPinger.HTTPS_204_GSTATIC, 3500);
                            }
                        } finally {
                            isKeepAliveInFlight.set(false);
                        }
                    }
                } catch (Exception ignored) {}
            }
        }, 15L, 15L, TimeUnit.SECONDS);
    }

    /**
     * Immediate non-blocking wake health probe triggered on ACTION_SCREEN_ON / ACTION_USER_PRESENT.
     * Verifies OS tunnel truth and Doze NAT liveness (2000ms + 1000ms retry), recovering or syncing state.
     */
    public void onScreenWakeHealthCheck() {
        long now = SystemClock.elapsedRealtime();
        if (now - lastWakeCheckMs < 1500L) {
            return;
        }
        if (!isWakeChecking.compareAndSet(false, true)) {
            return;
        }
        lastWakeCheckMs = now;
        scheduler.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    if (GoblinVpnService.isExplicitUserDisconnect
                            || GoblinVpnService.getCurrentState() != VpnState.CONNECTED) {
                        return;
                    }
                    final NetworkPreferences prefs = NetworkPreferences.getInstance(appContext);
                    VpnServer active = currentConnectedServer;

                    if (!GoblinVpnService.isTunnelActuallyAlive(appContext)) {
                        AppLogger.w(TAG, "⚠️ [WakeCheck] OS/Xray tunnel dead on screen wake!");
                        if (!AppAuthManager.isGuestMode(appContext) && (prefs.isAutoSwitchServerEnabled() || prefs.isAutoServerMode())) {
                            recoverAfterWakeDrop(active, "Туннель остановлен системой в режиме сна");
                        } else {
                            GoblinVpnService.syncDisconnectedFromSystem(appContext);
                        }
                        return;
                    }

                    int delay = GoblinVpnService.measureActiveTunnelDelay(ServerPinger.HTTPS_204_CLOUDFLARE, 2000);
                    if (delay > 0) {
                        GoblinVpnService.updateLivePing(delay);
                        AppLogger.d(TAG, "✅ [WakeCheck] Tunnel alive on screen wake (" + delay + "ms)");
                        return;
                    }

                    if (GoblinVpnService.isExplicitUserDisconnect
                            || GoblinVpnService.getCurrentState() != VpnState.CONNECTED) {
                        return;
                    }

                    // Stalled behind Doze NAT? Fast retry once on secondary HTTPS target
                    delay = GoblinVpnService.measureActiveTunnelDelay(ServerPinger.HTTPS_204_GSTATIC, 1500);
                    if (delay > 0) {
                        GoblinVpnService.updateLivePing(delay);
                        AppLogger.d(TAG, "✅ [WakeCheck] Tunnel alive on wake retry (" + delay + "ms)");
                        return;
                    }

                    if (GoblinVpnService.isExplicitUserDisconnect
                            || GoblinVpnService.getCurrentState() != VpnState.CONNECTED) {
                        return;
                    }

                    AppLogger.w(TAG, "⚠️ [WakeCheck] Tunnel stalled after standby (Doze NAT). Initiating recovery/sync...");
                    if (!AppAuthManager.isGuestMode(appContext) && (prefs.isAutoSwitchServerEnabled() || prefs.isAutoServerMode())) {
                        recoverAfterWakeDrop(active, "Зависание туннеля после сна (Doze NAT)");
                    } else {
                        GoblinVpnService.syncDisconnectedFromSystem(appContext);
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "onScreenWakeHealthCheck error: " + t.getMessage());
                } finally {
                    isWakeChecking.set(false);
                }
            }
        });
    }

    private final AtomicBoolean brokenHttpsCheckInFlight = new AtomicBoolean(false);

    public void reportBrokenHttpsOnCurrentNode(final String reason) {
        if (AppAuthManager.isGuestMode(appContext)) {
            return;
        }
        if (GoblinVpnService.isExplicitUserDisconnect
                || GoblinVpnService.getCurrentState() != VpnState.CONNECTED) {
            return;
        }
        if (!brokenHttpsCheckInFlight.compareAndSet(false, true)) {
            return;
        }
        scheduler.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    if (GoblinVpnService.isExplicitUserDisconnect
                            || GoblinVpnService.getCurrentState() != VpnState.CONNECTED) {
                        return;
                    }
                    int cfHttps = GoblinVpnService.measureActiveTunnelDelay(ServerPinger.HTTPS_204_CLOUDFLARE, 2500);
                    int gsHttps = cfHttps > 0 ? cfHttps : GoblinVpnService.measureActiveTunnelDelay(ServerPinger.HTTPS_204_GSTATIC, 2500);
                    if (gsHttps > 0) {
                        return;
                    }
                    final NetworkPreferences prefs = NetworkPreferences.getInstance(appContext);
                    VpnServer active = currentConnectedServer;
                    if (active != null) {
                        recordServerFailure(active.getServerKey());
                        boolean isCell = WhitelistPoolManager.isRunningOnCellular(appContext);
                        if (isCell) {
                            MobileProvenConfigStorage.getInstance(appContext).recordFailure(active.getServerKey());
                        } else {
                            MobileProvenConfigStorage.getInstance(appContext).recordWifiFailure(active.getServerKey());
                        }
                    }
                    if (prefs.isAutoSwitchServerEnabled() || prefs.isAutoServerMode()) {
                        AppLogger.w(TAG, "⚡ Broken HTTPS egress detected on active node (" + reason + "); switching node...");
                        recoverAfterWakeDrop(active, reason != null ? reason : "Разрыв HTTPS на текущем узле");
                    }
                } catch (Throwable ignored) {
                } finally {
                    brokenHttpsCheckInFlight.set(false);
                }
            }
        });
    }

    private void recoverAfterWakeDrop(final VpnServer stalledServer, final String reason) {
        if (GoblinVpnService.isExplicitUserDisconnect) return;
        if (AppAuthManager.isGuestMode(appContext)) {
            GoblinVpnService.syncDisconnectedFromSystem(appContext);
            return;
        }
        final NetworkPreferences prefs = NetworkPreferences.getInstance(appContext);
        if (prefs.isAutoSwitchServerEnabled()) {
            onTunnelDroppedUnexpectedly(stalledServer, reason);
            return;
        }
        if (!prefs.isAutoServerMode()) {
            GoblinVpnService.syncDisconnectedFromSystem(appContext);
            return;
        }

        boolean isCellular = WhitelistPoolManager.isRunningOnCellular(appContext);
        if (isCellular) {
            VpnServer next = popVerifiedCellularServer();
            if (next != null) {
                seamlessConnectToServer(next, reason);
            } else if (stalledServer != null && !isServerInCooldown(stalledServer.getServerKey())) {
                seamlessConnectToServer(stalledServer, reason);
            } else {
                seamlessConnectToWaveSearch(reason);
            }
        } else {
            VpnServer next = popVerifiedWifiServer();
            if (next != null) {
                seamlessConnectToServer(next, reason);
            } else {
                selectWifiServerFast(new ServerSelectCallback() {
                    @Override
                    public void onServerSelected(VpnServer selected) {
                        if (GoblinVpnService.isExplicitUserDisconnect) return;
                        if (selected != null) {
                            seamlessConnectToServer(selected, reason);
                        } else if (stalledServer != null) {
                            seamlessConnectToServer(stalledServer, reason);
                        } else if (prefs.isAutoServerMode() || prefs.isAutoSwitchServerEnabled()) {
                            triggerPersistentRetryRound(null, false);
                        } else {
                            GoblinVpnService.syncDisconnectedFromSystem(appContext);
                        }
                    }
                });
            }
        }
    }

    private synchronized void cancelKeepAliveSchedule() {
        if (keepAliveSchedule != null) {
            keepAliveSchedule.cancel(false);
            keepAliveSchedule = null;
        }
    }

    private synchronized void stopMonitoring() {
        isRunning = false;
        if (benchmarkSchedule != null) {
            benchmarkSchedule.cancel(false);
            benchmarkSchedule = null;
        }
        cancelHealthCheck();
        cancelKeepAliveSchedule();
        AppLogger.i(TAG, "Stopped AutoSwitchEngine monitoring.");
    }

    public void triggerImmediateBenchmark() {
        scheduler.execute(new Runnable() {
            @Override
            public void run() {
                runStandbyBenchmark();
            }
        });
    }

    /**
     * Экстренный перебор ВСЕГО пула (все 54+ конфига) скользящими батчами.
     */
    public void performEmergencyFullPoolSearchAndSwitch(final String reason) {
        if (GoblinVpnService.isExplicitUserDisconnect) {
            return;
        }
        if (!isEmergencySweeping.compareAndSet(false, true)) {
            return;
        }

        scheduler.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    if (GoblinVpnService.isExplicitUserDisconnect) {
                        return;
                    }
                    AppLogger.i(TAG, "🔍 Starting emergency mobile bypass sweep across full pool (Reason: " + reason + ")...");
                    WhitelistPoolManager whitelist = WhitelistPoolManager.getInstance(appContext);
                    List<VpnServer> allBypass = whitelist.getMobileBypassServerPool(appContext);
                    if (allBypass == null || allBypass.isEmpty()) {
                        allBypass = candidateServers;
                    }
                    if (allBypass == null || allBypass.isEmpty()) {
                        AppLogger.w(TAG, "No candidate bypass servers found in storage!");
                        triggerPersistentRetryRound(currentConnectedServer, WhitelistPoolManager.isRunningOnCellular(appContext));
                        return;
                    }

                    final VpnServer active = currentConnectedServer;
                    List<VpnServer> eligible = new ArrayList<>();
                    for (VpnServer s : allBypass) {
                        if (s == null) continue;
                        if (active != null && s.getServerKey().equalsIgnoreCase(active.getServerKey())) {
                            continue;
                        }
                        if (isServerInCooldown(s.getServerKey())) {
                            continue;
                        }
                        eligible.add(s);
                    }

                    // Если все узлы в штрафном боксе — сбрасываем штрафы для повторного круга
                    if (eligible.isEmpty()) {
                        AppLogger.i(TAG, "All bypass servers were on cooldown. Resetting cooldowns for second sweep...");
                        failedServerCooldowns.clear();
                        for (VpnServer s : allBypass) {
                            if (s == null) continue;
                            if (active != null && s.getServerKey().equalsIgnoreCase(active.getServerKey())) continue;
                            eligible.add(s);
                        }
                    }

                    int total = eligible.size();
                    if (total == 0) {
                        AppLogger.w(TAG, "No eligible servers to sweep!");
                        triggerPersistentRetryRound(active, WhitelistPoolManager.isRunningOnCellular(appContext));
                        return;
                    }

                    int startCursor = mobilePoolCursor % total;
                    VpnServer workingNode = null;
                    List<VpnServer> standbyCandidates = new ArrayList<>();

                    for (int offset = 0; offset < total; offset += BATCH_TEST_SIZE) {
                        if (GoblinVpnService.isExplicitUserDisconnect) {
                            return;
                        }
                        List<VpnServer> currentBatch = new ArrayList<>();
                        for (int i = 0; i < BATCH_TEST_SIZE && (offset + i) < total; i++) {
                            int idx = (startCursor + offset + i) % total;
                            currentBatch.add(eligible.get(idx));
                        }

                        final CountDownLatch latch = new CountDownLatch(currentBatch.size());
                        final List<VpnServer> batchAlive = Collections.synchronizedList(new ArrayList<VpnServer>());

                        for (final VpnServer candidate : currentBatch) {
                            benchmarkWorkerPool.execute(new Runnable() {
                                @Override
                                public void run() {
                                    try {
                                        int ping = measureServerRtt(candidate);
                                        if (ping > 0 && ping < 3200) {
                                            candidate.setPingMs(ping);
                                            candidate.setAlive(true);
                                            batchAlive.add(candidate);
                                        } else {
                                            failedServerCooldowns.put(candidate.getServerKey(), SystemClock.elapsedRealtime() + 60_000L);
                                        }
                                    } catch (Exception ignored) {
                                        failedServerCooldowns.put(candidate.getServerKey(), SystemClock.elapsedRealtime() + 60_000L);
                                    } finally {
                                        latch.countDown();
                                    }
                                }
                            });
                        }

                        latch.await(3000, TimeUnit.MILLISECONDS);

                        if (!batchAlive.isEmpty()) {
                            Collections.sort(batchAlive, new Comparator<VpnServer>() {
                                @Override
                                public int compare(VpnServer a, VpnServer b) {
                                    return Integer.compare(a.getPingMs(), b.getPingMs());
                                }
                            });

                            workingNode = batchAlive.remove(0);
                            standbyCandidates.addAll(batchAlive);
                            mobilePoolCursor = (startCursor + offset + BATCH_TEST_SIZE) % total;
                            break;
                        }
                    }

                    if (GoblinVpnService.isExplicitUserDisconnect) {
                        return;
                    }

                    if (workingNode != null) {
                        emergencySweepRetries.set(0);
                        AppLogger.i(TAG, "✅ Found working bypass node: " + workingNode.getDisplayName()
                                + " [" + workingNode.getHost() + "] Ping=" + workingNode.getPingMs() + "ms");

                        standbyPool.clear();
                        standbyPoolTimestampMs = SystemClock.elapsedRealtime();
                        for (int i = 0; i < Math.min(standbyCandidates.size(), STANDBY_POOL_SIZE); i++) {
                            standbyPool.add(standbyCandidates.get(i));
                        }

                        seamlessConnectToServer(workingNode, reason);
                    } else {
                        int retryCount = emergencySweepRetries.incrementAndGet();
                        if (retryCount > MAX_EMERGENCY_SWEEP_RETRIES) {
                            AppLogger.w(TAG, "🔄 Emergency pool sweep exceeded " + MAX_EMERGENCY_SWEEP_RETRIES
                                    + " retries without finding a working node. Falling back to persistent retry orchestrator...");
                            emergencySweepRetries.set(0);
                            triggerPersistentRetryRound(active, WhitelistPoolManager.isRunningOnCellular(appContext));
                        } else {
                            AppLogger.w(TAG, "Full pool sweep completed (" + retryCount + "/" + MAX_EMERGENCY_SWEEP_RETRIES
                                    + "), no nodes responded. Retrying in 8s...");
                            scheduler.schedule(new Runnable() {
                                @Override
                                public void run() {
                                    if (!GoblinVpnService.isExplicitUserDisconnect) {
                                        performEmergencyFullPoolSearchAndSwitch("Повторная попытка после неудачного перебора");
                                    }
                                }
                            }, 8, TimeUnit.SECONDS);
                        }
                    }

                } catch (Exception e) {
                    Log.e(TAG, "Error during emergency bypass sweep: " + e.getMessage(), e);
                } finally {
                    isEmergencySweeping.set(false);
                }
            }
        });
    }

    private boolean isScreenOn() {
        try {
            PowerManager pm = (PowerManager) appContext.getSystemService(Context.POWER_SERVICE);
            if (pm != null) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT_WATCH) {
                    return pm.isInteractive();
                } else {
                    @SuppressWarnings("deprecation")
                    boolean on = pm.isScreenOn();
                    return on;
                }
            }
        } catch (Throwable ignored) {}
        return true;
    }

    /**
     * Фоновый бенчмарк: тестирует доступные узлы и обновляет горячий резерв (Hot Standby).
     */
    private void runStandbyBenchmark() {
        final NetworkPreferences prefs = NetworkPreferences.getInstance(appContext);
        boolean isCellular = WhitelistPoolManager.isRunningOnCellular(appContext);
        if (isCellular && !prefs.isAutoSwitchServerEnabled()) {
            return; // Zero background cellular benchmarking when Auto-Switch is OFF
        }
        if (!isScreenOn()) {
            return; // Save battery: skip background 5-server benchmarks while screen is OFF
        }
        long nowBenchCheckMs = SystemClock.elapsedRealtime();
        if (standbyPool.size() >= STANDBY_POOL_SIZE && (nowBenchCheckMs - standbyPoolTimestampMs) < STANDBY_FRESHNESS_TTL_MS) {
            return; // Standby pool is already full and fresh
        }
        if (!isCellular && !prefs.isAutoSwitchServerEnabled()
                && !verifiedWifiQueue.isEmpty()
                && (nowBenchCheckMs - verifiedWifiQueueTimestampMs) < STANDBY_FRESHNESS_TTL_MS) {
            return; // One-shot Wi-Fi pre-warm already populated when Auto-Switch is OFF
        }

        if (!isBenchmarking.compareAndSet(false, true)) {
            return;
        }

        try {
            // Save cellular data & battery: never run continuous 5-node background sweeps while connected on mobile!
            if (isCellular && GoblinVpnService.getCurrentState() == VpnState.CONNECTED) {
                AppLogger.d(TAG, "Skipping periodic standby benchmark on cellular while tunnel is connected (saving mobile traffic).");
                return;
            }
            List<VpnServer> poolCandidates = new ArrayList<>();

            if (isCellular) {
                // Cellular: prioritize proven mobile bypass pool
                List<VpnServer> mobilePool = WhitelistPoolManager.getInstance(appContext).getMobileBypassServerPool(appContext);
                if (mobilePool != null && !mobilePool.isEmpty()) {
                    poolCandidates.addAll(mobilePool);
                }
            } else {
                // Wi-Fi: prioritize proven Wi-Fi + candidateServers + commTop BEFORE mobilePool
                poolCandidates.addAll(assembleWifiCandidateOrder(false));
            }

            if (poolCandidates.isEmpty()) {
                return;
            }

            final VpnServer active = currentConnectedServer;
            List<VpnServer> filtered = new ArrayList<>();
            for (VpnServer s : poolCandidates) {
                if (s == null) continue;
                if (active != null && s.getServerKey().equalsIgnoreCase(active.getServerKey())) {
                    continue;
                }
                if (isServerInCooldown(s.getServerKey())) {
                    continue;
                }
                filtered.add(s);
            }

            if (filtered.isEmpty()) {
                filtered.addAll(poolCandidates);
            }

            int total = filtered.size();
            int startIdx = (isCellular ? mobilePoolCursor : standbyPoolCursor) % total;
            int countToTest = Math.min(total, BATCH_TEST_SIZE); // 5 servers per wave

            final List<VpnServer> testBatch = new ArrayList<>();
            for (int i = 0; i < countToTest; i++) {
                testBatch.add(filtered.get((startIdx + i) % total));
            }

            if (isCellular) {
                mobilePoolCursor = (startIdx + countToTest) % total;
            } else {
                standbyPoolCursor = (startIdx + countToTest) % total;
            }

            int waveTimeoutMs = isCellular ? CELLULAR_WAVE_TIMEOUT_MS : WIFI_WAVE_TIMEOUT_MS;
            List<VpnServer> aliveServers = ServerPinger.benchmarkBatchSync(testBatch, waveTimeoutMs);
            if (!aliveServers.isEmpty()) {
                for (VpnServer alive : aliveServers) {
                    reportCommunityStats(alive, alive.getPingMs(), 0);
                }
                long nowBenchTs = SystemClock.elapsedRealtime();
                standbyPool.clear();
                standbyPoolTimestampMs = nowBenchTs;
                if (isCellular) {
                    verifiedQueueTimestampMs = nowBenchTs;
                    // Add fresh responsive cellular backups into verifiedCellularQueue (avoiding duplicates)
                    for (VpnServer alive : aliveServers) {
                        boolean dup = false;
                        for (VpnServer q : verifiedCellularQueue) {
                            if (q != null && q.getServerKey().equalsIgnoreCase(alive.getServerKey())) {
                                dup = true;
                                break;
                            }
                        }
                        if (!dup && verifiedCellularQueue.size() < 6) {
                            verifiedCellularQueue.add(alive);
                        }
                    }
                } else {
                    verifiedWifiQueueTimestampMs = nowBenchTs;
                    for (VpnServer alive : aliveServers) {
                        boolean dup = false;
                        for (VpnServer q : verifiedWifiQueue) {
                            if (q != null && q.getServerKey().equalsIgnoreCase(alive.getServerKey())) {
                                dup = true;
                                break;
                            }
                        }
                        if (!dup && verifiedWifiQueue.size() < 6) {
                            verifiedWifiQueue.offer(alive);
                        }
                    }
                }
                for (int i = 0; i < Math.min(aliveServers.size(), STANDBY_POOL_SIZE); i++) {
                    standbyPool.add(aliveServers.get(i));
                }

                AppLogger.i(TAG, "Standby Hot Pool refreshed (" + testBatch.size() + "-wide batch, cellular=" + isCellular
                        + "): standby=" + standbyPool.size()
                        + ", verifiedQueue=" + (isCellular ? verifiedCellularQueue.size() : verifiedWifiQueue.size()));
            } else {
                AppLogger.d(TAG, "Standby Hot Pool batch had 0 responsive nodes (" + testBatch.size() + " probed); cursor advanced.");
            }

        } catch (Exception e) {
            Log.w(TAG, "Standby benchmark error: " + e.getMessage());
        } finally {
            isBenchmarking.set(false);
        }
    }

    private int measureServerRtt(VpnServer server) {
        if (server == null) return -1;
        String host = server.getHost();
        if (host != null) {
            if (host.startsWith("172.64.") || host.startsWith("172.67.") || host.startsWith("104.") || "spacex.com".equalsIgnoreCase(host) || "87.228.101.3".equals(host)) {
                return -1;
            }
        }
        try {
            // 1. Полноценная проверка через Libv2ray с измерением сквозной задержки
            int realDelay = ServerPinger.measureRealProxyDelay(server, 2500);
            if (realDelay >= 20) return realDelay;

            // 2. Резервная прямая TLS проверка сокета ТОЛЬКО для Reality нод
            if (server.isReality()) {
                int directRtt = ServerPinger.pingServerDirect(server, 2500);
                if (directRtt >= 20) return directRtt;
            }

            return -1;
        } catch (Exception e) {
            return -1;
        }
    }

    /**
     * Проверка состояния туннеля и сете-адаптивное обнаружение деградации.
     */
    private void checkConnectionHealth() {
        if (GoblinVpnService.getCurrentState() != VpnState.CONNECTED) {
            return;
        }

        // ПЕРВЫМ ДЕЛОМ: Проверка физического переключения сети Wi-Fi <-> Сотовая сеть (только fallback, если NetworkCallback недоступен)
        long now = SystemClock.elapsedRealtime();
        boolean isCellular;
        if (defaultNetworkCallback != null) {
            isCellular = lastWasCellular;
        } else {
            isCellular = WhitelistPoolManager.isRunningOnCellular(appContext);
            if (isCellular && !lastWasCellular) {
                if (now - lastNetworkHandoverMs >= 800L) {
                    lastNetworkHandoverMs = now;
                    lastWasCellular = true;
                    consecutiveSwitchCount = 0; // Сброс бэкоффа при смене типа физической сети
                    currentSwitchCooldownMs = BASE_SWITCH_COOLDOWN_MS;
                    AppLogger.i(TAG, "⚡ Polling detected Wi-Fi -> Cellular transition.");
                    onNetworkSwitchedToCellular();
                    return;
                }
            } else if (!isCellular && lastWasCellular) {
                if (now - lastNetworkHandoverMs >= 800L) {
                    lastNetworkHandoverMs = now;
                    lastWasCellular = false;
                    consecutiveSwitchCount = 0; // Сброс бэкоффа при смене типа физической сети
                    currentSwitchCooldownMs = BASE_SWITCH_COOLDOWN_MS;
                    AppLogger.i(TAG, "⚡ Polling detected Cellular -> Wi-Fi transition.");
                    onNetworkSwitchedToWifi();
                    return;
                }
            }
        }

        final NetworkPreferences prefs = NetworkPreferences.getInstance(appContext);
        if (!prefs.isAutoSwitchServerEnabled()) {
            return;
        }

        // 1. Подавление флэппинга: динамический кулдаун с экспоненциальным бэкоффом
        // Если узел мертв при первичном подключении (livePing <= 0 и нет входящего трафика), не ждем 30-300 секунд!
        boolean isDeadOnArrival = (lastTrafficRxBytes == 0 && GoblinVpnService.getLastKnownPing() <= 0);
        long effectiveCooldown = (isCellular && isDeadOnArrival) ? 10000L : currentSwitchCooldownMs;
        if (now - lastSwitchTimestampMs < effectiveCooldown) {
            return;
        }

        // 2. Измерение пропускной способности и иммунитет активного потока (Data-Flow Immunity)
        long curRx = TrafficStats.getUidRxBytes(Process.myUid());
        if (curRx == TrafficStats.UNSUPPORTED) {
            curRx = TrafficStats.getTotalRxBytes();
        }
        long curTx = TrafficStats.getUidTxBytes(Process.myUid());
        if (curTx == TrafficStats.UNSUPPORTED) {
            curTx = TrafficStats.getTotalTxBytes();
        }
        long deltaBytes = (lastTrafficRxBytes > 0 && curRx >= lastTrafficRxBytes) ? (curRx - lastTrafficRxBytes) : 0;
        long txDeltaBytes = (lastTrafficTxBytes > 0 && curTx >= lastTrafficTxBytes) ? (curTx - lastTrafficTxBytes) : 0;
        long deltaMs = (lastTrafficTimestampMs > 0 && now > lastTrafficTimestampMs) ? (now - lastTrafficTimestampMs) : 0;
        long speedKbps = (deltaMs > 0) ? ((deltaBytes * 1000L) / (deltaMs * 1024L)) : 0;
        lastTrafficRxBytes = curRx;
        lastTrafficTxBytes = curTx;
        lastTrafficTimestampMs = now;

        // DATA-FLOW IMMUNITY: Если пользовательские приложения активно принимают данные (> 8 КБ за интервал),
        // туннель физически функционирует и передает пакеты. Срабатывание ложного обрыва категорически блокируется!
        boolean hasDataFlowImmunity = (deltaBytes > DATA_FLOW_IMMUNITY_BYTES);

        // Skip synthetic HTTPS probe when screen is OFF OR real traffic is actively flowing smoothly
        if (!isScreenOn() || hasDataFlowImmunity) {
            if (hasDataFlowImmunity) {
                consecutiveDropCount = 0;
                consecutiveDegradationCount = 0;
                if (now - lastSwitchTimestampMs >= HEALTHY_STABILITY_WINDOW_MS && consecutiveSwitchCount > 0) {
                    AppLogger.d(TAG, "Tunnel stable for " + (HEALTHY_STABILITY_WINDOW_MS / 1000) + "s, resetting switch backoff.");
                    consecutiveSwitchCount = 0;
                    currentSwitchCooldownMs = BASE_SWITCH_COOLDOWN_MS;
                }
                if (NodeRegistry.isNodeEnabled(NodeId.PREDICTIVE_ROUTING)) {
                    PredictiveRoutingNode prNode = PredictiveRoutingNode.getInstance();
                    if (prNode.isInitialized()) {
                        NetworkProfile immunityProfile = detectNetworkProfile(appContext);
                        int rttHint = GoblinVpnService.getLastKnownPing() > 0 ? GoblinVpnService.getLastKnownPing() : 50;
                        prNode.setEnabled(true);
                        prNode.onTick(
                                isCellular ? "cellular" : "wifi",
                                immunityProfile.name,
                                rttHint,
                                true,
                                txDeltaBytes,
                                deltaBytes,
                                isCellular ? 2 : 3,
                                (now - lastNetworkHandoverMs) < 15000L
                        );
                    }
                }
            }
            return;
        }

        NetworkProfile profile = detectNetworkProfile(appContext);

        // 3. Измерение доступности туннеля НАПРЯМУЮ ВНУТРИ Xray-core (через coreController.measureDelay)
        int livePing = ServerPinger.checkLiveTunnelHealth(isCellular);
        if (livePing > 0) {
            GoblinVpnService.updateLivePing(livePing);
        }

        // 3b. Предиктивная 3-уровневая нода (Monitor -> TFLite Predictor -> Executor)
        if (NodeRegistry.isNodeEnabled(NodeId.PREDICTIVE_ROUTING)) {
            PredictiveRoutingNode prNode = PredictiveRoutingNode.getInstance();
            if (prNode.isInitialized()) {
                prNode.setEnabled(true);
                prNode.onTick(
                        isCellular ? "cellular" : "wifi",
                        profile.name,
                        livePing > 0 ? livePing : 0,
                        livePing > 0,
                        txDeltaBytes,
                        deltaBytes,
                        isCellular ? 2 : 3,
                        (now - lastNetworkHandoverMs) < 15000L
                );
                if (prNode.getLastDecision() == SwitchExecutor.ExecutionDecision.SWITCH_EXECUTED) {
                    return;
                }
            }
        }

        // Сброс экспоненциального бэкоффа кулдауна при стабильной работе соединения (2 минуты)
        if (livePing > 0 || hasDataFlowImmunity) {
            if (pendingPredictiveFeedback && (now - pendingPredictiveFeedbackMs >= 45_000L)
                    && NodeRegistry.isNodeEnabled(NodeId.PREDICTIVE_ROUTING)) {
                pendingPredictiveFeedback = false;
                try {
                    PredictiveRoutingNode pr = PredictiveRoutingNode.getInstance();
                    if (pr.isInitialized()) {
                        pr.recordOnlineOutcome(OnlineCalibrationLayer.OutcomeType.HELPFUL_SWITCH, isCellular ? "cellular" : "wifi");
                    }
                } catch (Throwable ignored) {}
            }
            if (now - lastSwitchTimestampMs >= HEALTHY_STABILITY_WINDOW_MS) {
                if (consecutiveSwitchCount > 0) {
                    AppLogger.d(TAG, "Tunnel stable for " + (HEALTHY_STABILITY_WINDOW_MS / 1000) + "s, resetting switch backoff.");
                    consecutiveSwitchCount = 0;
                    currentSwitchCooldownMs = BASE_SWITCH_COOLDOWN_MS;
                }
            }
        }

        // 4. Обнаружение обрыва / потери пакетов с защитой Data-Flow Immunity
        if (livePing <= 0) {
            consecutiveDropCount++;
            if (hasDataFlowImmunity && consecutiveDropCount <= 2) {
                // Активный поток трафика защищает от кратковременных просадок синтетического пинга (до 2 интервалов)
                AppLogger.d(TAG, "Data-Flow Immunity active: rx delta=" + (deltaBytes / 1024) + " KB ("
                        + speedKbps + " KB/s). Suppressed temporary ping drop (streak " + consecutiveDropCount + ").");
            } else {
                boolean justHandedOver = (now - lastNetworkHandoverMs < 15000L);
                // В фоновом режиме (приложение свернуто) модем может засыпать (Doze mode / Deep sleep),
                // поэтому порог дропа увеличиваем до 6 попыток (~40 сек), исключая ложный разрыв при сворачивании!
                int dropThreshold;
                if (!isAppInForeground) {
                    dropThreshold = isCellular ? 6 : 5;
                } else {
                    dropThreshold = isCellular ? 3 : 3;
                    if (justHandedOver) {
                        dropThreshold = 2;
                    }
                }

                AppLogger.w(TAG, "Tunnel drop / packet loss detected (attempt " + consecutiveDropCount
                        + " of " + dropThreshold + ", isCellular=" + isCellular + ", isForeground=" + isAppInForeground + ", deltaRx=" + deltaBytes + " B)");

                if (consecutiveDropCount >= dropThreshold) {
                    triggerAutoSwitch(isCellular ? "Обрыв связи сотовой сетью (БС) / потеря пакетов" : "Потеря пакетов в туннеле");
                    return;
                }
            }
        } else {
            consecutiveDropCount = 0;
        }

        // 5. Сете-адаптивная проверка деградации (активна ТОЛЬКО при развернутом приложении)
        if (isAppInForeground) {
            boolean pingDegraded = (livePing > profile.maxPingMs);
            boolean speedDegraded = (!hasDataFlowImmunity && speedKbps > 0 && speedKbps < profile.minSpeedKbps && deltaBytes > 15000);

            if (pingDegraded || speedDegraded) {
                consecutiveDegradationCount++;
                AppLogger.w(TAG, "Degradation on " + profile.name + " [ping=" + livePing + "ms > "
                        + profile.maxPingMs + "ms, speed=" + speedKbps + " KB/s < " + profile.minSpeedKbps
                        + " KB/s, hits=" + consecutiveDegradationCount + "]");

                if (consecutiveDegradationCount >= 3) {
                    String reason = pingDegraded ? ("Высокий пинг (" + livePing + " мс > " + profile.maxPingMs + " мс)")
                            : ("Низкая скорость (" + speedKbps + " КБ/с < " + profile.minSpeedKbps + " КБ/с)");
                    triggerAutoSwitch(reason);
                }
            } else {
                consecutiveDegradationCount = 0;
                if (currentConnectedServer != null && livePing > 0) {
                    reportCommunityStats(currentConnectedServer, livePing, speedKbps);
                }
            }
        } else {
            consecutiveDegradationCount = 0;
        }
    }

    /**
     * Бесшовное переключение на лучший узел горячего пула без сброса UI-состояния.
     */
    private synchronized void triggerAutoSwitch(String reason) {
        if (!NetworkPreferences.getInstance(appContext).isAutoSwitchServerEnabled()) {
            AppLogger.d(TAG, "Auto-switch suppressed because toggle is disabled (" + reason + ")");
            return;
        }
        lastSwitchTimestampMs = SystemClock.elapsedRealtime();
        consecutiveDegradationCount = 0;
        consecutiveDropCount = 0;

        // Подавление флэппинга: экспоненциальный бэкофф кулдауна переключений (30с, 60с, 120с, 240с, до 300с)
        consecutiveSwitchCount++;
        currentSwitchCooldownMs = Math.min(MAX_SWITCH_COOLDOWN_MS,
                BASE_SWITCH_COOLDOWN_MS * (1L << Math.min(consecutiveSwitchCount - 1, 4)));

        AppLogger.w(TAG, "Flapping suppression: consecutive switch #" + consecutiveSwitchCount
                + ", next switch cooldown: " + (currentSwitchCooldownMs / 1000) + "s");

        // Штрафуем упавший сервер с экспоненциальным кулдауном и историей
        VpnServer failedServer = currentConnectedServer;
        if (failedServer != null) {
            recordServerFailure(failedServer.getServerKey());
            recordSwitchedServer(failedServer.getServerKey());
            sessionHandshakeFailedKeys.add(failedServer.getServerKey().toLowerCase(Locale.ROOT));
        }

        boolean isCellular = WhitelistPoolManager.isRunningOnCellular(appContext);
        VpnServer nextServer = null;
        if (isCellular) {
            nextServer = popVerifiedCellularServer();
            if (nextServer == null) {
                AppLogger.i(TAG, "⚡ [AutoSwitch] Cellular verified queue empty; launching 5-server Telegram wave probe...");
                seamlessConnectToWaveSearch(reason);
                return;
            }
        }

        while (nextServer == null && !standbyPool.isEmpty()) {
            VpnServer cand = standbyPool.remove(0);
            if (cand != null && !isServerInCooldown(cand.getServerKey()) && !isRecentlySwitched(cand.getServerKey()) && !MainActivity.isKnownDeadHost(cand.getHost())) {
                nextServer = cand;
                break;
            }
        }

        if (nextServer == null) {
            nextServer = pickNextEligibleCandidate(failedServer);
        }

        if (nextServer == null) {
            // Если резервный пул пуст — моментально запускаем экстренный перебор по всему списку
            AppLogger.i(TAG, "Standby pool empty on triggerAutoSwitch! Launching emergency sweep...");
            performEmergencyFullPoolSearchAndSwitch(reason);
            return;
        }

        seamlessConnectToServer(nextServer, reason);

        // Планируем фоновое пополнение горячего пула
        scheduler.schedule(new Runnable() {
            @Override
            public void run() {
                runStandbyBenchmark();
            }
        }, 2, TimeUnit.SECONDS);
    }

    private void seamlessConnectToWaveSearch(String reason) {
        lastSwitchTimestampMs = SystemClock.elapsedRealtime();
        consecutiveDegradationCount = 0;
        consecutiveDropCount = 0;

        AppLogger.i(TAG, "⚡ WAVE AUTO-SWITCH ACTIVATED (" + reason + ")! Launching 5-server wave selection...");

        final NetworkPreferences prefs = NetworkPreferences.getInstance(appContext);
        boolean restrictedTg = prefs.isRestrictedTelegramOnly();

        GoblinVpnService activeSvc = GoblinVpnService.getActiveInstance();
        if (activeSvc != null) {
            activeSvc.connect(null, restrictedTg, true, false);
            return;
        }

        Intent intent = new Intent(appContext, GoblinVpnService.class);
        intent.setAction(GoblinVpnService.ACTION_CONNECT);
        intent.putExtra(GoblinVpnService.EXTRA_AUTO_WAVE_SELECT, true);
        if (restrictedTg) {
            intent.putExtra(GoblinVpnService.EXTRA_RESTRICTED_TELEGRAM_ONLY, true);
        }

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                appContext.startForegroundService(intent);
            } else {
                appContext.startService(intent);
            }
        } catch (Exception e) {
            Log.e(TAG, "Failed to send wave auto-switch intent: " + e.getMessage(), e);
            GoblinVpnService.syncDisconnectedFromSystem(appContext);
        }
    }

    private void seamlessConnectToServer(VpnServer target, String reason) {
        seamlessConnectToServer(target, reason, false);
    }

    private void seamlessConnectToServer(VpnServer target, String reason, boolean speculativeWarmStart) {
        if (target == null) return;
        lastSwitchTimestampMs = SystemClock.elapsedRealtime();
        consecutiveDegradationCount = 0;
        consecutiveDropCount = 0;

        AppLogger.i(TAG, "⚡ AUTO-SWITCH ACTIVATED (" + reason + ")! Switching to " + target.getDisplayName() + " [" + target.getHost() + "]");

        final NetworkPreferences prefs = NetworkPreferences.getInstance(appContext);
        boolean restrictedTg = prefs.isRestrictedTelegramOnly();

        GoblinVpnService activeSvc = GoblinVpnService.getActiveInstance();
        if (activeSvc != null) {
            activeSvc.connect(target, restrictedTg, false, speculativeWarmStart);
            return;
        }

        Intent intent = new Intent(appContext, GoblinVpnService.class);
        intent.setAction(GoblinVpnService.ACTION_CONNECT);
        intent.putExtra(GoblinVpnService.EXTRA_SERVER, target);
        if (speculativeWarmStart) {
            intent.putExtra(GoblinVpnService.EXTRA_SPECULATIVE_WARM_START, true);
        }
        if (restrictedTg) {
            intent.putExtra(GoblinVpnService.EXTRA_RESTRICTED_TELEGRAM_ONLY, true);
        }

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                appContext.startForegroundService(intent);
            } else {
                appContext.startService(intent);
            }
        } catch (Exception e) {
            Log.e(TAG, "Failed to send auto-switch intent: " + e.getMessage(), e);
            GoblinVpnService.syncDisconnectedFromSystem(appContext);
        }
    }

    private void reportCommunityStats(VpnServer server, int pingMs, long speedKbps) {
        if (server == null) return;
        String key = server.getServerKey();
        if (key == null || key.trim().isEmpty()) return;
        String normKey = key.trim().toLowerCase(Locale.ROOT);
        long now = SystemClock.elapsedRealtime();
        Long lastSent = lastCommunityReportMs.get(normKey);
        if (lastSent != null && (now - lastSent) < COMMUNITY_REPORT_COOLDOWN_MS) {
            return;
        }
        lastCommunityReportMs.put(normKey, now);

        try {
            AppTelemetryClient.reportCommunityServerShare(appContext, server, pingMs, speedKbps);
        } catch (Exception ignored) {}

        try {
            long connectedTs = GoblinVpnService.getConnectedTimestamp();
            long uptimeSec = (connectedTs > 0) ? (System.currentTimeMillis() - connectedTs) / 1000L : 0;
            long curRx = TrafficStats.getUidRxBytes(Process.myUid());
            long initRx = GoblinVpnService.getInitialRxBytes();
            long sessionRx = (curRx != TrafficStats.UNSUPPORTED && curRx >= initRx) ? (curRx - initRx) : 0;
            if (uptimeSec >= 60 && sessionRx > 100 * 1024L && pingMs > 0 && pingMs < 250) {
                CommunityPoolManager.getInstance(appContext).shareStableServerAsync(server, pingMs, uptimeSec, sessionRx);
                ServerPenaltyManager.getInstance(appContext).recordSuccess(server.getServerKey());
            }
        } catch (Exception ignored) {}
    }

    /**
     * Сете-адаптивное определение типа подключения.
     */
    public static NetworkProfile detectNetworkProfile(Context context) {
        if (context == null) return NetworkProfile.UNKNOWN;
        try {
            ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return NetworkProfile.UNKNOWN;

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                Network activeNet = cm.getActiveNetwork();
                if (activeNet != null) {
                    NetworkCapabilities caps = cm.getNetworkCapabilities(activeNet);
                    if (caps != null) {
                        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                                || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) {
                            return NetworkProfile.WIFI;
                        }
                        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) {
                            return getCellularSubtype(context);
                        }
                    }
                }
            } else {
                NetworkInfo info = cm.getActiveNetworkInfo();
                if (info != null && info.isConnected()) {
                    int type = info.getType();
                    if (type == ConnectivityManager.TYPE_WIFI || type == ConnectivityManager.TYPE_ETHERNET) {
                        return NetworkProfile.WIFI;
                    }
                    if (type == ConnectivityManager.TYPE_MOBILE) {
                        return getCellularSubtype(context);
                    }
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "Error detecting network profile: " + e.getMessage());
        }
        return NetworkProfile.UNKNOWN;
    }

    private static NetworkProfile getCellularSubtype(Context context) {
        try {
            TelephonyManager tm = (TelephonyManager) context.getSystemService(Context.TELEPHONY_SERVICE);
            if (tm != null) {
                int netType = tm.getNetworkType();
                switch (netType) {
                    case TelephonyManager.NETWORK_TYPE_LTE:
                    case 20: // TelephonyManager.NETWORK_TYPE_NR (5G)
                    case TelephonyManager.NETWORK_TYPE_HSPAP:
                        return NetworkProfile.LTE_4G;
                    case TelephonyManager.NETWORK_TYPE_UMTS:
                    case TelephonyManager.NETWORK_TYPE_HSDPA:
                    case TelephonyManager.NETWORK_TYPE_HSUPA:
                    case TelephonyManager.NETWORK_TYPE_HSPA:
                    case TelephonyManager.NETWORK_TYPE_EDGE:
                    case TelephonyManager.NETWORK_TYPE_GPRS:
                    case TelephonyManager.NETWORK_TYPE_CDMA:
                    case TelephonyManager.NETWORK_TYPE_1xRTT:
                        return NetworkProfile.CELLULAR_3G;
                    default:
                        return NetworkProfile.LTE_4G;
                }
            }
        } catch (Exception ignored) {}
        return NetworkProfile.LTE_4G;
    }
}
