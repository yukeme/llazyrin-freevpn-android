package ru.llazyrin.goblinvpn.nodes;

import android.content.Context;

import org.json.JSONObject;

/**
 * Contract for isolated feature modules managed by {@link NodeRegistry}.
 */
public interface AppNode {

    NodeId getNodeId();

    String getDisplayName();

    boolean isDefaultEnabled();

    void init(Context context);

    void onEnabledChanged(boolean enabled);

    void onRemoteConfigUpdated(JSONObject config);

    void shutdown();
}
