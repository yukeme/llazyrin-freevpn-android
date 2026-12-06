package ru.llazyrin.goblinvpn.nodes.routing;

/**
 * Immutable telemetry sample captured on a monitoring tick for Tier 1 (NetworkQualityMonitor).
 * Pure Java 8 (no Android framework dependencies) so it executes identically on ART and JVM tests.
 */
public final class QualitySample {

    public static final String TRANSPORT_WIFI = "WIFI";
    public static final String TRANSPORT_LTE = "LTE";
    public static final String TRANSPORT_3G = "3G";
    public static final String TRANSPORT_UNKNOWN = "UNKNOWN";

    public final long timestampMs;
    public final String networkKey;
    public final String transportType;
    public final int rttMs;
    public final boolean probeSuccess;
    public final long txBytesDelta;
    public final long rxBytesDelta;
    public final long intervalMs;
    public final int signalQuality; // 0..100, or -1 if unavailable
    public final boolean handoffEvent;
    public final boolean screenOn;

    public QualitySample(
            long timestampMs,
            String networkKey,
            String transportType,
            int rttMs,
            boolean probeSuccess,
            long txBytesDelta,
            long rxBytesDelta,
            long intervalMs,
            int signalQuality,
            boolean handoffEvent,
            boolean screenOn) {
        this.timestampMs = timestampMs;
        this.networkKey = (networkKey != null && !networkKey.isEmpty()) ? networkKey : TRANSPORT_UNKNOWN;
        this.transportType = (transportType != null && !transportType.isEmpty()) ? transportType : TRANSPORT_UNKNOWN;
        this.rttMs = rttMs;
        this.probeSuccess = probeSuccess;
        this.txBytesDelta = Math.max(0L, txBytesDelta);
        this.rxBytesDelta = Math.max(0L, rxBytesDelta);
        this.intervalMs = Math.max(100L, intervalMs);
        this.signalQuality = signalQuality < 0 ? -1 : Math.min(100, signalQuality);
        this.handoffEvent = handoffEvent;
        this.screenOn = screenOn;
    }

    public static QualitySample create(
            long timestampMs,
            String networkKey,
            String transportType,
            int rttMs,
            boolean probeSuccess,
            long txBytesDelta,
            long rxBytesDelta,
            int signalQuality,
            boolean handoffEvent,
            boolean screenOn) {
        return new QualitySample(
                timestampMs,
                networkKey,
                transportType,
                rttMs,
                probeSuccess,
                txBytesDelta,
                rxBytesDelta,
                1500L,
                signalQuality,
                handoffEvent,
                screenOn
        );
    }

    public double getRxBytesPerSecond() {
        return (rxBytesDelta * 1000.0) / (double) intervalMs;
    }

    public double getTxBytesPerSecond() {
        return (txBytesDelta * 1000.0) / (double) intervalMs;
    }
}
