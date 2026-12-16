package org.chromium.support_lib_boundary;

import java.lang.reflect.InvocationHandler;

/** Minimal Chromium Support Library boundary contract for ProxyController discovery. */
public interface WebViewProviderFactoryBoundaryInterface {
    String[] getSupportedFeatures();
    InvocationHandler getProxyController();
}
