package ru.llazyrin.goblinvpn.ui;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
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

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.util.Locale;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

import org.chromium.support_lib_boundary.ProxyControllerBoundaryInterface;
import org.chromium.support_lib_boundary.WebViewProviderFactoryBoundaryInterface;

import ru.llazyrin.goblinvpn.R;
import ru.llazyrin.goblinvpn.net.AutoSwitchEngine;
import ru.llazyrin.goblinvpn.security.AppAuthManager;
import ru.llazyrin.goblinvpn.service.AppLogger;
import ru.llazyrin.goblinvpn.service.GoblinVpnService;

/**
 * Hardened in-app Obsidian Emerald WebView browser restricted exclusively to llazyrin.online HTTPS origins.
 * Third-party links (payment providers, Telegram, etc.) open safely outside the privileged WebView context.
 */
public class InAppBrowserActivity extends Activity {

    public static final String EXTRA_URL = "extra_url";
    public static final String EXTRA_TITLE = "extra_title";

    private static final Pattern BANK_SCHEME_PATTERN = Pattern.compile("^bank\\d+$");

    private WebView webView;
    private ProgressBar progressBar;
    private TextView tvBrowserTitle;
    private TextView tvBrowserHost;
    private ProxyControllerBoundaryInterface chromiumProxyController = null;
    private boolean chromiumProxyOverrideApplied = false;
    private boolean openedExternalCheckout = false;
    private volatile int activeProxyPort = -1;
    private volatile boolean usingEphemeralProxy = false;
    private final AtomicBoolean retriedOnCdnHost = new AtomicBoolean(false);
    private final AtomicBoolean retriedViaEphemeral = new AtomicBoolean(false);
    private final Handler watchdogHandler = new Handler(Looper.getMainLooper());
    private Runnable loadWatchdogRunnable = null;
    private volatile boolean pageLoadedSuccessfully = false;
    private volatile boolean showingSyntheticStatePage = false;
    private volatile int lastProgress = 0;
    private volatile String currentTargetUrl = "https://llazyrin.online/cabinet";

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
                    retriedOnCdnHost.set(false);
                    retriedViaEphemeral.set(false);
                    showingSyntheticStatePage = false;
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
            rawUrl = AppAuthManager.getPreferredCabinetOrigin() + "/cabinet";
        }

        final int warmEphPort = AppAuthManager.getEphemeralProxyPort();
        final boolean vpnAlive = GoblinVpnService.isTunnelConnectedAndAlive(this);
        if (!vpnAlive
                && warmEphPort <= 0
                && !rawUrl.contains("/cabinet/sso")
                && "https://cdn.llazyrin.online".equals(AppAuthManager.getPreferredCabinetOrigin())) {
            String cdnRewritten = rewriteToCdnHost(rawUrl);
            if (cdnRewritten != null) {
                rawUrl = cdnRewritten;
            }
        }
        final String targetLoadUrl = rawUrl;
        this.currentTargetUrl = targetLoadUrl;

        if (warmEphPort > 0 && (!vpnAlive || AppAuthManager.wasLastApiCallViaEphemeral())) {
            this.activeProxyPort = warmEphPort;
            this.usingEphemeralProxy = true;
            AppAuthManager.touchEphemeralSession();
            final AtomicBoolean loaded = new AtomicBoolean(false);
            final Runnable loadOnce = new Runnable() {
                @Override
                public void run() {
                    if (loaded.compareAndSet(false, true) && webView != null && !isFinishing()) {
                        showingSyntheticStatePage = false;
                        lastProgress = 0;
                        armLoadWatchdog(targetLoadUrl);
                        webView.loadUrl(targetLoadUrl);
                    }
                }
            };
            boolean chromiumOk = applyChromiumProxyOverride("127.0.0.1", warmEphPort, loadOnce);
            AppLogger.i("InAppBrowser", "WebView reusing warm ephemeral proxy port=" + warmEphPort
                    + " chromiumOverride=" + chromiumOk);
            if (chromiumOk) {
                webView.postDelayed(loadOnce, 1200L);
            } else {
                loadOnce.run();
            }
        } else if (vpnAlive) {
            final int proxyPort = GoblinVpnService.getLocalHttpProxyPort();
            this.activeProxyPort = proxyPort;
            this.usingEphemeralProxy = false;
            final AtomicBoolean loaded = new AtomicBoolean(false);
            final Runnable loadOnce = new Runnable() {
                @Override
                public void run() {
                    if (loaded.compareAndSet(false, true) && webView != null && !isFinishing()) {
                        showingSyntheticStatePage = false;
                        lastProgress = 0;
                        armLoadWatchdog(targetLoadUrl);
                        webView.loadUrl(targetLoadUrl);
                    }
                }
            };
            boolean chromiumOk = applyChromiumProxyOverride("127.0.0.1", proxyPort, loadOnce);
            AppLogger.i("InAppBrowser", "WebView proxy port=" + proxyPort
                    + " chromiumOverride=" + chromiumOk);
            if (chromiumOk) {
                webView.postDelayed(loadOnce, 1200L);
            } else {
                loadOnce.run();
            }
        } else if (AppAuthManager.areDirectOriginsLikelyBlocked()) {
            this.activeProxyPort = -1;
            this.usingEphemeralProxy = false;
            retriedOnCdnHost.set(true);
            retriedViaEphemeral.set(true);
            startEphemeralRecoveryLoad(webView, targetLoadUrl, "DIRECT_BLOCKED");
        } else {
            this.activeProxyPort = -1;
            this.usingEphemeralProxy = false;
            showingSyntheticStatePage = false;
            lastProgress = 0;
            armLoadWatchdog(targetLoadUrl);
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
                if (showingSyntheticStatePage
                        || (view != null && view.getUrl() != null && view.getUrl().contains("_goblin_state"))) {
                    return;
                }
                lastProgress = newProgress;
                if (newProgress >= 60) {
                    cancelLoadWatchdog();
                }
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
                if (showingSyntheticStatePage
                        || (view != null && view.getUrl() != null && view.getUrl().contains("_goblin_state"))) {
                    return;
                }
                if (tvBrowserTitle != null && pageTitle != null && !pageTitle.trim().isEmpty()) {
                    tvBrowserTitle.setText(pageTitle.trim());
                }
            }
        });

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageStarted(WebView view, String url, Bitmap favicon) {
                if (url == null || url.isEmpty() || "about:blank".equals(url) || url.startsWith("data:") || url.contains("_goblin_state")) {
                    return;
                }
                pageLoadedSuccessfully = false;
                lastProgress = 0;
                currentTargetUrl = url;
                if (usingEphemeralProxy) {
                    AppAuthManager.touchEphemeralSession();
                }
                if (tvBrowserHost != null) {
                    Uri u = Uri.parse(url);
                    if (u.getHost() != null) {
                        tvBrowserHost.setText("🔒 " + u.getHost());
                    }
                }
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                if (showingSyntheticStatePage
                        || url == null
                        || url.isEmpty()
                        || "about:blank".equals(url)
                        || url.startsWith("data:")
                        || url.contains("_goblin_state")) {
                    return;
                }
                pageLoadedSuccessfully = true;
                cancelLoadWatchdog();
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                    try {
                        CookieManager.getInstance().flush();
                    } catch (Throwable ignored) {}
                }
            }

            @Override
            public void onReceivedHttpAuthRequest(WebView view, HttpAuthHandler handler, String host, String realm) {
                AppLogger.i("InAppBrowser", "HttpAuth challenge host=" + host + " realm=" + realm);
                if (isTrustedLocalProxyAuth(host, realm)) {
                    String u = usingEphemeralProxy ? AppAuthManager.getEphemeralProxyUser() : GoblinVpnService.getLocalProxyUser();
                    String p = usingEphemeralProxy ? AppAuthManager.getEphemeralProxyPass() : GoblinVpnService.getLocalProxyPass();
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
                    cancelLoadWatchdog();
                    CharSequence desc = error != null ? error.getDescription() : "";
                    final String errStr = desc != null ? desc.toString() : "";
                    final String failedUrl = request.getUrl() != null ? request.getUrl().toString() : "https://llazyrin.online/cabinet";
                    if (shouldRetryViaEphemeral(errStr)) {
                        if (tryFastCdnHostRecovery(view, failedUrl)) {
                            return;
                        }
                        if (retriedViaEphemeral.compareAndSet(false, true)) {
                            startEphemeralRecoveryLoad(view, failedUrl, errStr);
                            return;
                        }
                    }
                    showingSyntheticStatePage = true;
                    renderStyledErrorPage(view, failedUrl, errStr);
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

    private boolean isTrustedLocalProxyAuth(String host, String realm) {
        if (host == null || !"llazyrinVPN".equals(realm)) {
            return false;
        }
        int expectedVpnPort = GoblinVpnService.getLocalHttpProxyPort();
        int expectedEphPort = AppAuthManager.getEphemeralProxyPort();
        String normalized = host.trim().toLowerCase(Locale.ROOT);
        int colonIdx = normalized.lastIndexOf(':');
        if (colonIdx > 0 && colonIdx < normalized.length() - 1) {
            String hostPart = normalized.substring(0, colonIdx);
            String portPart = normalized.substring(colonIdx + 1);
            if (!"127.0.0.1".equals(hostPart) && !"localhost".equals(hostPart)) {
                return false;
            }
            try {
                int port = Integer.parseInt(portPart);
                if (usingEphemeralProxy) {
                    return expectedEphPort > 0 && port == expectedEphPort;
                }
                return port == expectedVpnPort;
            } catch (NumberFormatException e) {
                return false;
            }
        }
        return chromiumProxyOverrideApplied
                && ("127.0.0.1".equals(normalized) || "localhost".equals(normalized));
    }

    private static String rewriteToCdnHost(String rawUrl) {
        if (rawUrl == null || rawUrl.trim().isEmpty()) {
            return null;
        }
        try {
            Uri u = Uri.parse(rawUrl.trim());
            String host = u.getHost();
            if (host != null && "llazyrin.online".equalsIgnoreCase(host)) {
                return u.buildUpon().authority("cdn.llazyrin.online").build().toString();
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private void renderStyledLoadingPage(WebView view, String statusText) {
        if (view == null) return;
        showingSyntheticStatePage = true;
        String safeStatus = escapeHtml(statusText != null ? statusText : "Подключаемся к личному кабинету...");
        String html = "<!DOCTYPE html><html lang='ru'><head><meta charset='UTF-8'>"
                + "<meta name='viewport' content='width=device-width,initial-scale=1.0'>"
                + "<style>body{margin:0;background:#0B0E14;color:#F8FAFC;font-family:-apple-system,Roboto,sans-serif;"
                + "display:flex;align-items:center;justify-content:center;min-height:100vh;padding:24px;box-sizing:border-box;}"
                + ".card{max-width:360px;width:100%;background:#131820;border:1px solid #1E3A30;border-radius:20px;"
                + "padding:28px 22px;text-align:center;box-shadow:0 18px 40px rgba(0,0,0,0.45);}"
                + ".sp{width:36px;height:36px;margin:0 auto 16px;border-radius:50%;border:3px solid #1E293B;"
                + "border-top-color:#10B981;animation:spin 0.9s linear infinite;}"
                + "@keyframes spin{to{transform:rotate(360deg);}}"
                + ".t{font-size:17px;font-weight:700;margin-bottom:6px;}"
                + ".d{font-size:13.5px;line-height:1.5;color:#94A3B8;}</style></head>"
                + "<body><div class='card'><div class='sp'></div>"
                + "<div class='t'>Открываем Личный кабинет</div>"
                + "<div class='d'>" + safeStatus + "</div>"
                + "</div></body></html>";
        view.loadDataWithBaseURL("https://llazyrin.online/_goblin_state", html, "text/html", "UTF-8", "https://llazyrin.online/_goblin_state");
    }

    private boolean tryFastCdnHostRecovery(final WebView view, final String failedUrl) {
        if (view == null || usingEphemeralProxy || AppAuthManager.areDirectOriginsLikelyBlocked()
                || !retriedOnCdnHost.compareAndSet(false, true)) {
            return false;
        }
        final String cdnUrl = rewriteToCdnHost(failedUrl);
        if (cdnUrl == null) {
            return false;
        }
        AppLogger.i("InAppBrowser", "Host llazyrin.online failed; retrying directly via cdn.llazyrin.online...");
        if (progressBar != null) {
            progressBar.setVisibility(View.VISIBLE);
        }
        if (tvBrowserHost != null) {
            tvBrowserHost.setText("⏳ Переключаем на резервный домен...");
        }
        cancelLoadWatchdog();
        currentTargetUrl = cdnUrl;
        pageLoadedSuccessfully = false;
        lastProgress = 0;
        renderStyledLoadingPage(view, "Подключаемся через резервный канал...");
        clearChromiumProxyOverride(new Runnable() {
            @Override
            public void run() {
                if (isFinishing() || webView == null) return;
                webView.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        if (!isFinishing() && webView != null) {
                            showingSyntheticStatePage = false;
                            lastProgress = 0;
                            armLoadWatchdog(cdnUrl, 4000L);
                            webView.loadUrl(cdnUrl);
                        }
                    }
                }, 60L);
            }
        });
        return true;
    }

    private void armLoadWatchdog(final String url) {
        armLoadWatchdog(url, usingEphemeralProxy ? 9000L : 5000L);
    }

    private void armLoadWatchdog(final String url, final long delayMs) {
        cancelLoadWatchdog();
        final String target = (url != null && !url.isEmpty()) ? url : "https://llazyrin.online/cabinet";
        loadWatchdogRunnable = new Runnable() {
            @Override
            public void run() {
                loadWatchdogRunnable = null;
                if (!isFinishing() && webView != null && !pageLoadedSuccessfully && lastProgress < 35) {
                    AppLogger.w("InAppBrowser", "WebView load watchdog triggered at " + delayMs + "ms (progress=" + lastProgress + ")");
                    try {
                        webView.stopLoading();
                    } catch (Throwable ignored) {}
                    if (tryFastCdnHostRecovery(webView, target)) {
                        return;
                    }
                    if (retriedViaEphemeral.compareAndSet(false, true)) {
                        startEphemeralRecoveryLoad(webView, target, "LOAD_TIMEOUT");
                    } else {
                        showingSyntheticStatePage = true;
                        renderStyledErrorPage(webView, target, "ERR_TIMED_OUT");
                    }
                }
            }
        };
        watchdogHandler.postDelayed(loadWatchdogRunnable, delayMs);
    }

    private void cancelLoadWatchdog() {
        if (loadWatchdogRunnable != null) {
            watchdogHandler.removeCallbacks(loadWatchdogRunnable);
            loadWatchdogRunnable = null;
        }
    }

    private static boolean shouldRetryViaEphemeral(String errDesc) {
        if (errDesc == null) return false;
        String upper = errDesc.toUpperCase(Locale.ROOT);
        return upper.contains("ERR_CONNECTION_CLOSED")
                || upper.contains("ERR_CONNECTION_RESET")
                || upper.contains("TIMED_OUT")
                || upper.contains("ERR_TUNNEL_CONNECTION_FAILED")
                || upper.contains("ERR_PROXY_CONNECTION_FAILED")
                || upper.contains("ERR_EMPTY_RESPONSE")
                || upper.contains("ERR_SSL_PROTOCOL_ERROR")
                || upper.contains("ERR_NAME_NOT_RESOLVED")
                || upper.contains("ERR_ADDRESS_UNREACHABLE")
                || upper.contains("ERR_NETWORK_CHANGED")
                || upper.contains("ERR_SOCKET_NOT_CONNECTED")
                || upper.contains("ERR_FAILED");
    }

    private void startEphemeralRecoveryLoad(final WebView view, final String failedUrl, final String errDesc) {
        AppLogger.w("InAppBrowser", "Cabinet load failed (" + errDesc + "); switching to verified ephemeral Xray fallback...");
        if (GoblinVpnService.isTunnelConnectedAndAlive(this)) {
            try {
                AutoSwitchEngine.getInstance(this).reportBrokenHttpsOnCurrentNode("Кабинет: " + errDesc);
            } catch (Throwable ignored) {}
        }
        if (progressBar != null) {
            progressBar.setVisibility(View.VISIBLE);
        }
        if (tvBrowserHost != null) {
            tvBrowserHost.setText("⏳ Переключаем канал к кабинету...");
        }
        renderStyledLoadingPage(view, "Подбираем защищённый канал к кабинету...");
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                final int epPort = AppAuthManager.ensureWarmEphemeralProxyForCabinet(InAppBrowserActivity.this);
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (isFinishing() || webView == null) return;
                        if (epPort > 0) {
                            usingEphemeralProxy = true;
                            activeProxyPort = epPort;
                            final AtomicBoolean loaded = new AtomicBoolean(false);
                            final Runnable loadFallback = new Runnable() {
                                @Override
                                public void run() {
                                    if (loaded.compareAndSet(false, true) && webView != null && !isFinishing()) {
                                        showingSyntheticStatePage = false;
                                        lastProgress = 0;
                                        armLoadWatchdog(failedUrl, 10000L);
                                        webView.loadUrl(failedUrl);
                                    }
                                }
                            };
                            boolean ok = applyChromiumProxyOverride("127.0.0.1", epPort, loadFallback);
                            AppLogger.i("InAppBrowser", "Ephemeral Cabinet proxy override port=" + epPort + " ok=" + ok);
                            if (ok) {
                                webView.postDelayed(loadFallback, 1200L);
                            } else {
                                showingSyntheticStatePage = true;
                                renderStyledErrorPage(view, failedUrl, errDesc);
                            }
                        } else {
                            showingSyntheticStatePage = true;
                            renderStyledErrorPage(view, failedUrl, errDesc);
                        }
                    }
                });
            }
        }, "InAppBrowser-EphRecover");
        t.setDaemon(true);
        t.start();
    }

    private static boolean isSbpOrBankScheme(String scheme) {
        if (scheme == null || scheme.isEmpty()) return false;
        return "sbp".equals(scheme)
                || "sberpay".equals(scheme)
                || "tinkoffbank".equals(scheme)
                || "tbank".equals(scheme)
                || "mirpay".equals(scheme)
                || "yoomoney".equals(scheme)
                || BANK_SCHEME_PATTERN.matcher(scheme).matches();
    }

    private static boolean isPaymentGatewayHost(String host) {
        if (host == null || host.isEmpty()) return false;
        return "qr.nspk.ru".equals(host) || host.endsWith(".qr.nspk.ru")
                || "yoomoney.ru".equals(host) || host.endsWith(".yoomoney.ru")
                || "yookassa.ru".equals(host) || host.endsWith(".yookassa.ru")
                || "auth.robokassa.ru".equals(host) || host.endsWith(".robokassa.ru")
                || host.startsWith("3ds.")
                || "pay.sber.ru".equals(host) || "sberpay.sber.ru".equals(host);
    }

    private boolean handleUriNavigation(Uri uri) {
        if (uri == null) return true;
        String scheme = uri.getScheme() != null ? uri.getScheme().toLowerCase(Locale.ROOT) : "";
        String host = uri.getHost() != null ? uri.getHost().toLowerCase(Locale.ROOT) : "";
        if ("https".equals(scheme) && isAllowedFirstPartyUri(uri)) {
            showingSyntheticStatePage = false;
            return false; // Load cleanly inside WebView
        }
        if ("llazyrinvpn".equals(scheme)) {
            try {
                Intent returnIntent = new Intent(Intent.ACTION_VIEW, uri);
                returnIntent.setPackage(getPackageName());
                startActivity(returnIntent);
                finish();
            } catch (Exception ignored) {}
            return true;
        }
        if (isSbpOrBankScheme(scheme)) {
            try {
                Intent bankIntent = new Intent(Intent.ACTION_VIEW, uri);
                bankIntent.addCategory(Intent.CATEGORY_BROWSABLE);
                openedExternalCheckout = true;
                startActivity(bankIntent);
            } catch (ActivityNotFoundException e) {
                try {
                    Intent fallbackBankIntent = new Intent(Intent.ACTION_VIEW, uri);
                    openedExternalCheckout = true;
                    startActivity(fallbackBankIntent);
                } catch (Exception e2) {
                    openedExternalCheckout = false;
                    Toast.makeText(this, "Банковское приложение для СБП/оплаты не установлено", Toast.LENGTH_LONG).show();
                }
            } catch (Exception e) {
                openedExternalCheckout = false;
                Toast.makeText(this, "Не удалось открыть банковское приложение", Toast.LENGTH_SHORT).show();
            }
            return true;
        }
        if ("https".equals(scheme) || "http".equals(scheme) || "tg".equals(scheme)) {
            boolean isPayment = ("https".equals(scheme) || "http".equals(scheme)) && isPaymentGatewayHost(host);
            try {
                Intent externalIntent = new Intent(Intent.ACTION_VIEW, uri);
                externalIntent.addCategory(Intent.CATEGORY_BROWSABLE);
                if (isPayment) {
                    openedExternalCheckout = true;
                }
                startActivity(externalIntent);
            } catch (Exception e) {
                if (isPayment) {
                    openedExternalCheckout = false;
                }
                Toast.makeText(this, isPayment ? "Не удалось открыть страницу оплаты" : "Не удалось открыть внешнюю ссылку", Toast.LENGTH_SHORT).show();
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

    private static String escapeHtml(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&#39;")
                .replace("\\", "&#92;");
    }

    private static void renderStyledErrorPage(WebView view, String url, String errDesc) {
        if (view == null) return;
        String validatedUrl = "https://llazyrin.online/cabinet";
        if (url != null) {
            try {
                if (isAllowedFirstPartyUri(Uri.parse(url))) {
                    validatedUrl = url;
                }
            } catch (Exception ignored) {}
        }
        String safeUrl = escapeHtml(validatedUrl);
        String safeErr = escapeHtml(errDesc);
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
                + "<button class='btn' data-url='" + safeUrl + "' onclick=\"var u=this.getAttribute('data-url');if(u){location.href=u;}else{location.reload();}\">↻ Повторить</button>"
                + "</div></body></html>";
        view.loadDataWithBaseURL("https://llazyrin.online/", html, "text/html", "UTF-8", validatedUrl);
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

    private void clearChromiumProxyOverride(final Runnable onCleared) {
        if (!chromiumProxyOverrideApplied || chromiumProxyController == null) {
            activeProxyPort = -1;
            usingEphemeralProxy = false;
            if (onCleared != null) {
                onCleared.run();
            }
            return;
        }
        final ProxyControllerBoundaryInterface ctrl = chromiumProxyController;
        chromiumProxyOverrideApplied = false;
        chromiumProxyController = null;
        activeProxyPort = -1;
        usingEphemeralProxy = false;

        final AtomicBoolean fired = new AtomicBoolean(false);
        final Runnable fireOnce = (onCleared != null) ? new Runnable() {
            @Override
            public void run() {
                if (fired.compareAndSet(false, true)) {
                    onCleared.run();
                }
            }
        } : null;

        try {
            Executor mainExec = new Executor() {
                @Override
                public void execute(Runnable command) {
                    runOnUiThread(command);
                }
            };
            ctrl.clearProxyOverride(new Runnable() {
                @Override
                public void run() {
                    AppLogger.i("InAppBrowser", "Chromium ProxyController clearProxyOverride callback fired");
                    if (fireOnce != null) {
                        fireOnce.run();
                    }
                }
            }, mainExec);
            if (fireOnce != null) {
                watchdogHandler.postDelayed(fireOnce, 600L);
            }
        } catch (Throwable t) {
            AppLogger.w("InAppBrowser", "clearProxyOverride failed: " + t.getMessage());
            if (fireOnce != null) {
                fireOnce.run();
            }
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (openedExternalCheckout) {
            openedExternalCheckout = false;
            AppLogger.i("InAppBrowser", "Returned from external checkout; syncing entitlement");
            AppAuthManager.syncEntitlement(this, new AppAuthManager.AuthCallback() {
                @Override
                public void onResult(AppAuthManager.AuthResult res) {
                    if (isFinishing()) return;
                    if (AppAuthManager.isPremiumActive(InAppBrowserActivity.this)) {
                        GoblinVpnService.clearFreeSessionTimerIfPremium(InAppBrowserActivity.this);
                        Toast.makeText(InAppBrowserActivity.this, "✓ Подписка Premium активирована!", Toast.LENGTH_LONG).show();
                        if (webView != null) {
                            webView.reload();
                        }
                    }
                }
            });
        }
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
        cancelLoadWatchdog();
        clearChromiumProxyOverride(null);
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
