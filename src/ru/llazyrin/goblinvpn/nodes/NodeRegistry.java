package ru.llazyrin.goblinvpn.nodes;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

import ru.llazyrin.goblinvpn.nodes.config.CascadeConfigFailoverNode;
import ru.llazyrin.goblinvpn.nodes.config.ServerPoolUiNode;
import ru.llazyrin.goblinvpn.nodes.routing.PredictiveRoutingNode;
import ru.llazyrin.goblinvpn.nodes.ui.HomeTelemetryNode;
import ru.llazyrin.goblinvpn.nodes.ui.LivePingNode;
import ru.llazyrin.goblinvpn.nodes.update.UpdateCloudBannerNode;

/**
 * Thread-safe singleton registry for modular feature nodes and ~1ns volatile flag lookups.
 */
public class NodeRegistry {

    public static final String PREFS_NAME = "goblin_node_flags";
    private static final String KEY_LOCAL_PREFIX = "local_";
    private static final String KEY_REMOTE_PREFIX = "remote_";

    public static class NodeInfo {
        public final NodeId nodeId;
        public final String id;
        public final String titleRu;
        public final String descriptionRu;
        public final boolean defaultEnabled;
        public final boolean localEnabled;
        public final boolean remoteEnabled;
        public final boolean effectiveEnabled;
        public final boolean registered;

        public NodeInfo(
                NodeId nodeId,
                boolean localEnabled,
                boolean remoteEnabled,
                boolean effectiveEnabled,
                boolean registered) {
            this.nodeId = nodeId;
            this.id = nodeId.getId();
            this.titleRu = nodeId.getTitleRu();
            this.descriptionRu = nodeId.getDescriptionRu();
            this.defaultEnabled = nodeId.isDefaultEnabled();
            this.localEnabled = localEnabled;
            this.remoteEnabled = remoteEnabled;
            this.effectiveEnabled = effectiveEnabled;
            this.registered = registered;
        }
    }

    private static volatile NodeRegistry sInstance;
    private static volatile boolean[] sEffectiveFlags = createDefaultLocalFlags();

    private final Context appContext;
    private final SharedPreferences prefs;
    private final Object flagsLock = new Object();

    private volatile boolean[] localFlags;
    private volatile boolean[] remoteFlags;
    private volatile boolean[] effectiveFlags;

    private final ConcurrentHashMap<NodeId, AppNode> nodes = new ConcurrentHashMap<NodeId, AppNode>();
    private final ConcurrentHashMap<NodeId, JSONObject> remoteConfigs = new ConcurrentHashMap<NodeId, JSONObject>();

    private NodeRegistry(Context context) {
        this.appContext = context.getApplicationContext();
        this.prefs = this.appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);

        NodeId[] all = NodeId.values();
        boolean[] loadedLocal = new boolean[all.length];
        boolean[] loadedRemote = new boolean[all.length];
        boolean[] loadedEffective = new boolean[all.length];

        for (int i = 0; i < all.length; i++) {
            NodeId n = all[i];
            boolean loc = prefs.getBoolean(KEY_LOCAL_PREFIX + n.getId(), n.isDefaultEnabled());
            boolean rem = prefs.getBoolean(KEY_REMOTE_PREFIX + n.getId(), true);
            loadedLocal[i] = loc;
            loadedRemote[i] = rem;
            loadedEffective[i] = loc && rem;
        }

        this.localFlags = loadedLocal;
        this.remoteFlags = loadedRemote;
        this.effectiveFlags = loadedEffective;
        sEffectiveFlags = loadedEffective;

        registerBuiltinNodes();
    }

    public static NodeRegistry getInstance(Context context) {
        NodeRegistry inst = sInstance;
        if (inst != null) {
            return inst;
        }
        if (context == null) {
            return null;
        }
        synchronized (NodeRegistry.class) {
            if (sInstance == null) {
                sInstance = new NodeRegistry(context);
            }
            return sInstance;
        }
    }

    public static NodeRegistry getInstanceIfInitialized() {
        return sInstance;
    }

    /**
     * ~1ns zero-overhead static flag check safe to invoke from any thread or before init().
     */
    public static boolean isNodeEnabled(NodeId nodeId) {
        if (nodeId == null) {
            return false;
        }
        boolean[] flags = sEffectiveFlags;
        int idx = nodeId.ordinal();
        return idx < flags.length && flags[idx];
    }

    /**
     * ~1ns zero-overhead instance flag check backed by volatile boolean[].
     */
    public boolean isEnabled(NodeId nodeId) {
        if (nodeId == null) {
            return false;
        }
        boolean[] flags = effectiveFlags;
        int idx = nodeId.ordinal();
        return idx < flags.length && flags[idx];
    }

    public void setLocalEnabled(NodeId nodeId, boolean enabled) {
        if (nodeId == null) {
            return;
        }
        boolean previousEffective;
        boolean nextEffective;
        synchronized (flagsLock) {
            int idx = nodeId.ordinal();
            boolean[] nextLocal = localFlags.clone();
            previousEffective = effectiveFlags[idx];
            nextLocal[idx] = enabled;

            boolean[] nextEff = effectiveFlags.clone();
            nextEffective = enabled && remoteFlags[idx];
            nextEff[idx] = nextEffective;

            localFlags = nextLocal;
            effectiveFlags = nextEff;
            sEffectiveFlags = nextEff;
        }

        prefs.edit().putBoolean(KEY_LOCAL_PREFIX + nodeId.getId(), enabled).apply();

        if (previousEffective != nextEffective) {
            AppNode node = nodes.get(nodeId);
            if (node != null) {
                try {
                    node.onEnabledChanged(nextEffective);
                } catch (Throwable ignored) {}
            }
        }
    }

    public void applyRemoteFlags(JSONObject nodeFlags) {
        if (nodeFlags == null) {
            return;
        }

        List<NodeId> changedEffectiveNodes = new ArrayList<NodeId>();
        List<NodeId> configUpdatedNodes = new ArrayList<NodeId>();
        SharedPreferences.Editor editor = prefs.edit();
        boolean prefsChanged = false;

        synchronized (flagsLock) {
            boolean[] nextRemote = remoteFlags.clone();
            boolean[] nextEff = effectiveFlags.clone();

            Iterator<String> keys = nodeFlags.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                NodeId nodeId = NodeId.fromId(key);
                if (nodeId == null) {
                    continue;
                }
                int idx = nodeId.ordinal();
                Object rawVal = nodeFlags.opt(key);

                boolean newRemoteVal = nextRemote[idx];
                if (rawVal instanceof Boolean) {
                    newRemoteVal = ((Boolean) rawVal).booleanValue();
                } else if (rawVal instanceof Number) {
                    newRemoteVal = ((Number) rawVal).intValue() != 0;
                } else if (rawVal instanceof JSONObject) {
                    JSONObject cfgObj = (JSONObject) rawVal;
                    if (cfgObj.has("enabled")) {
                        newRemoteVal = cfgObj.optBoolean("enabled", newRemoteVal);
                    }
                    remoteConfigs.put(nodeId, cfgObj);
                    configUpdatedNodes.add(nodeId);
                }

                if (nextRemote[idx] != newRemoteVal) {
                    nextRemote[idx] = newRemoteVal;
                    editor.putBoolean(KEY_REMOTE_PREFIX + nodeId.getId(), newRemoteVal);
                    prefsChanged = true;
                }

                boolean oldEff = nextEff[idx];
                boolean newEff = localFlags[idx] && newRemoteVal;
                if (oldEff != newEff) {
                    nextEff[idx] = newEff;
                    changedEffectiveNodes.add(nodeId);
                }
            }

            remoteFlags = nextRemote;
            effectiveFlags = nextEff;
            sEffectiveFlags = nextEff;
        }

        if (prefsChanged) {
            editor.apply();
        }

        for (NodeId nodeId : configUpdatedNodes) {
            AppNode node = nodes.get(nodeId);
            JSONObject cfg = remoteConfigs.get(nodeId);
            if (node != null && cfg != null) {
                try {
                    node.onRemoteConfigUpdated(cfg);
                } catch (Throwable ignored) {}
            }
        }

        for (NodeId nodeId : changedEffectiveNodes) {
            AppNode node = nodes.get(nodeId);
            if (node != null) {
                try {
                    node.onEnabledChanged(isEnabled(nodeId));
                } catch (Throwable ignored) {}
            }
        }
    }

    public void registerNode(AppNode node) {
        if (node == null || node.getNodeId() == null) {
            return;
        }
        NodeId id = node.getNodeId();
        AppNode existing = nodes.putIfAbsent(id, node);
        if (existing == null) {
            try {
                node.init(appContext);
            } catch (Throwable ignored) {}
            JSONObject pendingCfg = remoteConfigs.get(id);
            if (pendingCfg != null) {
                try {
                    node.onRemoteConfigUpdated(pendingCfg);
                } catch (Throwable ignored) {}
            }
        }
    }

    public <T extends AppNode> T getNode(NodeId nodeId, Class<T> type) {
        if (nodeId == null || type == null) {
            return null;
        }
        AppNode node = nodes.get(nodeId);
        if (node != null && type.isInstance(node)) {
            return type.cast(node);
        }
        return null;
    }

    public List<NodeInfo> listNodeInfos() {
        NodeId[] all = NodeId.values();
        boolean[] loc = localFlags;
        boolean[] rem = remoteFlags;
        boolean[] eff = effectiveFlags;
        List<NodeInfo> list = new ArrayList<NodeInfo>(all.length);
        for (int i = 0; i < all.length; i++) {
            NodeId n = all[i];
            list.add(new NodeInfo(n, loc[i], rem[i], eff[i], nodes.containsKey(n)));
        }
        return Collections.unmodifiableList(list);
    }

    public void shutdownAll() {
        for (AppNode node : nodes.values()) {
            try {
                node.shutdown();
            } catch (Throwable ignored) {}
        }
    }

    private void registerBuiltinNodes() {
        registerNode(new CascadeConfigFailoverNode());
        registerNode(PredictiveRoutingNode.getInstance());
        registerNode(new UpdateCloudBannerNode());
        registerNode(new HomeTelemetryNode());
        registerNode(new LivePingNode());
        registerNode(new ServerPoolUiNode());
    }

    private static boolean[] createDefaultLocalFlags() {
        NodeId[] all = NodeId.values();
        boolean[] defaults = new boolean[all.length];
        for (int i = 0; i < all.length; i++) {
            defaults[i] = all[i].isDefaultEnabled();
        }
        return defaults;
    }
}
