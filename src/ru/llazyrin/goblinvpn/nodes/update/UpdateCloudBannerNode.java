package ru.llazyrin.goblinvpn.nodes.update;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.view.View;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.io.File;
import java.lang.ref.WeakReference;

import ru.llazyrin.goblinvpn.net.AppUpdateManager;
import ru.llazyrin.goblinvpn.nodes.AppNode;
import ru.llazyrin.goblinvpn.nodes.NodeId;
import ru.llazyrin.goblinvpn.nodes.NodeRegistry;
import ru.llazyrin.goblinvpn.service.AppLogger;

/**
 * SEAMLESS_UPDATE_BANNER node: manages the non-blocking floating top cloud update banner
 * ("Приложение обновлено. Перезайдите для применения" + "Перезапустить" / optional download).
 */
public class UpdateCloudBannerNode implements AppNode {

    private static final String TAG = "UpdateCloudBannerNode";
    private static final String PREF_NAME = "goblin_seamless_update_prefs";
    private static final String KEY_DISMISSED_VC = "dismissed_banner_vc";
    private static final String KEY_LAST_SEEN_VC = "last_seen_version_code";
    private static final String KEY_RESTART_PENDING = "restart_pending_to_apply";
    private static final String KEY_RESTART_BANNER_SHOWN_PREFIX = "restart_banner_shown_for_";

    public enum BannerState {
        HIDDEN,
        AVAILABLE,
        DOWNLOADING,
        READY_TO_INSTALL,
        RESTART_TO_APPLY,
        ERROR
    }

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private volatile Context appContext;
    private volatile BannerState state = BannerState.HIDDEN;
    private volatile AppUpdateManager.UpdateInfo latestInfo;
    private volatile File readyApkFile;
    private volatile int downloadPercent = 0;

    private WeakReference<Activity> activityRef = new WeakReference<Activity>(null);
    private View bannerRoot;
    private TextView tvTitle;
    private TextView tvSubtitle;
    private ProgressBar progressBar;
    private TextView btnAction;
    private View btnDismiss;

    @Override
    public NodeId getNodeId() {
        return NodeId.SEAMLESS_UPDATE_BANNER;
    }

    @Override
    public String getDisplayName() {
        return NodeId.SEAMLESS_UPDATE_BANNER.getTitleRu();
    }

    @Override
    public boolean isDefaultEnabled() {
        return NodeId.SEAMLESS_UPDATE_BANNER.isDefaultEnabled();
    }

    @Override
    public void init(Context context) {
        if (context == null) return;
        this.appContext = context.getApplicationContext();
        try {
            int curVc = AppUpdateManager.getAppVersionCode(this.appContext);
            SharedPreferences sp = this.appContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
            int prevVc = sp.getInt(KEY_LAST_SEEN_VC, 0);
            SharedPreferences.Editor ed = sp.edit();
            if (prevVc != curVc) {
                ed.putInt(KEY_LAST_SEEN_VC, curVc);
            }
            if (prevVc > 0 && curVc > prevVc) {
                ed.putBoolean(KEY_RESTART_BANNER_SHOWN_PREFIX + curVc, true);
            }
            // Clear pending restart flag on cold start so RESTART_TO_APPLY never sticks across restarts.
            if (sp.getBoolean(KEY_RESTART_PENDING, false)) {
                ed.putBoolean(KEY_RESTART_PENDING, false);
            }
            ed.apply();
            this.state = BannerState.HIDDEN;
        } catch (Throwable ignored) {}
    }

    @Override
    public void onEnabledChanged(boolean enabled) {
        if (!enabled) {
            state = BannerState.HIDDEN;
        }
        renderCurrentState();
    }

    @Override
    public void onRemoteConfigUpdated(JSONObject config) {
        if (config != null && config.optBoolean("force_banner_restart", false)) {
            Context ctx = this.appContext;
            if (ctx != null) {
                int curVc = AppUpdateManager.getAppVersionCode(ctx);
                SharedPreferences sp = ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
                String shownKey = KEY_RESTART_BANNER_SHOWN_PREFIX + curVc;
                if (!sp.getBoolean(shownKey, false)) {
                    sp.edit().putBoolean(shownKey, true).apply();
                    markRestartPending(true);
                }
            }
        }
    }

    @Override
    public void shutdown() {
        unbindViews();
    }

    public static boolean isActiveAndEnabled() {
        return NodeRegistry.isNodeEnabled(NodeId.SEAMLESS_UPDATE_BANNER);
    }

    public synchronized void bindViews(
            Activity activity,
            View bannerRoot,
            TextView tvTitle,
            TextView tvSubtitle,
            ProgressBar progressBar,
            TextView btnAction,
            View btnDismiss) {
        this.activityRef = new WeakReference<Activity>(activity);
        this.bannerRoot = bannerRoot;
        this.tvTitle = tvTitle;
        this.tvSubtitle = tvSubtitle;
        this.progressBar = progressBar;
        this.btnAction = btnAction;
        this.btnDismiss = btnDismiss;

        if (btnAction != null) {
            btnAction.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    onActionClicked();
                }
            });
        }
        if (btnDismiss != null) {
            btnDismiss.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    dismissBanner();
                }
            });
        }
        renderCurrentState();
    }

    public synchronized void unbindViews() {
        this.bannerRoot = null;
        this.tvTitle = null;
        this.tvSubtitle = null;
        this.progressBar = null;
        this.btnAction = null;
        this.btnDismiss = null;
    }

    public void markRestartPending(boolean pending) {
        markRestartPending(pending, false);
    }

    private void markRestartPending(boolean pending, boolean syncCommit) {
        Context ctx = this.appContext;
        if (ctx != null) {
            SharedPreferences.Editor ed = ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .putBoolean(KEY_RESTART_PENDING, pending);
            if (!pending) {
                int curVc = AppUpdateManager.getAppVersionCode(ctx);
                ed.putBoolean(KEY_RESTART_BANNER_SHOWN_PREFIX + curVc, true);
            }
            if (syncCommit) {
                ed.commit();
            } else {
                ed.apply();
            }
        }
        if (pending && isActiveAndEnabled()) {
            state = BannerState.RESTART_TO_APPLY;
            renderCurrentState();
        } else if (!pending && state == BannerState.RESTART_TO_APPLY) {
            state = BannerState.HIDDEN;
            renderCurrentState();
        }
    }

    public void onUpdateAvailable(final Activity activity, final AppUpdateManager.UpdateInfo info) {
        if (info == null || !isActiveAndEnabled()) {
            return;
        }
        Context ctx = this.appContext != null ? this.appContext : (activity != null ? activity.getApplicationContext() : null);
        if (ctx != null) {
            int dismissedVc = ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).getInt(KEY_DISMISSED_VC, 0);
            if (dismissedVc == info.versionCode) {
                return;
            }
        }
        this.latestInfo = info;
        if (activity != null) {
            this.activityRef = new WeakReference<Activity>(activity);
        }

        // Check if verified APK already cached locally
        if (ctx != null) {
            File cached = new File(ctx.getCacheDir(), "llazyrin_update_" + info.versionCode + ".apk");
            if (cached.exists() && info.sha256 != null && !info.sha256.isEmpty()
                    && cached.length() == info.fileSize) {
                this.readyApkFile = cached;
                this.state = BannerState.READY_TO_INSTALL;
                renderCurrentState();
                return;
            }
        }

        this.state = BannerState.AVAILABLE;
        renderCurrentState();
    }

    public void onDownloadProgress(int percent) {
        this.downloadPercent = Math.max(0, Math.min(100, percent));
        this.state = BannerState.DOWNLOADING;
        renderCurrentState();
    }

    public void onVerifiedApkReady(File apkFile) {
        this.readyApkFile = apkFile;
        this.state = BannerState.READY_TO_INSTALL;
        renderCurrentState();
    }

    public void dismissBanner() {
        Context ctx = this.appContext;
        if (ctx != null) {
            int curVc = AppUpdateManager.getAppVersionCode(ctx);
            SharedPreferences.Editor ed = ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).edit();
            if (latestInfo != null) {
                ed.putInt(KEY_DISMISSED_VC, latestInfo.versionCode);
            }
            ed.putBoolean(KEY_RESTART_PENDING, false);
            ed.putBoolean(KEY_RESTART_BANNER_SHOWN_PREFIX + curVc, true);
            ed.apply();
        }
        this.state = BannerState.HIDDEN;
        renderCurrentState();
    }

    private void onActionClicked() {
        Activity act = activityRef.get();
        if (act == null || act.isFinishing()) return;

        if (state == BannerState.RESTART_TO_APPLY) {
            markRestartPending(false, true);
            restartApplication(act);
            return;
        }
        if (state == BannerState.READY_TO_INSTALL && readyApkFile != null && readyApkFile.exists()) {
            AppUpdateManager.installApk(act, readyApkFile);
            markRestartPending(true);
            return;
        }
        if (state == BannerState.AVAILABLE && latestInfo != null) {
            AppUpdateManager.showUpdateDialog(act, latestInfo, AppUpdateManager.getAppVersionName(act));
        }
    }

    public static void restartApplication(Activity activity) {
        if (activity == null) return;
        try {
            Context ctx = activity.getApplicationContext();
            Intent launch = ctx.getPackageManager().getLaunchIntentForPackage(ctx.getPackageName());
            if (launch == null) {
                activity.recreate();
                return;
            }
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
            ctx.startActivity(launch);
            activity.finish();
            Process.killProcess(Process.myPid());
        } catch (Throwable t) {
            AppLogger.w(TAG, "Seamless restart fallback recreate: " + t.getMessage());
            try { activity.recreate(); } catch (Throwable ignored) {}
        }
    }

    private void renderCurrentState() {
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                if (bannerRoot == null) return;
                if (!isActiveAndEnabled() || state == BannerState.HIDDEN) {
                    bannerRoot.setVisibility(View.GONE);
                    return;
                }
                bannerRoot.setVisibility(View.VISIBLE);
                if (progressBar != null) {
                    progressBar.setVisibility(state == BannerState.DOWNLOADING ? View.VISIBLE : View.GONE);
                    progressBar.setProgress(downloadPercent);
                }
                if (state == BannerState.RESTART_TO_APPLY) {
                    if (tvTitle != null) tvTitle.setText("Приложение обновлено. Перезайдите для применения");
                    if (tvSubtitle != null) tvSubtitle.setText("Новая версия готова к запуску");
                    if (btnAction != null) btnAction.setText("Перезапустить");
                } else if (state == BannerState.READY_TO_INSTALL && latestInfo != null) {
                    if (tvTitle != null) tvTitle.setText("Обновление v" + latestInfo.versionName + " загружено");
                    if (tvSubtitle != null) tvSubtitle.setText("Подпись проверена • Готово к установке");
                    if (btnAction != null) btnAction.setText("Установить");
                } else if (state == BannerState.DOWNLOADING) {
                    if (tvTitle != null) tvTitle.setText("Загрузка обновления… " + downloadPercent + "%");
                    if (tvSubtitle != null) tvSubtitle.setText("Проверка SHA-256 и RSA-подписи");
                    if (btnAction != null) btnAction.setText(downloadPercent + "%");
                } else if (latestInfo != null) {
                    double mb = latestInfo.fileSize > 0 ? (latestInfo.fileSize / (1024.0 * 1024.0)) : 72.5;
                    if (tvTitle != null) tvTitle.setText("Доступна версия v" + latestInfo.versionName);
                    if (tvSubtitle != null) tvSubtitle.setText(String.format(java.util.Locale.US, "Бесшовное обновление • %.1f МБ", mb));
                    if (btnAction != null) btnAction.setText("Обновить");
                }
            }
        });
    }
}
