package org.chromium.support_lib_boundary;

import java.util.concurrent.Executor;

/** Minimal Chromium Support Library boundary contract for per-app WebView proxy override. */
public interface ProxyControllerBoundaryInterface {
    void setProxyOverride(String[][] proxyRules, String[] bypassRules, Runnable listener, Executor executor);
    void setProxyOverride(String[][] proxyRules, String[] bypassRules, Runnable listener, Executor executor, boolean reverseBypass);
    void clearProxyOverride(Runnable listener, Executor executor);
}
