package ru.llazyrin.goblinvpn.ui;

import android.animation.ArgbEvaluator;
import android.animation.ValueAnimator;
import android.app.AlertDialog;
import android.app.Dialog;
import android.content.DialogInterface;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.CountDownTimer;
import android.os.Handler;
import android.os.Looper;
import android.transition.AutoTransition;
import android.transition.TransitionManager;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.view.animation.DecelerateInterpolator;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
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

    private LinearLayout cardAuthGatekeeperContainer;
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
    private TextView tvForgotPassword;
    private FrameLayout btnSubmit;
    private TextView tvSubmitText;

    private LinearLayout panelVerifyEmail;
    private TextView tvVerifyDesc;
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
        super(activity, android.R.style.Theme_Black_NoTitleBar_Fullscreen);
        this.activity = activity;
    }

    public static synchronized void checkAndShowIfNeeded(final MainActivity activity) {
        if (activity == null || activity.isFinishing()) return;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR1 && activity.isDestroyed()) return;

        if (AppAuthManager.isAccountBanned(activity)) {
            forceDisconnectVpn(activity);
            showDialog(activity, true);
            return;
        }

        if (!AppAuthManager.isLoggedInAndVerified(activity)) {
            forceDisconnectVpn(activity);
            showDialog(activity, false);
            return;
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
            window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            window.setGravity(Gravity.CENTER);
            window.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
            window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        }

        initViews();
        setupListeners();

        if (AppAuthManager.isAccountBanned(activity)) {
            showBannedPanel(AppAuthManager.getBanReason(activity));
        } else {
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
        cardAuthGatekeeperContainer = findViewById(R.id.cardAuthGatekeeperContainer);
        tvAuthTitle = findViewById(R.id.tvAuthTitle);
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
        tvRegPrivacyLabel = findViewById(R.id.tvRegPrivacyLabel);
        cbRegMarketing = findViewById(R.id.cbRegMarketing);
        tvForgotPassword = findViewById(R.id.tvForgotPasswordLink);
        btnSubmit = findViewById(R.id.btnAuthPrimarySubmit);
        tvSubmitText = findViewById(R.id.tvAuthSubmitText);

        panelVerifyEmail = findViewById(R.id.panelVerifyEmail);
        tvVerifyDesc = findViewById(R.id.tvVerifyDesc);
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

    private void setupListeners() {
        tabAuthLogin.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { setAuthTabMode(false, true); }
        });
        tabAuthRegister.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { setAuthTabMode(true, true); }
        });

        tvRegPrivacyLabel.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                new PrivacyPolicyDialog(activity).show();
            }
        });

        tvForgotPassword.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showForgotPasswordPrompt(); }
        });

        btnSubmit.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { handleSubmit(); }
        });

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
                AppAuthManager.logout(activity);
                showPanel(panelAuthForms);
                setAuthTabMode(false, false);
                tvAuthTitle.setText("llazyrinVPN");
                tvAuthSubtitle.setText("Войдите под другим аккаунтом");
            }
        });
    }

    private void showPanel(View target) {
        panelAuthForms.setVisibility(target == panelAuthForms ? View.VISIBLE : View.GONE);
        panelVerifyEmail.setVisibility(target == panelVerifyEmail ? View.VISIBLE : View.GONE);
        panelDeviceLimit.setVisibility(target == panelDeviceLimit ? View.VISIBLE : View.GONE);
        panelBanned.setVisibility(target == panelBanned ? View.VISIBLE : View.GONE);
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
            tvForgotPassword.setVisibility(View.GONE);
            tvSubmitText.setText("Создать аккаунт");
            tvAuthSubtitle.setText("Регистрация за 15 секунд • Подтвердите почту");
        } else {
            layoutRegisterExtra.animate().cancel();
            layoutRegisterExtra.setAlpha(1f);
            layoutRegisterExtra.setVisibility(View.GONE);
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
        if (res.isBanned) {
            showBannedPanel(res.banReason);
            return;
        }
        if ("ERR_EMAIL_NOT_VERIFIED".equals(res.errorCode) || res.requiresVerification) {
            showVerifyPanel(email);
            return;
        }
        if ("ERR_MAX_DEVICES_EXCEEDED".equals(res.errorCode) && res.swapToken != null && !res.swapToken.isEmpty()) {
            showDeviceSwapPanel(res.swapToken, res.devices);
            return;
        }
        if (res.ok) {
            completeAuthSuccess();
        } else {
            showStatus(res.message, false);
        }
    }

    private void showVerifyPanel(String email) {
        showPanel(panelVerifyEmail);
        tvAuthTitle.setText("Подтвердите почту");
        tvAuthSubtitle.setText(email);
        tvVerifyDesc.setText("Мы отправили письмо со ссылкой подтверждения на " + email
                + ".\n\nПерейдите по ссылке из письма (откроется личный кабинет llazyrin.online), а затем нажмите кнопку ниже.");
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
        final EditText input = new EditText(activity);
        input.setHint("you@example.com");
        input.setText(etEmail.getText().toString().trim());
        new AlertDialog.Builder(activity)
                .setTitle("Сброс пароля")
                .setMessage("Введите почту аккаунта — отправим ссылку для смены пароля:")
                .setView(input)
                .setPositiveButton("Отправить", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface dialog, int which) {
                        String em = input.getText().toString().trim();
                        AppAuthManager.forgotPassword(activity, em, new AppAuthManager.AuthCallback() {
                            @Override public void onResult(AppAuthManager.AuthResult res) {
                                Toast.makeText(activity, res.message, Toast.LENGTH_LONG).show();
                            }
                        });
                    }
                })
                .setNegativeButton("Отмена", null)
                .show();
    }

    private void completeAuthSuccess() {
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
        // Non-dismissible: user must authenticate / verify / cannot bypass ban screen
    }
}
