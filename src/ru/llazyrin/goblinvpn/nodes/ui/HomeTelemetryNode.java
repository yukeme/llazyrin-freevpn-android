package ru.llazyrin.goblinvpn.nodes.ui;

import android.content.Context;
import android.net.TrafficStats;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;

import org.json.JSONObject;

import java.util.Locale;

import ru.llazyrin.goblinvpn.nodes.AppNode;
import ru.llazyrin.goblinvpn.nodes.NodeId;
import ru.llazyrin.goblinvpn.nodes.NodeRegistry;
import ru.llazyrin.goblinvpn.service.GoblinVpnService;
import ru.llazyrin.goblinvpn.service.VpnState;

/**
 * Extracted session timer, traffic volume, and instant speed polling/formatting node.
 */
public class HomeTelemetryNode implements AppNode {

    private static final long DEFAULT_INTERVAL_MS = 1000L;

    public static class TelemetrySnapshot {
        public final String formattedTimer;
        public final String trafficValue;
        public final String trafficUnit;
        public final String speedSubtext;
        public final long totalBytes;
        public final long speedRxBytesPerSec;
        public final long speedTxBytesPerSec;

        public TelemetrySnapshot(
                String formattedTimer,
                String trafficValue,
                String trafficUnit,
                String speedSubtext,
                long totalBytes,
                long speedRxBytesPerSec,
                long speedTxBytesPerSec) {
            this.formattedTimer = formattedTimer;
            this.trafficValue = trafficValue;
            this.trafficUnit = trafficUnit;
            this.speedSubtext = speedSubtext;
            this.totalBytes = totalBytes;
            this.speedRxBytesPerSec = speedRxBytesPerSec;
            this.speedTxBytesPerSec = speedTxBytesPerSec;
        }
    }

    public interface TelemetryListener {
        boolean isUiActive();
        void onTelemetryUpdated(TelemetrySnapshot snapshot);
    }

    private final Handler handler = new Handler(Looper.getMainLooper());
    private volatile long intervalMs = DEFAULT_INTERVAL_MS;
    private volatile boolean isRunning = false;
    private volatile TelemetryListener activeListener;

    private long sessionStartTimeMs = 0L;
    private long initialRxBytes = 0L;
    private long initialTxBytes = 0L;
    private long lastRxBytes = 0L;
    private long lastTxBytes = 0L;

    private final Runnable pollRunnable = new Runnable() {
        @Override
        public void run() {
            TelemetryListener listener = activeListener;
            if (isRunning
                    && NodeRegistry.isNodeEnabled(NodeId.TELEMETRY_UI)
                    && GoblinVpnService.getCurrentState() == VpnState.CONNECTED
                    && listener != null
                    && listener.isUiActive()) {
                listener.onTelemetryUpdated(sampleNow());
                handler.postDelayed(this, intervalMs);
            } else {
                isRunning = false;
            }
        }
    };

    @Override
    public NodeId getNodeId() {
        return NodeId.TELEMETRY_UI;
    }

    @Override
    public String getDisplayName() {
        return NodeId.TELEMETRY_UI.getTitleRu();
    }

    @Override
    public boolean isDefaultEnabled() {
        return NodeId.TELEMETRY_UI.isDefaultEnabled();
    }

    @Override
    public void init(Context context) {
        // Stateless context setup; polling is bound dynamically by UI lifecycle.
    }

    @Override
    public void onEnabledChanged(boolean enabled) {
        if (!enabled) {
            pause();
        }
    }

    @Override
    public void onRemoteConfigUpdated(JSONObject config) {
        if (config == null) {
            return;
        }
        long remoteInterval = config.optLong("interval_ms", -1L);
        if (remoteInterval >= 500L && remoteInterval <= 10_000L) {
            this.intervalMs = remoteInterval;
        }
    }

    @Override
    public void shutdown() {
        stop();
        activeListener = null;
    }

    public synchronized void start(TelemetryListener listener) {
        this.activeListener = listener;
        long serviceStart = GoblinVpnService.getConnectedTimestamp();
        if (serviceStart > 0L) {
            sessionStartTimeMs = serviceStart;
        } else if (sessionStartTimeMs <= 0L) {
            sessionStartTimeMs = System.currentTimeMillis();
        }

        int uid = Process.myUid();
        long curRx = safeUidRx(uid);
        long curTx = safeUidTx(uid);

        long sRx = GoblinVpnService.getInitialRxBytes();
        long sTx = GoblinVpnService.getInitialTxBytes();
        if (sRx > 0L && curRx >= sRx) {
            initialRxBytes = sRx;
        } else if (initialRxBytes <= 0L) {
            initialRxBytes = curRx;
        }

        if (sTx > 0L && curTx >= sTx) {
            initialTxBytes = sTx;
        } else if (initialTxBytes <= 0L) {
            initialTxBytes = curTx;
        }

        lastRxBytes = curRx;
        lastTxBytes = curTx;

        if (!NodeRegistry.isNodeEnabled(NodeId.TELEMETRY_UI)
                || GoblinVpnService.getCurrentState() != VpnState.CONNECTED
                || listener == null
                || !listener.isUiActive()) {
            return;
        }

        isRunning = true;
        handler.removeCallbacks(pollRunnable);
        handler.post(pollRunnable);
    }

    public synchronized void pause() {
        isRunning = false;
        handler.removeCallbacks(pollRunnable);
    }

    public synchronized void stop() {
        isRunning = false;
        handler.removeCallbacks(pollRunnable);
        sessionStartTimeMs = 0L;
        initialRxBytes = 0L;
        initialTxBytes = 0L;
        lastRxBytes = 0L;
        lastTxBytes = 0L;
    }

    public synchronized TelemetrySnapshot sampleNow() {
        if (GoblinVpnService.getCurrentState() != VpnState.CONNECTED) {
            return new TelemetrySnapshot("00:00:00", "0.0", "МБ", "↓ 0 КБ/с • ↑ 0 КБ/с", 0L, 0L, 0L);
        }

        long now = System.currentTimeMillis();
        if (sessionStartTimeMs <= 0L) {
            long serviceStart = GoblinVpnService.getConnectedTimestamp();
            sessionStartTimeMs = serviceStart > 0L ? serviceStart : now;
        }

        long elapsedMillis = Math.max(0L, now - sessionStartTimeMs);
        String timerStr = formatDuration(elapsedMillis);

        int uid = Process.myUid();
        long currentRx = safeUidRx(uid);
        long currentTx = safeUidTx(uid);

        if (initialRxBytes <= 0L && currentRx > 0L) {
            long sRx = GoblinVpnService.getInitialRxBytes();
            initialRxBytes = (sRx > 0L && currentRx >= sRx) ? sRx : currentRx;
        }
        if (initialTxBytes <= 0L && currentTx > 0L) {
            long sTx = GoblinVpnService.getInitialTxBytes();
            initialTxBytes = (sTx > 0L && currentTx >= sTx) ? sTx : currentTx;
        }

        if (lastRxBytes <= 0L) {
            lastRxBytes = currentRx;
        }
        if (lastTxBytes <= 0L) {
            lastTxBytes = currentTx;
        }

        long speedRx = Math.max(0L, currentRx - lastRxBytes);
        long speedTx = Math.max(0L, currentTx - lastTxBytes);
        lastRxBytes = currentRx;
        lastTxBytes = currentTx;

        long sessionRx = Math.max(0L, currentRx - initialRxBytes);
        long sessionTx = Math.max(0L, currentTx - initialTxBytes);
        long totalBytes = sessionRx + sessionTx;

        String[] formattedVolume = formatTrafficVolume(totalBytes);
        String speedSubtext = "↓ " + formatSpeed(speedRx) + " • ↑ " + formatSpeed(speedTx);

        return new TelemetrySnapshot(
                timerStr,
                formattedVolume[0],
                formattedVolume[1],
                speedSubtext,
                totalBytes,
                speedRx,
                speedTx
        );
    }

    public static String formatDuration(long elapsedMillis) {
        long totalSeconds = Math.max(0L, elapsedMillis) / 1000L;
        long hours = totalSeconds / 3600L;
        long minutes = (totalSeconds % 3600L) / 60L;
        long seconds = totalSeconds % 60L;
        return String.format(Locale.US, "%02d:%02d:%02d", hours, minutes, seconds);
    }

    public static String[] formatTrafficVolume(long totalBytes) {
        long safe = Math.max(0L, totalBytes);
        if (safe < 1024L * 1024L * 1024L) {
            double mb = safe / (1024.0 * 1024.0);
            return new String[] { String.format(Locale.US, "%.1f", mb), "МБ" };
        }
        double gb = safe / (1024.0 * 1024.0 * 1024.0);
        return new String[] { String.format(Locale.US, "%.2f", gb), "ГБ" };
    }

    public static String formatSpeed(long bytesPerSec) {
        if (bytesPerSec <= 0L) {
            return "0 КБ/с";
        }
        if (bytesPerSec < 1024L * 1024L) {
            double kb = bytesPerSec / 1024.0;
            if (kb < 10.0) {
                return String.format(Locale.US, "%.1f КБ/с", kb);
            }
            return String.format(Locale.US, "%.0f КБ/с", kb);
        }
        if (bytesPerSec < 1024L * 1024L * 1024L) {
            double mb = bytesPerSec / (1024.0 * 1024.0);
            return String.format(Locale.US, "%.1f МБ/с", mb);
        }
        double gb = bytesPerSec / (1024.0 * 1024.0 * 1024.0);
        return String.format(Locale.US, "%.2f ГБ/с", gb);
    }

    private static long safeUidRx(int uid) {
        long val = TrafficStats.getUidRxBytes(uid);
        return val == TrafficStats.UNSUPPORTED ? 0L : val;
    }

    private static long safeUidTx(int uid) {
        long val = TrafficStats.getUidTxBytes(uid);
        return val == TrafficStats.UNSUPPORTED ? 0L : val;
    }
}
