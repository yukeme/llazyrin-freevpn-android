package ru.llazyrin.goblinvpn.nodes.ui;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import org.json.JSONObject;

import ru.llazyrin.goblinvpn.ads.AdManager;
import ru.llazyrin.goblinvpn.model.VpnServer;
import ru.llazyrin.goblinvpn.net.ServerPinger;
import ru.llazyrin.goblinvpn.net.WhitelistPoolManager;
import ru.llazyrin.goblinvpn.nodes.AppNode;
import ru.llazyrin.goblinvpn.nodes.NodeId;
import ru.llazyrin.goblinvpn.nodes.NodeRegistry;
import ru.llazyrin.goblinvpn.service.GoblinVpnService;
import ru.llazyrin.goblinvpn.service.VpnState;

/**
 * Extracted live tunnel proxy-GET ping loop and latency badge formatting node.
 */
public class LivePingNode implements AppNode {

    public static final long DEFAULT_LIVE_PING_INTERVAL_MS = 12_000L;

    public enum DotTier {
        GREEN,
        YELLOW,
        RED
    }

    public static class PingDisplay {
        public final String valueText;
        public final String unitText;
        public final String colorHex;
        public final String badgeText;
        public final String badgeColorHex;
        public final DotTier dotTier;

        public PingDisplay(
                String valueText,
                String unitText,
                String colorHex,
                String badgeText,
                String badgeColorHex,
                DotTier dotTier) {
            this.valueText = valueText;
            this.unitText = unitText;
            this.colorHex = colorHex;
            this.badgeText = badgeText;
            this.badgeColorHex = badgeColorHex;
            this.dotTier = dotTier;
        }
    }

    public interface ActiveServerProvider {
        boolean isUiActive();
        VpnServer getActiveServer();
    }

    public interface LivePingListener {
        void onPingUpdated(int rttMs, VpnServer activeServer, PingDisplay display);
        void onTunnelLost();
    }

    private final Handler handler = new Handler(Looper.getMainLooper());
    private volatile Context appContext;
    private volatile long intervalMs = DEFAULT_LIVE_PING_INTERVAL_MS;
    private volatile boolean isRunning = false;
    private volatile ActiveServerProvider serverProvider;
    private volatile LivePingListener listener;

    private final Runnable pingRunnable = new Runnable() {
        @Override
        public void run() {
            ActiveServerProvider provider = serverProvider;
            if (isRunning
                    && NodeRegistry.isNodeEnabled(NodeId.LIVE_PING_UI)
                    && GoblinVpnService.getCurrentState() == VpnState.CONNECTED
                    && provider != null
                    && provider.isUiActive()) {
                checkNow(provider.getActiveServer(), listener);
                handler.postDelayed(this, intervalMs);
            } else {
                isRunning = false;
            }
        }
    };

    @Override
    public NodeId getNodeId() {
        return NodeId.LIVE_PING_UI;
    }

    @Override
    public String getDisplayName() {
        return NodeId.LIVE_PING_UI.getTitleRu();
    }

    @Override
    public boolean isDefaultEnabled() {
        return NodeId.LIVE_PING_UI.isDefaultEnabled();
    }

    @Override
    public void init(Context context) {
        if (context != null) {
            this.appContext = context.getApplicationContext();
        }
    }

    @Override
    public void onEnabledChanged(boolean enabled) {
        if (!enabled) {
            stop();
        }
    }

    @Override
    public void onRemoteConfigUpdated(JSONObject config) {
        if (config == null) {
            return;
        }
        long remoteInterval = config.optLong("interval_ms", -1L);
        if (remoteInterval >= 3_000L && remoteInterval <= 60_000L) {
            this.intervalMs = remoteInterval;
        }
    }

    @Override
    public void shutdown() {
        stop();
        serverProvider = null;
        listener = null;
    }

    public synchronized void start(ActiveServerProvider provider, LivePingListener pingListener) {
        this.serverProvider = provider;
        this.listener = pingListener;
        if (!NodeRegistry.isNodeEnabled(NodeId.LIVE_PING_UI)
                || GoblinVpnService.getCurrentState() != VpnState.CONNECTED
                || provider == null
                || !provider.isUiActive()) {
            return;
        }
        if (!isRunning) {
            isRunning = true;
            handler.removeCallbacks(pingRunnable);
            handler.post(pingRunnable);
        }
    }

    public synchronized void stop() {
        isRunning = false;
        handler.removeCallbacks(pingRunnable);
    }

    public void checkNow(final VpnServer activeServer, final LivePingListener pingListener) {
        final Context ctx = appContext;
        if (ctx == null
                || !NodeRegistry.isNodeEnabled(NodeId.LIVE_PING_UI)
                || GoblinVpnService.getCurrentState() != VpnState.CONNECTED) {
            return;
        }

        boolean isCellular = false;
        try {
            isCellular = WhitelistPoolManager.isRunningOnCellular(ctx);
        } catch (Throwable ignored) {}

        ServerPinger.checkLiveTunnelHealthAsync(isCellular, new ServerPinger.SinglePingCallback() {
            @Override
            public void onResult(final int rttMs) {
                handler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (GoblinVpnService.getCurrentState() != VpnState.CONNECTED) {
                            return;
                        }
                        if (rttMs <= 0) {
                            if (!GoblinVpnService.isTunnelActuallyAlive(ctx)) {
                                if (pingListener != null) {
                                    pingListener.onTunnelLost();
                                }
                                return;
                            }
                            if (pingListener != null) {
                                pingListener.onPingUpdated(0, activeServer, formatPlaceholderDisplay());
                            }
                            return;
                        }

                        if (activeServer != null) {
                            activeServer.setPingMs(rttMs);
                            activeServer.setAlive(true);
                        }
                        if (pingListener != null) {
                            pingListener.onPingUpdated(rttMs, activeServer, formatPingDisplay(ctx, rttMs));
                        }
                    }
                });
            }
        });
    }

    public static PingDisplay formatPlaceholderDisplay() {
        return new PingDisplay("...", "мс", "#E3B341", "...", "#E3B341", DotTier.YELLOW);
    }

    public static PingDisplay formatPingDisplay(Context context, int pingMs) {
        if (pingMs <= 0) {
            return formatPlaceholderDisplay();
        }
        boolean isVip = false;
        int displayPing = pingMs;
        if (context != null) {
            try {
                isVip = AdManager.getInstance().isVipBoostActive(context);
                if (isVip) {
                    displayPing = AdManager.getInstance().getOptimizedPing(context, pingMs);
                }
            } catch (Throwable ignored) {}
        }

        if (isVip) {
            return new PingDisplay(
                    String.valueOf(displayPing),
                    "мс ⚡",
                    "#FFD56B",
                    displayPing + " мс ⚡",
                    "#FFD56B",
                    DotTier.GREEN
            );
        }

        if (displayPing < 80) {
            return new PingDisplay(
                    String.valueOf(displayPing),
                    "мс",
                    "#7EC461",
                    displayPing + " мс",
                    "#A8B8AA",
                    DotTier.GREEN
            );
        }
        if (displayPing < 150) {
            return new PingDisplay(
                    String.valueOf(displayPing),
                    "мс",
                    "#E3B341",
                    displayPing + " мс",
                    "#E3B341",
                    DotTier.YELLOW
            );
        }
        return new PingDisplay(
                String.valueOf(displayPing),
                "мс",
                "#F85149",
                ">150 мс",
                "#F85149",
                DotTier.RED
        );
    }
}
