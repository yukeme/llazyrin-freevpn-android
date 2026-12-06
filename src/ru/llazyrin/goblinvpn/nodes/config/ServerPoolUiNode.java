package ru.llazyrin.goblinvpn.nodes.config;

import android.content.Context;
import android.util.Log;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import ru.llazyrin.goblinvpn.model.VpnServer;
import ru.llazyrin.goblinvpn.net.AutoSwitchEngine;
import ru.llazyrin.goblinvpn.net.CommunityPoolManager;
import ru.llazyrin.goblinvpn.net.ServerPenaltyManager;
import ru.llazyrin.goblinvpn.net.VpnSubscriptionClient;
import ru.llazyrin.goblinvpn.net.WhitelistPoolManager;
import ru.llazyrin.goblinvpn.nodes.AppNode;
import ru.llazyrin.goblinvpn.nodes.NodeId;
import ru.llazyrin.goblinvpn.nodes.NodeRegistry;
import ru.llazyrin.goblinvpn.security.EmergencyConfigStorage;
import ru.llazyrin.goblinvpn.security.MobileProvenConfigStorage;
import ru.llazyrin.goblinvpn.service.AppLogger;

/**
 * Extracted target server resolution, pool merging, and display metadata helper node.
 */
public class ServerPoolUiNode implements AppNode {

    private static final String TAG = "ServerPoolUiNode";
    private volatile Context appContext;
    private volatile String lastLoggedTargetKey = "";

    @Override
    public NodeId getNodeId() {
        return NodeId.SERVER_DISCOVERY;
    }

    @Override
    public String getDisplayName() {
        return NodeId.SERVER_DISCOVERY.getTitleRu();
    }

    @Override
    public boolean isDefaultEnabled() {
        return NodeId.SERVER_DISCOVERY.isDefaultEnabled();
    }

    @Override
    public void init(Context context) {
        if (context != null) {
            this.appContext = context.getApplicationContext();
        }
    }

    @Override
    public void onEnabledChanged(boolean enabled) {
        logDebug("ServerPoolUiNode enabled=" + enabled);
    }

    @Override
    public void onRemoteConfigUpdated(JSONObject config) {
        // Reserved for remote discovery parameters.
    }

    @Override
    public void shutdown() {
        lastLoggedTargetKey = "";
    }

    public static boolean isKnownDeadHost(String host) {
        if (host == null || host.trim().isEmpty()) {
            return true;
        }
        String h = host.trim().toLowerCase(Locale.ROOT);
        return h.startsWith("172.64.")
                || h.startsWith("172.67.")
                || h.startsWith("104.18.")
                || h.startsWith("104.21.")
                || "spacex.com".equals(h)
                || "87.228.101.3".equals(h)
                || "78.159.250.155".equals(h);
    }

    public List<VpnServer> getMergedServerList(Context context) {
        Context ctx = resolveContext(context);
        List<VpnServer> list = new ArrayList<VpnServer>();
        if (ctx != null) {
            try {
                List<VpnServer> bypass = WhitelistPoolManager.getInstance(ctx).getMobileBypassServerPool(ctx);
                if (bypass != null) {
                    list.addAll(bypass);
                }
                List<VpnServer> emergency = EmergencyConfigStorage.loadEmergencyReserve(ctx);
                if (emergency != null) {
                    for (VpnServer es : emergency) {
                        if (es != null && !list.contains(es)) {
                            list.add(es);
                        }
                    }
                }
            } catch (Exception e) {
                Log.w(TAG, "Error merging servers: " + e.getMessage());
            }
        }
        if (list.isEmpty()) {
            list.addAll(VpnSubscriptionClient.getBuiltinFallbackServers());
        }
        return list;
    }

    public List<VpnServer> mergeDiscoveryResult(Context context, List<VpnServer> balancedServers) {
        Context ctx = resolveContext(context);
        List<VpnServer> combined = new ArrayList<VpnServer>();
        if (balancedServers != null) {
            for (VpnServer bs : balancedServers) {
                if (bs != null && !isKnownDeadHost(bs.getHost())) {
                    combined.add(bs);
                }
            }
        }
        if (ctx == null) {
            return combined;
        }
        try {
            List<VpnServer> bypass = WhitelistPoolManager.getInstance(ctx).getMobileBypassServerPool(ctx);
            if (bypass != null) {
                for (VpnServer bp : bypass) {
                    if (bp != null && !isKnownDeadHost(bp.getHost())) {
                        boolean exists = false;
                        for (VpnServer existing : combined) {
                            if (existing != null && existing.getHost() != null
                                    && existing.getHost().equalsIgnoreCase(bp.getHost())) {
                                exists = true;
                                break;
                            }
                        }
                        if (!exists) {
                            combined.add(bp);
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}
        return combined;
    }

    public List<VpnServer> filterServersForDialog(Context context, List<VpnServer> serverList, boolean isCellular) {
        Context ctx = resolveContext(context);
        List<VpnServer> result = new ArrayList<VpnServer>();
        if (serverList == null) {
            return result;
        }
        if (isCellular && ctx != null) {
            WhitelistPoolManager wpm = WhitelistPoolManager.getInstance(ctx);
            for (VpnServer s : serverList) {
                if (s != null && !isKnownDeadHost(s.getHost()) && wpm.isWhitelistedForMobile(s.getHost())) {
                    result.add(s);
                }
            }
            if (!result.isEmpty()) {
                return result;
            }
        }
        for (VpnServer s : serverList) {
            if (s != null && !isKnownDeadHost(s.getHost())) {
                result.add(s);
            }
        }
        return result;
    }

    public VpnServer resolveTargetServer(
            Context context,
            List<VpnServer> currentServerList,
            VpnServer selectedServer,
            boolean isAutoMode) {
        Context ctx = resolveContext(context);
        if (!isAutoMode && selectedServer != null && !isKnownDeadHost(selectedServer.getHost())) {
            return selectedServer;
        }
        if (ctx == null) {
            return currentServerList != null && !currentServerList.isEmpty() ? currentServerList.get(0) : null;
        }
        if (!NodeRegistry.isNodeEnabled(NodeId.SERVER_DISCOVERY)) {
            if (currentServerList != null && !currentServerList.isEmpty()) {
                return currentServerList.get(0);
            }
            List<VpnServer> fallback = VpnSubscriptionClient.getBuiltinFallbackServers();
            return fallback != null && !fallback.isEmpty() ? fallback.get(0) : null;
        }

        boolean isCellular = false;
        try {
            isCellular = WhitelistPoolManager.isRunningOnCellular(ctx);
        } catch (Throwable ignored) {}

        AutoSwitchEngine autoSwitch = AutoSwitchEngine.getInstance(ctx);
        ServerPenaltyManager penaltyMgr = ServerPenaltyManager.getInstance(ctx);
        WhitelistPoolManager whitelistMgr = WhitelistPoolManager.getInstance(ctx);

        if (isCellular) {
            try {
                MobileProvenConfigStorage provenStorage = MobileProvenConfigStorage.getInstance(ctx);
                VpnServer sticky = provenStorage.getStickyMobileServer();
                if (sticky != null && !isKnownDeadHost(sticky.getHost())
                        && !autoSwitch.isServerInCooldown(sticky.getServerKey())
                        && !penaltyMgr.isPenalized(sticky.getServerKey())) {
                    return sticky;
                }
                List<VpnServer> provenList = provenStorage.getProvenMobileServers();
                if (provenList != null) {
                    for (VpnServer ps : provenList) {
                        if (ps != null && ps.getHost() != null
                                && !WhitelistPoolManager.isBlockedMobileHost(ps.getHost())
                                && !WhitelistPoolManager.isBlockedMobileSni(ps.getSni())
                                && !isKnownDeadHost(ps.getHost())
                                && !autoSwitch.isServerInCooldown(ps.getServerKey())
                                && !penaltyMgr.isPenalized(ps.getServerKey())) {
                            return ps;
                        }
                    }
                }
            } catch (Throwable t) {
                logWarn("Error querying MobileProvenConfigStorage: " + t.getMessage());
            }

            try {
                List<VpnServer> communityServers = CommunityPoolManager.getInstance(ctx).getTopCommunityServers();
                if (communityServers != null) {
                    for (VpnServer cs : communityServers) {
                        if (cs != null && cs.getHost() != null
                                && !"193.233.199.233".equals(cs.getHost())
                                && !isKnownDeadHost(cs.getHost())
                                && whitelistMgr.isWhitelistedForMobile(cs.getHost())
                                && !autoSwitch.isServerInCooldown(cs.getServerKey())
                                && !penaltyMgr.isPenalized(cs.getServerKey())) {
                            return cs;
                        }
                    }
                }
            } catch (Throwable t) {
                logWarn("Error querying CommunityPoolManager: " + t.getMessage());
            }

            List<VpnServer> bypassPool = whitelistMgr.getMobileBypassServerPool(ctx);
            if (bypassPool != null && !bypassPool.isEmpty()) {
                List<VpnServer> validCandidates = new ArrayList<VpnServer>();
                for (VpnServer s : bypassPool) {
                    if (s != null && !"193.233.199.233".equals(s.getHost())
                            && !isKnownDeadHost(s.getHost())
                            && whitelistMgr.isWhitelistedForMobile(s.getHost())
                            && !autoSwitch.isServerInCooldown(s.getServerKey())
                            && !penaltyMgr.isPenalized(s.getServerKey())) {
                        validCandidates.add(s);
                    }
                }
                if (!validCandidates.isEmpty()) {
                    VpnServer bestTier1 = null;
                    for (VpnServer s : validCandidates) {
                        if (s.getPingMs() >= 20 && s.isAlive() && s.getMobileTier() == 1) {
                            if (bestTier1 == null || s.getPingMs() < bestTier1.getPingMs()) {
                                bestTier1 = s;
                            }
                        }
                    }
                    if (bestTier1 != null) {
                        return bestTier1;
                    }
                    VpnServer bestAlive = null;
                    for (VpnServer s : validCandidates) {
                        if (s.getPingMs() >= 20 && s.isAlive()) {
                            if (bestAlive == null || s.getPingMs() < bestAlive.getPingMs()) {
                                bestAlive = s;
                            }
                        }
                    }
                    if (bestAlive != null) {
                        return bestAlive;
                    }
                    return validCandidates.get(0);
                }
                for (VpnServer s : bypassPool) {
                    if (s != null && !"193.233.199.233".equals(s.getHost())
                            && !isKnownDeadHost(s.getHost())
                            && whitelistMgr.isWhitelistedForMobile(s.getHost())) {
                        return s;
                    }
                }
            }
        } else {
            try {
                List<VpnServer> warmStandby = autoSwitch.getStandbyPool();
                if (warmStandby != null) {
                    for (VpnServer s : warmStandby) {
                        if (s != null && s.isAlive() && !isKnownDeadHost(s.getHost())
                                && !autoSwitch.isServerInCooldown(s.getServerKey())
                                && !penaltyMgr.isPenalized(s.getServerKey())) {
                            logTargetSelectionOnce("standby:" + s.getServerKey(),
                                    "Fast Pre-Flight: Selected warm standby node " + s.getDisplayName());
                            return s;
                        }
                    }
                }
            } catch (Throwable ignored) {}

            try {
                VpnServer stickyWifi = MobileProvenConfigStorage.getInstance(ctx).getStickyOrBestWifiServer();
                if (stickyWifi != null && !isKnownDeadHost(stickyWifi.getHost())
                        && !autoSwitch.isServerInCooldown(stickyWifi.getServerKey())
                        && !penaltyMgr.isPenalized(stickyWifi.getServerKey())) {
                    logTargetSelectionOnce("sticky_wifi:" + stickyWifi.getServerKey(),
                            "Selected sticky/proven Wi-Fi node: " + stickyWifi.getDisplayName());
                    return stickyWifi;
                }
            } catch (Throwable ignored) {}

            try {
                List<VpnServer> commTop = CommunityPoolManager.getInstance(ctx).getTopCommunityServers();
                if (commTop != null) {
                    for (VpnServer s : commTop) {
                        if (s != null && !isKnownDeadHost(s.getHost())
                                && !autoSwitch.isServerInCooldown(s.getServerKey())
                                && !penaltyMgr.isPenalized(s.getServerKey())) {
                            logTargetSelectionOnce("comm_top:" + s.getServerKey(),
                                    "Selected verified Community Top node: " + s.getDisplayName());
                            return s;
                        }
                    }
                }
            } catch (Throwable ignored) {}
        }

        List<VpnServer> workingList = (currentServerList != null && !currentServerList.isEmpty())
                ? currentServerList
                : getMergedServerList(ctx);

        if (workingList != null && !workingList.isEmpty()) {
            List<VpnServer> prioritized = null;
            try {
                prioritized = whitelistMgr.prioritizeServersForNetwork(ctx, workingList);
            } catch (Throwable t) {
                logWarn("WhitelistPool prioritization error: " + t.getMessage());
            }
            if (prioritized == null || prioritized.isEmpty()) {
                prioritized = workingList;
            }

            List<VpnServer> candidates = new ArrayList<VpnServer>();
            for (VpnServer s : prioritized) {
                if (s != null && !isKnownDeadHost(s.getHost())
                        && !autoSwitch.isServerInCooldown(s.getServerKey())
                        && !penaltyMgr.isPenalized(s.getServerKey())) {
                    candidates.add(s);
                }
            }

            VpnServer bestMeasured = null;
            for (VpnServer s : candidates) {
                if (s.isPingMeasured() && s.getPingMs() > 0 && s.getPingMs() < 9999 && s.isAlive()) {
                    if (bestMeasured == null || s.getPingMs() < bestMeasured.getPingMs()) {
                        bestMeasured = s;
                    }
                }
            }
            if (bestMeasured != null) {
                return bestMeasured;
            }
            for (VpnServer s : candidates) {
                if (s.isAlive()) {
                    return s;
                }
            }
            if (!candidates.isEmpty()) {
                return candidates.get(0);
            }
            return prioritized.get(0);
        }

        List<VpnServer> emergency = EmergencyConfigStorage.loadEmergencyReserve(ctx);
        if (emergency != null && !emergency.isEmpty()) {
            return emergency.get(0);
        }
        List<VpnServer> fallback = VpnSubscriptionClient.getBuiltinFallbackServers();
        return (fallback != null && !fallback.isEmpty()) ? fallback.get(0) : null;
    }

    public static String extractDisplayCity(VpnServer target) {
        String fallbackCountry = (target != null && target.getCountry() != null)
                ? target.getCountry()
                : "Нидерланды";
        String cityOrRemark = fallbackCountry;
        if (target != null && target.getRemark() != null && !target.getRemark().trim().isEmpty()) {
            cityOrRemark = target.getRemark();
            int hashIdx = cityOrRemark.indexOf('#');
            if (hashIdx >= 0) {
                cityOrRemark = cityOrRemark.substring(0, hashIdx).trim();
            }
            int dashIdx = cityOrRemark.indexOf('—');
            if (dashIdx >= 0) {
                cityOrRemark = cityOrRemark.substring(0, dashIdx).trim();
            }
        }
        if (cityOrRemark != null) {
            cityOrRemark = cityOrRemark
                    .replace("⭐ Проверен на сотовой связи:", "⭐ ")
                    .replace("⭐ Проверен на сотовой связи", "⭐ ")
                    .replace("Проверен на сотовой связи:", "")
                    .replace("Проверен на сотовой связи", "")
                    .replaceAll("\\s{2,}", " ")
                    .trim();
        }
        return (cityOrRemark == null || cityOrRemark.isEmpty()) ? fallbackCountry : cityOrRemark;
    }

    private Context resolveContext(Context context) {
        if (context != null) {
            return context.getApplicationContext();
        }
        return appContext;
    }

    private void logTargetSelectionOnce(String tagKey, String message) {
        if (tagKey != null && !tagKey.equals(lastLoggedTargetKey)) {
            lastLoggedTargetKey = tagKey;
            logDebug(message);
        }
    }

    private static void logDebug(String msg) {
        try {
            AppLogger.d(TAG, msg);
        } catch (Throwable ignored) {
            Log.d(TAG, msg);
        }
    }

    private static void logWarn(String msg) {
        try {
            AppLogger.w(TAG, msg);
        } catch (Throwable ignored) {
            Log.w(TAG, msg);
        }
    }
}
