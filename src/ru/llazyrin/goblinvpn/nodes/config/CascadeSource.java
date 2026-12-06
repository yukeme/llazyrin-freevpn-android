package ru.llazyrin.goblinvpn.nodes.config;

/**
 * Describes a remote configuration endpoint with tier, timeout, TLS pinning, and priority.
 */
public class CascadeSource {

    public enum Tier {
        GITHUB(0),
        PROXY_CDN(1),
        BACKUP(2);

        private final int stageOrder;

        Tier(int stageOrder) {
            this.stageOrder = stageOrder;
        }

        public int getStageOrder() {
            return stageOrder;
        }
    }

    public static final int DEFAULT_TIMEOUT_MS = 3500;

    private final String url;
    private final Tier tier;
    private final int timeoutMs;
    private final boolean pinnedTls;
    private final int priority;

    public CascadeSource(String url, Tier tier) {
        this(url, tier, DEFAULT_TIMEOUT_MS, false, 0);
    }

    public CascadeSource(String url, Tier tier, int timeoutMs, boolean pinnedTls, int priority) {
        this.url = url != null ? url.trim() : "";
        this.tier = tier != null ? tier : Tier.BACKUP;
        this.timeoutMs = timeoutMs > 0 ? timeoutMs : DEFAULT_TIMEOUT_MS;
        this.pinnedTls = pinnedTls;
        this.priority = priority;
    }

    public String getUrl() {
        return url;
    }

    public Tier getTier() {
        return tier;
    }

    public int getTimeoutMs() {
        return timeoutMs;
    }

    public boolean isPinnedTls() {
        return pinnedTls;
    }

    public int getPriority() {
        return priority;
    }

    @Override
    public String toString() {
        return "CascadeSource{"
                + "tier=" + tier
                + ", priority=" + priority
                + ", timeoutMs=" + timeoutMs
                + ", pinnedTls=" + pinnedTls
                + ", url='" + url + '\''
                + '}';
    }
}
