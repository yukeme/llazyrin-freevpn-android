package ru.llazyrin.goblinvpn.ui;

import android.animation.ArgbEvaluator;
import android.animation.ValueAnimator;
import android.app.Dialog;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Outline;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.CountDownTimer;
import android.os.Handler;
import android.os.Looper;
import android.text.Layout;
import android.text.SpannableString;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextPaint;
import android.text.style.ClickableSpan;
import android.text.style.ForegroundColorSpan;
import android.text.style.StyleSpan;
import android.transition.AutoTransition;
import android.transition.TransitionManager;
import android.util.Log;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.animation.DecelerateInterpolator;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import ru.llazyrin.goblinvpn.MainActivity;
import ru.llazyrin.goblinvpn.R;
import ru.llazyrin.goblinvpn.security.AppAuthManager;
import ru.llazyrin.goblinvpn.service.AppLogger;
import ru.llazyrin.goblinvpn.service.GoblinVpnService;

/**
 * AuthGatekeeperDialog — Обязательная регистрация и вход по Email + Пароль,
 * подтверждение по ссылке на почте (с редиректом в личный кабинет llazyrin.online),
 * выбор устройства при лимите 3/3 и полная блокировка при бане аккаунта.
 */
public class AuthGatekeeperDialog extends Dialog {
    private static final String TAG = "AuthGatekeeperDialog";
    private static volatile AuthGatekeeperDialog currentDialog = null;

    private static final int COLOR_TAB_ACTIVE = Color.parseColor("#34D399");
    private static final int COLOR_TAB_INACTIVE = Color.parseColor("#94A3B8");

    private final MainActivity activity;

    private AdaptiveContainer cardAuthGatekeeperContainer;
    private LinearLayout layoutAuthScrollContent;
    private ImageView ivAuthBrandLogo;
    private TextView tvAuthTitle;
    private TextView tvAuthSubtitle;
    private TextView tvAuthStatus;

    private LinearLayout panelAuthForms;
    private FrameLayout authTabTrack;
    private View viewAuthTabCapsule;
    private TextView tabAuthLogin;
    private TextView tabAuthRegister;
    private ValueAnimator tabColorAnimator;
    private EditText etEmail;
    private EditText etPassword;
    private LinearLayout layoutRegisterExtra;
    private EditText etConfirmPassword;
    private EditText etReferralCode;
    private CheckBox cbRegPrivacy;
    private TextView tvRegPrivacyLabel;
    private CheckBox cbRegMarketing;
    private TextView tvRegMarketingLabel;
    private TextView tvForgotPassword;
    private TextView tvGuestModeLink;
    private FrameLayout btnSubmit;
    private TextView tvSubmitText;
    private FrameLayout btnGoogleSignIn;
    private TextView tvGoogleSignInText;

    private LinearLayout panelForgotPassword;
    private EditText etForgotEmail;
    private FrameLayout btnForgotSubmit;
    private TextView tvForgotSubmitText;
    private FrameLayout btnForgotBack;

    private LinearLayout panelVerifyEmail;
    private TextView tvVerifyDesc;
    private EditText etAuthVerifyCode;
    private Button btnAuthVerifyCodeSubmit;
    private FrameLayout btnVerifyCheck;
    private FrameLayout btnVerifyResend;
    private TextView tvVerifyResendText;
    private TextView btnVerifyBackToAuth;

    private LinearLayout panelDeviceLimit;
    private LinearLayout layoutSwapDeviceList;
    private TextView btnSwapCancel;

    private LinearLayout panelBanned;
    private TextView tvBannedReason;
    private FrameLayout btnBannedSupport;
    private TextView btnBannedLogout;

    private boolean isRegisterMode = false;
    private String lastEnteredEmail = "";
    private String lastEnteredPassword = "";
    private String pendingSwapToken = "";
    private CountDownTimer resendTimer = null;

    public AuthGatekeeperDialog(MainActivity activity) {
        super(activity, R.style.AppTheme);
        this.activity = activity;
    }

    public static synchronized void checkAndShowIfNeeded(final MainActivity activity) {
        checkAndShowIfNeeded(activity, false);
    }

    public static synchronized void checkAndShowIfNeeded(final MainActivity activity, final boolean forceRefresh) {
        if (activity == null || activity.isFinishing()) return;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR1 && activity.isDestroyed()) return;

        if (AppAuthManager.isAccountBanned(activity)) {
            forceDisconnectVpn(activity);
            showDialog(activity, true);
            return;
        }

        if (AppAuthManager.isGuestMode(activity)) {
            return;
        }

        if (!AppAuthManager.isLoggedInAndVerified(activity)) {
            forceDisconnectVpn(activity);
            showDialog(activity, false);
            return;
        }

        if (!forceRefresh && AppAuthManager.isCurrentDeviceBound(activity)
                && AppAuthManager.getVerifiedEntitlement(activity) != null) {
            long lastSyncMs = AppAuthManager.getLastSuccessfulBundleSyncMs();
            long nowMs = System.currentTimeMillis();
            if (lastSyncMs > 0L && nowMs >= lastSyncMs && (nowMs - lastSyncMs) < 60_000L) {
                return;
            }
        }

        // Sync fresh entitlement & ban status in background
        AppAuthManager.syncEntitlement(activity, new AppAuthManager.AuthCallback() {
            @Override
            public void onResult(AppAuthManager.AuthResult result) {
                if (activity.isFinishing()) return;
                if (result.isBanned) {
                    forceDisconnectVpn(activity);
                    showDialog(activity, true);
                } else if ("ERR_SESSION_INVALID".equals(result.errorCode)
                        || "ERR_DEVICE_REVOKED".equals(result.errorCode)
                        || "ERR_EMAIL_NOT_VERIFIED".equals(result.errorCode)) {
                    forceDisconnectVpn(activity);
                    showDialog(activity, false);
                } else if ("ERR_DEVICE_NOT_BOUND".equals(result.errorCode)
                        || (!AppAuthManager.isCurrentDeviceBound(activity) && AppAuthManager.isLoggedInAndVerified(activity))) {
                    AppAuthManager.bindCurrentDevice(activity, new AppAuthManager.AuthCallback() {
                        @Override
                        public void onResult(AppAuthManager.AuthResult bindRes) {
                            if (activity.isFinishing()) return;
                            if (bindRes.isBanned) {
                                forceDisconnectVpn(activity);
                                showDialog(activity, true);
                            } else if ("ERR_MAX_DEVICES_EXCEEDED".equals(bindRes.errorCode)
                                    && bindRes.swapToken != null && !bindRes.swapToken.isEmpty()) {
                                forceDisconnectVpn(activity);
                                showSwapDialog(activity, bindRes.swapToken, bindRes.devices);
                            } else if ("ERR_SESSION_INVALID".equals(bindRes.errorCode)
                                    || "ERR_DEVICE_REVOKED".equals(bindRes.errorCode)
                                    || "ERR_EMAIL_NOT_VERIFIED".equals(bindRes.errorCode)) {
                                forceDisconnectVpn(activity);
                                showDialog(activity, false);
                            } else {
                                activity.onAccountEntitlementRefreshed();
                            }
                        }
                    });
                } else {
                    activity.onAccountEntitlementRefreshed();
                }
            }
        });
    }

    private static void forceDisconnectVpn(MainActivity activity) {
        try {
            Intent dc = new Intent(activity, GoblinVpnService.class);
            dc.setAction(GoblinVpnService.ACTION_DISCONNECT);
            activity.startService(dc);
        } catch (Throwable ignored) {}
    }

    public static synchronized void showSwapDialog(final MainActivity activity, final String swapToken, final JSONArray devices) {
        if (activity == null || activity.isFinishing()) return;
        new Handler(Looper.getMainLooper()).post(new Runnable() {
            @Override
            public void run() {
                if (activity.isFinishing()) return;
                try {
                    if (currentDialog == null || !currentDialog.isShowing()) {
                        currentDialog = new AuthGatekeeperDialog(activity);
                        currentDialog.show();
                    }
                    currentDialog.showDeviceSwapPanel(swapToken, devices);
                } catch (Throwable t) {
                    Log.e(TAG, "Error showing device swap dialog: " + t.getMessage(), t);
                }
            }
        });
    }

    public static synchronized void showDialog(final MainActivity activity, final boolean forceBanMode) {
        if (activity == null || activity.isFinishing()) return;
        new Handler(Looper.getMainLooper()).post(new Runnable() {
            @Override
            public void run() {
                if (activity.isFinishing()) return;
                try {
                    if (currentDialog != null && currentDialog.isShowing()) {
                        if (forceBanMode) currentDialog.showBannedPanel(AppAuthManager.getBanReason(activity));
                        return;
                    }
                    currentDialog = new AuthGatekeeperDialog(activity);
                    currentDialog.show();
                    if (forceBanMode || AppAuthManager.isAccountBanned(activity)) {
                        currentDialog.showBannedPanel(AppAuthManager.getBanReason(activity));
                    }
                } catch (Throwable t) {
                    Log.e(TAG, "Error showing AuthGatekeeperDialog: " + t.getMessage(), t);
                }
            }
        });
    }

    public static boolean isDialogShowing() {
        return currentDialog != null && currentDialog.isShowing();
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.dialog_auth_gatekeeper);
        setCancelable(false);
        setCanceledOnTouchOutside(false);

        Window window = getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new ColorDrawable(Color.parseColor("#080C09")));
            window.setGravity(Gravity.CENTER);
            window.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
            window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                window.clearFlags(WindowManager.LayoutParams.FLAG_TRANSLUCENT_STATUS
                        | WindowManager.LayoutParams.FLAG_TRANSLUCENT_NAVIGATION
                        | WindowManager.LayoutParams.FLAG_FULLSCREEN);
                window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
                window.setStatusBarColor(Color.TRANSPARENT);
                window.setNavigationBarColor(Color.TRANSPARENT);
                window.getDecorView().setSystemUiVisibility(
                        View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                window.getAttributes().layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            }
            if (Build.VERSION.SDK_INT >= 30) {
                try {
                    window.setDecorFitsSystemWindows(false);
                } catch (Throwable ignored) {}
            }
        }

        initViews();
        applyEdgeToEdgeInsets();
        setupListeners();

        if (AppAuthManager.isAccountBanned(activity)) {
            showBannedPanel(AppAuthManager.getBanReason(activity));
        } else {
            AppAuthManager.prewarmAuthTransportAsync(activity);
            String pending = AppAuthManager.getPendingVerifyEmail(activity);
            if (pending != null && !pending.isEmpty()) {
                lastEnteredEmail = pending;
                showVerifyPanel(pending);
            } else {
                setAuthTabMode(false, false);
            }
        }
    }

    private void initViews() {
        StarfieldView authStarfieldView = findViewById(R.id.authStarfieldView);
        if (authStarfieldView != null) {
            authStarfieldView.setStarfieldZoomMode(true);
        }
        layoutAuthScrollContent = findViewById(R.id.layoutAuthScrollContent);
        cardAuthGatekeeperContainer = findViewById(R.id.cardAuthGatekeeperContainer);
        if (cardAuthGatekeeperContainer != null) {
            cardAuthGatekeeperContainer.setMaxWidthDp(440);
        }
        ivAuthBrandLogo = findViewById(R.id.ivAuthBrandLogo);
        if (ivAuthBrandLogo != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            final float cornerPx = 10f * activity.getResources().getDisplayMetrics().density;
            ivAuthBrandLogo.setOutlineProvider(new ViewOutlineProvider() {
                @Override
                public void getOutline(View view, Outline outline) {
                    outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), cornerPx);
                }
            });
            ivAuthBrandLogo.setClipToOutline(true);
        }
        tvAuthTitle = findViewById(R.id.tvAuthTitle);
        setBrandAuthTitle();
        tvAuthSubtitle = findViewById(R.id.tvAuthSubtitle);
        tvAuthStatus = findViewById(R.id.tvAuthStatus);

        panelAuthForms = findViewById(R.id.panelAuthForms);
        authTabTrack = findViewById(R.id.authTabTrack);
        viewAuthTabCapsule = findViewById(R.id.viewAuthTabCapsule);
        tabAuthLogin = findViewById(R.id.tabAuthLogin);
        tabAuthRegister = findViewById(R.id.tabAuthRegister);
        etEmail = findViewById(R.id.etAuthEmail);
        etPassword = findViewById(R.id.etAuthPassword);
        layoutRegisterExtra = findViewById(R.id.layoutRegisterExtra);
        etConfirmPassword = findViewById(R.id.etAuthConfirmPassword);
        etReferralCode = findViewById(R.id.etAuthReferralCode);
        cbRegPrivacy = findViewById(R.id.cbRegPrivacy);
        if (cbRegPrivacy != null) {
            cbRegPrivacy.setChecked(false);
        }
        tvRegPrivacyLabel = findViewById(R.id.tvRegPrivacyLabel);
        cbRegMarketing = findViewById(R.id.cbRegMarketing);
        if (cbRegMarketing != null) {
            cbRegMarketing.setChecked(true);
        }
        tvRegMarketingLabel = findViewById(R.id.tvRegMarketingLabel);
        tvForgotPassword = findViewById(R.id.tvForgotPasswordLink);
        tvGuestModeLink = findViewById(R.id.tvGuestModeLink);
        btnSubmit = findViewById(R.id.btnAuthPrimarySubmit);
        tvSubmitText = findViewById(R.id.tvAuthSubmitText);
        btnGoogleSignIn = findViewById(R.id.btnGoogleSignIn);
        tvGoogleSignInText = findViewById(R.id.tvGoogleSignInText);

        panelForgotPassword = findViewById(R.id.panelForgotPassword);
        etForgotEmail = findViewById(R.id.etForgotEmail);
        btnForgotSubmit = findViewById(R.id.btnForgotSubmit);
        tvForgotSubmitText = findViewById(R.id.tvForgotSubmitText);
        btnForgotBack = findViewById(R.id.btnForgotBack);

        panelVerifyEmail = findViewById(R.id.panelVerifyEmail);
        tvVerifyDesc = findViewById(R.id.tvVerifyDesc);
        etAuthVerifyCode = findViewById(R.id.etAuthVerifyCode);
        btnAuthVerifyCodeSubmit = findViewById(R.id.btnAuthVerifyCodeSubmit);
        btnVerifyCheck = findViewById(R.id.btnVerifyCheck);
        btnVerifyResend = findViewById(R.id.btnVerifyResend);
        tvVerifyResendText = findViewById(R.id.tvVerifyResendText);
        btnVerifyBackToAuth = findViewById(R.id.btnVerifyBackToAuth);

        panelDeviceLimit = findViewById(R.id.panelDeviceLimit);
        layoutSwapDeviceList = findViewById(R.id.layoutSwapDeviceList);
        btnSwapCancel = findViewById(R.id.btnSwapCancel);

        panelBanned = findViewById(R.id.panelBanned);
        tvBannedReason = findViewById(R.id.tvBannedReason);
        btnBannedSupport = findViewById(R.id.btnBannedSupport);
        btnBannedLogout = findViewById(R.id.btnBannedLogout);
    }

    private void setBrandAuthTitle() {
        if (tvAuthTitle == null) return;
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                tvAuthTitle.setTypeface(Typeface.create(Typeface.SANS_SERIF, 750, false));
            } else {
                tvAuthTitle.setTypeface(Typeface.create("sans-serif", Typeface.BOLD));
            }
            tvAuthTitle.getPaint().setFakeBoldText(false);
        } catch (Throwable ignored) {}
        SpannableStringBuilder sb = new SpannableStringBuilder("llazyrinVPN");
        sb.setSpan(new ForegroundColorSpan(Color.parseColor("#F8FAFC")), 0, 8, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        sb.setSpan(new ForegroundColorSpan(Color.parseColor("#34D399")), 8, 11, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        tvAuthTitle.setText(sb);
    }

    private void applyEdgeToEdgeInsets() {
        final View root = findViewById(R.id.layoutAuthGatekeeperRoot);
        if (layoutAuthScrollContent == null) return;
        final float d = activity.getResources().getDisplayMetrics().density;
        final int sidePad = (int) (16f * d);
        final int baseVert = (int) (16f * d);

        int fallbackStatusBar = 0;
        int resId = activity.getResources().getIdentifier("status_bar_height", "dimen", "android");
        if (resId > 0) {
            fallbackStatusBar = activity.getResources().getDimensionPixelSize(resId);
        }
        int fallbackNavBar = (int) (48f * d);
        int navId = activity.getResources().getIdentifier("navigation_bar_height", "dimen", "android");
        if (navId > 0) {
            int measuredNav = activity.getResources().getDimensionPixelSize(navId);
            if (measuredNav > 0) {
                fallbackNavBar = measuredNav;
            }
        }
        final int minTop = fallbackStatusBar + baseVert;
        final int minBottom = fallbackNavBar + (int) (18f * d);
        layoutAuthScrollContent.setPadding(sidePad, minTop, sidePad, minBottom);

        if (root != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT_WATCH) {
            root.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
                @Override
                public WindowInsets onApplyWindowInsets(View v, WindowInsets insets) {
                    int top = minTop;
                    int bottom = minBottom;
                    int left = sidePad;
                    int right = sidePad;
                    if (Build.VERSION.SDK_INT >= 30) {
                        android.graphics.Insets sys = insets.getInsets(
                                WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
                        top = Math.max(minTop, sys.top + baseVert);
                        bottom = Math.max(minBottom, sys.bottom + baseVert);
                        left = Math.max(sidePad, sys.left + sidePad);
                        right = Math.max(sidePad, sys.right + sidePad);
                    } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                        top = Math.max(minTop, insets.getSystemWindowInsetTop() + baseVert);
                        bottom = Math.max(minBottom, insets.getSystemWindowInsetBottom() + baseVert);
                        left = Math.max(sidePad, insets.getSystemWindowInsetLeft() + sidePad);
                        right = Math.max(sidePad, insets.getSystemWindowInsetRight() + sidePad);
                    }
                    layoutAuthScrollContent.setPadding(left, top, right, bottom);
                    return insets;
                }
            });
            root.requestApplyInsets();
        }
    }

    private void setupPrivacyPolicySpan() {
        if (tvRegPrivacyLabel == null) return;
        final String fullText = "Принимаю политику конфиденциальности";
        final String target = "политику конфиденциальности";
        final int start = fullText.indexOf(target);
        final int end = start + target.length();

        SpannableString span = new SpannableString(fullText);
        if (start >= 0) {
            span.setSpan(new ClickableSpan() {
                @Override
                public void onClick(View widget) {
                    HapticFeedbackHelper.performTick(widget);
                    new PrivacyPolicyDialog(activity).show();
                }

                @Override
                public void updateDrawState(TextPaint ds) {
                    ds.setColor(Color.parseColor("#34D399"));
                    ds.setUnderlineText(true);
                }
            }, start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            span.setSpan(new ForegroundColorSpan(Color.parseColor("#34D399")), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            span.setSpan(new StyleSpan(Typeface.BOLD), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        tvRegPrivacyLabel.setText(span);
        tvRegPrivacyLabel.setHighlightColor(Color.TRANSPARENT);
        tvRegPrivacyLabel.setOnTouchListener(new View.OnTouchListener() {
            private float downX, downY;
            @Override
            public boolean onTouch(View v, MotionEvent event) {
                int act = event.getActionMasked();
                if (act == MotionEvent.ACTION_DOWN) {
                    downX = event.getX();
                    downY = event.getY();
                    return true;
                }
                if (act == MotionEvent.ACTION_UP) {
                    float dx = Math.abs(event.getX() - downX);
                    float dy = Math.abs(event.getY() - downY);
                    if (dx > 36 || dy > 36) {
                        return false;
                    }
                    TextView tv = (TextView) v;
                    Layout layout = tv.getLayout();
                    if (layout != null) {
                        int x = (int) event.getX() - tv.getTotalPaddingLeft() + tv.getScrollX();
                        int y = (int) event.getY() - tv.getTotalPaddingTop() + tv.getScrollY();
                        int line = layout.getLineForVertical(y);
                        int off = layout.getOffsetForHorizontal(line, x);
                        if (start >= 0 && off >= start && off <= end) {
                            HapticFeedbackHelper.performTick(tv);
                            new PrivacyPolicyDialog(activity).show();
                            return true;
                        }
                    }
                    if (cbRegPrivacy != null) {
                        cbRegPrivacy.toggle();
                        HapticFeedbackHelper.performToggle(cbRegPrivacy, cbRegPrivacy.isChecked());
                    }
                    return true;
                }
                return false;
            }
        });
    }

    private void setupListeners() {
        tabAuthLogin.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                HapticFeedbackHelper.performTick(v);
                setAuthTabMode(false, true);
            }
        });
        tabAuthRegister.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                HapticFeedbackHelper.performTick(v);
                setAuthTabMode(true, true);
            }
        });

        setupPrivacyPolicySpan();
        if (cbRegPrivacy != null) {
            cbRegPrivacy.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    HapticFeedbackHelper.performToggle(v, cbRegPrivacy.isChecked());
                }
            });
        }
        if (tvRegMarketingLabel != null && cbRegMarketing != null) {
            tvRegMarketingLabel.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    cbRegMarketing.toggle();
                    HapticFeedbackHelper.performToggle(cbRegMarketing, cbRegMarketing.isChecked());
                }
            });
            cbRegMarketing.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    HapticFeedbackHelper.performToggle(v, cbRegMarketing.isChecked());
                }
            });
        }

        tvForgotPassword.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                HapticFeedbackHelper.performTick(v);
                showForgotPasswordPrompt();
            }
        });

        if (tvGuestModeLink != null) {
            tvGuestModeLink.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    HapticFeedbackHelper.performSoftTap(v);
                    handleGuestModeClick();
                }
            });
        }

        if (btnGoogleSignIn != null) {
            btnGoogleSignIn.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    HapticFeedbackHelper.performSoftTap(v);
                    handleGoogleSignInClick();
                }
            });
        }

        if (btnForgotSubmit != null) {
            btnForgotSubmit.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    HapticFeedbackHelper.performSoftTap(v);
                    handleForgotPasswordSubmit();
                }
            });
        }
        if (btnForgotBack != null) {
            btnForgotBack.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    HapticFeedbackHelper.performTick(v);
                    beginCardTransition();
                    showPanel(panelAuthForms);
                    setAuthTabMode(false, false);
                }
            });
        }

        btnSubmit.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                HapticFeedbackHelper.performSoftTap(v);
                handleSubmit();
            }
        });

        if (btnAuthVerifyCodeSubmit != null) {
            btnAuthVerifyCodeSubmit.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    HapticFeedbackHelper.performSoftTap(v);
                    handleVerifyCodeSubmit();
                }
            });
        }

        btnVerifyCheck.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { handleVerifyCheck(); }
        });

        btnVerifyResend.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { handleResendVerification(); }
        });

        btnVerifyBackToAuth.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                AppAuthManager.setPendingVerifyEmail(activity, "");
                showPanel(panelAuthForms);
                setAuthTabMode(false, false);
            }
        });

        btnSwapCancel.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                pendingSwapToken = "";
                showPanel(panelAuthForms);
            }
        });

        btnBannedSupport.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                try {
                    activity.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse("https://t.me/llazyrin")));
                } catch (Exception ignored) {}
            }
        });

        btnBannedLogout.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                HapticFeedbackHelper.performTick(v);
                AppAuthManager.logout(activity);
                AppAuthManager.prewarmAuthTransportAsync(activity);
                showPanel(panelAuthForms);
                setAuthTabMode(false, false);
                setBrandAuthTitle();
                tvAuthSubtitle.setText("Войдите под другим аккаунтом");
            }
        });
    }

    private void beginCardTransition() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT && cardAuthGatekeeperContainer != null) {
            try {
                AutoTransition transition = new AutoTransition();
                transition.setDuration(220L);
                transition.setInterpolator(new DecelerateInterpolator());
                TransitionManager.beginDelayedTransition(cardAuthGatekeeperContainer, transition);
            } catch (Throwable ignored) {}
        }
    }

    private void showPanel(View target) {
        panelAuthForms.setVisibility(target == panelAuthForms ? View.VISIBLE : View.GONE);
        panelVerifyEmail.setVisibility(target == panelVerifyEmail ? View.VISIBLE : View.GONE);
        panelDeviceLimit.setVisibility(target == panelDeviceLimit ? View.VISIBLE : View.GONE);
        panelBanned.setVisibility(target == panelBanned ? View.VISIBLE : View.GONE);
        if (panelForgotPassword != null) {
            panelForgotPassword.setVisibility(target == panelForgotPassword ? View.VISIBLE : View.GONE);
        }
        tvAuthStatus.setVisibility(View.GONE);
    }

    private void setAuthTabMode(boolean register) {
        setAuthTabMode(register, true);
    }

    private void setAuthTabMode(final boolean register, final boolean animate) {
        boolean modeChanged = (isRegisterMode != register);
        if (animate && modeChanged && Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT
                && cardAuthGatekeeperContainer != null) {
            try {
                AutoTransition transition = new AutoTransition();
                transition.setDuration(220L);
                transition.setInterpolator(new DecelerateInterpolator());
                TransitionManager.beginDelayedTransition(cardAuthGatekeeperContainer, transition);
            } catch (Throwable ignored) {}
        }

        isRegisterMode = register;
        setBrandAuthTitle();
        showPanel(panelAuthForms);
        updateAuthCapsulePosition(register, animate && modeChanged);
        animateAuthTabColors(register, animate && modeChanged);

        if (register) {
            if (animate && modeChanged) {
                layoutRegisterExtra.animate().cancel();
                layoutRegisterExtra.setAlpha(0f);
                layoutRegisterExtra.setVisibility(View.VISIBLE);
                layoutRegisterExtra.animate()
                        .alpha(1f)
                        .setDuration(220L)
                        .setInterpolator(new DecelerateInterpolator())
                        .start();
            } else {
                layoutRegisterExtra.setAlpha(1f);
                layoutRegisterExtra.setVisibility(View.VISIBLE);
            }
            if (tvGuestModeLink != null) {
                tvGuestModeLink.setVisibility(View.VISIBLE);
            }
            tvForgotPassword.setVisibility(View.INVISIBLE);
            tvSubmitText.setText("Создать аккаунт");
            tvAuthSubtitle.setText("Регистрация за 15 секунд • Подтвердите почту");
        } else {
            layoutRegisterExtra.animate().cancel();
            layoutRegisterExtra.setAlpha(1f);
            layoutRegisterExtra.setVisibility(View.GONE);
            if (tvGuestModeLink != null) {
                tvGuestModeLink.setVisibility(View.VISIBLE);
            }
            tvForgotPassword.setVisibility(View.VISIBLE);
            tvSubmitText.setText("Войти в аккаунт");
            tvAuthSubtitle.setText("Вход в ваш аккаунт llazyrinVPN");
        }
    }

    private void updateAuthCapsulePosition(final boolean register, final boolean animate) {
        if (authTabTrack == null || viewAuthTabCapsule == null) return;
        authTabTrack.post(new Runnable() {
            @Override
            public void run() {
                int innerWidth = authTabTrack.getWidth() - authTabTrack.getPaddingStart() - authTabTrack.getPaddingEnd();
                if (innerWidth <= 0) return;
                int halfWidth = innerWidth / 2;
                ViewGroup.LayoutParams lp = viewAuthTabCapsule.getLayoutParams();
                if (lp != null && lp.width != halfWidth) {
                    lp.width = halfWidth;
                    viewAuthTabCapsule.setLayoutParams(lp);
                }
                float targetX = register ? (innerWidth - halfWidth) : 0f;
                viewAuthTabCapsule.animate().cancel();
                if (animate) {
                    viewAuthTabCapsule.animate()
                            .translationX(targetX)
                            .setDuration(220L)
                            .setInterpolator(new DecelerateInterpolator())
                            .start();
                } else {
                    viewAuthTabCapsule.setTranslationX(targetX);
                }
            }
        });
    }

    private void animateAuthTabColors(final boolean register, boolean animate) {
        if (tabAuthLogin == null || tabAuthRegister == null) return;
        if (tabColorAnimator != null) {
            tabColorAnimator.cancel();
            tabColorAnimator = null;
        }
        if (!animate) {
            tabAuthLogin.setTextColor(register ? COLOR_TAB_INACTIVE : COLOR_TAB_ACTIVE);
            tabAuthRegister.setTextColor(register ? COLOR_TAB_ACTIVE : COLOR_TAB_INACTIVE);
            return;
        }
        final int loginStart = tabAuthLogin.getCurrentTextColor();
        final int loginEnd = register ? COLOR_TAB_INACTIVE : COLOR_TAB_ACTIVE;
        final int regStart = tabAuthRegister.getCurrentTextColor();
        final int regEnd = register ? COLOR_TAB_ACTIVE : COLOR_TAB_INACTIVE;
        final ArgbEvaluator eval = new ArgbEvaluator();
        tabColorAnimator = ValueAnimator.ofFloat(0f, 1f);
        tabColorAnimator.setDuration(220L);
        tabColorAnimator.setInterpolator(new DecelerateInterpolator());
        tabColorAnimator.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            @Override
            public void onAnimationUpdate(ValueAnimator animation) {
                float f = animation.getAnimatedFraction();
                tabAuthLogin.setTextColor((Integer) eval.evaluate(f, loginStart, loginEnd));
                tabAuthRegister.setTextColor((Integer) eval.evaluate(f, regStart, regEnd));
            }
        });
        tabColorAnimator.start();
    }

    private void showStatus(String msg, boolean isSuccess) {
        tvAuthStatus.setVisibility(View.VISIBLE);
        tvAuthStatus.setText(msg);
        if (isSuccess) {
            tvAuthStatus.setBackgroundColor(Color.parseColor("#2410B981"));
            tvAuthStatus.setTextColor(Color.parseColor("#6EE7B7"));
        } else {
            tvAuthStatus.setBackgroundColor(Color.parseColor("#26EF4444"));
            tvAuthStatus.setTextColor(Color.parseColor("#FCA5A5"));
        }
    }

    private void handleSubmit() {
        final String email = etEmail.getText().toString().trim();
        final String password = etPassword.getText().toString();

        if (email.isEmpty() || !email.contains("@")) {
            showStatus("Введите корректный адрес электронной почты", false);
            return;
        }
        if (password.length() < 8) {
            showStatus("Пароль должен содержать минимум 8 символов", false);
            return;
        }

        lastEnteredEmail = email;
        lastEnteredPassword = password;

        if (isRegisterMode) {
            String confirm = etConfirmPassword.getText().toString();
            String ref = etReferralCode.getText().toString().trim();
            if (!password.equals(confirm)) {
                showStatus("Пароли не совпадают", false);
                return;
            }
            if (!ref.isEmpty() && AppAuthManager.isOwnReferralCode(activity, ref)) {
                String msg = "Нельзя активировать собственный реферальный код";
                showStatus(msg, false);
                Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show();
                return;
            }
            if (!cbRegPrivacy.isChecked()) {
                showStatus("Необходимо принять политику конфиденциальности", false);
                return;
            }

            btnSubmit.setEnabled(false);
            tvSubmitText.setText("Регистрация...");
            AppAuthManager.register(activity, email, password, confirm, ref, true, cbRegMarketing.isChecked(),
                    new AppAuthManager.AuthCallback() {
                        @Override
                        public void onResult(AppAuthManager.AuthResult res) {
                            btnSubmit.setEnabled(true);
                            tvSubmitText.setText("Создать аккаунт");
                            if (res.isBanned) {
                                showBannedPanel(res.banReason);
                                return;
                            }
                            if (res.ok) {
                                showVerifyPanel(email);
                                startResendCooldown();
                            } else {
                                showStatus(res.message, false);
                            }
                        }
                    });
        } else {
            btnSubmit.setEnabled(false);
            tvSubmitText.setText("Вход...");
            AppAuthManager.login(activity, email, password, new AppAuthManager.AuthCallback() {
                @Override
                public void onResult(AppAuthManager.AuthResult res) {
                    btnSubmit.setEnabled(true);
                    tvSubmitText.setText("Войти в аккаунт");
                    handleLoginOutcome(email, res);
                }
            });
        }
    }

    private void handleLoginOutcome(String email, AppAuthManager.AuthResult res) {
        handleLoginOutcome(res, email);
    }

    private void handleLoginOutcome(AppAuthManager.AuthResult res, String email) {
        if (res == null) {
            showStatus("Проблема с подключением к серверу. Повторите попытку немного позднее.", false);
            return;
        }
        if (res.isBanned) {
            showBannedPanel(res.banReason);
            return;
        }
        if ("ERR_EMAIL_NOT_VERIFIED".equals(res.errorCode) || res.requiresVerification) {
            showVerifyPanel(email);
            return;
        }
        if (("ERR_MAX_DEVICES_EXCEEDED".equals(res.errorCode) || "ERR_DEVICE_LIMIT".equals(res.errorCode))
                && res.swapToken != null && !res.swapToken.isEmpty()) {
            showDeviceSwapPanel(res.swapToken, res.devices);
            return;
        }
        if (res.ok) {
            completeAuthSuccess();
        } else {
            String msg = (res.message != null && !res.message.trim().isEmpty())
                    ? res.message
                    : "Проблема с подключением к серверу. Повторите попытку немного позднее.";
            showStatus(msg, false);
        }
    }

    private AppAuthManager.GoogleLoopbackServer activeLoopbackServer;
    private boolean googleExchangeInFlight = false;
    private String pendingOAuthState = "";
    private String pendingPkceVerifier = "";
    private String pendingGoogleReferral = "";

    private void stopActiveLoopbackServer() {
        if (activeLoopbackServer != null) {
            try { activeLoopbackServer.close(); } catch (Throwable ignored) {}
            activeLoopbackServer = null;
        }
    }

    @Override
    protected void onStop() {
        super.onStop();
        // Keep activeLoopbackServer alive while Chrome Custom Tab is foregrounded;
        // cleanup happens when dialog finishes or starts a new sign-in.
    }

    public static synchronized void handleGoogleCallback(final MainActivity activity, final String handoff, final String error) {
        handleGoogleCallback(activity, handoff, error, false);
    }

    public static synchronized void handleGoogleCallback(final MainActivity activity, final String handoff, final String error, final boolean localLoopbackOnly) {
        if (activity == null || activity.isFinishing()) return;
        new Handler(Looper.getMainLooper()).post(new Runnable() {
            @Override
            public void run() {
                if (activity.isFinishing()) return;
                try {
                    if (currentDialog == null || !currentDialog.isShowing()) {
                        if (localLoopbackOnly) {
                            return;
                        }
                        currentDialog = new AuthGatekeeperDialog(activity);
                        currentDialog.show();
                    }
                    if (AppAuthManager.isAccountBanned(activity)) {
                        currentDialog.showBannedPanel(AppAuthManager.getBanReason(activity));
                        return;
                    }
                    if (localLoopbackOnly) {
                        if (currentDialog.googleExchangeInFlight || currentDialog.activeLoopbackServer != null) {
                            currentDialog.showStatus("Завершаем вход через Google...", true);
                        }
                        return;
                    }
                    currentDialog.processGoogleCallback(handoff, error);
                } catch (Throwable t) {
                    Log.e(TAG, "Error handling Google callback: " + t.getMessage(), t);
                }
            }
        });
    }

    private void processGoogleCallback(String handoff, String error) {
        showPanel(panelAuthForms);
        setAuthTabMode(false, false);
        if (error != null && !error.trim().isEmpty()) {
            showStatus(formatGoogleCallbackError(error.trim()), false);
            return;
        }
        if (handoff == null || handoff.trim().isEmpty()) {
            showStatus("Не получен токен входа через Google. Повторите попытку.", false);
            return;
        }
        if (btnGoogleSignIn != null) btnGoogleSignIn.setEnabled(false);
        if (tvGoogleSignInText != null) tvGoogleSignInText.setText("Завершение входа...");
        showStatus("Завершаем вход через Google...", true);
        String deviceModel = Build.MANUFACTURER + " " + Build.MODEL;
        AppAuthManager.exchangeGoogleHandoff(activity, handoff.trim(), deviceModel, new AppAuthManager.AuthCallback() {
            @Override
            public void onResult(AppAuthManager.AuthResult res) {
                if (btnGoogleSignIn != null) btnGoogleSignIn.setEnabled(true);
                if (tvGoogleSignInText != null) tvGoogleSignInText.setText("Войти через Google");
                handleLoginOutcome(res, "");
            }
        });
    }

    private static String formatGoogleCallbackError(String error) {
        if ("access_denied".equalsIgnoreCase(error) || "cancelled".equalsIgnoreCase(error)) {
            return "Вход через Google отменён.";
        }
        if ("ERR_GOOGLE_NOT_CONFIGURED".equalsIgnoreCase(error)) {
            return "Вход через Google временно недоступен.";
        }
        if ("ERR_ACCOUNT_BANNED".equalsIgnoreCase(error)) {
            return "Аккаунт заблокирован администратором.";
        }
        if (error.startsWith("ERR_")) {
            return "Не удалось выполнить вход через Google. Повторите попытку немного позднее.";
        }
        return error;
    }

    private void handleGoogleSignInClick() {
        String ref = "";
        if (isRegisterMode && etReferralCode != null && etReferralCode.getText() != null) {
            ref = etReferralCode.getText().toString().trim();
            if (!ref.isEmpty() && AppAuthManager.isOwnReferralCode(activity, ref)) {
                String msg = "Нельзя активировать собственный реферальный код";
                showStatus(msg, false);
                Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show();
                return;
            }
        }
        stopActiveLoopbackServer();
        googleExchangeInFlight = false;
        pendingOAuthState = "";
        pendingPkceVerifier = "";
        pendingGoogleReferral = ref;

        final String pkceVerifier;
        final String pkceChallenge;
        final String loopbackRedirectUri;
        try {
            pkceVerifier = AppAuthManager.generatePkceVerifier();
            pkceChallenge = AppAuthManager.computePkceChallengeS256(pkceVerifier);
            activeLoopbackServer = new AppAuthManager.GoogleLoopbackServer(new AppAuthManager.GoogleLoopbackCallback() {
                @Override
                public void onResult(String state, String code, String error) {
                    onGoogleLoopbackCompleted(state, code, error);
                }
            });
            loopbackRedirectUri = activeLoopbackServer.getRedirectUri();
            pendingPkceVerifier = pkceVerifier;
        } catch (Throwable t) {
            stopActiveLoopbackServer();
            showStatus("Не удалось подготовить безопасный вход через Google", false);
            return;
        }

        if (btnGoogleSignIn != null) btnGoogleSignIn.setEnabled(false);
        if (tvGoogleSignInText != null) tvGoogleSignInText.setText("Подключение к Google...");
        tvAuthStatus.setVisibility(View.GONE);
        final String deviceModel = Build.MANUFACTURER + " " + Build.MODEL;
        AppAuthManager.startGoogleAuth(activity, deviceModel, ref, loopbackRedirectUri, pkceChallenge, new AppAuthManager.AuthCallback() {
            @Override
            public void onResult(AppAuthManager.AuthResult res) {
                if (btnGoogleSignIn != null) btnGoogleSignIn.setEnabled(true);
                if (tvGoogleSignInText != null) tvGoogleSignInText.setText("Войти через Google");
                if (res == null) {
                    stopActiveLoopbackServer();
                    showStatus("Проблема со входом — не удалось связаться с сервером. Повторите попытку немного позднее.", false);
                    return;
                }
                if (res.isBanned) {
                    stopActiveLoopbackServer();
                    showBannedPanel(res.banReason);
                    return;
                }
                if (res.ok && res.authUrl != null && !res.authUrl.trim().isEmpty()) {
                    pendingOAuthState = res.oauthState != null ? res.oauthState : "";
                    if (!activity.launchCustomTabUrl(res.authUrl.trim())) {
                        stopActiveLoopbackServer();
                        showStatus("Не удалось открыть браузер для входа через Google", false);
                    }
                } else {
                    stopActiveLoopbackServer();
                    String msg = (res.message != null && !res.message.trim().isEmpty())
                            ? res.message
                            : "Вход через Google временно недоступен";
                    showStatus(msg, false);
                }
            }
        });
    }

    private void onGoogleLoopbackCompleted(String state, String code, String error) {
        stopActiveLoopbackServer();
        if (error != null && !error.trim().isEmpty()) {
            googleExchangeInFlight = false;
            if (!"timeout".equalsIgnoreCase(error.trim())) {
                showStatus(formatGoogleCallbackError(error.trim()), false);
            }
            return;
        }
        if (code == null || code.trim().isEmpty() || state == null || state.trim().isEmpty()) {
            googleExchangeInFlight = false;
            showStatus("Не получен код авторизации Google. Повторите попытку.", false);
            return;
        }
        if (pendingOAuthState != null && !pendingOAuthState.isEmpty() && !pendingOAuthState.equals(state.trim())) {
            googleExchangeInFlight = false;
            showStatus("Ошибка проверки состояния входа Google. Повторите попытку.", false);
            return;
        }
        googleExchangeInFlight = true;
        if (btnGoogleSignIn != null) btnGoogleSignIn.setEnabled(false);
        if (tvGoogleSignInText != null) tvGoogleSignInText.setText("Завершение входа...");
        showStatus("Завершаем вход через Google...", true);
        String deviceModel = Build.MANUFACTURER + " " + Build.MODEL;
        AppAuthManager.exchangeGoogleCode(activity, state.trim(), code.trim(), pendingPkceVerifier, deviceModel, pendingGoogleReferral,
                new AppAuthManager.AuthCallback() {
                    @Override
                    public void onResult(AppAuthManager.AuthResult res) {
                        googleExchangeInFlight = false;
                        if (btnGoogleSignIn != null) btnGoogleSignIn.setEnabled(true);
                        if (tvGoogleSignInText != null) tvGoogleSignInText.setText("Войти через Google");
                        handleLoginOutcome(res, "");
                    }
                });
    }

    private void handleGuestModeClick() {
        stopActiveLoopbackServer();
        if (AppAuthManager.isAccountBanned(activity)) {
            showBannedPanel(AppAuthManager.getBanReason(activity));
            return;
        }
        if (!AppAuthManager.enterGuestMode(activity)) {
            showStatus("Не удалось активировать гостевой режим", false);
            return;
        }
        try {
            if (resendTimer != null) resendTimer.cancel();
            if (tabColorAnimator != null) tabColorAnimator.cancel();
            dismiss();
            currentDialog = null;
            Toast.makeText(activity, "Гостевой режим активирован", Toast.LENGTH_SHORT).show();
            activity.onGuestModeEntered();
        } catch (Throwable t) {
            Log.e(TAG, "Error entering guest mode: " + t.getMessage(), t);
        }
    }

    private void showVerifyPanel(String email) {
        showPanel(panelVerifyEmail);
        tvAuthTitle.setText("Подтвердите почту");
        tvAuthSubtitle.setText(email);
        if (etAuthVerifyCode != null) {
            etAuthVerifyCode.setText("");
        }
        tvVerifyDesc.setText("Мы отправили письмо с 6-значным кодом и ссылкой подтверждения на " + email
                + ".\n\nВведите 6-значный код из письма ниже или перейдите по ссылке (откроется личный кабинет llazyrin.online).");
    }

    private void handleVerifyCodeSubmit() {
        String targetEmail = (lastEnteredEmail != null && !lastEnteredEmail.isEmpty())
                ? lastEnteredEmail : AppAuthManager.getPendingVerifyEmail(activity);
        if ((targetEmail == null || targetEmail.isEmpty()) && etEmail != null) {
            targetEmail = etEmail.getText().toString().trim();
        }
        if (targetEmail == null || targetEmail.isEmpty()) {
            showStatus("Укажите email для подтверждения", false);
            return;
        }
        String code = etAuthVerifyCode != null && etAuthVerifyCode.getText() != null
                ? etAuthVerifyCode.getText().toString().trim() : "";
        if (code.length() != 6 || !code.matches("\\d{6}")) {
            showStatus("Введите корректный 6-значный код из письма", false);
            return;
        }
        final String emailToVerify = targetEmail;
        if (btnAuthVerifyCodeSubmit != null) {
            btnAuthVerifyCodeSubmit.setEnabled(false);
            btnAuthVerifyCodeSubmit.setText("Проверка...");
        }
        AppAuthManager.verifyEmailCode(activity, emailToVerify, code, new AppAuthManager.AuthCallback() {
            @Override
            public void onResult(AppAuthManager.AuthResult res) {
                if (btnAuthVerifyCodeSubmit != null) {
                    btnAuthVerifyCodeSubmit.setEnabled(true);
                    btnAuthVerifyCodeSubmit.setText("Подтвердить кодом");
                }
                if (res.ok) {
                    completeAuthSuccess();
                } else {
                    handleLoginOutcome(emailToVerify, res);
                }
            }
        });
    }

    private void handleVerifyCheck() {
        if (lastEnteredEmail == null || lastEnteredEmail.isEmpty()) {
            lastEnteredEmail = AppAuthManager.getPendingVerifyEmail(activity);
        }
        if (lastEnteredPassword == null || lastEnteredPassword.isEmpty()) {
            showPanel(panelAuthForms);
            setAuthTabMode(false, false);
            if (lastEnteredEmail != null) etEmail.setText(lastEnteredEmail);
            showStatus("Почта подтверждена? Введите пароль для входа.", true);
            return;
        }
        btnVerifyCheck.setEnabled(false);
        AppAuthManager.login(activity, lastEnteredEmail, lastEnteredPassword, new AppAuthManager.AuthCallback() {
            @Override
            public void onResult(AppAuthManager.AuthResult res) {
                btnVerifyCheck.setEnabled(true);
                if (res.ok) {
                    completeAuthSuccess();
                } else if ("ERR_EMAIL_NOT_VERIFIED".equals(res.errorCode)) {
                    showStatus("Почта ещё не подтверждена. Проверьте папку «Входящие» и «Спам».", false);
                } else {
                    handleLoginOutcome(lastEnteredEmail, res);
                }
            }
        });
    }

    private void handleResendVerification() {
        final String targetEmail = (lastEnteredEmail != null && !lastEnteredEmail.isEmpty())
                ? lastEnteredEmail : etEmail.getText().toString().trim();
        if (targetEmail.isEmpty()) {
            showStatus("Укажите email для повторной отправки", false);
            return;
        }
        btnVerifyResend.setEnabled(false);
        AppAuthManager.resendVerification(activity, targetEmail, new AppAuthManager.AuthCallback() {
            @Override
            public void onResult(AppAuthManager.AuthResult res) {
                if (res.ok) {
                    showStatus(res.message, true);
                    startResendCooldown();
                } else {
                    btnVerifyResend.setEnabled(true);
                    showStatus(res.message, false);
                }
            }
        });
    }

    private void startResendCooldown() {
        if (resendTimer != null) resendTimer.cancel();
        btnVerifyResend.setEnabled(false);
        resendTimer = new CountDownTimer(60000L, 1000L) {
            @Override public void onTick(long ms) {
                tvVerifyResendText.setText("Повторно через " + ((ms / 1000L) + 1) + " сек.");
            }
            @Override public void onFinish() {
                btnVerifyResend.setEnabled(true);
                tvVerifyResendText.setText("Отправить письмо повторно");
            }
        };
        resendTimer.start();
    }

    private void showDeviceSwapPanel(final String swapToken, JSONArray devices) {
        pendingSwapToken = swapToken;
        showPanel(panelDeviceLimit);
        tvAuthTitle.setText("Лимит 3 устройства");
        tvAuthSubtitle.setText("Замените одно из старых устройств");
        layoutSwapDeviceList.removeAllViews();

        if (devices == null) return;
        float d = activity.getResources().getDisplayMetrics().density;
        for (int i = 0; i < devices.length(); i++) {
            final JSONObject dev = devices.optJSONObject(i);
            if (dev == null) continue;
            final int slot = dev.optInt("slot_index", i + 1);
            final String devId = dev.optString("device_id", "");
            String model = dev.optString("device_model", "Android");

            LinearLayout row = new LinearLayout(activity);
            row.setOrientation(LinearLayout.VERTICAL);
            row.setBackgroundResource(R.drawable.bg_settings_glass_card);
            int pad = (int) (12 * d);
            row.setPadding(pad, pad, pad, pad);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.bottomMargin = (int) (8 * d);
            row.setLayoutParams(lp);

            TextView tv = new TextView(activity);
            tv.setText("Слот #" + slot + " • " + model + "\nЗаменить и войти →");
            tv.setTextColor(Color.parseColor("#34D399"));
            tv.setTextSize(13.5f);
            row.addView(tv);

            row.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    AppAuthManager.swapDevice(activity, pendingSwapToken, slot, devId, new AppAuthManager.AuthCallback() {
                        @Override public void onResult(AppAuthManager.AuthResult res) {
                            if (res.ok) {
                                completeAuthSuccess();
                            } else {
                                showStatus(res.message, false);
                            }
                        }
                    });
                }
            });
            layoutSwapDeviceList.addView(row);
        }
    }

    private void showBannedPanel(String reason) {
        showPanel(panelBanned);
        tvAuthTitle.setText("Доступ закрыт");
        tvAuthSubtitle.setText("Аккаунт заблокирован");
        tvBannedReason.setText("Доступ к приложению полностью закрыт администратором.\n\nПричина: "
                + (reason != null && !reason.isEmpty() ? reason : "Нарушение правил"));
    }

    private void showForgotPasswordPrompt() {
        beginCardTransition();
        if (panelForgotPassword != null) {
            showPanel(panelForgotPassword);
            tvAuthTitle.setText("Сброс пароля");
            tvAuthSubtitle.setText("Восстановление доступа к аккаунту");
            if (etForgotEmail != null && etEmail != null) {
                String currentEmail = etEmail.getText().toString().trim();
                if (!currentEmail.isEmpty()) {
                    etForgotEmail.setText(currentEmail);
                    etForgotEmail.setSelection(currentEmail.length());
                }
            }
            if (tvForgotSubmitText != null) {
                tvForgotSubmitText.setText("Отправить ссылку");
            }
            if (btnForgotSubmit != null) {
                btnForgotSubmit.setEnabled(true);
            }
        }
    }

    private void handleForgotPasswordSubmit() {
        if (etForgotEmail == null) return;
        final String em = etForgotEmail.getText().toString().trim();
        if (em.isEmpty() || !em.contains("@")) {
            showStatus("Введите корректный адрес электронной почты", false);
            return;
        }
        if (btnForgotSubmit != null) btnForgotSubmit.setEnabled(false);
        if (tvForgotSubmitText != null) tvForgotSubmitText.setText("Отправка...");

        AppAuthManager.forgotPassword(activity, em, new AppAuthManager.AuthCallback() {
            @Override
            public void onResult(AppAuthManager.AuthResult res) {
                if (btnForgotSubmit != null) btnForgotSubmit.setEnabled(true);
                if (tvForgotSubmitText != null) tvForgotSubmitText.setText("Отправить ссылку");
                if (res.ok) {
                    HapticFeedbackHelper.performSuccess(activity);
                    showStatus(res.message != null && !res.message.isEmpty()
                            ? res.message
                            : "Ссылка для сброса пароля отправлена на " + em, true);
                } else {
                    showStatus(res.message != null ? res.message : "Не удалось отправить письмо", false);
                }
            }
        });
    }

    private void completeAuthSuccess() {
        stopActiveLoopbackServer();
        try {
            if (resendTimer != null) resendTimer.cancel();
            if (tabColorAnimator != null) tabColorAnimator.cancel();
            dismiss();
            currentDialog = null;
            Toast.makeText(activity, "✓ Добро пожаловать в llazyrinVPN!", Toast.LENGTH_SHORT).show();
            activity.onAccountAuthenticated();
        } catch (Throwable t) {
            Log.e(TAG, "Error completing auth: " + t.getMessage(), t);
        }
    }

    @Override
    public void onBackPressed() {
        if (panelForgotPassword != null && panelForgotPassword.getVisibility() == View.VISIBLE) {
            HapticFeedbackHelper.performTick(panelForgotPassword);
            beginCardTransition();
            showPanel(panelAuthForms);
            setAuthTabMode(false, false);
            return;
        }
        // Non-dismissible: user must authenticate / verify / cannot bypass ban screen
    }
}
