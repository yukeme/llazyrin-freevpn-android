package ru.llazyrin.goblinvpn.ui;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.net.Proxy;
import android.net.ProxyInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.util.ArrayMap;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.webkit.CookieManager;
import android.webkit.HttpAuthHandler;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.util.Locale;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;

import org.chromium.support_lib_boundary.ProxyControllerBoundaryInterface;
import org.chromium.support_lib_boundary.WebViewProviderFactoryBoundaryInterface;

import ru.llazyrin.goblinvpn.R;
import ru.llazyrin.goblinvpn.service.AppLogger;
import ru.llazyrin.goblinvpn.service.GoblinVpnService;

/**
 * Hardened in-app Obsidian Emerald WebView browser restricted exclusively to llazyrin.online HTTPS origins.
 * Third-party links (payment providers, Telegram, etc.) open safely outside the privileged WebView context.
 */
public class InAppBrowserActivity extends Activity {

    public static final String EXTRA_URL = "extra_url";
    public static final String EXTRA_TITLE = "extra_title";

    private WebView webView;
    private ProgressBar progressBar;
    private TextView tvBrowserTitle;
    private TextView tvBrowserHost;
    private boolean proxyAppliedForSession = false;
    private ProxyControllerBoundaryInterface chromiumProxyController = null;
    private boolean chromiumProxyOverrideApplied = false;

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                Window window = getWindow();
                window.clearFlags(WindowManager.LayoutParams.FLAG_TRANSLUCENT_STATUS);
                window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
                window.setStatusBarColor(Color.parseColor("#0F141C"));
                window.setNavigationBarColor(Color.parseColor("#080C09"));
            }
        } catch (Throwable ignored) {}

        setContentView(R.layout.activity_in_app_browser);

        final View root = findViewById(R.id.browserRootLayout);
        if (root != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT_WATCH) {
            root.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
                @Override
                public WindowInsets onApplyWindowInsets(View v, WindowInsets insets) {
                    int top = 0;
                    int bottom = 0;
                    if (Build.VERSION.SDK_INT >= 30) {
                        android.graphics.Insets sys = insets.getInsets(
                                WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
                        top = sys.top;
                        bottom = sys.bottom;
                    } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                        top = insets.getSystemWindowInsetTop();
                        bottom = insets.getSystemWindowInsetBottom();
                    }
                    v.setPadding(0, top, 0, bottom);
                    return insets;
                }
            });
            root.requestApplyInsets();
        }

        tvBrowserTitle = findViewById(R.id.tvBrowserTitle);
        tvBrowserHost = findViewById(R.id.tvBrowserHost);
        progressBar = findViewById(R.id.browserProgressBar);
        webView = findViewById(R.id.inAppWebView);

        String title = getIntent().getStringExtra(EXTRA_TITLE);
        if (title != null && !title.trim().isEmpty() && tvBrowserTitle != null) {
            tvBrowserTitle.setText(title.trim());
        }

        View btnBack = findViewById(R.id.btnBrowserBack);
        View btnRefresh = findViewById(R.id.btnBrowserRefresh);
        View btnClose = findViewById(R.id.btnBrowserClose);

        if (btnBack != null) {
            btnBack.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    HapticFeedbackHelper.performTick(v);
                    if (webView != null && webView.canGoBack()) {
                        webView.goBack();
                    } else {
                        finish();
                    }
                }
            });
        }
        if (btnRefresh != null) {
            btnRefresh.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    HapticFeedbackHelper.performTick(v);
                    if (webView != null) {
                        webView.reload();
                    }
                }
            });
        }
        if (btnClose != null) {
            btnClose.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    HapticFeedbackHelper.performTick(v);
                    finish();
                }
            });
        }

        if (webView == null) {
            finish();
            return;
        }

        configureWebView();

        String rawUrl = getIntent().getStringExtra(EXTRA_URL);
        if (!isAllowedFirstPartyUri(rawUrl != null ? Uri.parse(rawUrl) : null)) {
            rawUrl = "https://llazyrin.online/cabinet";
        }
        final String targetLoadUrl = rawUrl;

        if (GoblinVpnService.isTunnelActuallyAlive(this)) {
            final int proxyPort = GoblinVpnService.getLocalHttpProxyPort();
            final AtomicBoolean loaded = new AtomicBoolean(false);
            final Runnable loadOnce = new Runnable() {
                @Override
                public void run() {
                    if (loaded.compareAndSet(false, true) && webView != null && !isFinishing()) {
                        webView.loadUrl(targetLoadUrl);
                    }
                }
            };
            boolean chromiumOk = applyChromiumProxyOverride("127.0.0.1", proxyPort, loadOnce);
            proxyAppliedForSession = applyWebViewProxy("127.0.0.1", proxyPort);
            AppLogger.i("InAppBrowser", "WebView proxy port=" + proxyPort
                    + " chromiumOverride=" + chromiumOk + " legacyHook=" + proxyAppliedForSession);
            if (chromiumOk) {
                webView.postDelayed(loadOnce, 1200L);
            } else {
                loadOnce.run();
            }
        } else {
            webView.loadUrl(targetLoadUrl);
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private void configureWebView() {
        webView.setBackgroundColor(Color.parseColor("#0B0E14"));
        WebSettings ws = webView.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setAllowFileAccess(false);
        ws.setAllowContentAccess(false);
        ws.setSupportMultipleWindows(false);
        ws.setJavaScriptCanOpenWindowsAutomatically(false);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            ws.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        }

        try {
            CookieManager cm = CookieManager.getInstance();
            cm.setAcceptCookie(true);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                cm.setAcceptThirdPartyCookies(webView, false);
            }
        } catch (Throwable ignored) {}

        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onProgressChanged(WebView view, int newProgress) {
                if (progressBar == null) return;
                if (newProgress >= 100) {
                    progressBar.setVisibility(View.GONE);
                } else {
                    if (progressBar.getVisibility() != View.VISIBLE) {
                        progressBar.setVisibility(View.VISIBLE);
                    }
                    progressBar.setProgress(newProgress);
                }
            }

            @Override
            public void onReceivedTitle(WebView view, String pageTitle) {
                if (tvBrowserTitle != null && pageTitle != null && !pageTitle.trim().isEmpty()) {
                    tvBrowserTitle.setText(pageTitle.trim());
                }
            }
        });

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageStarted(WebView view, String url, Bitmap favicon) {
                if (tvBrowserHost != null && url != null) {
                    Uri u = Uri.parse(url);
                    if (u.getHost() != null) {
                        tvBrowserHost.setText("🔒 " + u.getHost());
                    }
                }
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                    try {
                        CookieManager.getInstance().flush();
                    } catch (Throwable ignored) {}
                }
            }

            @Override
            public void onReceivedHttpAuthRequest(WebView view, HttpAuthHandler handler, String host, String realm) {
                AppLogger.i("InAppBrowser", "HttpAuth challenge host=" + host + " realm=" + realm);
                if (host != null && (host.equals("127.0.0.1") || host.equalsIgnoreCase("localhost") || host.startsWith("127.0.0.1:"))) {
                    String u = GoblinVpnService.getLocalProxyUser();
                    String p = GoblinVpnService.getLocalProxyPass();
                    if (u != null && p != null && !u.isEmpty() && !p.isEmpty()) {
                        handler.proceed(u, p);
                        return;
                    }
                }
                super.onReceivedHttpAuthRequest(view, handler, host, realm);
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && request != null && request.isForMainFrame()) {
                    CharSequence desc = error != null ? error.getDescription() : "";
                    String failedUrl = request.getUrl() != null ? request.getUrl().toString() : "https://llazyrin.online/cabinet";
                    renderStyledErrorPage(view, failedUrl, desc != null ? desc.toString() : "");
                }
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP && request != null) {
                    return handleUriNavigation(request.getUrl());
                }
                return false;
            }

            @Override
            @SuppressWarnings("deprecation")
            public boolean shouldOverrideUrlLoading(WebView view, String url) {
                return handleUriNavigation(url != null ? Uri.parse(url) : null);
            }
        });
    }

    private boolean handleUriNavigation(Uri uri) {
        if (uri == null) return true;
        String scheme = uri.getScheme() != null ? uri.getScheme().toLowerCase(Locale.ROOT) : "";
        if ("https".equals(scheme) && isAllowedFirstPartyUri(uri)) {
            return false; // Load cleanly inside WebView
        }
        if ("https".equals(scheme) || "http".equals(scheme) || "tg".equals(scheme)) {
            try {
                Intent externalIntent = new Intent(Intent.ACTION_VIEW, uri);
                externalIntent.addCategory(Intent.CATEGORY_BROWSABLE);
                startActivity(externalIntent);
            } catch (Exception e) {
                Toast.makeText(this, "Не удалось открыть внешнюю ссылку", Toast.LENGTH_SHORT).show();
            }
        }
        return true;
    }

    private static boolean isAllowedFirstPartyUri(Uri uri) {
        if (uri == null) return false;
        String scheme = uri.getScheme() != null ? uri.getScheme().toLowerCase(Locale.ROOT) : "";
        String host = uri.getHost() != null ? uri.getHost().toLowerCase(Locale.ROOT) : "";
        String userInfo = uri.getUserInfo();
        return "https".equals(scheme)
                && (userInfo == null || userInfo.isEmpty())
                && ("llazyrin.online".equals(host) || host.endsWith(".llazyrin.online"));
    }

    private static void renderStyledErrorPage(WebView view, String url, String errDesc) {
        if (view == null) return;
        String safeUrl = url != null ? url.replace("\"", "&quot;").replace("<", "&lt;") : "https://llazyrin.online/cabinet";
        String safeErr = errDesc != null ? errDesc.replace("<", "&lt;") : "";
        String html = "<!DOCTYPE html><html lang='ru'><head><meta charset='UTF-8'>"
                + "<meta name='viewport' content='width=device-width,initial-scale=1.0'>"
                + "<style>body{margin:0;background:#0B0E14;color:#F8FAFC;font-family:-apple-system,Roboto,sans-serif;display:flex;align-items:center;justify-content:center;min-height:100vh;padding:24px;box-sizing:border-box;}"
                + ".card{max-width:400px;width:100%;background:#131820;border:1px solid #1E3A30;border-radius:20px;padding:24px;text-align:center;box-shadow:0 18px 40px rgba(0,0,0,0.45);}"
                + ".icon{font-size:34px;margin-bottom:12px;}.t{font-size:18px;font-weight:700;margin-bottom:8px;}"
                + ".d{font-size:13.5px;line-height:1.55;color:#94A3B8;margin-bottom:18px;}"
                + ".code{font-size:11.5px;color:#64748B;margin-bottom:18px;font-family:monospace;}"
                + ".btn{display:inline-block;width:100%;padding:13px 18px;border-radius:12px;border:none;background:linear-gradient(180deg,#10B981,#059669);color:#042412;font-size:15px;font-weight:700;cursor:pointer;}</style></head>"
                + "<body><div class='card'><div class='icon'>🛡️</div>"
                + "<div class='t'>Не удалось загрузить страницу</div>"
                + "<div class='d'>Если вы открываете кабинет из РФ без VPN, подключите VPN в приложении и нажмите «Повторить».</div>"
                + (safeErr.isEmpty() ? "" : "<div class='code'>" + safeErr + "</div>")
                + "<button class='btn' onclick=\"location.href='" + safeUrl + "'\">↻ Повторить</button>"
                + "</div></body></html>";
        view.loadDataWithBaseURL("https://llazyrin.online/", html, "text/html", "UTF-8", url);
    }

    private boolean applyChromiumProxyOverride(String host, int port, final Runnable onReady) {
        try {
            ClassLoader webViewCl = null;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                webViewCl = WebView.getWebViewClassLoader();
            } else {
                Class<?> wf = Class.forName("android.webkit.WebViewFactory");
                Method getProvider = wf.getDeclaredMethod("getProvider");
                getProvider.setAccessible(true);
                Object provider = getProvider.invoke(null);
                if (provider != null) {
                    webViewCl = provider.getClass().getClassLoader();
                }
            }
            if (webViewCl == null) {
                return false;
            }
            Class<?> utilCls = Class.forName("org.chromium.support_lib_glue.SupportLibReflectionUtil", false, webViewCl);
            Method createFactory = utilCls.getDeclaredMethod("createWebViewProviderFactory");
            Object factoryObj = createFactory.invoke(null);
            if (!(factoryObj instanceof InvocationHandler)) {
                return false;
            }
            WebViewProviderFactoryBoundaryInterface factory = (WebViewProviderFactoryBoundaryInterface) java.lang.reflect.Proxy.newProxyInstance(
                    WebViewProviderFactoryBoundaryInterface.class.getClassLoader(),
                    new Class<?>[]{WebViewProviderFactoryBoundaryInterface.class},
                    (InvocationHandler) factoryObj
            );
            InvocationHandler ctrlHandler = factory.getProxyController();
            if (ctrlHandler == null) {
                return false;
            }
            ProxyControllerBoundaryInterface ctrl = (ProxyControllerBoundaryInterface) java.lang.reflect.Proxy.newProxyInstance(
                    ProxyControllerBoundaryInterface.class.getClassLoader(),
                    new Class<?>[]{ProxyControllerBoundaryInterface.class},
                    ctrlHandler
            );
            Executor mainExec = new Executor() {
                @Override
                public void execute(Runnable command) {
                    runOnUiThread(command);
                }
            };
            String[][] rules = new String[][]{
                    new String[]{"*", "http://" + host + ":" + port}
            };
            String[] bypass = new String[]{"<-loopback>"};
            ctrl.setProxyOverride(rules, bypass, new Runnable() {
                @Override
                public void run() {
                    AppLogger.i("InAppBrowser", "Chromium ProxyController setProxyOverride callback fired");
                    if (onReady != null) onReady.run();
                }
            }, mainExec);
            this.chromiumProxyController = ctrl;
            this.chromiumProxyOverrideApplied = true;
            return true;
        } catch (Throwable t) {
            AppLogger.w("InAppBrowser", "Chromium ProxyController unavailable: " + t.getMessage());
            return false;
        }
    }

    private boolean applyWebViewProxy(String host, int port) {
        try {
            if (host != null && port > 0) {
                System.setProperty("http.proxyHost", host);
                System.setProperty("http.proxyPort", String.valueOf(port));
                System.setProperty("https.proxyHost", host);
                System.setProperty("https.proxyPort", String.valueOf(port));
            } else {
                System.clearProperty("http.proxyHost");
                System.clearProperty("http.proxyPort");
                System.clearProperty("https.proxyHost");
                System.clearProperty("https.proxyPort");
            }
            Context appCtx = getApplicationContext();
            Context baseCtx = appCtx;
            while (baseCtx instanceof ContextWrapper) {
                Context next = ((ContextWrapper) baseCtx).getBaseContext();
                if (next == null || next == baseCtx) break;
                baseCtx = next;
            }
            Field loadedApkField = findFieldInHierarchy(baseCtx.getClass(), "mPackageInfo");
            if (loadedApkField == null) {
                AppLogger.w("InAppBrowser", "WebView proxy hook: mPackageInfo not found on " + baseCtx.getClass().getName());
                return false;
            }
            loadedApkField.setAccessible(true);
            Object loadedApk = loadedApkField.get(baseCtx);
            Field receiversField = Class.forName("android.app.LoadedApk").getDeclaredField("mReceivers");
            receiversField.setAccessible(true);
            @SuppressWarnings("unchecked")
            ArrayMap<Context, ArrayMap<Object, Object>> receivers =
                    (ArrayMap<Context, ArrayMap<Object, Object>>) receiversField.get(loadedApk);
            if (receivers == null) return false;

            boolean notified = false;
            for (ArrayMap<Object, Object> map : receivers.values()) {
                for (Object rec : map.keySet()) {
                    String clsName = rec.getClass().getName();
                    if (clsName.contains("ProxyChangeListener")) {
                        Intent intent = new Intent(Proxy.PROXY_CHANGE_ACTION);
                        if (host != null && port > 0 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                            ProxyInfo info = ProxyInfo.buildDirectProxy(host, port);
                            intent.putExtra("android.intent.extra.PROXY_INFO", info);
                        }
                        Method onReceive = rec.getClass().getDeclaredMethod("onReceive", Context.class, Intent.class);
                        onReceive.setAccessible(true);
                        onReceive.invoke(rec, appCtx, intent);
                        notified = true;
                    }
                }
            }
            return notified;
        } catch (Throwable t) {
            AppLogger.w("InAppBrowser", "WebView proxy hook: " + t.getMessage());
            return false;
        }
    }

    private static Field findFieldInHierarchy(Class<?> cls, String name) {
        Class<?> c = cls;
        while (c != null) {
            try {
                return c.getDeclaredField(name);
            } catch (NoSuchFieldException ignored) {
                c = c.getSuperclass();
            }
        }
        return null;
    }

    @Override
    public void onBackPressed() {
        if (webView != null && webView.canGoBack()) {
            webView.goBack();
        } else {
            super.onBackPressed();
        }
    }

    @Override
    protected void onDestroy() {
        if (chromiumProxyOverrideApplied && chromiumProxyController != null) {
            try {
                chromiumProxyController.clearProxyOverride(new Runnable() {
                    @Override public void run() {}
                }, new Executor() {
                    @Override public void execute(Runnable command) { command.run(); }
                });
            } catch (Throwable ignored) {}
            chromiumProxyOverrideApplied = false;
            chromiumProxyController = null;
        }
        if (proxyAppliedForSession) {
            applyWebViewProxy(null, 0);
            proxyAppliedForSession = false;
        }
        if (webView != null) {
            try {
                ViewGroup parent = (ViewGroup) webView.getParent();
                if (parent != null) parent.removeView(webView);
                webView.stopLoading();
                webView.destroy();
            } catch (Throwable ignored) {}
            webView = null;
        }
        super.onDestroy();
    }
}
