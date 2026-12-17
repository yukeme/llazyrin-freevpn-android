package ru.llazyrin.goblinvpn.service;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.graphics.Color;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.TrafficStats;
import android.net.VpnService;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.PowerManager;
import android.os.Process;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Base64;
import android.util.Log;
import android.view.View;
import android.widget.RemoteViews;

import ru.llazyrin.goblinvpn.net.LocalHttpProxyBridge;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Authenticator;
import java.net.PasswordAuthentication;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.json.JSONObject;

import go.Seq;
import libv2ray.CoreCallbackHandler;
import libv2ray.CoreController;
import libv2ray.Libv2ray;
import ru.llazyrin.goblinvpn.MainActivity;
import ru.llazyrin.goblinvpn.R;
import ru.llazyrin.goblinvpn.model.NetworkPreferences;
import ru.llazyrin.goblinvpn.model.VpnServer;
import ru.llazyrin.goblinvpn.net.AppTelemetryClient;
import ru.llazyrin.goblinvpn.net.AutoSwitchEngine;
import ru.llazyrin.goblinvpn.net.ServerPinger;
import ru.llazyrin.goblinvpn.net.NotificationCenter;
import ru.llazyrin.goblinvpn.net.VpnSubscriptionClient;
import ru.llazyrin.goblinvpn.net.WhitelistPoolManager;
import ru.llazyrin.goblinvpn.net.XrayConfigGenerator;
import ru.llazyrin.goblinvpn.security.AppAuthManager;

/**
 * Hardened Android VpnService implementation for llazyrinVPN powered by Xray-core engine.
 * Routes all system network traffic through VLESS Reality tunnel.
 */
public class GoblinVpnService extends VpnService {
    private static final String TAG = "GoblinVpnService";

    public static final String ACTION_CONNECT = "ru.llazyrin.goblinvpn.CONNECT";
    public static final String ACTION_DISCONNECT = "ru.llazyrin.goblinvpn.DISCONNECT";
    public static final String ACTION_PAUSE = "ru.llazyrin.goblinvpn.PAUSE";
    public static final String ACTION_RESUME = "ru.llazyrin.goblinvpn.RESUME";
    public static final String ACTION_STATE_CHANGED = "ru.llazyrin.goblinvpn.STATE_CHANGED";
    public static final String ACTION_RESTORE_NOTIFICATION = "ru.llazyrin.goblinvpn.action.RESTORE_NOTIFICATION";
    public static final String ACTION_FREE_LIMIT_REACHED = "ru.llazyrin.goblinvpn.FREE_LIMIT_REACHED";

    public static final long FREE_SESSION_LIMIT_MS = AppAuthManager.FREE_SESSION_LIMIT_MS;
    private static volatile long freeSessionExpireElapsedMs = 0L;
    private static final String FREE_SESSION_PREFS_NAME = "goblin_free_session_prefs";
    private static final String KEY_FREE_WINDOW_ACTIVE = "free_window_active";
    private static final String KEY_FREE_WINDOW_END_ELAPSED_MS = "free_window_end_elapsed_ms";
    private static final String KEY_FREE_WINDOW_BOOT_COUNT = "free_window_boot_count";
    private static final String KEY_FREE_REMAINING_MS = "free_remaining_ms";
    private static final Object FREE_SESSION_LOCK = new Object();
    private static final long ENTITLEMENT_SYNC_INTERVAL_MS = 45L * 60L * 1000L;

    public static final String EXTRA_SERVER = "extra_server";
    public static final String EXTRA_STATE = "extra_state";
    public static final String EXTRA_ERROR_MESSAGE = "extra_error_message";
    public static final String EXTRA_RESTRICTED_TELEGRAM_ONLY = "extra_restricted_telegram_only";
    public static final String EXTRA_AUTO_WAVE_SELECT = "extra_auto_wave_select";
    public static final String EXTRA_SPECULATIVE_WARM_START = "extra_speculative_warm_start";

    private static final String CHANNEL_ID = "goblin_vpn_channel";
    private static final int NOTIFICATION_ID = 1001;
    private static final long NOTIF_TRAFFIC_INTERVAL_MS = 3000L;
    private static final long WAKELOCK_SAFETY_TIMEOUT_MS = 20_000L;

    private static final String SESSION_PREFS_NAME = "goblin_vpn_session";
    private static final String KEY_WAS_VPN_ACTIVE = "was_vpn_active";
    private static final String KEY_LAST_SERVER_RAW_URI = "last_server_raw_uri";
    private static final String KEY_LAST_SERVER_KEY = "last_server_key";
    private static final String KEY_LAST_SERVER_HOST = "last_server_host";
    private static final String KEY_LAST_SERVER_PORT = "last_server_port";
    private static final String KEY_LAST_SERVER_FLAG = "last_server_flag";
    private static final String KEY_LAST_SERVER_COUNTRY = "last_server_country";
    private static final String KEY_LAST_SERVER_REMARK = "last_server_remark";
    private static final String KEY_LAST_SERVER_SNI = "last_server_sni";
    private static final String KEY_LAST_SERVER_SECURITY = "last_server_security";
    private static final String KEY_LAST_RESTRICTED_TG = "last_restricted_tg";

    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());
    private static final ThreadPoolExecutor DELAY_PROBE_EXECUTOR = new ThreadPoolExecutor(
            2,
            8,
            30L,
            TimeUnit.SECONDS,
            new LinkedBlockingQueue<Runnable>(32),
            new ThreadFactory() {
                private final AtomicInteger count = new AtomicInteger(0);
                @Override
                public Thread newThread(Runnable r) {
                    Thread t = new Thread(r, "GoblinTunnelProbe-" + count.incrementAndGet());
                    t.setDaemon(true);
                    return t;
                }
            },
            new ThreadPoolExecutor.AbortPolicy()
    );
    private static final ExecutorService TUNNEL_LIFECYCLE_EXEC = Executors.newSingleThreadExecutor(new ThreadFactory() {
        @Override
        public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "GoblinTunnelLifecycle");
            t.setDaemon(true);
            return t;
        }
    });
    private static final Object CORE_ENV_LOCK = new Object();
    private static final AtomicBoolean CORE_ENV_INITIALIZED = new AtomicBoolean(false);
    private static final AtomicBoolean AUTHENTICATOR_INSTALLED = new AtomicBoolean(false);

    static {
        DELAY_PROBE_EXECUTOR.allowCoreThreadTimeOut(true);
    }

    public interface StateListener {
        void onStateChanged(VpnState state, VpnServer server);
    }
    private static volatile StateListener stateListener;

    public static void setStateListener(StateListener listener) {
        stateListener = listener;
    }

    private static volatile VpnState currentState = VpnState.DISCONNECTED;
    private static volatile VpnServer currentServer = null;
    private static volatile long connectedTimestamp = 0;
    private static volatile int lastKnownPing = 0;
    private static volatile GoblinVpnService activeInstance = null;
    private static volatile Context sAppContext = null;
    private static volatile long initialUidRxBytes = 0;
    private static volatile long initialUidTxBytes = 0;
    private static volatile long lastNotifRx = 0;
    private static volatile long lastNotifTx = 0;
    public static volatile boolean isExplicitUserDisconnect = false;
    private static volatile boolean isPausedByUser = false;
    private static volatile VpnServer pausedServer = null;
    private static volatile long lastNotifTimeMs = 0;
    private static volatile long lastSpeedRx = 0;
    private static volatile long lastSpeedTx = 0;
    private static volatile String connectionStageHint = null;
    private static volatile boolean waveSelecting = false;
    private volatile AtomicBoolean waveCancelToken = new AtomicBoolean(false);

    private static final String PROXY_CRED_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";
    private static final Object PROXY_CRED_LOCK = new Object();
    private static volatile String sProxyUser = null;
    private static volatile String sProxyPass = null;
    private static volatile String sProxyAuthHeader = null;

    private static final Authenticator LOCAL_PROXY_AUTHENTICATOR = new Authenticator() {
        @Override
        protected PasswordAuthentication getPasswordAuthentication() {
            if (getRequestorType() == Authenticator.RequestorType.PROXY) {
                java.net.InetAddress site = getRequestingSite();
                String host = getRequestingHost();
                int port = getRequestingPort();
                boolean isLoopbackSite = (site != null && site.isLoopbackAddress());
                boolean isLocalHost = "127.0.0.1".equals(host) || "localhost".equalsIgnoreCase(host);
                if (isLoopbackSite
                        || (isLocalHost && (port == LocalHttpProxyBridge.BRIDGE_PORT || port == 10809 || port == 10808 || port > 0))
                        || (host == null && (port == LocalHttpProxyBridge.BRIDGE_PORT || port == 10809 || port == 10808 || port > 0))) {
                    java.net.PasswordAuthentication epAuth = AppAuthManager.getEphemeralPasswordAuthentication(port);
                    if (epAuth != null) {
                        return epAuth;
                    }
                    String u = sProxyUser;
                    String p = sProxyPass;
                    if (u != null && p != null && !u.isEmpty() && !p.isEmpty()) {
                        return new PasswordAuthentication(u, p.toCharArray());
                    }
                }
            }
            return null;
        }
    };

    private static String generateRandomAlphaNum(SecureRandom rng, int length) {
        StringBuilder sb = new StringBuilder(length);
        for (int i = 0; i < length; i++) {
            sb.append(PROXY_CRED_ALPHABET.charAt(rng.nextInt(PROXY_CRED_ALPHABET.length())));
        }
        return sb.toString();
    }

    private static void rotateProxyCredentials() {
        synchronized (PROXY_CRED_LOCK) {
            SecureRandom rng = new SecureRandom();
            String u = generateRandomAlphaNum(rng, 16);
            String p = generateRandomAlphaNum(rng, 24);
            sProxyUser = u;
            sProxyPass = p;
            sProxyAuthHeader = "Basic " + Base64.encodeToString(
                    (u + ":" + p).getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP);
        }
        installLocalProxyAuthenticator();
    }

    private static void ensureProxyCredentials() {
        if (sProxyUser == null || sProxyPass == null || sProxyAuthHeader == null) {
            synchronized (PROXY_CRED_LOCK) {
                if (sProxyUser == null || sProxyPass == null || sProxyAuthHeader == null) {
                    rotateProxyCredentials();
                }
            }
        }
    }

    private static void clearProxyCredentials() {
        synchronized (PROXY_CRED_LOCK) {
            sProxyUser = null;
            sProxyPass = null;
            sProxyAuthHeader = null;
        }
    }

    public static void installLocalProxyAuthenticator() {
        if (AUTHENTICATOR_INSTALLED.compareAndSet(false, true)) {
            try {
                Authenticator.setDefault(LOCAL_PROXY_AUTHENTICATOR);
            } catch (Throwable t) {
                AUTHENTICATOR_INSTALLED.set(false);
            }
        }
    }

    public static String getLocalProxyUser() {
        ensureProxyCredentials();
        return sProxyUser;
    }

    public static String getLocalProxyPass() {
        ensureProxyCredentials();
        return sProxyPass;
    }

    public static String getProxyBasicAuthHeader() {
        return getLocalProxyAuthHeader();
    }

    private static volatile LocalHttpProxyBridge sHttpProxyBridge = null;

    private static void ensureHttpProxyBridge() {
        ensureProxyCredentials();
        synchronized (PROXY_CRED_LOCK) {
            if (sHttpProxyBridge == null) {
                sHttpProxyBridge = new LocalHttpProxyBridge(new LocalHttpProxyBridge.CredentialSupplier() {
                    @Override public String getUser() { return getLocalProxyUser(); }
                    @Override public String getPass() { return getLocalProxyPass(); }
                    @Override public String getAuthHeader() { return getLocalProxyAuthHeader(); }
                    @Override public LocalHttpProxyBridge.CredentialSnapshot getSnapshot() {
                        ensureProxyCredentials();
                        synchronized (PROXY_CRED_LOCK) {
                            return new LocalHttpProxyBridge.CredentialSnapshot(sProxyUser, sProxyPass, sProxyAuthHeader);
                        }
                    }
                });
            }
            sHttpProxyBridge.start();
        }
    }

    private static void stopHttpProxyBridge() {
        synchronized (PROXY_CRED_LOCK) {
            if (sHttpProxyBridge != null) {
                sHttpProxyBridge.stop();
            }
        }
    }

    public static int getLocalHttpProxyPort() {
        return LocalHttpProxyBridge.BRIDGE_PORT;
    }

    public static String getLocalProxyAuthHeader() {
        if (sProxyAuthHeader == null) {
            GoblinVpnService svc = activeInstance;
            if (svc != null && svc.isRunning) {
                ensureProxyCredentials();
            }
        }
        return sProxyAuthHeader;
    }

    public static boolean isWaveSelecting() {
        return waveSelecting;
    }

    public static String getConnectionStageHint() {
        return connectionStageHint;
    }

    public static void setConnectionStageHint(String hint) {
        connectionStageHint = hint;
        GoblinVpnService instance = activeInstance;
        if (instance != null && currentState == VpnState.CONNECTING) {
            instance.updateNotification(hint);
            instance.broadcastStateOnly();
        }
    }

    public static long getInitialRxBytes() {
        return initialUidRxBytes;
    }

    public static long getInitialTxBytes() {
        return initialUidTxBytes;
    }

    public static int getLastKnownPing() {
        return lastKnownPing;
    }

    private volatile boolean isScreenOn = true;
    private volatile boolean lastWasIdleZero = false;
    private boolean isScreenReceiverRegistered = false;

    private final BroadcastReceiver screenStateReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null) return;
            String action = intent.getAction();
            if (Intent.ACTION_SCREEN_OFF.equals(action)) {
                isScreenOn = false;
                MAIN_HANDLER.removeCallbacks(notifTrafficRunnable);
            } else if (Intent.ACTION_SCREEN_ON.equals(action) || Intent.ACTION_USER_PRESENT.equals(action)) {
                isScreenOn = true;
                if (currentState == VpnState.CONNECTED || currentState == VpnState.CONNECTING) {
                    lastWasIdleZero = false;
                    updateNotification(null, false);
                    MAIN_HANDLER.removeCallbacks(notifTrafficRunnable);
                    MAIN_HANDLER.postDelayed(notifTrafficRunnable, NOTIF_TRAFFIC_INTERVAL_MS);
                }
                if (isRunning && currentState == VpnState.CONNECTED) {
                    try {
                        AutoSwitchEngine.getInstance(GoblinVpnService.this).onScreenWakeHealthCheck();
                    } catch (Throwable ignored) {}
                }
                try {
                    AutoSwitchEngine.getInstance(GoblinVpnService.this).onScreenOn();
                } catch (Throwable ignored) {}
            }
        }
    };

    private final Runnable notifTrafficRunnable = new Runnable() {
        @Override
        public void run() {
            if (!isScreenOn) {
                return;
            }
            if (currentState == VpnState.CONNECTED || currentState == VpnState.CONNECTING) {
                updateNotification(null, currentState == VpnState.CONNECTED);
                if (isScreenOn && (currentState == VpnState.CONNECTED || currentState == VpnState.CONNECTING)) {
                    MAIN_HANDLER.postDelayed(this, NOTIF_TRAFFIC_INTERVAL_MS);
                }
            }
        }
    };

    public static void updateLivePing(int pingMs) {
        if (pingMs > 0) {
            lastKnownPing = pingMs;
        }
    }

    private Network findActiveCellularNetwork() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP) {
            return null;
        }
        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) {
                return null;
            }
            Network fallbackCell = null;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                Network activeNet = cm.getActiveNetwork();
                if (activeNet != null) {
                    NetworkCapabilities activeCaps = cm.getNetworkCapabilities(activeNet);
                    if (activeCaps != null
                            && !activeCaps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                            && activeCaps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
                            && activeCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                            && activeCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED)) {
                        if (activeCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) {
                            return activeNet;
                        }
                        fallbackCell = activeNet;
                    }
                }
            }
            Network[] allNetworks = cm.getAllNetworks();
            if (allNetworks != null) {
                for (Network net : allNetworks) {
                    if (net == null) continue;
                    NetworkCapabilities caps = cm.getNetworkCapabilities(net);
                    if (caps == null || caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                        continue;
                    }
                    if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) {
                        continue;
                    }
                    boolean hasInternet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
                    boolean notSuspended = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED);
                    if (!hasInternet || !notSuspended) {
                        continue;
                    }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) {
                            return net;
                        }
                        if (fallbackCell == null) {
                            fallbackCell = net;
                        }
                    } else {
                        return net;
                    }
                }
            }
            return fallbackCell;
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static void updateUnderlyingNetwork(Network network) {
        GoblinVpnService instance = activeInstance;
        if (instance != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP_MR1) {
            try {
                if (network != null) {
                    ConnectivityManager cm = (ConnectivityManager) instance.getSystemService(Context.CONNECTIVITY_SERVICE);
                    NetworkCapabilities caps = (cm != null) ? cm.getNetworkCapabilities(network) : null;
                    if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                        // Ни в коем случае не привязываем VPN к самому себе!
                        Network cellNet = WhitelistPoolManager.isRunningOnCellular(instance)
                                ? instance.findActiveCellularNetwork()
                                : null;
                        if (cellNet != null) {
                            instance.setUnderlyingNetworks(new Network[]{ cellNet });
                            AppLogger.i(TAG, "Ignored virtual VPN network binding; Underlying network explicitly bound: " + cellNet + " (cellular)");
                        } else {
                            instance.setUnderlyingNetworks(null);
                            AppLogger.i(TAG, "Ignored virtual VPN network binding, kept underlying route as system default");
                        }
                        return;
                    }
                    instance.setUnderlyingNetworks(new Network[]{ network });
                    boolean isCell = caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR);
                    AppLogger.i(TAG, "Underlying network explicitly bound: " + network + (isCell ? " (cellular)" : ""));
                } else {
                    if (WhitelistPoolManager.isRunningOnCellular(instance)) {
                        Network cellNet = instance.findActiveCellularNetwork();
                        if (cellNet != null) {
                            instance.setUnderlyingNetworks(new Network[]{ cellNet });
                            AppLogger.i(TAG, "Underlying network explicitly bound: " + cellNet + " (cellular)");
                            return;
                        }
                    }
                    instance.setUnderlyingNetworks(null);
                    AppLogger.i(TAG, "Underlying network reset to system default");
                }
            } catch (Throwable ignored) {}
        }
    }

    private final AtomicLong activeSessionId = new AtomicLong(0);
    private volatile int lastStartId = 0;
    private ParcelFileDescriptor vpnInterface = null;
    private volatile int lastEstablishedMtu = 1500;
    private volatile CoreController coreController = null;
    private volatile boolean coreShutdownSignaled = false;
    private Thread monitorThread = null;
    private volatile boolean isRunning = false;
    private final Object tunnelLock = new Object();

    private PowerManager.WakeLock tunnelWakeLock = null;
    private WifiManager.WifiLock tunnelWifiLock = null;
    private volatile boolean isRestrictedTelegramOnly = false;

    private final Runnable wakeLockSafetyTimeoutRunnable = new Runnable() {
        @Override
        public void run() {
            AppLogger.d(TAG, "WakeLock/WifiLock 20s safety timeout reached; releasing transition locks");
            releaseWakeLocks();
        }
    };

    private synchronized void acquireWakeLocks() {
        MAIN_HANDLER.removeCallbacks(wakeLockSafetyTimeoutRunnable);
        MAIN_HANDLER.postDelayed(wakeLockSafetyTimeoutRunnable, WAKELOCK_SAFETY_TIMEOUT_MS);

        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm != null) {
                if (tunnelWakeLock == null) {
                    tunnelWakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "llazyrinVPN:TunnelWakeLock");
                    tunnelWakeLock.setReferenceCounted(false);
                }
                tunnelWakeLock.acquire(WAKELOCK_SAFETY_TIMEOUT_MS);
                AppLogger.i(TAG, "Acquired PowerManager.WakeLock (llazyrinVPN:TunnelWakeLock, timeout=20s)");
            }
        } catch (Exception e) {
            Log.w(TAG, "Failed to acquire WakeLock: " + e.getMessage());
        }

        try {
            boolean isOnWifi = false;
            ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    Network active = cm.getActiveNetwork();
                    if (active != null) {
                        NetworkCapabilities caps = cm.getNetworkCapabilities(active);
                        if (caps != null
                                && !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                                && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                                && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                            isOnWifi = true;
                        }
                    }
                }
                if (!isOnWifi && !WhitelistPoolManager.isRunningOnCellular(this)) {
                    Network[] nets = cm.getAllNetworks();
                    if (nets != null) {
                        for (Network net : nets) {
                            if (net == null) continue;
                            NetworkCapabilities caps = cm.getNetworkCapabilities(net);
                            if (caps != null
                                    && !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                                    && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                                    && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                                isOnWifi = true;
                                break;
                            }
                        }
                    }
                }
            }
            if (isOnWifi) {
                WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
                if (wm != null) {
                    if (tunnelWifiLock == null) {
                        int wifiMode = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
                                ? WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                                : WifiManager.WIFI_MODE_FULL_HIGH_PERF;
                        tunnelWifiLock = wm.createWifiLock(wifiMode, "llazyrinVPN:WifiLock");
                        tunnelWifiLock.setReferenceCounted(false);
                    }
                    if (!tunnelWifiLock.isHeld()) {
                        tunnelWifiLock.acquire();
                        AppLogger.i(TAG, "Acquired WifiManager.WifiLock (llazyrinVPN:WifiLock)");
                    }
                }
            } else if (tunnelWifiLock != null && tunnelWifiLock.isHeld()) {
                tunnelWifiLock.release();
                tunnelWifiLock = null;
            }
        } catch (Exception e) {
            Log.w(TAG, "Failed to acquire WifiLock: " + e.getMessage());
        }
    }

    private synchronized void releaseWakeLocks() {
        MAIN_HANDLER.removeCallbacks(wakeLockSafetyTimeoutRunnable);

        try {
            if (tunnelWakeLock != null && tunnelWakeLock.isHeld()) {
                tunnelWakeLock.release();
                AppLogger.i(TAG, "Released PowerManager.WakeLock");
            }
        } catch (Exception e) {
            Log.w(TAG, "Error releasing WakeLock: " + e.getMessage());
        } finally {
            tunnelWakeLock = null;
        }

        try {
            if (tunnelWifiLock != null && tunnelWifiLock.isHeld()) {
                tunnelWifiLock.release();
                AppLogger.i(TAG, "Released WifiManager.WifiLock");
            }
        } catch (Exception e) {
            Log.w(TAG, "Error releasing WifiLock: " + e.getMessage());
        } finally {
            tunnelWifiLock = null;
        }
    }

    public static GoblinVpnService getActiveInstance() {
        return activeInstance;
    }

    /**
     * Authoritative OS + Xray truth check: verifies that the service instance,
     * TUN file descriptor, Xray core loop, and Android VPN transport network are all active.
     */
    public static boolean isTunnelActuallyAlive(Context context) {
        GoblinVpnService svc = activeInstance;
        if (svc == null || !svc.isRunning) {
            return false;
        }
        ParcelFileDescriptor pfd;
        CoreController cc;
        synchronized (svc.tunnelLock) {
            pfd = svc.vpnInterface;
            cc = svc.coreController;
        }
        if (pfd == null || cc == null) {
            return false;
        }
        try {
            if (!cc.getIsRunning()) {
                return false;
            }
        } catch (Throwable t) {
            return false;
        }
        Context appCtx = (context != null) ? context.getApplicationContext() : sAppContext;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && appCtx != null) {
            try {
                ConnectivityManager cm = (ConnectivityManager) appCtx.getSystemService(Context.CONNECTIVITY_SERVICE);
                if (cm != null) {
                    boolean hasVpnTransport = false;
                    Network active = cm.getActiveNetwork();
                    if (active != null) {
                        NetworkCapabilities caps = cm.getNetworkCapabilities(active);
                        if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                            hasVpnTransport = true;
                        }
                    }
                    if (!hasVpnTransport) {
                        Network[] networks = cm.getAllNetworks();
                        if (networks != null) {
                            for (Network net : networks) {
                                if (net == null) continue;
                                NetworkCapabilities caps = cm.getNetworkCapabilities(net);
                                if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                                    hasVpnTransport = true;
                                    break;
                                }
                            }
                        }
                    }
                    if (!hasVpnTransport) {
                        return false;
                    }
                }
            } catch (Throwable ignored) {}
        }
        return true;
    }

    public static boolean isTunnelConnectedAndAlive(Context context) {
        return currentState == VpnState.CONNECTED && isTunnelActuallyAlive(context);
    }

    /**
     * Resets VPN state to DISCONNECTED when the OS or standby killed the tunnel/service
     * so UI, notification, persisted session, and AutoSwitchEngine stay synchronized.
     */
    public static void syncDisconnectedFromSystem(Context context) {
        final Context appCtx = (context != null) ? context.getApplicationContext() : sAppContext;
        final GoblinVpnService svc = activeInstance;

        isExplicitUserDisconnect = false;
        isPausedByUser = false;
        pausedServer = null;
        connectionStageHint = null;
        waveSelecting = false;
        connectedTimestamp = 0;
        initialUidRxBytes = 0;
        initialUidTxBytes = 0;
        lastNotifRx = 0;
        lastNotifTx = 0;
        lastNotifTimeMs = 0;
        lastSpeedRx = 0;
        lastSpeedTx = 0;
        lastKnownPing = 0;

        persistSessionActiveStatic(appCtx, false, null, false);

        if (svc != null) {
            svc.isRunning = false;
            svc.activeSessionId.incrementAndGet();
            synchronized (svc.tunnelLock) {
                svc.tunnelLock.notifyAll();
            }
            svc.stopForegroundNotification();
            currentServer = null;
            svc.updateState(VpnState.DISCONNECTED);
            TUNNEL_LIFECYCLE_EXEC.execute(new Runnable() {
                @Override
                public void run() {
                    svc.stopTunnelInternal();
                    if (!svc.isRunning) {
                        stopHttpProxyBridge();
                        clearProxyCredentials();
                        svc.stopSelfIfNotRunning();
                    }
                }
            });
            return;
        }

        clearProxyCredentials();
        currentState = VpnState.DISCONNECTED;
        currentServer = null;

        if (appCtx != null) {
            try {
                NotificationManager manager = (NotificationManager) appCtx.getSystemService(Context.NOTIFICATION_SERVICE);
                if (manager != null) {
                    manager.cancel(NOTIFICATION_ID);
                }
            } catch (Throwable ignored) {}
            try {
                AutoSwitchEngine.getInstance(appCtx).onVpnDisconnected();
            } catch (Throwable ignored) {}
        }

        final StateListener listener = stateListener;
        if (listener != null) {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                try {
                    listener.onStateChanged(VpnState.DISCONNECTED, null);
                } catch (Throwable ignored) {}
            } else {
                MAIN_HANDLER.post(new Runnable() {
                    @Override
                    public void run() {
                        StateListener l = stateListener;
                        if (l != null) {
                            try {
                                l.onStateChanged(VpnState.DISCONNECTED, null);
                            } catch (Throwable ignored) {}
                        }
                    }
                });
            }
        }

        if (appCtx != null) {
            try {
                Intent broadcast = new Intent(ACTION_STATE_CHANGED);
                broadcast.setPackage(appCtx.getPackageName());
                broadcast.putExtra(EXTRA_STATE, VpnState.DISCONNECTED.name());
                appCtx.sendBroadcast(broadcast);
            } catch (Throwable ignored) {}
        }
    }

    private void persistSessionActive(boolean active, VpnServer server) {
        persistSessionActiveStatic(this, active, server, this.isRestrictedTelegramOnly);
    }

    private static void persistSessionActiveStatic(Context context, boolean active, VpnServer server, boolean restrictedTg) {
        if (context == null) return;
        try {
            SharedPreferences prefs = context.getApplicationContext().getSharedPreferences(SESSION_PREFS_NAME, Context.MODE_PRIVATE);
            SharedPreferences.Editor editor = prefs.edit();
            if (active && server != null && !AppAuthManager.isGuestMode(context)) {
                editor.putBoolean(KEY_WAS_VPN_ACTIVE, true);
                editor.putString(KEY_LAST_SERVER_RAW_URI, server.getRawUri() != null ? server.getRawUri() : "");
                editor.putString(KEY_LAST_SERVER_KEY, server.getServerKey() != null ? server.getServerKey() : "");
                editor.putString(KEY_LAST_SERVER_HOST, server.getHost() != null ? server.getHost() : "");
                editor.putInt(KEY_LAST_SERVER_PORT, server.getPort());
                editor.putString(KEY_LAST_SERVER_FLAG, server.getFlag() != null ? server.getFlag() : "🌐");
                editor.putString(KEY_LAST_SERVER_COUNTRY, server.getCountry() != null ? server.getCountry() : "Сервер");
                editor.putString(KEY_LAST_SERVER_REMARK, server.getRemark() != null ? server.getRemark() : "");
                editor.putString(KEY_LAST_SERVER_SNI, server.getSni() != null ? server.getSni() : "");
                editor.putString(KEY_LAST_SERVER_SECURITY, server.getSecurity() != null ? server.getSecurity() : "reality");
                editor.putBoolean(KEY_LAST_RESTRICTED_TG, restrictedTg);
            } else {
                editor.putBoolean(KEY_WAS_VPN_ACTIVE, false);
                editor.remove(KEY_LAST_SERVER_RAW_URI);
                editor.remove(KEY_LAST_SERVER_KEY);
                editor.remove(KEY_LAST_SERVER_HOST);
                editor.remove(KEY_LAST_SERVER_PORT);
                editor.remove(KEY_LAST_SERVER_FLAG);
                editor.remove(KEY_LAST_SERVER_COUNTRY);
                editor.remove(KEY_LAST_SERVER_REMARK);
                editor.remove(KEY_LAST_SERVER_SNI);
                editor.remove(KEY_LAST_SERVER_SECURITY);
                editor.remove(KEY_LAST_RESTRICTED_TG);
            }
            editor.apply();
        } catch (Throwable ignored) {}
    }

    private static VpnServer restoreSavedSessionServer(Context context) {
        if (context == null) return null;
        try {
            SharedPreferences prefs = context.getApplicationContext().getSharedPreferences(SESSION_PREFS_NAME, Context.MODE_PRIVATE);
            if (!prefs.getBoolean(KEY_WAS_VPN_ACTIVE, false)) {
                return null;
            }
            String rawUri = prefs.getString(KEY_LAST_SERVER_RAW_URI, "");
            if (rawUri != null && !rawUri.trim().isEmpty()) {
                VpnServer parsed = VpnSubscriptionClient.parseVlessLine(rawUri);
                if (parsed != null) {
                    return parsed;
                }
            }
            String host = prefs.getString(KEY_LAST_SERVER_HOST, "");
            int port = prefs.getInt(KEY_LAST_SERVER_PORT, 0);
            if (host != null && !host.trim().isEmpty() && port > 0) {
                String flag = prefs.getString(KEY_LAST_SERVER_FLAG, "🌐");
                String country = prefs.getString(KEY_LAST_SERVER_COUNTRY, "Сервер");
                String remark = prefs.getString(KEY_LAST_SERVER_REMARK, country);
                String sni = prefs.getString(KEY_LAST_SERVER_SNI, host);
                String security = prefs.getString(KEY_LAST_SERVER_SECURITY, "reality");
                return new VpnServer(rawUri != null ? rawUri : "", host, port, flag, country, remark, 0, sni, security);
            }
        } catch (Throwable ignored) {}
        return null;
    }

    /**
     * Measures round-trip delay through the currently active and running VPN tunnel.
     * Uses CoreController.measureDelay(url) so the probe originates directly INSIDE
     * the active Xray outbound handler (within the encrypted VPN session).
     *
     * This avoids false drop reports caused by builder.addDisallowedApplication(getPackageName())
     * where app process sockets bypass the VPN and hit physical ISP DPI filters.
     *
     * @param targetUrl Target HTTP/HTTPS endpoint (e.g. ServerPinger.TELEGRAM_API_URL or HTTP_204_GSTATIC).
     * @return delay in milliseconds if successful, or -1 if failed / tunnel not running.
     */
    public static int measureActiveTunnelDelay(String targetUrl) {
        GoblinVpnService service = activeInstance;
        if (service == null || !service.isRunning) {
            return -1;
        }
        CoreController controller;
        synchronized (service.tunnelLock) {
            controller = service.coreController;
        }
        if (controller == null || !controller.getIsRunning()) {
            return -1;
        }
        try {
            if (targetUrl == null || targetUrl.trim().isEmpty()) {
                targetUrl = "https://cp.cloudflare.com/generate_204";
            }
            long delay = controller.measureDelay(targetUrl);
            if (delay > 0) {
                return (int) delay;
            }
        } catch (Throwable t) {
            // Core delay measurement timed out or returned error
        }
        return -1;
    }

    /**
     * Bounded-timeout variant of measureActiveTunnelDelay for wake health checks
     * so Doze/NAT stalls cannot block longer than timeoutMs.
     */
    public static int measureActiveTunnelDelay(final String targetUrl, int timeoutMs) {
        if (timeoutMs <= 0) {
            return measureActiveTunnelDelay(targetUrl);
        }
        GoblinVpnService service = activeInstance;
        if (service == null || !service.isRunning) {
            return -1;
        }
        final CoreController controller;
        synchronized (service.tunnelLock) {
            controller = service.coreController;
        }
        if (controller == null || !controller.getIsRunning()) {
            return -1;
        }
        final String effectiveUrl = (targetUrl == null || targetUrl.trim().isEmpty())
                ? "https://cp.cloudflare.com/generate_204" : targetUrl;
        Future<Integer> future = null;
        try {
            future = DELAY_PROBE_EXECUTOR.submit(new Callable<Integer>() {
                @Override
                public Integer call() {
                    try {
                        long delay = controller.measureDelay(effectiveUrl);
                        return (delay > 0) ? (int) delay : -1;
                    } catch (Throwable t) {
                        return -1;
                    }
                }
            });
            Integer res = future.get(timeoutMs, TimeUnit.MILLISECONDS);
            return (res != null && res > 0) ? res : -1;
        } catch (Throwable t) {
            if (future != null) {
                future.cancel(true);
            }
            return -1;
        }
    }

    /**
     * Protects a socket from being routed through the VPN tunnel, ensuring it
     * reaches the underlying network directly.
     */
    public static boolean protectSocket(java.net.Socket socket) {
        GoblinVpnService instance = activeInstance;
        if (instance != null && socket != null) {
            try {
                return instance.protect(socket);
            } catch (Exception e) {
                Log.w(TAG, "protect(Socket) failed: " + e.getMessage());
            }
        }
        return false;
    }

    public static boolean protectSocket(int socketFd) {
        GoblinVpnService instance = activeInstance;
        if (instance != null && socketFd > 0) {
            try {
                return instance.protect(socketFd);
            } catch (Exception e) {
                Log.w(TAG, "protect(socketFd) failed: " + e.getMessage());
            }
        }
        return false;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        activeInstance = this;
        sAppContext = getApplicationContext();
        createNotificationChannel();
        AppLogger.init(getApplicationContext());
        AppLogger.i(TAG, "GoblinVpnService created (CoreEnv deferred off Main Thread).");

        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm != null) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT_WATCH) {
                    isScreenOn = pm.isInteractive();
                } else {
                    isScreenOn = pm.isScreenOn();
                }
            }
        } catch (Exception ignored) {}

        if (!isScreenReceiverRegistered) {
            try {
                IntentFilter screenFilter = new IntentFilter();
                screenFilter.addAction(Intent.ACTION_SCREEN_ON);
                screenFilter.addAction(Intent.ACTION_SCREEN_OFF);
                screenFilter.addAction(Intent.ACTION_USER_PRESENT);
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    registerReceiver(screenStateReceiver, screenFilter, Context.RECEIVER_NOT_EXPORTED);
                } else {
                    registerReceiver(screenStateReceiver, screenFilter);
                }
                isScreenReceiverRegistered = true;
            } catch (Throwable t) {
                Log.w(TAG, "Failed to register screen state receiver: " + t.getMessage());
            }
        }
    }

    public static void ensureCoreEnvInitialized(Context ctx) {
        if (CORE_ENV_INITIALIZED.get()) {
            return;
        }
        Context resolved = (ctx != null) ? ctx.getApplicationContext() : sAppContext;
        if (resolved == null) {
            return;
        }
        synchronized (CORE_ENV_LOCK) {
            if (CORE_ENV_INITIALIZED.get()) {
                return;
            }
            try {
                boolean geoipOk = copyAssetFileAtomic(resolved, "geoip.dat");
                boolean geositeOk = copyAssetFileAtomic(resolved, "geosite.dat");
                if (!geoipOk || !geositeOk) {
                    Log.e(TAG, "Asset copy incomplete (geoip=" + geoipOk + ", geosite=" + geositeOk + ")");
                    return;
                }
                Seq.setContext(resolved);
                Libv2ray.initCoreEnv(resolved.getFilesDir().getAbsolutePath(), "");
                CORE_ENV_INITIALIZED.set(true);
                Log.i(TAG, "Xray-core initialized off Main Thread. Version: " + Libv2ray.checkVersionX());
            } catch (Throwable t) {
                Log.e(TAG, "Failed to initialize Xray environment: " + t.getMessage(), t);
            }
        }
    }

    private void initXrayEnvironment() {
        ensureCoreEnvInitialized(this);
    }

    private static boolean copyAssetFileAtomic(Context ctx, String fileName) {
        File filesDir = ctx.getFilesDir();
        File dest = new File(filesDir, fileName);
        if (dest.exists() && dest.length() > 1024L) {
            return true;
        }
        File tmp = new File(filesDir, fileName + ".tmp");
        if (tmp.exists()) {
            tmp.delete();
        }
        long writtenBytes = 0L;
        try (InputStream in = ctx.getAssets().open(fileName);
             FileOutputStream out = new FileOutputStream(tmp)) {
            byte[] buf = new byte[65536];
            int r;
            while ((r = in.read(buf)) != -1) {
                out.write(buf, 0, r);
                writtenBytes += r;
            }
            out.flush();
            out.getFD().sync();
        } catch (Exception e) {
            Log.e(TAG, "Error copying asset " + fileName + ": " + e.getMessage(), e);
            if (tmp.exists()) tmp.delete();
            return dest.exists() && dest.length() > 0L;
        }
        if (writtenBytes <= 0L || tmp.length() != writtenBytes) {
            Log.e(TAG, "Atomic copy size mismatch for " + fileName + ": written=" + writtenBytes + ", tmpLen=" + tmp.length());
            tmp.delete();
            return false;
        }
        if (dest.exists() && !dest.delete()) {
            Log.w(TAG, "Could not delete stale asset file before rename: " + dest.getAbsolutePath());
        }
        if (!tmp.renameTo(dest)) {
            Log.e(TAG, "Failed to rename tmp asset file to " + dest.getAbsolutePath());
            tmp.delete();
            return false;
        }
        Log.i(TAG, "Copied asset atomically " + fileName + " (" + dest.length() + " bytes)");
        return dest.exists() && dest.length() == writtenBytes;
    }

    public static VpnState getCurrentState() {
        return currentState;
    }

    public static VpnServer getCurrentServer() {
        return currentServer;
    }

    public static long getConnectedTimestamp() {
        return connectedTimestamp;
    }

    public static boolean isPausedByUser() {
        return isPausedByUser;
    }

    private static int getBootCount(Context ctx) {
        if (ctx == null) return 0;
        try {
            return Settings.Global.getInt(ctx.getContentResolver(), "boot_count", 0);
        } catch (Throwable ignored) {
            return 0;
        }
    }

    public static long getFreeSessionRemainingMs() {
        long exp = freeSessionExpireElapsedMs;
        if (exp <= 0L) return 0L;
        long rem = exp - SystemClock.elapsedRealtime();
        return Math.max(0L, rem);
    }

    public static boolean isFreeSessionExpired(Context ctx) {
        if (ctx == null) return false;
        if (AppAuthManager.isPremiumActive(ctx)) {
            return false;
        }
        synchronized (FREE_SESSION_LOCK) {
            try {
                SharedPreferences sp = ctx.getApplicationContext().getSharedPreferences(FREE_SESSION_PREFS_NAME, Context.MODE_PRIVATE);
                if (!sp.getBoolean(KEY_FREE_WINDOW_ACTIVE, false)) {
                    return false;
                }
                int currentBoot = getBootCount(ctx);
                int savedBoot = sp.getInt(KEY_FREE_WINDOW_BOOT_COUNT, -1);
                if (savedBoot == currentBoot) {
                    long endElapsed = sp.getLong(KEY_FREE_WINDOW_END_ELAPSED_MS, 0L);
                    return (endElapsed - SystemClock.elapsedRealtime()) <= 0L;
                }
                long savedRemaining = sp.getLong(KEY_FREE_REMAINING_MS, 0L);
                return savedRemaining <= 0L;
            } catch (Throwable ignored) {
                return false;
            }
        }
    }

    public static void extendFreeSessionByReward(Context ctx, long extraMs) {
        if (ctx == null || extraMs <= 0L) return;
        Context appCtx = ctx.getApplicationContext();
        synchronized (FREE_SESSION_LOCK) {
            long nowElapsed = SystemClock.elapsedRealtime();
            int bootCount = getBootCount(appCtx);
            SharedPreferences sp = appCtx.getSharedPreferences(FREE_SESSION_PREFS_NAME, Context.MODE_PRIVATE);

            long currentRemaining = 0L;
            if (freeSessionExpireElapsedMs > nowElapsed) {
                currentRemaining = freeSessionExpireElapsedMs - nowElapsed;
            } else if (sp.getBoolean(KEY_FREE_WINDOW_ACTIVE, false)) {
                int savedBoot = sp.getInt(KEY_FREE_WINDOW_BOOT_COUNT, -1);
                if (savedBoot == bootCount) {
                    currentRemaining = Math.max(0L, sp.getLong(KEY_FREE_WINDOW_END_ELAPSED_MS, 0L) - nowElapsed);
                } else {
                    currentRemaining = Math.max(0L, sp.getLong(KEY_FREE_REMAINING_MS, 0L));
                }
            }

            long newRemaining = currentRemaining + extraMs;
            long newEndElapsed = nowElapsed + newRemaining;
            sp.edit()
                    .putBoolean(KEY_FREE_WINDOW_ACTIVE, true)
                    .putLong(KEY_FREE_WINDOW_END_ELAPSED_MS, newEndElapsed)
                    .putInt(KEY_FREE_WINDOW_BOOT_COUNT, bootCount)
                    .putLong(KEY_FREE_REMAINING_MS, newRemaining)
                    .apply();

            GoblinVpnService svc = activeInstance;
            if ((freeSessionExpireElapsedMs > 0L || (svc != null && svc.isRunning))
                    && !AppAuthManager.isPremiumActive(appCtx)) {
                freeSessionExpireElapsedMs = newEndElapsed;
            }
            AppLogger.i(TAG, "🎁 Extended Free session quota by " + (extraMs / 60000L)
                    + "m -> remaining=" + (newRemaining / 60000L) + "m");
        }
    }

    public static void clearFreeSessionTimerIfPremium(Context ctx) {
        Context appCtx = (ctx != null) ? ctx.getApplicationContext() : sAppContext;
        if (appCtx == null) return;
        if (!AppAuthManager.isPremiumActive(appCtx)) {
            return;
        }
        synchronized (FREE_SESSION_LOCK) {
            freeSessionExpireElapsedMs = 0L;
            try {
                appCtx.getSharedPreferences(FREE_SESSION_PREFS_NAME, Context.MODE_PRIVATE)
                        .edit()
                        .clear()
                        .apply();
            } catch (Throwable ignored) {}
        }
        final GoblinVpnService svc = activeInstance;
        if (svc != null && currentState == VpnState.CONNECTED) {
            try {
                NetworkPreferences prefs = NetworkPreferences.getInstance(appCtx);
                VpnServer srv = currentServer;
                String ksSuffix = prefs.isKillSwitchEnabled() ? " • Kill Switch" : "";
                String dnsSuffix = " • DNS: " + prefs.getDnsOption().getBadge();
                svc.updateNotification("Защищенный туннель активен (" + (srv != null ? srv.getDisplayName() : "VLESS Reality") + ")" + dnsSuffix + ksSuffix + " • ⚡ PREMIUM");
            } catch (Throwable ignored) {}
        }
    }

    private static long activateOrResumeFreeSessionWindow(Context ctx) {
        Context appCtx = (ctx != null) ? ctx.getApplicationContext() : sAppContext;
        if (appCtx == null) return 0L;
        if (AppAuthManager.isPremiumActive(appCtx)) {
            clearFreeSessionTimerIfPremium(appCtx);
            return 0L;
        }
        synchronized (FREE_SESSION_LOCK) {
            long nowElapsed = SystemClock.elapsedRealtime();
            int bootCount = getBootCount(appCtx);
            SharedPreferences sp = appCtx.getSharedPreferences(FREE_SESSION_PREFS_NAME, Context.MODE_PRIVATE);
            boolean hasWindow = sp.getBoolean(KEY_FREE_WINDOW_ACTIVE, false);
            int savedBoot = sp.getInt(KEY_FREE_WINDOW_BOOT_COUNT, -1);
            long savedEnd = sp.getLong(KEY_FREE_WINDOW_END_ELAPSED_MS, 0L);
            long savedRem = sp.getLong(KEY_FREE_REMAINING_MS, 0L);

            long remaining;
            if (!hasWindow) {
                remaining = FREE_SESSION_LIMIT_MS;
            } else if (savedBoot == bootCount) {
                long rem = savedEnd - nowElapsed;
                remaining = (rem > 0L) ? rem : FREE_SESSION_LIMIT_MS;
            } else {
                remaining = (savedRem > 0L) ? savedRem : FREE_SESSION_LIMIT_MS;
            }

            long newEnd = nowElapsed + remaining;
            sp.edit()
                    .putBoolean(KEY_FREE_WINDOW_ACTIVE, true)
                    .putLong(KEY_FREE_WINDOW_END_ELAPSED_MS, newEnd)
                    .putInt(KEY_FREE_WINDOW_BOOT_COUNT, bootCount)
                    .putLong(KEY_FREE_REMAINING_MS, remaining)
                    .apply();
            freeSessionExpireElapsedMs = newEnd;
            return newEnd;
        }
    }

    private static void persistFreeSessionRemaining(Context ctx, long remainingMs) {
        if (ctx == null) return;
        synchronized (FREE_SESSION_LOCK) {
            try {
                SharedPreferences sp = ctx.getApplicationContext().getSharedPreferences(FREE_SESSION_PREFS_NAME, Context.MODE_PRIVATE);
                SharedPreferences.Editor ed = sp.edit()
                        .putBoolean(KEY_FREE_WINDOW_ACTIVE, true)
                        .putInt(KEY_FREE_WINDOW_BOOT_COUNT, getBootCount(ctx))
                        .putLong(KEY_FREE_REMAINING_MS, Math.max(0L, remainingMs));
                if (remainingMs <= 0L) {
                    ed.putLong(KEY_FREE_WINDOW_END_ELAPSED_MS, 0L);
                }
                ed.apply();
            } catch (Throwable ignored) {}
        }
    }

    private void showFreeLimitExpiredNotification() {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            Intent intent = new Intent(this, ru.llazyrin.goblinvpn.MainActivity.class);
            intent.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            int pFlags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) pFlags |= PendingIntent.FLAG_IMMUTABLE;
            PendingIntent pi = PendingIntent.getActivity(this, 1099, intent, pFlags);
            Notification.Builder b = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                    ? new Notification.Builder(this, CHANNEL_ID)
                    : new Notification.Builder(this);
            b.setContentTitle("⏱️ Время бесплатной сессии истекло")
             .setContentText("Прошло 3 часа бесплатного доступа. Включите VPN повторно или оформите Premium.")
             .setSmallIcon(ru.llazyrin.goblinvpn.R.drawable.ic_launcher)
             .setContentIntent(pi)
             .setAutoCancel(true);
            nm.notify(1099, b.build());
        } catch (Throwable ignored) {}
    }

    private boolean startForegroundCompat(Notification notification) {
        if (notification == null) return false;
        if (Build.VERSION.SDK_INT >= 34) { // Android 14+ (UPSIDE_DOWN_CAKE)
            try {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
                return true;
            } catch (Exception se) {
                Log.e(TAG, "Error starting foreground service with SPECIAL_USE: " + se.getMessage(), se);
                try {
                    startForeground(NOTIFICATION_ID, notification);
                    return true;
                } catch (Exception fallbackEx) {
                    Log.e(TAG, "Fallback startForeground failed: " + fallbackEx.getMessage(), fallbackEx);
                    return false;
                }
            }
        } else {
            try {
                startForeground(NOTIFICATION_ID, notification);
                return true;
            } catch (Exception e) {
                Log.e(TAG, "Error starting foreground service: " + e.getMessage(), e);
                return false;
            }
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        activeInstance = this;
        sAppContext = getApplicationContext();
        lastStartId = startId;
        createNotificationChannel();

        if (intent == null) {
            // Android восстанавливает процесс после нехватки памяти / ожидания (START_STICKY)
            startForegroundCompat(buildNotification("Восстановление VPN-соединения…", false));

            if (isRunning && currentState == VpnState.CONNECTED && isTunnelActuallyAlive(this)) {
                updateNotification(null);
                return START_STICKY;
            }

            SharedPreferences sessionPrefs = getSharedPreferences(SESSION_PREFS_NAME, Context.MODE_PRIVATE);
            boolean wasVpnActive = sessionPrefs.getBoolean(KEY_WAS_VPN_ACTIVE, false);
            boolean restrictedTg = sessionPrefs.getBoolean(KEY_LAST_RESTRICTED_TG, false);
            VpnServer savedServer = wasVpnActive ? restoreSavedSessionServer(this) : null;

            if (wasVpnActive && savedServer != null && !isExplicitUserDisconnect) {
                AppLogger.i(TAG, "START_STICKY null-intent restart: reconnecting saved session (" + savedServer.getDisplayName() + ")");
                connect(savedServer, restrictedTg, false);
                return START_STICKY;
            }

            AppLogger.i(TAG, "START_STICKY null-intent restart with no active session; resetting to DISCONNECTED.");
            persistSessionActive(false, null);
            currentServer = null;
            updateState(VpnState.DISCONNECTED);
            stopForegroundNotification();
            stopSelfResult(startId);
            return START_NOT_STICKY;
        }

        String action = intent.getAction();
        if (ACTION_CONNECT.equals(action) || ACTION_RESUME.equals(action) || action == null) {
            startForegroundCompat(buildNotification("Подключение…", false));
        }

        if (ACTION_CONNECT.equals(action)) {
            VpnServer server = null;
            try {
                server = (VpnServer) intent.getSerializableExtra(EXTRA_SERVER);
            } catch (Exception e) {
                Log.w(TAG, "Failed to parse EXTRA_SERVER from intent", e);
            }
            boolean restrictedTelegram = intent.getBooleanExtra(EXTRA_RESTRICTED_TELEGRAM_ONLY, false);
            boolean autoWaveSelect = intent.getBooleanExtra(EXTRA_AUTO_WAVE_SELECT, false);
            boolean speculativeWarmStart = intent.getBooleanExtra(EXTRA_SPECULATIVE_WARM_START, false);
            connect(server, restrictedTelegram, autoWaveSelect, speculativeWarmStart);
        } else if (ACTION_DISCONNECT.equals(action)) {
            disconnect();
        } else if (ACTION_PAUSE.equals(action)) {
            pauseVpn();
        } else if (ACTION_RESUME.equals(action)) {
            resumeVpn();
        } else if (ACTION_RESTORE_NOTIFICATION.equals(action)) {
            if (currentState == VpnState.CONNECTED || currentState == VpnState.CONNECTING || currentState == VpnState.PAUSED) {
                updateNotification(null);
            }
        }

        return START_STICKY;
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        if (AppAuthManager.isGuestMode(this)) {
            Log.i(TAG, "onTaskRemoved: Guest session active — disconnecting VPN and exiting guest mode.");
            isExplicitUserDisconnect = true;
            persistSessionActive(false, null);
            AppAuthManager.exitGuestMode();
            disconnect();
            super.onTaskRemoved(rootIntent);
            return;
        }
        Log.i(TAG, "onTaskRemoved: Activity task removed/swiped, keeping VPN foreground service active.");
        if (currentState == VpnState.CONNECTED || currentState == VpnState.CONNECTING || currentState == VpnState.PAUSED) {
            updateNotification(null);
        }
        super.onTaskRemoved(rootIntent);
    }

    public void connect(final VpnServer server) {
        connect(server, false, false);
    }

    public void connect(final VpnServer server, final boolean restrictedTelegramOnly) {
        connect(server, restrictedTelegramOnly, false);
    }

    public void connect(final VpnServer server, final boolean restrictedTelegramOnly, final boolean autoWaveSelect) {
        connect(server, restrictedTelegramOnly, autoWaveSelect, false);
    }

    public void connect(final VpnServer server, final boolean restrictedTelegramOnly, final boolean autoWaveSelect, final boolean speculativeWarmStart) {
        final long session = activeSessionId.incrementAndGet();
        isRunning = true;
        waveSelecting = false;
        try {
            if (waveCancelToken != null) waveCancelToken.set(true);
        } catch (Throwable ignored) {}
        synchronized (tunnelLock) {
            tunnelLock.notifyAll();
        }
        final Thread prevMonitor = monitorThread;
        if (prevMonitor != null) {
            try { prevMonitor.interrupt(); } catch (Exception ignored) {}
            monitorThread = null;
        }
        isExplicitUserDisconnect = false;
        isPausedByUser = false;
        pausedServer = null;
        this.isRestrictedTelegramOnly = restrictedTelegramOnly;
        final AtomicBoolean currentWaveCancel = new AtomicBoolean(false);
        this.waveCancelToken = currentWaveCancel;

        currentServer = server;
        final boolean isCellAtStart = WhitelistPoolManager.isRunningOnCellular(this);
        final boolean needWaveResolution = (autoWaveSelect || server == null);
        waveSelecting = needWaveResolution && autoWaveSelect && isCellAtStart;
        connectionStageHint = (needWaveResolution && isCellAtStart) ? "Волна 1/4…" : null;
        updateState(VpnState.CONNECTING);
        broadcastStateOnly();
        createNotificationChannel();

        String connectingText = needWaveResolution
                ? "Подбор быстрого узла…"
                : ("Подключение к " + server.getDisplayName() + "…");
        Notification notification = buildNotification(connectingText);

        boolean foregroundStarted = startForegroundCompat(notification);

        if (!foregroundStarted) {
            Log.e(TAG, "Could not start foreground service. Aborting connection.");
            isRunning = false;
            connectionStageHint = null;
            releaseWakeLocks();
            updateState(VpnState.ERROR);
            stopSelfIfNotRunning();
            return;
        }

        TUNNEL_LIFECYCLE_EXEC.execute(new Runnable() {
            @Override
            public void run() {
                boolean initialHandshakeFailed = false;
                boolean handedOffToMonitor = false;
                try {
                    if (activeSessionId.get() != session || !isRunning || isExplicitUserDisconnect) {
                        return;
                    }

                    // 1. Auth & RSA Entitlement check off Main Thread (supports 1x syncEntitlement recovery)
                    if (!verifyAuthAndEntitlementOffMain()) {
                        if (activeSessionId.get() == session) {
                            isRunning = false;
                            waveSelecting = false;
                            connectionStageHint = null;
                            updateState(VpnState.DISCONNECTED);
                            try {
                                Intent errBc = new Intent(ACTION_STATE_CHANGED);
                                errBc.setPackage(getPackageName());
                                errBc.putExtra(EXTRA_STATE, VpnState.DISCONNECTED.name());
                                errBc.putExtra(EXTRA_ERROR_MESSAGE, AppAuthManager.isAccountBanned(GoblinVpnService.this)
                                        ? "Доступ к приложению заблокирован"
                                        : "Войдите и подтвердите почту для запуска VPN");
                                sendBroadcast(errBc);
                            } catch (Throwable ignored) {}
                            stopForegroundNotification();
                            stopSelfIfNotRunning();
                        }
                        return;
                    }

                    if (activeSessionId.get() != session || !isRunning || isExplicitUserDisconnect) {
                        return;
                    }

                    acquireWakeLocks();
                    rotateProxyCredentials();
                    ensureHttpProxyBridge();

                    // Tear down any previous Xray core/TUN serialized on TUNNEL_LIFECYCLE_EXEC
                    closeVpnInterface();
                    if (activeSessionId.get() != session || !isRunning) {
                        return;
                    }

                    // Ensure 28MB geoip/geosite assets & Libv2ray core env are initialized off Main Thread
                    ensureCoreEnvInitialized(GoblinVpnService.this);
                    if (activeSessionId.get() != session || !isRunning) {
                        return;
                    }

                    VpnServer targetNode = server;
                    if (needWaveResolution) {
                        boolean isCellNow = WhitelistPoolManager.isRunningOnCellular(GoblinVpnService.this);
                        if (isCellNow) {
                            waveSelecting = true;
                            try {
                                targetNode = AutoSwitchEngine.getInstance(GoblinVpnService.this).selectCellularServerByWaves(
                                        null,
                                        new AutoSwitchEngine.WaveProgressListener() {
                                            @Override
                                            public void onWaveProgress(int waveIndex, int totalWaves, int batchSize) {
                                                if (isRunning && activeSessionId.get() == session && !currentWaveCancel.get()) {
                                                    setConnectionStageHint("Волна " + waveIndex + "/" + totalWaves + "…");
                                                }
                                            }
                                        },
                                        currentWaveCancel
                                );
                            } finally {
                                waveSelecting = false;
                            }
                        } else {
                            waveSelecting = false;
                            final CountDownLatch wifiLatch = new CountDownLatch(1);
                            final VpnServer[] wifiWinner = new VpnServer[1];
                            final AtomicBoolean wifiRaceCancel = new AtomicBoolean(false);
                            AutoSwitchEngine.getInstance(GoblinVpnService.this).selectWifiServerFast(
                                    new AutoSwitchEngine.ServerSelectCallback() {
                                        @Override
                                        public void onServerSelected(VpnServer selected) {
                                            wifiWinner[0] = selected;
                                            wifiLatch.countDown();
                                        }
                                    },
                                    wifiRaceCancel
                            );
                            try {
                                long wifiWaitStart = SystemClock.elapsedRealtime();
                                while (wifiLatch.getCount() > 0) {
                                    if (currentWaveCancel.get()
                                            || !isRunning
                                            || activeSessionId.get() != session
                                            || isExplicitUserDisconnect) {
                                        wifiRaceCancel.set(true);
                                        break;
                                    }
                                    if (SystemClock.elapsedRealtime() - wifiWaitStart > 6500L) {
                                        wifiRaceCancel.set(true);
                                        break;
                                    }
                                    wifiLatch.await(35, TimeUnit.MILLISECONDS);
                                }
                            } catch (InterruptedException ignored) {
                                wifiRaceCancel.set(true);
                            }
                            targetNode = wifiWinner[0];
                            if (targetNode == null && !currentWaveCancel.get() && activeSessionId.get() == session && isRunning && !isExplicitUserDisconnect) {
                                targetNode = AutoSwitchEngine.getInstance(GoblinVpnService.this).selectFallbackNonCellularServer();
                            }
                        }
                        if (currentWaveCancel.get() || activeSessionId.get() != session || !isRunning || isExplicitUserDisconnect) {
                            return;
                        }
                        if (targetNode == null) {
                            if (AutoSwitchEngine.getInstance(GoblinVpnService.this).hasActivePersistentRetry()
                                    && !isExplicitUserDisconnect && !isPausedByUser) {
                                AppLogger.i(TAG, "Wave selection yielded no node; keeping FGS alive in persistent retry state.");
                                isRunning = false;
                                if (connectionStageHint == null || connectionStageHint.isEmpty()) {
                                    connectionStageHint = "Поиск рабочего узла…";
                                }
                                releaseWakeLocks();
                                startForegroundCompat(buildNotification("Поиск рабочего узла…", false));
                                updateNotification(null);
                                broadcastStateOnly();
                                return;
                            }
                            connectionStageHint = null;
                            AppLogger.e(TAG, "Wave selection yielded no target server. Stopping.");
                            isRunning = false;
                            releaseWakeLocks();
                            updateState(VpnState.ERROR);
                            stopForegroundNotification();
                            stopSelfIfNotRunning();
                            return;
                        }
                        connectionStageHint = null;
                        currentServer = targetNode;
                        updateNotification(null);
                        broadcastStateOnly();
                        acquireWakeLocks();
                    }

                    final VpnServer activeTarget = targetNode;

                    // Create TUN and start Xray outside tunnelLock so pause/disconnect/connect never deadlock.
                    ParcelFileDescriptor localPfd = establishTunInterface(activeTarget);
                    if (localPfd == null) {
                        Log.e(TAG, "Failed to establish VPN interface (null returned from establish)");
                        if (activeSessionId.get() == session) {
                            isRunning = false;
                            releaseWakeLocks();
                            updateState(VpnState.ERROR);
                            stopForegroundNotification();
                            stopSelfIfNotRunning();
                        }
                        return;
                    }
                    if (activeSessionId.get() != session || !isRunning) {
                        try { localPfd.close(); } catch (Throwable ignored) {}
                        return;
                    }
                    synchronized (tunnelLock) {
                        vpnInterface = localPfd;
                    }
                    final int actualMtu = lastEstablishedMtu;

                    int tunFd = localPfd.getFd();
                    Log.i(TAG, "Virtual TUN interface established. FD=" + tunFd + ", MTU=" + actualMtu);

                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP_MR1) {
                        try {
                            boolean isCellForUnderlying = isCellAtStart
                                    || WhitelistPoolManager.isRunningOnCellular(GoblinVpnService.this);
                            Network cellNet = isCellForUnderlying ? findActiveCellularNetwork() : null;
                            if (isCellForUnderlying && cellNet == null) {
                                try {
                                    Thread.sleep(120);
                                } catch (InterruptedException ie) {
                                    Thread.currentThread().interrupt();
                                }
                                if (activeSessionId.get() == session && isRunning) {
                                    cellNet = findActiveCellularNetwork();
                                }
                            }
                            if (cellNet != null) {
                                setUnderlyingNetworks(new Network[]{ cellNet });
                                AppLogger.i(TAG, "Underlying network explicitly bound: " + cellNet + " (cellular)");
                            } else {
                                setUnderlyingNetworks(null);
                            }
                        } catch (Throwable ignored) {}
                    }

                    NetworkPreferences prefs = NetworkPreferences.getInstance(GoblinVpnService.this);
                    boolean bypassRu = prefs.isBypassRuTrafficEnabled();
                    String configJson = XrayConfigGenerator.generateXrayConfig(activeTarget, bypassRu, actualMtu);
                    Log.i(TAG, "Starting Xray-core loop with generated VLESS Reality configuration (MTU=" + actualMtu + ")...");

                    // Ensure no ephemeral auth proxy holds loopback sockets or conflicts before CoreController start
                    try {
                        AppAuthManager.stopEphemeralAuthProxy();
                    } catch (Throwable ignored) {}

                    CoreController localController = Libv2ray.newCoreController(new CoreCallbackHandler() {
                        @Override
                        public long startup() {
                            Log.i(TAG, "Xray-core startup callback");
                            return 0;
                        }

                        @Override
                        public long shutdown() {
                            Log.i(TAG, "Xray-core shutdown callback");
                            synchronized (tunnelLock) {
                                coreShutdownSignaled = true;
                                tunnelLock.notifyAll();
                            }
                            return 0;
                        }

                        @Override
                        public long onEmitStatus(long code, String msg) {
                            Log.d(TAG, "Xray status [code=" + code + "]: " + msg);
                            return 0;
                        }
                    });

                    synchronized (tunnelLock) {
                        if (activeSessionId.get() != session || !isRunning) {
                            return;
                        }
                        coreShutdownSignaled = false;
                        coreController = localController;
                    }
                    localController.startLoop(configJson, tunFd);

                    // =========================================================================
                    // FAST INITIAL HANDSHAKE WATCHDOG + PARALLEL WARM-START CHECK
                    // =========================================================================
                    boolean handshakeOk = false;
                    final long watchdogStartMs = SystemClock.elapsedRealtime();
                    final boolean isCellular = WhitelistPoolManager.isRunningOnCellular(GoblinVpnService.this);
                    final boolean isWarmStartDirect = !needWaveResolution && speculativeWarmStart;
                    final long watchdogDeadlineMs = isCellular
                            ? (isWarmStartDirect ? 2800L : 6500L)
                            : (isWarmStartDirect ? 4000L : 4500L);

                    AppLogger.i(TAG, "Starting Initial Handshake Watchdog (" + watchdogDeadlineMs + "ms deadline, cellular="
                            + isCellular + ", warmStart=" + isWarmStartDirect + ") on node " + (activeTarget != null ? activeTarget.getDisplayName() + " [" + activeTarget.getHost() + ":" + activeTarget.getPort()
                            + "] (SNI=" + activeTarget.getSni() + ", Tier=" + activeTarget.getMobileTier() + ")" : "unknown"));

                    final AtomicInteger probeDelay = new AtomicInteger(-1);
                    final AtomicBoolean probeConfirmed = new AtomicBoolean(false);
                    final AtomicBoolean globalEgressConfirmed = new AtomicBoolean(false);
                    final AtomicBoolean fastTcpDead = new AtomicBoolean(false);

                    final ExecutorService probeExecutor = Executors.newFixedThreadPool(isWarmStartDirect ? 4 : 3);
                    if (isWarmStartDirect && activeTarget != null && activeTarget.getHost() != null) {
                        probeExecutor.execute(new Runnable() {
                            @Override
                            public void run() {
                                int tcpRtt = ServerPinger.pingSocketDirectFastWithRtt(
                                        activeTarget.getHost(), activeTarget.getPort(), isCellular ? 900 : 1400);
                                if (tcpRtt <= 0 && !probeConfirmed.get() && isRunning && activeSessionId.get() == session) {
                                    AppLogger.w(TAG, "⚡ [WarmStart Parallel Check] TCP unreachable for "
                                            + activeTarget.getHost() + ":" + activeTarget.getPort()
                                            + " — triggering immediate auto-selection!");
                                    fastTcpDead.set(true);
                                }
                            }
                        });
                    }
                    final String[] cellularTargets = new String[]{
                            ServerPinger.HTTPS_204_GSTATIC,
                            ServerPinger.HTTPS_204_CLOUDFLARE,
                            ServerPinger.TELEGRAM_API_URL
                    };
                    final String[] wifiTargets = new String[]{
                            ServerPinger.HTTPS_204_CLOUDFLARE,
                            ServerPinger.HTTPS_204_GSTATIC
                    };
                    final String[] targets = isCellular ? cellularTargets : wifiTargets;
                    final int initialWarmupMs = isCellular ? 80 : 150;
                    final int retrySpacingMs = isCellular ? 300 : 150;
                    final int pollIntervalMs = isCellular ? 50 : 35;
                    final long minRemainingProbeMs = isCellular ? 450L : 250L;
                    final long minRemainingRetryMs = isCellular ? 700L : 300L;

                    for (final String targetUrl : targets) {
                        probeExecutor.execute(new Runnable() {
                            @Override
                            public void run() {
                                try {
                                    Thread.sleep(initialWarmupMs);
                                } catch (InterruptedException ie) {
                                    return;
                                }
                                int attemptProbe = 0;
                                while (isRunning
                                        && activeSessionId.get() == session
                                        && !probeConfirmed.get()
                                        && !Thread.currentThread().isInterrupted()) {
                                    long remaining = watchdogDeadlineMs - (SystemClock.elapsedRealtime() - watchdogStartMs);
                                    if (remaining < minRemainingProbeMs) {
                                        break;
                                    }
                                    attemptProbe++;
                                    int d = measureActiveTunnelDelay(targetUrl, 2500);
                                    if (!isRunning || activeSessionId.get() != session) {
                                        return;
                                    }
                                    if (d > 0) {
                                        AppLogger.i(TAG, "🔍 In-tunnel probe OK (" + targetUrl + "): " + d + "ms");
                                        globalEgressConfirmed.set(true);
                                        if (probeConfirmed.compareAndSet(false, true)) {
                                            probeDelay.set(d);
                                        }
                                        return;
                                    }
                                    if (attemptProbe == 1) {
                                        AppLogger.d(TAG, "🔍 In-tunnel probe FAILED (" + targetUrl + "), retrying...");
                                    }
                                    if (attemptProbe >= 4 || (watchdogDeadlineMs - (SystemClock.elapsedRealtime() - watchdogStartMs)) < minRemainingRetryMs) {
                                        break;
                                    }
                                    try {
                                        Thread.sleep(retrySpacingMs);
                                    } catch (InterruptedException ie) {
                                        return;
                                    }
                                }
                            }
                        });
                    }
                    probeExecutor.shutdown();

                    while (isRunning && activeSessionId.get() == session && (SystemClock.elapsedRealtime() - watchdogStartMs < watchdogDeadlineMs)) {
                        try {
                            Thread.sleep(pollIntervalMs);
                        } catch (InterruptedException ie) {
                            break;
                        }

                        if (coreController != null && !coreController.getIsRunning()) {
                            AppLogger.w(TAG, "Xray core loop exited during handshake watchdog");
                            break;
                        }

                        if (fastTcpDead.get() && !probeConfirmed.get()) {
                            break;
                        }

                        if ((probeConfirmed.get() || probeDelay.get() > 0) && (!isCellular || globalEgressConfirmed.get())) {
                            handshakeOk = true;
                            AppLogger.i(TAG, "✅ Initial Handshake VERIFIED in " + (SystemClock.elapsedRealtime() - watchdogStartMs)
                                    + "ms! (probeDelay=" + probeDelay.get() + "ms, globalEgress=" + globalEgressConfirmed.get() + ")");
                            break;
                        }
                    }

                    try {
                        probeExecutor.shutdownNow();
                    } catch (Throwable ignored) {}

                    if (activeSessionId.get() != session || !isRunning) {
                        return;
                    }

                    if (!handshakeOk) {
                        int finalDelay = probeDelay.get();
                        if (finalDelay > 0 && (!isCellular || globalEgressConfirmed.get())) {
                            handshakeOk = true;
                        }
                    }

                    if (handshakeOk) {
                        if (isCellular && activeTarget != null
                                && !ru.llazyrin.goblinvpn.net.WhitelistPoolManager.isBlockedMobileSni(activeTarget.getSni())
                                && !ru.llazyrin.goblinvpn.net.WhitelistPoolManager.isBlockedMobileHost(activeTarget.getHost())
                                && (globalEgressConfirmed.get() || !isDomesticOnlySni(activeTarget.getSni()))) {
                            ru.llazyrin.goblinvpn.security.MobileProvenConfigStorage.getInstance(GoblinVpnService.this)
                                    .recordSuccess(activeTarget, probeDelay.get());
                            ru.llazyrin.goblinvpn.net.WhitelistPoolManager.recordServerPing(activeTarget.getServerKey(), probeDelay.get());
                        } else if (!isCellular && activeTarget != null) {
                            ru.llazyrin.goblinvpn.security.MobileProvenConfigStorage.getInstance(GoblinVpnService.this)
                                    .recordWifiSuccess(activeTarget, probeDelay.get());
                        }
                        if (activeTarget != null) {
                            ru.llazyrin.goblinvpn.net.ServerPenaltyManager.getInstance(GoblinVpnService.this).recordSuccess(activeTarget.getServerKey());
                        }
                        AutoSwitchEngine.getInstance(GoblinVpnService.this).notifyHandshakeSucceeded(activeTarget);
                    } else {
                        initialHandshakeFailed = true;
                        AppLogger.w(TAG, "❌ Initial Handshake FAILED after " + watchdogDeadlineMs
                                + "ms (target=" + (activeTarget != null ? activeTarget.getHost() + ":" + activeTarget.getPort() + ", SNI=" + activeTarget.getSni() : "null")
                                + ", cellular=" + isCellular + "). Closing Session #" + session + " before auto-failover!");
                        if (isCellular && activeTarget != null) {
                            ru.llazyrin.goblinvpn.security.MobileProvenConfigStorage.getInstance(GoblinVpnService.this)
                                    .recordFailure(activeTarget.getServerKey());
                        } else if (!isCellular && activeTarget != null) {
                            ru.llazyrin.goblinvpn.security.MobileProvenConfigStorage.getInstance(GoblinVpnService.this)
                                    .recordWifiFailure(activeTarget.getServerKey());
                        }
                        // Close Session N BEFORE invoking onInitialConnectFailed so Session N+1 is never raced
                        if (activeSessionId.get() == session) {
                            closeVpnInterface();
                        }
                        AutoSwitchEngine.getInstance(GoblinVpnService.this).onInitialConnectFailed(activeTarget);
                        if (activeSessionId.get() == session
                                && !isExplicitUserDisconnect
                                && !isPausedByUser
                                && AutoSwitchEngine.getInstance(GoblinVpnService.this).hasActivePersistentRetry()) {
                            isRunning = false;
                            releaseWakeLocks();
                            startForegroundCompat(buildNotification("Поиск рабочего узла…", false));
                            updateNotification(null);
                            broadcastStateOnly();
                        }
                        return;
                    }

                    if (activeSessionId.get() != session || !isRunning) {
                        return;
                    }

                    boolean isPremNow = AppAuthManager.isPremiumActive(GoblinVpnService.this);
                    if (isPremNow) {
                        clearFreeSessionTimerIfPremium(GoblinVpnService.this);
                    } else {
                        activateOrResumeFreeSessionWindow(GoblinVpnService.this);
                    }
                    connectionStageHint = null;
                    updateState(VpnState.CONNECTED);
                    String ksSuffix = prefs.isKillSwitchEnabled() ? " • Kill Switch" : "";
                    String dnsSuffix = " • DNS: " + prefs.getDnsOption().getBadge();
                    String tierSuffix = isPremNow ? " • ⚡ PREMIUM" : " • Free (3ч)";
                    updateNotification("Защищенный туннель активен (" + (activeTarget != null ? activeTarget.getDisplayName() : "VLESS Reality") + ")" + dnsSuffix + ksSuffix + tierSuffix);
                    Log.i(TAG, "VPN tunnel actively routing traffic through Xray-core.");

                    // Hand off idle wait loop to monitor thread so TUNNEL_LIFECYCLE_EXEC stays non-blocking
                    handedOffToMonitor = true;
                    Thread mThread = new Thread(new Runnable() {
                        @Override
                        public void run() {
                            runMonitorLoop(session);
                        }
                    }, "GoblinVpnMonitor-" + session);
                    mThread.setDaemon(true);
                    monitorThread = mThread;
                    mThread.start();
                } catch (Throwable t) {
                    Log.e(TAG, "Error in VPN lifecycle connect task", t);
                } finally {
                    if (!handedOffToMonitor && activeSessionId.get() == session) {
                        if (initialHandshakeFailed) {
                            closeVpnInterface();
                            Log.i(TAG, "Session #" + session + " closed cleanly after initial handshake failover.");
                        } else if (!isRunning) {
                            closeVpnInterface();
                        }
                    }
                }
            }
        });
    }

    private boolean verifyAuthAndEntitlementOffMain() {
        if (!AppAuthManager.isApkSignatureValid(this)
                || AppAuthManager.isAccountBanned(this)) {
            AppLogger.w(TAG, "Refusing VPN start: account banned or tampered APK.");
            return false;
        }
        if (AppAuthManager.isGuestMode(this)) {
            return true;
        }
        if (!AppAuthManager.isLoggedInAndVerified(this)) {
            AppLogger.w(TAG, "Refusing VPN start: account unverified.");
            return false;
        }
        JSONObject ent = AppAuthManager.getVerifiedEntitlement(this);
        if (ent == null) {
            AppLogger.w(TAG, "Verified entitlement missing or expired/clock-skewed; running single syncEntitlement recovery...");
            final CountDownLatch syncLatch = new CountDownLatch(1);
            try {
                AppAuthManager.syncEntitlement(this, new AppAuthManager.AuthCallback() {
                    @Override
                    public void onResult(AppAuthManager.AuthResult res) {
                        syncLatch.countDown();
                    }
                });
                syncLatch.await(6000L, TimeUnit.MILLISECONDS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            } catch (Throwable ignored) {}
            ent = AppAuthManager.getVerifiedEntitlement(this);
        }
        if (ent == null || AppAuthManager.isAccountBanned(this)) {
            AppLogger.w(TAG, "Refusing VPN start: verified entitlement unavailable after sync or account banned.");
            return false;
        }
        return true;
    }

    private void runMonitorLoop(final long session) {
        long lastEntSyncElapsedMs = SystemClock.elapsedRealtime();
        try {
            while (isRunning && activeSessionId.get() == session) {
                long nowElapsed = SystemClock.elapsedRealtime();
                if (!AppAuthManager.isGuestMode(GoblinVpnService.this)
                        && (nowElapsed - lastEntSyncElapsedMs) >= ENTITLEMENT_SYNC_INTERVAL_MS) {
                    lastEntSyncElapsedMs = nowElapsed;
                    try {
                        AppAuthManager.syncEntitlement(GoblinVpnService.this, new AppAuthManager.AuthCallback() {
                            @Override
                            public void onResult(AppAuthManager.AuthResult res) {
                                if (activeSessionId.get() != session || !isRunning) return;
                                if (AppAuthManager.isAccountBanned(GoblinVpnService.this)) {
                                    AppLogger.w(TAG, "🚫 Remote ban detected on 45m entitlement sync — terminating tunnel.");
                                    isExplicitUserDisconnect = true;
                                    persistSessionActive(false, null);
                                    synchronized (tunnelLock) {
                                        tunnelLock.notifyAll();
                                    }
                                } else if (AppAuthManager.isPremiumActive(GoblinVpnService.this)) {
                                    clearFreeSessionTimerIfPremium(GoblinVpnService.this);
                                }
                            }
                        });
                    } catch (Throwable ignored) {}
                }

                if (freeSessionExpireElapsedMs > 0L) {
                    if (AppAuthManager.isPremiumActive(GoblinVpnService.this)) {
                        clearFreeSessionTimerIfPremium(GoblinVpnService.this);
                    } else {
                        long remMs = freeSessionExpireElapsedMs - nowElapsed;
                        if (remMs <= 0L) {
                            AppLogger.w(TAG, "⏱️ Free 3-hour session limit reached — disconnecting VPN tunnel.");
                            persistFreeSessionRemaining(GoblinVpnService.this, 0L);
                            freeSessionExpireElapsedMs = 0L;
                            isExplicitUserDisconnect = true;
                            persistSessionActive(false, null);
                            showFreeLimitExpiredNotification();
                            try {
                                Intent limitBc = new Intent(ACTION_FREE_LIMIT_REACHED);
                                limitBc.setPackage(getPackageName());
                                sendBroadcast(limitBc);
                            } catch (Throwable ignored) {}
                            break;
                        } else {
                            persistFreeSessionRemaining(GoblinVpnService.this, remMs);
                        }
                    }
                }
                if (AppAuthManager.isAccountBanned(GoblinVpnService.this)) {
                    AppLogger.w(TAG, "🚫 Account banned while VPN active — terminating tunnel.");
                    isExplicitUserDisconnect = true;
                    persistSessionActive(false, null);
                    break;
                }
                CoreController controllerSnapshot;
                synchronized (tunnelLock) {
                    if (!isRunning || activeSessionId.get() != session || vpnInterface == null || coreShutdownSignaled) {
                        break;
                    }
                    controllerSnapshot = coreController;
                }
                if (controllerSnapshot != null && !controllerSnapshot.getIsRunning()) {
                    Log.w(TAG, "Xray core loop exited unexpectedly");
                    break;
                }
                synchronized (tunnelLock) {
                    if (!isRunning || activeSessionId.get() != session || vpnInterface == null || coreShutdownSignaled) {
                        break;
                    }
                    try {
                        tunnelLock.wait(5000L);
                    } catch (InterruptedException ie) {
                        break;
                    }
                }
            }
        } catch (Throwable t) {
            Log.e(TAG, "Error in VPN monitor loop", t);
        } finally {
            if (activeSessionId.get() == session) {
                final boolean wasRunning = isRunning;
                final boolean explicitDc = isExplicitUserDisconnect;
                final VpnServer lastSrv = currentServer;
                if (explicitDc) {
                    isRunning = false;
                }
                TUNNEL_LIFECYCLE_EXEC.execute(new Runnable() {
                    @Override
                    public void run() {
                        if (activeSessionId.get() != session) {
                            return;
                        }
                        closeVpnInterface();
                        if (wasRunning && !explicitDc && !isExplicitUserDisconnect) {
                            AppLogger.w(TAG, "Tunnel dropped unexpectedly while active! Triggering auto-recovery...");
                            AutoSwitchEngine.getInstance(GoblinVpnService.this)
                                    .onTunnelDroppedUnexpectedly(lastSrv, "Обрыв соединения сотовой сетью (БС)");
                        } else if (explicitDc || isExplicitUserDisconnect) {
                            isRunning = false;
                            stopHttpProxyBridge();
                            clearProxyCredentials();
                            stopForegroundNotification();
                            updateState(VpnState.DISCONNECTED);
                            stopSelfIfNotRunning();
                        } else {
                            isRunning = false;
                            if (currentState != VpnState.DISCONNECTED && currentState != VpnState.ERROR) {
                                updateState(VpnState.DISCONNECTED);
                            }
                            stopSelfIfNotRunning();
                        }
                    }
                });
            } else {
                Log.i(TAG, "Monitor session #" + session + " terminated gracefully (superseded by session #" + activeSessionId.get() + ")");
            }
        }
    }

    /**
     * Robust establishment of Android VPN Virtual Interface (TUN).
     * Routes entire IPv4 traffic (0.0.0.0/0) through TUN so 2ip.ru shows the proxy IP.
     * Exempts llazyrinVPN package from tunnel to prevent loopback.
     */
    private ParcelFileDescriptor establishTunInterface(VpnServer server) {
        NetworkPreferences prefs = NetworkPreferences.getInstance(this);
        boolean killSwitch = prefs.isKillSwitchEnabled();
        NetworkPreferences.DnsOption dnsOption = prefs.getDnsOption();

        boolean isCellular = WhitelistPoolManager.isRunningOnCellular(this);
        int[] mtuCandidates = isCellular ? new int[] { 1380, 1360, 0 } : new int[] { 1500, 1400, 0 };

        for (int mtu : mtuCandidates) {
            try {
                Builder builder = new Builder();
                String sessionTitle = "llazyrinVPN (" + (server != null ? server.getCountry() : "Авто") + ")";
                builder.setSession(sessionTitle);
                builder.addAddress("172.19.0.1", 30);

                // ROUTE ALL IPv4 TRAFFIC INTO TUN INTERFACE
                builder.addRoute("0.0.0.0", 0);

                // IPv6 Routing: Do NOT force ::/0 on cellular or Wi-Fi (prevents Happy Eyeballs / broken ISP IPv6 delays)

                // Per-App Proxy / Split Tunneling & Restricted Routing configuration
                boolean restrictedMode = this.isRestrictedTelegramOnly || prefs.isRestrictedTelegramOnly();

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                    if (restrictedMode) {
                        AppLogger.i(TAG, "Restricted Telegram-Only mode active. Only Telegram apps and llazyrinVPN routed.");
                        String[] telegramApps = new String[]{
                                "org.telegram.messenger",
                                "org.telegram.plus",
                                "org.thunderdog.challegram",
                                "org.telegram.messenger.web"
                        };
                        int allowedTelegramCount = 0;
                        for (String pkg : telegramApps) {
                            try {
                                builder.addAllowedApplication(pkg);
                                allowedTelegramCount++;
                            } catch (Exception e) {
                                AppLogger.w(TAG, "Restricted Telegram-Only: package " + pkg + " not installed: " + e.getMessage());
                            }
                        }
                        try {
                            builder.addDisallowedApplication(getPackageName());
                        } catch (Exception ignored) {}
                        AppLogger.i(TAG, "Restricted Telegram-Only mode configured for " + allowedTelegramCount + " packages.");
                    } else {
                        // Regular split tunneling configuration
                        NetworkPreferences.AppRoutingMode routingMode = AppAuthManager.isGuestMode(this)
                                ? NetworkPreferences.AppRoutingMode.ALL
                                : prefs.getAppRoutingMode();
                        java.util.Set<String> routedPackages = prefs.getRoutedPackages();

                        if (routingMode == NetworkPreferences.AppRoutingMode.ONLY_SELECTED) {
                            // ВКЛ: Только выбранные приложения идут через прокси
                            int allowedCount = 0;
                            if (routedPackages != null && !routedPackages.isEmpty()) {
                                for (String pkg : routedPackages) {
                                    if (pkg != null && !pkg.trim().isEmpty() && !pkg.equals(getPackageName())) {
                                        try {
                                            builder.addAllowedApplication(pkg.trim());
                                            allowedCount++;
                                        } catch (Exception e) {
                                            AppLogger.w(TAG, "Failed to addAllowedApplication (" + pkg + "): " + e.getMessage());
                                        }
                                    }
                                }
                            }
                            try {
                                builder.addDisallowedApplication(getPackageName());
                            } catch (Exception ignored) {}
                            AppLogger.i(TAG, "Per-App Proxy [ВКЛ]: туннель активен ТОЛЬКО для " + allowedCount + " выбранных приложений");
                        } else if (routingMode == NetworkPreferences.AppRoutingMode.BYPASS_SELECTED) {
                            // ОБХОД: Выбранные приложения обходят прокси и идут напрямую
                            try {
                                builder.addDisallowedApplication(getPackageName());
                            } catch (Exception ignored) {}

                            int bypassCount = 0;
                            if (routedPackages != null && !routedPackages.isEmpty()) {
                                for (String pkg : routedPackages) {
                                    if (pkg != null && !pkg.trim().isEmpty() && !pkg.equals(getPackageName())) {
                                        try {
                                            builder.addDisallowedApplication(pkg.trim());
                                            bypassCount++;
                                        } catch (Exception e) {
                                            AppLogger.w(TAG, "Failed to addDisallowedApplication (" + pkg + "): " + e.getMessage());
                                        }
                                    }
                                }
                            }
                            AppLogger.i(TAG, "Per-App Proxy [ОБХОД]: " + bypassCount + " приложений пущены НАПРЯМУЮ в обход VPN");
                        } else {
                            // ВЫКЛ: Все приложения идут через прокси
                            try {
                                builder.addDisallowedApplication(getPackageName());
                            } catch (Exception ignored) {}
                            AppLogger.i(TAG, "Per-App Proxy [ВЫКЛ]: полный туннель для всех приложений устройства");
                        }
                    }
                }

                if (killSwitch) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        try {
                            builder.setBlocking(true);
                            Log.i(TAG, "Kill Switch active: builder.setBlocking(true)");
                        } catch (Exception e) {
                            Log.w(TAG, "Kill Switch configuration failed: " + e.getMessage());
                        }
                    }
                }

                // DNS configuration
                List<String> dnsList = new ArrayList<>();
                String[] configuredDns = dnsOption.getServers();
                if (configuredDns != null) {
                    for (String dns : configuredDns) {
                        if (dns != null && !dnsList.contains(dns)) {
                            dnsList.add(dns);
                        }
                    }
                }
                if (!dnsList.contains("1.1.1.1")) dnsList.add("1.1.1.1");
                if (!dnsList.contains("8.8.8.8")) dnsList.add("8.8.8.8");

                for (String dns : dnsList) {
                    try {
                        builder.addDnsServer(dns);
                    } catch (Exception e) {
                        Log.w(TAG, "Failed to configure DNS " + dns + ": " + e.getMessage());
                    }
                }

                if (mtu > 0) {
                    builder.setMtu(mtu);
                }

                try {
                    Intent contentIntent = new Intent(this, MainActivity.class);
                    contentIntent.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
                    PendingIntent piConfig = PendingIntent.getActivity(
                            this, 0, contentIntent,
                            Build.VERSION.SDK_INT >= Build.VERSION_CODES.M ? PendingIntent.FLAG_IMMUTABLE : 0
                    );
                    builder.setConfigureIntent(piConfig);
                } catch (Exception ignored) {}

                ParcelFileDescriptor pfd = builder.establish();
                if (pfd != null) {
                    lastEstablishedMtu = (mtu > 0) ? mtu : 1500;
                    Log.i(TAG, "TUN interface established successfully with MTU " + (mtu > 0 ? mtu : "default"));
                    return pfd;
                }
            } catch (Exception e) {
                Log.w(TAG, "Exception with MTU " + mtu + ": " + e.getMessage() + ", trying fallback...");
            }
        }
        return null;
    }

    /**
     * Stop active monitor thread and close tunnel without calling stopSelf().
     */
    private void stopTunnelInternal() {
        closeVpnInterface();
        releaseWakeLocks();
    }

    private void stopSelfIfNotRunning() {
        if (isRunning || isPausedByUser) {
            return;
        }
        try {
            if (!isExplicitUserDisconnect && AutoSwitchEngine.getInstance(this).hasActivePersistentRetry()) {
                return;
            }
        } catch (Throwable ignored) {}
        int sid = lastStartId;
        if (sid > 0) {
            stopSelfResult(sid);
        } else {
            stopSelf();
        }
    }

    /**
     * Cleanly terminates the VPN connection attempt in ERROR state without switching servers
     * (used when auto-switch is disabled or manual server is locked).
     */
    public static void onPinnedConnectionFailed(final VpnServer failedServer, final String errorMessage) {
        final GoblinVpnService svc = activeInstance;
        connectionStageHint = null;
        waveSelecting = false;
        currentServer = failedServer;

        if (svc == null) {
            clearProxyCredentials();
            currentState = VpnState.ERROR;
            connectedTimestamp = 0;
            final Context appCtx = sAppContext;
            if (appCtx != null) {
                persistSessionActiveStatic(appCtx, false, null, false);
                try {
                    AutoSwitchEngine.getInstance(appCtx).onVpnDisconnected();
                } catch (Throwable ignored) {}
            }
            final StateListener listener = stateListener;
            if (listener != null) {
                MAIN_HANDLER.post(new Runnable() {
                    @Override
                    public void run() {
                        StateListener l = stateListener;
                        if (l != null) {
                            try {
                                l.onStateChanged(VpnState.ERROR, failedServer);
                            } catch (Throwable ignored) {}
                        }
                    }
                });
            }
            if (appCtx != null) {
                try {
                    Intent broadcast = new Intent(ACTION_STATE_CHANGED);
                    broadcast.setPackage(appCtx.getPackageName());
                    broadcast.putExtra(EXTRA_STATE, VpnState.ERROR.name());
                    if (errorMessage != null && !errorMessage.isEmpty()) {
                        broadcast.putExtra(EXTRA_ERROR_MESSAGE, errorMessage);
                    }
                    if (failedServer != null) {
                        broadcast.putExtra(EXTRA_SERVER, failedServer);
                    }
                    appCtx.sendBroadcast(broadcast);
                } catch (Exception ignored) {}
            }
            return;
        }

        svc.isRunning = false;
        svc.activeSessionId.incrementAndGet();
        synchronized (svc.tunnelLock) {
            svc.tunnelLock.notifyAll();
        }
        final Thread prevMon = svc.monitorThread;
        if (prevMon != null) {
            try { prevMon.interrupt(); } catch (Exception ignored) {}
            svc.monitorThread = null;
        }
        svc.persistSessionActive(false, null);
        svc.stopForegroundNotification();
        svc.releaseWakeLocks();
        svc.updateState(VpnState.ERROR);
        if (errorMessage != null && !errorMessage.isEmpty()) {
            try {
                Intent broadcast = new Intent(ACTION_STATE_CHANGED);
                broadcast.setPackage(svc.getPackageName());
                broadcast.putExtra(EXTRA_STATE, VpnState.ERROR.name());
                broadcast.putExtra(EXTRA_ERROR_MESSAGE, errorMessage);
                if (failedServer != null) {
                    broadcast.putExtra(EXTRA_SERVER, failedServer);
                }
                svc.sendBroadcast(broadcast);
            } catch (Exception ignored) {}
        }
        TUNNEL_LIFECYCLE_EXEC.execute(new Runnable() {
            @Override
            public void run() {
                svc.stopTunnelInternal();
                if (!svc.isRunning) {
                    stopHttpProxyBridge();
                    clearProxyCredentials();
                    svc.stopSelfIfNotRunning();
                }
            }
        });
    }

    /**
     * Pauses the VPN tunnel while keeping the foreground notification visible with a quick Resume button.
     */
    public void pauseVpn() {
        Log.i(TAG, "Pausing llazyrinVPN service...");
        isPausedByUser = true;
        isExplicitUserDisconnect = true;
        isRunning = false;
        connectionStageHint = null;
        waveSelecting = false;
        pausedServer = currentServer;
        persistSessionActive(false, null);
        try {
            if (waveCancelToken != null) waveCancelToken.set(true);
        } catch (Throwable ignored) {}
        activeSessionId.incrementAndGet();
        synchronized (tunnelLock) {
            tunnelLock.notifyAll();
        }
        final Thread prevMon = monitorThread;
        if (prevMon != null) {
            try { prevMon.interrupt(); } catch (Exception ignored) {}
            monitorThread = null;
        }
        releaseWakeLocks();
        updateState(VpnState.PAUSED);
        createNotificationChannel();
        startForegroundCompat(buildNotification("Пауза", false));

        TUNNEL_LIFECYCLE_EXEC.execute(new Runnable() {
            @Override
            public void run() {
                stopTunnelInternal();
                if (!isRunning) {
                    stopHttpProxyBridge();
                }
            }
        });
    }

    /**
     * Resumes a paused VPN session onto the previously active server (or auto-selects if none).
     */
    public void resumeVpn() {
        Log.i(TAG, "Resuming llazyrinVPN service...");
        VpnServer target = pausedServer != null ? pausedServer : currentServer;
        isPausedByUser = false;
        isExplicitUserDisconnect = false;
        pausedServer = null;
        connect(target, isRestrictedTelegramOnly, target == null);
    }

    /**
     * Safely disconnects the VPN service, closes ParcelFileDescriptor,
     * removes foreground notifications, and stops the service.
     */
    public void disconnect() {
        Log.i(TAG, "Disconnecting llazyrinVPN service asynchronously...");
        isExplicitUserDisconnect = true;
        isPausedByUser = false;
        pausedServer = null;
        isRunning = false;
        connectionStageHint = null;
        persistSessionActive(false, null);
        try {
            if (waveCancelToken != null) waveCancelToken.set(true);
        } catch (Throwable ignored) {}
        activeSessionId.incrementAndGet();
        synchronized (tunnelLock) {
            tunnelLock.notifyAll();
        }
        final Thread prevMon = monitorThread;
        if (prevMon != null) {
            try { prevMon.interrupt(); } catch (Exception ignored) {}
            monitorThread = null;
        }
        updateState(VpnState.DISCONNECTED);
        stopForegroundNotification();
        releaseWakeLocks();

        TUNNEL_LIFECYCLE_EXEC.execute(new Runnable() {
            @Override
            public void run() {
                stopTunnelInternal();
                if (!isRunning) {
                    stopHttpProxyBridge();
                    clearProxyCredentials();
                    stopSelfIfNotRunning();
                }
            }
        });
    }

    /**
     * Safely closes the ParcelFileDescriptor and terminates Xray core loop.
     */
    private void closeVpnInterface() {
        CoreController controllerToStop;
        ParcelFileDescriptor pfdToClose;
        synchronized (tunnelLock) {
            controllerToStop = coreController;
            coreController = null;
            pfdToClose = vpnInterface;
            vpnInterface = null;
            coreShutdownSignaled = true;
            tunnelLock.notifyAll();
        }

        if (controllerToStop != null) {
            try {
                Log.i(TAG, "Stopping Xray core loop...");
                controllerToStop.stopLoop();
            } catch (Exception e) {
                Log.w(TAG, "Error stopping core loop: " + e.getMessage());
            }
        }

        if (pfdToClose != null) {
            try {
                Log.d(TAG, "Closing ParcelFileDescriptor");
                pfdToClose.close();
            } catch (IOException e) {
                Log.w(TAG, "IOException closing vpnInterface: " + e.getMessage(), e);
            } catch (Exception e) {
                Log.e(TAG, "Unexpected error closing vpnInterface: " + e.getMessage(), e);
            }
        }
    }

    private void stopForegroundNotification() {
        try {
            if (Build.VERSION.SDK_INT >= 24) {
                stopForeground(STOP_FOREGROUND_REMOVE);
            } else {
                stopForeground(true);
            }
        } catch (Exception e) {
            Log.w(TAG, "Error stopping foreground: " + e.getMessage(), e);
        }

        try {
            NotificationManager manager = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (manager != null) {
                manager.cancel(NOTIFICATION_ID);
            }
        } catch (Exception ignored) {}
    }

    @Override
    public void onRevoke() {
        Log.i(TAG, "VPN service revoked by system");
        disconnect();
        super.onRevoke();
    }

    @Override
    public void onDestroy() {
        Log.i(TAG, "onDestroy() called");
        MAIN_HANDLER.removeCallbacks(notifTrafficRunnable);
        MAIN_HANDLER.removeCallbacks(wakeLockSafetyTimeoutRunnable);
        if (isScreenReceiverRegistered) {
            try {
                unregisterReceiver(screenStateReceiver);
            } catch (Exception ignored) {
            } finally {
                isScreenReceiverRegistered = false;
            }
        }
        isRunning = false;
        waveSelecting = false;
        try {
            if (waveCancelToken != null) waveCancelToken.set(true);
        } catch (Throwable ignored) {}
        activeSessionId.incrementAndGet();
        synchronized (tunnelLock) {
            tunnelLock.notifyAll();
        }
        final Thread prevMon = monitorThread;
        if (prevMon != null) {
            try { prevMon.interrupt(); } catch (Exception ignored) {}
            monitorThread = null;
        }
        releaseWakeLocks();
        TUNNEL_LIFECYCLE_EXEC.execute(new Runnable() {
            @Override
            public void run() {
                stopTunnelInternal();
                if (!isRunning) {
                    stopHttpProxyBridge();
                    clearProxyCredentials();
                }
            }
        });
        if (isExplicitUserDisconnect) {
            persistSessionActive(false, null);
        } else if (currentState != VpnState.DISCONNECTED && currentState != VpnState.ERROR) {
            connectionStageHint = null;
            waveSelecting = false;
            updateState(VpnState.DISCONNECTED);
        }
        if (activeInstance == this) {
            activeInstance = null;
        }
        super.onDestroy();
    }

    private void updateState(final VpnState state) {
        currentState = state;
        if (state == VpnState.CONNECTED) {
            releaseWakeLocks();
            persistSessionActive(true, currentServer);
            if (connectedTimestamp == 0) {
                connectedTimestamp = System.currentTimeMillis();
            }
            long curRx = TrafficStats.getUidRxBytes(Process.myUid());
            long curTx = TrafficStats.getUidTxBytes(Process.myUid());
            initialUidRxBytes = (curRx != TrafficStats.UNSUPPORTED) ? curRx : 0;
            initialUidTxBytes = (curTx != TrafficStats.UNSUPPORTED) ? curTx : 0;
            lastNotifRx = initialUidRxBytes;
            lastNotifTx = initialUidTxBytes;
            lastNotifTimeMs = SystemClock.elapsedRealtime();
            lastSpeedRx = 0;
            lastSpeedTx = 0;
            lastWasIdleZero = false;
            MAIN_HANDLER.removeCallbacks(notifTrafficRunnable);
            if (isScreenOn) {
                MAIN_HANDLER.postDelayed(notifTrafficRunnable, NOTIF_TRAFFIC_INTERVAL_MS);
            }

            AppLogger.i(TAG, "VPN CONNECTED! Node: " + (currentServer != null ? currentServer.getDisplayName() : "Auto")
                    + " (" + (currentServer != null ? currentServer.getHost() : "") + ")");
            AppTelemetryClient.sendHeartbeat(this, true, currentServer);
            AppLogger.flushIfPending();
            try {
                AutoSwitchEngine.getInstance(this).onVpnConnected(currentServer);
            } catch (Exception e) {
                Log.w(TAG, "Failed to notify AutoSwitchEngine on connected: " + e.getMessage());
            }
        } else if (state == VpnState.DISCONNECTED) {
            releaseWakeLocks();
            connectedTimestamp = 0;
            initialUidRxBytes = 0;
            initialUidTxBytes = 0;
            lastNotifRx = 0;
            lastNotifTx = 0;
            lastNotifTimeMs = 0;
            lastSpeedRx = 0;
            lastSpeedTx = 0;
            lastWasIdleZero = false;
            MAIN_HANDLER.removeCallbacks(notifTrafficRunnable);
            AppLogger.i(TAG, "VPN DISCONNECTED");
            AppTelemetryClient.sendHeartbeat(this, false, null);
            try {
                AutoSwitchEngine.getInstance(this).onVpnDisconnected();
            } catch (Exception e) {
                Log.w(TAG, "Failed to notify AutoSwitchEngine on disconnected: " + e.getMessage());
            }
        } else if (state == VpnState.ERROR) {
            releaseWakeLocks();
            connectedTimestamp = 0;
            initialUidRxBytes = 0;
            initialUidTxBytes = 0;
            lastNotifRx = 0;
            lastNotifTx = 0;
            lastNotifTimeMs = 0;
            lastSpeedRx = 0;
            lastSpeedTx = 0;
            lastWasIdleZero = false;
            MAIN_HANDLER.removeCallbacks(notifTrafficRunnable);
            AppLogger.e(TAG, "VPN ERROR encountered");
            AppTelemetryClient.sendHeartbeat(this, false, null);
            try {
                AutoSwitchEngine.getInstance(this).onVpnDisconnected();
            } catch (Exception e) {
                Log.w(TAG, "Failed to notify AutoSwitchEngine on error: " + e.getMessage());
            }
        } else if (state == VpnState.CONNECTING) {
            lastNotifRx = 0;
            lastNotifTx = 0;
            lastNotifTimeMs = 0;
            lastSpeedRx = 0;
            lastSpeedTx = 0;
            lastWasIdleZero = false;
            MAIN_HANDLER.removeCallbacks(notifTrafficRunnable);
            if (isScreenOn) {
                MAIN_HANDLER.post(notifTrafficRunnable);
            }
            AppLogger.i(TAG, "VPN CONNECTING to " + (currentServer != null ? currentServer.getDisplayName() : "Auto") + "...");
        } else if (state == VpnState.PAUSED) {
            releaseWakeLocks();
            connectedTimestamp = 0;
            initialUidRxBytes = 0;
            initialUidTxBytes = 0;
            lastNotifRx = 0;
            lastNotifTx = 0;
            lastNotifTimeMs = 0;
            lastSpeedRx = 0;
            lastSpeedTx = 0;
            lastWasIdleZero = false;
            MAIN_HANDLER.removeCallbacks(notifTrafficRunnable);
            AppLogger.i(TAG, "VPN PAUSED");
            AppTelemetryClient.sendHeartbeat(this, false, null);
            try {
                AutoSwitchEngine.getInstance(this).onVpnDisconnected();
            } catch (Exception e) {
                Log.w(TAG, "Failed to notify AutoSwitchEngine on pause: " + e.getMessage());
            }
        }

        final StateListener listener = stateListener;
        if (listener != null) {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                try {
                    listener.onStateChanged(state, currentServer);
                } catch (Exception e) {
                    Log.e(TAG, "Error in stateListener on main thread: " + e.getMessage(), e);
                }
            } else {
                MAIN_HANDLER.post(new Runnable() {
                    @Override
                    public void run() {
                        StateListener l = stateListener;
                        if (l != null) {
                            try {
                                l.onStateChanged(state, currentServer);
                            } catch (Exception e) {
                                Log.e(TAG, "Error in stateListener callback: " + e.getMessage(), e);
                            }
                        }
                    }
                });
            }
        }

        try {
            Intent broadcast = new Intent(ACTION_STATE_CHANGED);
            broadcast.setPackage(getPackageName());
            broadcast.putExtra(EXTRA_STATE, state.name());
            if (currentServer != null) {
                broadcast.putExtra(EXTRA_SERVER, currentServer);
            }
            sendBroadcast(broadcast);
        } catch (Exception e) {
            Log.e(TAG, "Failed to send state broadcast: " + e.getMessage(), e);
        }
    }

    private void broadcastStateOnly() {
        final VpnState state = currentState;
        final VpnServer srv = currentServer;
        final StateListener listener = stateListener;
        if (listener != null) {
            MAIN_HANDLER.post(new Runnable() {
                @Override
                public void run() {
                    StateListener l = stateListener;
                    if (l != null) {
                        try {
                            l.onStateChanged(state, srv);
                        } catch (Exception ignored) {}
                    }
                }
            });
        }
        try {
            Intent broadcast = new Intent(ACTION_STATE_CHANGED);
            broadcast.setPackage(getPackageName());
            broadcast.putExtra(EXTRA_STATE, state.name());
            if (srv != null) {
                broadcast.putExtra(EXTRA_SERVER, srv);
            }
            sendBroadcast(broadcast);
        } catch (Exception ignored) {}
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                NotificationChannel channel = new NotificationChannel(
                        CHANNEL_ID,
                        "llazyrinVPN Service",
                        NotificationManager.IMPORTANCE_DEFAULT
                );
                channel.setDescription("Уведомления о состоянии защищенного VPN-канала");
                channel.setSound(null, null);
                channel.enableVibration(false);
                channel.setShowBadge(true);
                channel.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
                NotificationManager manager = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
                if (manager != null) {
                    manager.createNotificationChannel(channel);
                }
            } catch (Exception e) {
                Log.w(TAG, "Failed to create NotificationChannel", e);
            }
        }
    }

    private Notification buildNotification(String text) {
        return buildNotification(text, true);
    }

    private long[] refreshTrafficStats() {
        long curRx = TrafficStats.getUidRxBytes(Process.myUid());
        long curTx = TrafficStats.getUidTxBytes(Process.myUid());
        if (curRx == TrafficStats.UNSUPPORTED) curRx = 0;
        if (curTx == TrafficStats.UNSUPPORTED) curTx = 0;

        if (currentState == VpnState.CONNECTED) {
            if (initialUidRxBytes <= 0 && curRx > 0) initialUidRxBytes = curRx;
            if (initialUidTxBytes <= 0 && curTx > 0) initialUidTxBytes = curTx;

            long now = SystemClock.elapsedRealtime();
            long deltaMs = (lastNotifTimeMs > 0) ? (now - lastNotifTimeMs) : 0;
            if (deltaMs >= 500 && lastNotifRx > 0 && curRx >= lastNotifRx) {
                lastSpeedRx = (curRx - lastNotifRx) * 1000 / deltaMs;
            } else if (lastNotifRx == 0 || deltaMs >= 500) {
                lastSpeedRx = 0;
            }
            if (deltaMs >= 500 && lastNotifTx > 0 && curTx >= lastNotifTx) {
                lastSpeedTx = (curTx - lastNotifTx) * 1000 / deltaMs;
            } else if (lastNotifTx == 0 || deltaMs >= 500) {
                lastSpeedTx = 0;
            }

            lastNotifRx = curRx;
            lastNotifTx = curTx;
            lastNotifTimeMs = now;
        } else {
            lastSpeedRx = 0;
            lastSpeedTx = 0;
        }

        return new long[]{curRx, curTx};
    }

    private Notification buildNotification(String text, boolean refreshStats) {
        Intent contentIntent = new Intent(this, MainActivity.class);
        contentIntent.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent piContent = PendingIntent.getActivity(
                this, 0, contentIntent,
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.M ? PendingIntent.FLAG_IMMUTABLE : 0
        );

        int piFlags = PendingIntent.FLAG_UPDATE_CURRENT
                | (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M ? PendingIntent.FLAG_IMMUTABLE : 0);

        Intent dcIntent = new Intent(this, GoblinVpnService.class);
        dcIntent.setAction(ACTION_DISCONNECT);
        PendingIntent piDisconnect = PendingIntent.getService(
                this, 1, dcIntent, piFlags
        );

        Intent pauseIntent = new Intent(this, GoblinVpnService.class);
        pauseIntent.setAction(ACTION_PAUSE);
        PendingIntent piPause = PendingIntent.getService(
                this, 2, pauseIntent, piFlags
        );

        Intent resumeIntent = new Intent(this, GoblinVpnService.class);
        resumeIntent.setAction(ACTION_RESUME);
        PendingIntent piResume = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                ? PendingIntent.getForegroundService(this, 3, resumeIntent, piFlags)
                : PendingIntent.getService(this, 3, resumeIntent, piFlags);

        Notification.Builder builder;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            builder = new Notification.Builder(this, CHANNEL_ID);
        } else {
            builder = new Notification.Builder(this);
        }

        String disconnectLabel = "Отключить";
        try {
            disconnectLabel = getString(R.string.vpn_action_disconnect);
        } catch (Exception ignored) {}

        VpnServer s = currentServer;
        String flag = (s != null && s.getFlag() != null && !s.getFlag().isEmpty()) ? s.getFlag() : "🌐";
        String country = (s != null && s.getCountry() != null && !s.getCountry().isEmpty()) ? s.getCountry() : "Автовыбор";
        String dispName = (s != null && s.getDisplayName() != null) ? s.getDisplayName() : "VLESS Reality";

        int ping = lastKnownPing;
        if (ping <= 0 && s != null && s.getPingMs() > 0) {
            ping = s.getPingMs();
        }

        String statusText;
        if (currentState == VpnState.CONNECTED) {
            statusText = "llazyrinVPN: Защита активна";
        } else if (currentState == VpnState.CONNECTING) {
            statusText = "llazyrinVPN: Подключение...";
        } else if (currentState == VpnState.PAUSED) {
            statusText = "llazyrinVPN: На паузе";
        } else {
            statusText = "llazyrinVPN: Отключено";
        }

        String pingText = (currentState == VpnState.CONNECTED && ping > 0) ? (" • ⚡ " + ping + " мс") : "";
        String notifContent = statusText + " • " + flag + " " + country + " (" + dispName + ")" + pingText;

        builder.setSmallIcon(R.drawable.ic_launcher)
                .setContentIntent(piContent)
                .setOngoing(currentState == VpnState.CONNECTED || currentState == VpnState.CONNECTING || currentState == VpnState.PAUSED)
                .setAutoCancel(false)
                .setCategory(Notification.CATEGORY_SERVICE)
                .setPriority(Notification.PRIORITY_MAX)
                .setContentTitle("llazyrinVPN")
                .setContentText(statusText)
                .setSubText("llazyrinVPN")
                .setOnlyAlertOnce(true)
                .setTicker(statusText);

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE);
        }

        if (connectedTimestamp > 0 && currentState == VpnState.CONNECTED) {
            builder.setWhen(connectedTimestamp);
            builder.setShowWhen(true);
        }

        // Calculate real traffic stats and instant speeds (TrafficStats)
        long curRx;
        long curTx;
        if (refreshStats) {
            long[] rxTx = refreshTrafficStats();
            curRx = rxTx[0];
            curTx = rxTx[1];
        } else {
            curRx = lastNotifRx;
            curTx = lastNotifTx;
        }

        long sessionRx = (currentState == VpnState.CONNECTED && curRx >= initialUidRxBytes && initialUidRxBytes > 0)
                ? (curRx - initialUidRxBytes) : 0;
        long sessionTx = (currentState == VpnState.CONNECTED && curTx >= initialUidTxBytes && initialUidTxBytes > 0)
                ? (curTx - initialUidTxBytes) : 0;

        // Custom Minimalistic Notification Widget RemoteViews (Reference style)
        try {
            // Collapsed RemoteViews (strictly 64dp height for Android notifications)
            RemoteViews rvCollapsed = new RemoteViews(getPackageName(), R.layout.notification_vpn_widget_collapsed);
            // Expanded RemoteViews (big view with complete stats)
            RemoteViews rvExpanded = new RemoteViews(getPackageName(), R.layout.notification_vpn_widget);

            // Left App Icon
            rvCollapsed.setImageViewResource(R.id.notifAppIcon, R.drawable.ic_launcher);
            rvExpanded.setImageViewResource(R.id.notifAppIcon, R.drawable.ic_launcher);

            // Title: llazyrinVPN (bold crisp white)
            rvCollapsed.setTextViewText(R.id.notifAppTitle, "llazyrinVPN");
            rvCollapsed.setTextColor(R.id.notifAppTitle, Color.parseColor("#FFFFFF"));
            rvExpanded.setTextViewText(R.id.notifAppTitle, "llazyrinVPN");
            rvExpanded.setTextColor(R.id.notifAppTitle, Color.parseColor("#FFFFFF"));

            // Subtitle / Status: "Подключено • Варшава" (or server city/country)
            String serverName = "Варшава";
            if (s != null) {
                if (s.getCity() != null && !s.getCity().isEmpty()) {
                    serverName = s.getCity();
                } else if (s.getCountry() != null && !s.getCountry().isEmpty()) {
                    serverName = s.getCountry();
                }
            }

            if (currentState == VpnState.CONNECTED) {
                String connectedStr = "Подключено • " + serverName;
                rvCollapsed.setTextViewText(R.id.notifStatusText, connectedStr);
                rvCollapsed.setTextColor(R.id.notifStatusText, Color.parseColor("#94A3B8"));
                rvExpanded.setTextViewText(R.id.notifStatusText, connectedStr);
                rvExpanded.setTextColor(R.id.notifStatusText, Color.parseColor("#94A3B8"));

                String speedStr = "↓ " + NotificationCenter.formatSpeed(lastSpeedRx) + " • ↑ " + NotificationCenter.formatSpeed(lastSpeedTx);
                rvCollapsed.setTextViewText(R.id.notifTrafficText, speedStr);

                String rxStr = "Получено: " + NotificationCenter.formatBytes(sessionRx) + " (↓ " + NotificationCenter.formatSpeed(lastSpeedRx) + ")";
                String txStr = "Передано: " + NotificationCenter.formatBytes(sessionTx) + " (↑ " + NotificationCenter.formatSpeed(lastSpeedTx) + ")";
                rvExpanded.setTextViewText(R.id.notifTrafficRx, rxStr);
                rvExpanded.setTextViewText(R.id.notifTrafficTx, txStr);

                // Quick Action Pill Buttons (⏸ + Отключить)
                rvCollapsed.setViewVisibility(R.id.notifBtnPause, View.VISIBLE);
                rvCollapsed.setTextViewText(R.id.notifBtnPause, "⏸");
                rvCollapsed.setTextColor(R.id.notifBtnPause, Color.parseColor("#FFFFFF"));
                rvCollapsed.setOnClickPendingIntent(R.id.notifBtnPause, piPause);

                rvExpanded.setViewVisibility(R.id.notifBtnPause, View.VISIBLE);
                rvExpanded.setTextViewText(R.id.notifBtnPause, "⏸");
                rvExpanded.setTextColor(R.id.notifBtnPause, Color.parseColor("#FFFFFF"));
                rvExpanded.setOnClickPendingIntent(R.id.notifBtnPause, piPause);

                rvCollapsed.setTextViewText(R.id.notifBtnAction, "Отключить");
                rvCollapsed.setTextColor(R.id.notifBtnAction, Color.parseColor("#FFFFFF"));
                rvCollapsed.setOnClickPendingIntent(R.id.notifBtnAction, piDisconnect);

                rvExpanded.setTextViewText(R.id.notifBtnAction, "Отключить");
                rvExpanded.setTextColor(R.id.notifBtnAction, Color.parseColor("#FFFFFF"));
                rvExpanded.setOnClickPendingIntent(R.id.notifBtnAction, piDisconnect);
            } else if (currentState == VpnState.CONNECTING) {
                String hint = connectionStageHint;
                String connectingStr = (hint != null && !hint.isEmpty())
                        ? ("Подбор • " + hint)
                        : ("Подключение • " + serverName);
                rvCollapsed.setTextViewText(R.id.notifStatusText, connectingStr);
                rvCollapsed.setTextColor(R.id.notifStatusText, Color.parseColor("#FBBF24"));
                rvExpanded.setTextViewText(R.id.notifStatusText, connectingStr);
                rvExpanded.setTextColor(R.id.notifStatusText, Color.parseColor("#FBBF24"));

                String detail = (hint != null && !hint.isEmpty()) ? "Параллельный пинг (5 узлов)…" : "Настройка туннеля...";
                rvCollapsed.setTextViewText(R.id.notifTrafficText, detail);
                rvExpanded.setTextViewText(R.id.notifTrafficRx, "Получено: 0 Б");
                rvExpanded.setTextViewText(R.id.notifTrafficTx, "Передано: 0 Б");

                rvCollapsed.setViewVisibility(R.id.notifBtnPause, View.VISIBLE);
                rvCollapsed.setTextViewText(R.id.notifBtnPause, "⏸");
                rvCollapsed.setTextColor(R.id.notifBtnPause, Color.parseColor("#FFFFFF"));
                rvCollapsed.setOnClickPendingIntent(R.id.notifBtnPause, piPause);

                rvExpanded.setViewVisibility(R.id.notifBtnPause, View.VISIBLE);
                rvExpanded.setTextViewText(R.id.notifBtnPause, "⏸");
                rvExpanded.setTextColor(R.id.notifBtnPause, Color.parseColor("#FFFFFF"));
                rvExpanded.setOnClickPendingIntent(R.id.notifBtnPause, piPause);

                rvCollapsed.setTextViewText(R.id.notifBtnAction, "Отключить");
                rvCollapsed.setTextColor(R.id.notifBtnAction, Color.parseColor("#FFFFFF"));
                rvCollapsed.setOnClickPendingIntent(R.id.notifBtnAction, piDisconnect);

                rvExpanded.setTextViewText(R.id.notifBtnAction, "Отключить");
                rvExpanded.setTextColor(R.id.notifBtnAction, Color.parseColor("#FFFFFF"));
                rvExpanded.setOnClickPendingIntent(R.id.notifBtnAction, piDisconnect);
            } else if (currentState == VpnState.PAUSED) {
                String pausedStr = "На паузе • " + serverName;
                rvCollapsed.setTextViewText(R.id.notifStatusText, pausedStr);
                rvCollapsed.setTextColor(R.id.notifStatusText, Color.parseColor("#FBBF24"));
                rvExpanded.setTextViewText(R.id.notifStatusText, pausedStr);
                rvExpanded.setTextColor(R.id.notifStatusText, Color.parseColor("#FBBF24"));

                rvCollapsed.setTextViewText(R.id.notifTrafficText, "↓ 0 КБ/с • ↑ 0 КБ/с");
                rvExpanded.setTextViewText(R.id.notifTrafficRx, "Пауза (нажмите ▶ для возобновления)");
                rvExpanded.setTextViewText(R.id.notifTrafficTx, "↓ 0 КБ/с • ↑ 0 КБ/с");

                rvCollapsed.setViewVisibility(R.id.notifBtnPause, View.VISIBLE);
                rvCollapsed.setTextViewText(R.id.notifBtnPause, "▶");
                rvCollapsed.setTextColor(R.id.notifBtnPause, Color.parseColor("#34D399"));
                rvCollapsed.setOnClickPendingIntent(R.id.notifBtnPause, piResume);

                rvExpanded.setViewVisibility(R.id.notifBtnPause, View.VISIBLE);
                rvExpanded.setTextViewText(R.id.notifBtnPause, "▶");
                rvExpanded.setTextColor(R.id.notifBtnPause, Color.parseColor("#34D399"));
                rvExpanded.setOnClickPendingIntent(R.id.notifBtnPause, piResume);

                rvCollapsed.setTextViewText(R.id.notifBtnAction, "Отключить");
                rvCollapsed.setTextColor(R.id.notifBtnAction, Color.parseColor("#FFFFFF"));
                rvCollapsed.setOnClickPendingIntent(R.id.notifBtnAction, piDisconnect);

                rvExpanded.setTextViewText(R.id.notifBtnAction, "Отключить");
                rvExpanded.setTextColor(R.id.notifBtnAction, Color.parseColor("#FFFFFF"));
                rvExpanded.setOnClickPendingIntent(R.id.notifBtnAction, piDisconnect);
            } else {
                rvCollapsed.setTextViewText(R.id.notifStatusText, "Отключено");
                rvCollapsed.setTextColor(R.id.notifStatusText, Color.parseColor("#94A3B8"));
                rvExpanded.setTextViewText(R.id.notifStatusText, "Отключено");
                rvExpanded.setTextColor(R.id.notifStatusText, Color.parseColor("#94A3B8"));

                rvCollapsed.setTextViewText(R.id.notifTrafficText, "Туннель выключен");
                rvExpanded.setTextViewText(R.id.notifTrafficRx, "Получено: 0 Б");
                rvExpanded.setTextViewText(R.id.notifTrafficTx, "Передано: 0 Б");

                rvCollapsed.setViewVisibility(R.id.notifBtnPause, View.GONE);
                rvExpanded.setViewVisibility(R.id.notifBtnPause, View.GONE);

                rvCollapsed.setTextViewText(R.id.notifBtnAction, "Подключить");
                rvCollapsed.setTextColor(R.id.notifBtnAction, Color.parseColor("#FFFFFF"));
                rvCollapsed.setOnClickPendingIntent(R.id.notifBtnAction, piContent);

                rvExpanded.setTextViewText(R.id.notifBtnAction, "Подключить");
                rvExpanded.setTextColor(R.id.notifBtnAction, Color.parseColor("#FFFFFF"));
                rvExpanded.setOnClickPendingIntent(R.id.notifBtnAction, piContent);
            }

            // Click entire notification body to open app
            rvCollapsed.setOnClickPendingIntent(R.id.notifRoot, piContent);
            rvCollapsed.setOnClickPendingIntent(R.id.notifAppTitle, piContent);
            rvCollapsed.setOnClickPendingIntent(R.id.notifAppIcon, piContent);
            rvCollapsed.setOnClickPendingIntent(R.id.notifStatusText, piContent);
            rvCollapsed.setOnClickPendingIntent(R.id.notifTrafficText, piContent);

            rvExpanded.setOnClickPendingIntent(R.id.notifRoot, piContent);
            rvExpanded.setOnClickPendingIntent(R.id.notifAppTitle, piContent);
            rvExpanded.setOnClickPendingIntent(R.id.notifAppIcon, piContent);
            rvExpanded.setOnClickPendingIntent(R.id.notifStatusText, piContent);
            rvExpanded.setOnClickPendingIntent(R.id.notifTrafficRx, piContent);
            rvExpanded.setOnClickPendingIntent(R.id.notifTrafficTx, piContent);

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                builder.setCustomContentView(rvCollapsed);
                builder.setCustomBigContentView(rvExpanded);
                builder.setStyle(new Notification.DecoratedCustomViewStyle());
            } else {
                builder.setContent(rvCollapsed);
            }
        } catch (Throwable t) {
            Log.w(TAG, "Error building custom notification RemoteViews: " + t.getMessage(), t);
        }

        Notification notification = builder.build();
        if (currentState == VpnState.CONNECTED || currentState == VpnState.CONNECTING || currentState == VpnState.PAUSED) {
            notification.flags |= Notification.FLAG_ONGOING_EVENT | Notification.FLAG_NO_CLEAR | Notification.FLAG_FOREGROUND_SERVICE;
        }
        return notification;
    }

    private void updateNotification(String text) {
        updateNotification(text, false);
    }

    private void updateNotification(String text, boolean skipIfConsecutiveIdleZero) {
        try {
            refreshTrafficStats();
            if (currentState == VpnState.CONNECTED) {
                boolean isIdleZero = (lastSpeedRx == 0 && lastSpeedTx == 0);
                if (skipIfConsecutiveIdleZero && isIdleZero && lastWasIdleZero) {
                    return;
                }
                lastWasIdleZero = isIdleZero;
            } else {
                lastWasIdleZero = false;
            }

            NotificationManager manager = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (manager != null) {
                manager.notify(NOTIFICATION_ID, buildNotification(text, false));
            }
        } catch (Exception e) {
            Log.w(TAG, "Failed to update notification: " + e.getMessage(), e);
        }
    }

    private static boolean isDomesticOnlySni(String sni) {
        if (sni == null || sni.trim().isEmpty()) return false;
        String s = sni.trim().toLowerCase(Locale.ROOT);
        return s.contains("wholebeam.com") || s.contains("vk.com") || s.contains("ok.ru") || s.contains("mail.ru");
    }
}
