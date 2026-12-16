package ru.llazyrin.goblinvpn.net;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.Base64;
import android.util.Log;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.Signature;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.security.spec.X509EncodedKeySpec;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;

import ru.llazyrin.goblinvpn.MainActivity;
import ru.llazyrin.goblinvpn.R;
import ru.llazyrin.goblinvpn.security.AppAuthManager;
import ru.llazyrin.goblinvpn.security.AppFileProvider;
import ru.llazyrin.goblinvpn.service.AppLogger;
import ru.llazyrin.goblinvpn.service.GoblinVpnService;

/**
 * AppUpdateManager — Высокозащищенная система проверки и загрузки автообновлений Goblin VPN.
 *
 * Архитектурные уровни защиты:
 * 1. Строгая проверка HTTPS и доверенного домена сервера (Anti-Spoofing / Anti-DNS Poisoning).
 * 2. Аппаратный расчет контрольной суммы SHA-256 потока данных "на лету" (Anti-MITM / Anti-Tampering).
 * 3. Немедленное удаление файла при малейшем расхождении хеша или размера до передачи системе.
 * 4. Защита сокетов через GoblinVpnService.protectSocket(...) от зацикливания при активном VPN.
 * 5. Безопасная передача APK установщику Android через собственный AppFileProvider без androidx.
 */
public class AppUpdateManager {

    private static final String TAG = "AppUpdateManager";

    public static final String CDN_UPDATE_CHECK_URL = "https://cdn.llazyrin.online/version.json";
    public static final String GITHUB_RAW_MANIFEST_URL = "https://raw.githubusercontent.com/yukeme/llazyrin-freevpn-android/main/version.json";
    public static final String UPDATE_CHECK_URL = "https://llazyrin.online/api/app/version/latest";
    public static final String GITHUB_RELEASES_API_URL = "https://api.github.com/repos/yukeme/llazyrin-freevpn-android/releases/latest";
    public static final String GITHUB_RELEASE_DOWNLOAD_BASE = "https://github.com/yukeme/llazyrin-freevpn-android/releases/download/";
    public static final String TRUSTED_HOST = "llazyrin.online";
    public static final String APK_FILE_NAME = "update_download.apk";
    private static final int MAX_REDIRECTS = 5;

    public static final String UPDATE_SIGNING_PUBLIC_KEY_PEM =
            "-----BEGIN PUBLIC KEY-----\n" +
            "MIIBIjANBgkqhkiG9w0BAQEFAAOCAQ8AMIIBCgKCAQEA1lRvII1+izhifHf9hl6B\n" +
            "1PPH3mc9fM45sFWGAUfFNqwICSJc9D2ikHOWN3CbFnn9mar46fEX7EvpVwY+p5jB\n" +
            "+2wWweYoGTXwY8xN/mqm4OyZnHpC2doY3sN54y3pQH1jQLJBGnOYjiVI6wVTGXSV\n" +
            "8soiw7+haWcxxtSZrL3uLZrzgJGi9MV9OgTjGpdOe4vWF9eRE1dvaeT/vTSL1Y1s\n" +
            "3pIkCMAm1uuqVHga9UzNDllbDImklzoxpADfWPTssZIYsXFPTP0MiOwQ8OJHoiTG\n" +
            "bYcUXqmt8EZcU/3FrpGal5vKc4k4Lur0Mo7HvArYNnex4BCGTM6FqwK48mehLTuL\n" +
            "hwIDAQAB\n" +
            "-----END PUBLIC KEY-----";

    private static final String[] PINNED_CERT_SHA256 = new String[] {
            // Current leaf & intermediate CA for origin llazyrin.online (YE1 + Let's Encrypt)
            "216b6ef20f3e364c5cd27bb99556a30ced41254d8c8f8c70d7177a3f5d65acec",
            "a2372d06431e9716365eeed47ec020351497d182fcc038e457e58168a03cac07",
            // Backup leaf & Let's Encrypt intermediate/root CAs
            "08a1edd35587578975f3a8a31b5881c9b368722c1bddd21ea114672db9816892",
            "97658de8c68dfa98ace1e5028a63d54a1aae911b3e21471076c6850cd08cbab4",
            "0fc0901cca2bae9e9fdbb02d50d02f1094f7b36672086991b9e897626dc485f0",
            "ee5f7abd6981bb0255632cd8f49283451b4b18844d12040b44ee00f07b8fe2c6"
    };

    public static final String EXTRA_CHECK_UPDATE = "ru.llazyrin.goblinvpn.EXTRA_CHECK_UPDATE";
    public static final String UPDATE_CHANNEL_ID = "llazyrin_updates_channel";
    public static final String UPDATE_CHANNEL_NAME = "Обновления llazyrinVPN";
    public static final int NOTIF_ID_UPDATE_TRAY = 5001;

    private static final int TIMEOUT_CONNECT_MS = 4500;
    private static final int TIMEOUT_READ_MS = 12000;
    private static final int MANIFEST_TIMEOUT_CONNECT_MS = 3000;
    private static final int MANIFEST_TIMEOUT_READ_MS = 5000;
    private static final int PROBE_TIMEOUT_CONNECT_MS = 2500;
    private static final int PROBE_TIMEOUT_READ_MS = 3000;
    private static final int DOWNLOAD_TIMEOUT_CONNECT_MS = 4500;
    private static final int DOWNLOAD_TIMEOUT_READ_MS = 8000;
    private static final long STALL_GRACE_MS = 4000L;
    private static final long STALL_LIMIT_MS = 8000L;
    private static final long STALL_MIN_BYTES_PER_SEC = 35L * 1024L;

    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());
    private static final ExecutorService CHECK_EXECUTOR = Executors.newSingleThreadExecutor();
    private static final ExecutorService DOWNLOAD_EXECUTOR = Executors.newSingleThreadExecutor();

    private static volatile File pendingInstallFile = null;
    private static volatile boolean isDownloading = false;
    private static volatile boolean isAppBlocked = false;
    private static volatile UpdateInfo blockedUpdateInfo = null;
    private static volatile Dialog activeBlockDialog = null;
    private static volatile Dialog activeUpdateDialog = null;
    private static final String PREFS_UPDATE_NAME = "goblin_update_prefs";
    private static final String PREF_KEY_LAST_NOTIFIED_VERSION = "last_notified_tray_version_code";
    private static final String PREF_KEY_LAST_NOTIFIED_TIME = "last_notified_tray_time_ms";
    private static final long TRAY_NOTIF_DEBOUNCE_MS = 24L * 3600L * 1000L;

    public static boolean isAppBlocked() {
        return isAppBlocked;
    }

    public static UpdateInfo getBlockedUpdateInfo() {
        return blockedUpdateInfo;
    }

    /**
     * DTO информации об обновлении.
     */
    public static class UpdateInfo {
        public final boolean hasUpdate;
        public final int versionCode;
        public final String versionName;
        public final String apkUrl;
        public final String originApkUrl;
        public final String githubAssetUrl;
        public final String source;
        public final long fileSize;
        public final String sha256;
        public final String signature;
        public final String releaseNotes;
        // Поля политики блокировки устаревших версий (Force Update / Deprecation)
        public final int minSupportedVersionCode;
        public final String minSupportedVersionName;
        public final boolean isBlocked;
        public final String blockMessage;
        public final int maxVersionsBehind;
        public final String policyMode;

        public UpdateInfo(boolean hasUpdate, int versionCode, String versionName,
                          String apkUrl, String originApkUrl, String githubAssetUrl, String source,
                          long fileSize, String sha256, String signature, String releaseNotes,
                          int minSupportedVersionCode, String minSupportedVersionName, boolean isBlocked,
                          String blockMessage, int maxVersionsBehind, String policyMode) {
            this.hasUpdate = hasUpdate;
            this.versionCode = versionCode;
            this.versionName = versionName != null ? versionName.trim() : "";
            this.apkUrl = apkUrl != null ? apkUrl.trim() : "";
            this.originApkUrl = originApkUrl != null ? originApkUrl.trim() : "";
            String resolvedGithubUrl = githubAssetUrl != null ? githubAssetUrl.trim() : "";
            if (resolvedGithubUrl.isEmpty() && !this.versionName.isEmpty() && versionCode > 0) {
                resolvedGithubUrl = buildGithubReleaseAssetUrl(this.versionName, versionCode);
            }
            this.githubAssetUrl = resolvedGithubUrl;
            this.source = source != null && !source.trim().isEmpty() ? source.trim() : "api";
            this.fileSize = fileSize;
            this.sha256 = sha256 != null ? sha256.trim().toLowerCase(Locale.ROOT) : "";
            this.signature = signature != null ? signature.trim() : "";
            this.releaseNotes = releaseNotes != null ? releaseNotes.trim() : "";
            this.minSupportedVersionCode = minSupportedVersionCode;
            this.minSupportedVersionName = minSupportedVersionName != null ? minSupportedVersionName.trim() : "";
            this.isBlocked = isBlocked;
            this.blockMessage = blockMessage != null ? blockMessage.trim() : "";
            this.maxVersionsBehind = maxVersionsBehind;
            this.policyMode = policyMode != null ? policyMode.trim() : "auto";
        }

        public UpdateInfo(boolean hasUpdate, int versionCode, String versionName,
                          String apkUrl, String githubAssetUrl, String source,
                          long fileSize, String sha256, String signature, String releaseNotes,
                          int minSupportedVersionCode, String minSupportedVersionName, boolean isBlocked,
                          String blockMessage, int maxVersionsBehind, String policyMode) {
            this(hasUpdate, versionCode, versionName, apkUrl, "", githubAssetUrl, source,
                    fileSize, sha256, signature, releaseNotes,
                    minSupportedVersionCode, minSupportedVersionName, isBlocked, blockMessage, maxVersionsBehind, policyMode);
        }

        public UpdateInfo(boolean hasUpdate, int versionCode, String versionName,
                          String apkUrl, long fileSize, String sha256, String signature, String releaseNotes,
                          int minSupportedVersionCode, String minSupportedVersionName, boolean isBlocked,
                          String blockMessage, int maxVersionsBehind, String policyMode) {
            this(hasUpdate, versionCode, versionName, apkUrl, "", "", "api", fileSize, sha256, signature, releaseNotes,
                    minSupportedVersionCode, minSupportedVersionName, isBlocked, blockMessage, maxVersionsBehind, policyMode);
        }

        public UpdateInfo(boolean hasUpdate, int versionCode, String versionName,
                          String apkUrl, long fileSize, String sha256, String signature, String releaseNotes) {
            this(hasUpdate, versionCode, versionName, apkUrl, "", "", "api", fileSize, sha256, signature, releaseNotes, 0, "", false, "", 3, "auto");
        }

        public UpdateInfo(boolean hasUpdate, int versionCode, String versionName,
                          String apkUrl, long fileSize, String sha256, String releaseNotes) {
            this(hasUpdate, versionCode, versionName, apkUrl, "", "", "api", fileSize, sha256, "", releaseNotes, 0, "", false, "", 3, "auto");
        }
    }

    public static String buildGithubReleaseAssetUrl(String versionName, int versionCode) {
        String cleanVer = normalizeVersionName(versionName);
        if (cleanVer.isEmpty() || versionCode <= 0) {
            return "";
        }
        return GITHUB_RELEASE_DOWNLOAD_BASE + "v" + cleanVer + "/llazyrinVPN_v" + cleanVer + "_b" + versionCode + ".apk";
    }

    /**
     * Проверка обновлений (вызывается при старте и по нажатию пользователем).
     *
     * @param activity       текущая активность
     * @param userTriggered  true если вызов инициирован вручную пользователем
     */
    public static void checkForUpdates(final Activity activity, final boolean userTriggered) {
        if (activity == null || activity.isFinishing()) return;

        if (userTriggered) {
            Toast.makeText(activity, "Проверка обновлений на официальном сервере...", Toast.LENGTH_SHORT).show();
        }

        CHECK_EXECUTOR.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    final UpdateInfo info = fetchUpdateInfo(activity);
                    if (info == null) {
                        if (userTriggered) {
                            MAIN_HANDLER.post(new Runnable() {
                                @Override
                                public void run() {
                                    if (!activity.isFinishing()) {
                                        Toast.makeText(activity, "Сервер обновлений временно недоступен", Toast.LENGTH_SHORT).show();
                                    }
                                }
                            });
                        }
                        return;
                    }

                    final int currentVersionCode = getAppVersionCode(activity);
                    final String currentVersionName = getAppVersionName(activity);

                    NotificationCenter.handleUpdateCheck(activity, info);

                    AppLogger.i(TAG, "Проверка версии: текущая code=" + currentVersionCode +
                            " (" + currentVersionName + "), на сервере code=" + info.versionCode + " (" + info.versionName + ")");

                    MAIN_HANDLER.post(new Runnable() {
                        @Override
                        public void run() {
                            if (activity.isFinishing()) return;

                            // =========================================================================
                            // КРИТИЧЕСКАЯ ПРОВЕРКА ПОЛИТИКИ ПОДДЕРЖКИ ВЕРСИЙ (Force Update / Deprecation)
                            // =========================================================================
                            boolean isDeprecated = info.isBlocked || (info.minSupportedVersionCode > 0 && currentVersionCode < info.minSupportedVersionCode);
                            if (isDeprecated) {
                                AppLogger.w(TAG, "⛔ Версия приложения заблокирована политикой сервера! Current: " + currentVersionCode +
                                        ", Min: " + info.minSupportedVersionCode + ", Latest: " + info.versionCode);

                                isAppBlocked = true;
                                blockedUpdateInfo = info;

                                // Отключаем активный VPN при блокировке версии
                                try {
                                    Intent stopIntent = new Intent(activity, GoblinVpnService.class);
                                    stopIntent.setAction(GoblinVpnService.ACTION_DISCONNECT);
                                    activity.startService(stopIntent);
                                } catch (Throwable ignored) {}

                                // Отправляем уведомление в трей
                                showForceUpdateNotification(activity, info);

                                // Показываем блокирующий диалог
                                showForceUpdateDialog(activity, info, currentVersionName);
                                return;
                            }

                            // Если версия не заблокирована, сбрасываем статус блокировки
                            isAppBlocked = false;
                            blockedUpdateInfo = null;
                            if (activeBlockDialog != null && activeBlockDialog.isShowing()) {
                                try { activeBlockDialog.dismiss(); } catch (Throwable ignored) {}
                                activeBlockDialog = null;
                            }

                            if (info.hasUpdate && info.versionCode > currentVersionCode && !info.apkUrl.isEmpty()) {
                                // Асимметричная криптографическая проверка манифеста обновления (или SHA-256 для GitHub Releases)
                                if (!isManifestTrusted(info)) {
                                    AppLogger.e(TAG, "🚨 Манифест обновления не прошел верификацию подписи/SHA-256! Уведомление отклонено.");
                                    if (userTriggered) {
                                        showSecurityAlert(activity, "🚨 ОШИБКА БЕЗОПАСНОСТИ: Манифест обновления не прошел проверку подписи или контрольной суммы!");
                                    }
                                    return;
                                }

                                // Всегда отправляем системное уведомление в трей Android
                                showUpdateNotification(activity, info);

                                // Если включена нода бесшовного баннера и проверка не вызвана вручную — показываем верхнее облачко
                                ru.llazyrin.goblinvpn.nodes.NodeRegistry reg = ru.llazyrin.goblinvpn.nodes.NodeRegistry.getInstance(activity);
                                ru.llazyrin.goblinvpn.nodes.update.UpdateCloudBannerNode bannerNode = reg != null
                                        ? reg.getNode(ru.llazyrin.goblinvpn.nodes.NodeId.SEAMLESS_UPDATE_BANNER,
                                                ru.llazyrin.goblinvpn.nodes.update.UpdateCloudBannerNode.class)
                                        : null;
                                if (!userTriggered && bannerNode != null && ru.llazyrin.goblinvpn.nodes.update.UpdateCloudBannerNode.isActiveAndEnabled()) {
                                    bannerNode.onUpdateAvailable(activity, info);
                                } else {
                                    showUpdateDialog(activity, info, currentVersionName);
                                }
                            } else {
                                if (userTriggered) {
                                    Toast.makeText(activity,
                                            "У вас установлена самая последняя версия llazyrinVPN (" + currentVersionName + ")",
                                            Toast.LENGTH_LONG).show();
                                }
                            }
                        }
                    });

                } catch (final Exception e) {
                    AppLogger.w(TAG, "Ошибка проверки обновлений: " + e.getMessage());
                    if (userTriggered) {
                        MAIN_HANDLER.post(new Runnable() {
                            @Override
                            public void run() {
                                if (!activity.isFinishing()) {
                                    Toast.makeText(activity, "Ошибка проверки: " + e.getMessage(), Toast.LENGTH_SHORT).show();
                                }
                            }
                        });
                    }
                }
            }
        });
    }

    /**
     * Создание выделенного канала системных уведомлений об обновлениях (Android 8.0+, API 26+).
     */
    public static void ensureUpdateChannelCreated(Context context) {
        if (context == null) return;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                NotificationManager nm = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
                if (nm != null && nm.getNotificationChannel(UPDATE_CHANNEL_ID) == null) {
                    NotificationChannel channel = new NotificationChannel(
                            UPDATE_CHANNEL_ID,
                            UPDATE_CHANNEL_NAME,
                            NotificationManager.IMPORTANCE_HIGH
                    );
                    channel.setDescription("Уведомления о новых версиях и официальных обновлениях llazyrinVPN");
                    channel.enableLights(true);
                    channel.setLightColor(0xFF10B981);
                    channel.enableVibration(true);
                    channel.setShowBadge(true);
                    nm.createNotificationChannel(channel);
                }
            } catch (Exception e) {
                AppLogger.w(TAG, "Ошибка создания канала обновлений: " + e.getMessage());
            }
        }
    }

    /**
     * Отправляет системное push-уведомление в трей Android о доступности новой версии.
     * Нажатие на уведомление открывает MainActivity с флагом EXTRA_CHECK_UPDATE.
     */
    public static void showUpdateNotification(Context context, UpdateInfo info) {
        if (context == null || info == null) return;
        if (!NotificationCenter.isNotificationsEnabled(context)) return;

        try {
            SharedPreferences prefs = context.getSharedPreferences(PREFS_UPDATE_NAME, Context.MODE_PRIVATE);
            int lastNotifiedVersion = prefs.getInt(PREF_KEY_LAST_NOTIFIED_VERSION, -1);
            long lastNotifiedTime = prefs.getLong(PREF_KEY_LAST_NOTIFIED_TIME, 0L);
            long now = System.currentTimeMillis();

            if (lastNotifiedVersion == info.versionCode && (now - lastNotifiedTime < TRAY_NOTIF_DEBOUNCE_MS)) {
                AppLogger.d(TAG, "Skip tray notification: already notified for version " + info.versionName + " less than 24h ago");
                return;
            }
        } catch (Throwable t) {
            AppLogger.d(TAG, "Notification debounce check failed: " + t.getMessage());
        }

        ensureUpdateChannelCreated(context);

        try {
            NotificationManager nm = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;

            Intent intent = new Intent(context, MainActivity.class);
            intent.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            intent.putExtra(EXTRA_CHECK_UPDATE, true);

            int pendingFlags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                pendingFlags |= PendingIntent.FLAG_IMMUTABLE;
            }

            PendingIntent pendingIntent = PendingIntent.getActivity(
                    context,
                    NOTIF_ID_UPDATE_TRAY,
                    intent,
                    pendingFlags
            );

            String title = "🚀 Доступно обновление llazyrinVPN " + info.versionName;
            String text = "Новая версия " + info.versionName + " уже доступна. Нажмите для быстрой установки";

            Notification.Builder builder;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                builder = new Notification.Builder(context, UPDATE_CHANNEL_ID);
            } else {
                builder = new Notification.Builder(context);
                builder.setPriority(Notification.PRIORITY_HIGH);
            }

            builder.setContentTitle(title)
                    .setContentText(text)
                    .setSmallIcon(R.drawable.ic_launcher)
                    .setContentIntent(pendingIntent)
                    .setAutoCancel(true);

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN) {
                String bigText = text + (info.releaseNotes != null && !info.releaseNotes.isEmpty()
                        ? "\n\nЧто нового:\n" + info.releaseNotes
                        : "");
                builder.setStyle(new Notification.BigTextStyle().bigText(bigText));
            }

            nm.notify(NOTIF_ID_UPDATE_TRAY, builder.build());
            AppLogger.i(TAG, "Системное уведомление о новой версии отправлено в трей: " + info.versionName);

            try {
                SharedPreferences prefs = context.getSharedPreferences(PREFS_UPDATE_NAME, Context.MODE_PRIVATE);
                prefs.edit()
                        .putInt(PREF_KEY_LAST_NOTIFIED_VERSION, info.versionCode)
                        .putLong(PREF_KEY_LAST_NOTIFIED_TIME, System.currentTimeMillis())
                        .apply();
            } catch (Throwable ignored) {}
        } catch (SecurityException se) {
            AppLogger.w(TAG, "Разрешение POST_NOTIFICATIONS не предоставлено: " + se.getMessage());
        } catch (Exception e) {
            AppLogger.e(TAG, "Не удалось отправить уведомление об обновлении в трей: " + e.getMessage());
        }
    }

    /**
     * Проверяет отложенную установку APK (например, после возврата из системных настроек
     * с разрешением REQUEST_INSTALL_PACKAGES).
     */
    public static void checkPendingInstall(final Activity activity) {
        if (activity == null || activity.isFinishing()) return;

        if (pendingInstallFile != null && pendingInstallFile.exists()) {
            boolean canInstall = true;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                canInstall = activity.getPackageManager().canRequestPackageInstalls();
            }
            if (canInstall) {
                File fileToInstall = pendingInstallFile;
                pendingInstallFile = null;
                installApk(activity, fileToInstall);
            }
        }
    }

    /**
     * Быстрая параллельная проверка метаданных обновления:
     * 1. Одновременно опрашиваем GitHub raw (прямой защищённый сокет в обход медленного VPN) и CDN version.json — берём первый валидный ответ.
     * 2. При сбое обоих падаем на origin API (Pinned TLS) и GitHub Releases API.
     */
    private static UpdateInfo fetchUpdateInfo(final Context context) throws Exception {
        final int currentCode = getAppVersionCode(context);
        final String currentName = getAppVersionName(context);

        UpdateInfo raced = fetchManifestInParallelRace(context, currentCode, currentName);
        if (raced != null) {
            return raced;
        }

        // Origin API manifest
        try {
            UpdateInfo apiInfo = fetchSiteManifest(context, UPDATE_CHECK_URL, "api", false, false,
                    TIMEOUT_CONNECT_MS, TIMEOUT_READ_MS, currentCode, currentName);
            if (apiInfo != null) {
                if (!apiInfo.hasUpdate || apiInfo.versionCode <= currentCode || verifyUpdateSignature(apiInfo)) {
                    AppLogger.i(TAG, "Манифест обновления получен с API (" + apiInfo.versionName + ")");
                    return apiInfo;
                }
                AppLogger.w(TAG, "API манифест не прошел проверку RSA-подписи, переход к GitHub Releases...");
            }
        } catch (Exception e) {
            AppLogger.w(TAG, "Основной API недоступен (" + e.getMessage() + "), переход к GitHub Releases...");
        }

        // Decentralized GitHub Releases API fallback (direct bypass first, then VPN if active)
        UpdateInfo ghDirect = fetchGithubReleaseInfo(context, currentCode, true);
        if (ghDirect != null) {
            return ghDirect;
        }
        return fetchGithubReleaseInfo(context, currentCode, false);
    }

    private static UpdateInfo fetchManifestInParallelRace(final Context context, final int currentCode, final String currentName) {
        final AtomicReference<UpdateInfo> winner = new AtomicReference<UpdateInfo>(null);
        final CountDownLatch finished = new CountDownLatch(2);
        final ExecutorService racePool = Executors.newFixedThreadPool(2);

        Runnable ghTask = new Runnable() {
            @Override
            public void run() {
                try {
                    UpdateInfo info = fetchSiteManifest(context, GITHUB_RAW_MANIFEST_URL, "github_manifest", true, true,
                            MANIFEST_TIMEOUT_CONNECT_MS, MANIFEST_TIMEOUT_READ_MS, currentCode, currentName);
                    if (info != null && (!info.hasUpdate || info.versionCode <= currentCode || verifyUpdateSignature(info))) {
                        if (winner.compareAndSet(null, info)) {
                            AppLogger.i(TAG, "Манифест обновления получен быстро с GitHub raw (" + info.versionName + ")");
                            finished.countDown();
                        }
                    }
                } catch (Exception e) {
                    AppLogger.w(TAG, "GitHub raw манифест недоступен (" + e.getMessage() + ")");
                } finally {
                    finished.countDown();
                }
            }
        };

        Runnable cdnTask = new Runnable() {
            @Override
            public void run() {
                try {
                    UpdateInfo info = fetchSiteManifest(context, CDN_UPDATE_CHECK_URL, "cdn", true, false,
                            MANIFEST_TIMEOUT_CONNECT_MS, MANIFEST_TIMEOUT_READ_MS, currentCode, currentName);
                    if (info != null && (!info.hasUpdate || info.versionCode <= currentCode || verifyUpdateSignature(info))) {
                        if (winner.compareAndSet(null, info)) {
                            AppLogger.i(TAG, "Манифест обновления получен быстро с CDN (" + info.versionName + ")");
                            finished.countDown();
                        }
                    }
                } catch (Exception e) {
                    AppLogger.w(TAG, "CDN манифест недоступен (" + e.getMessage() + ")");
                } finally {
                    finished.countDown();
                }
            }
        };

        racePool.execute(ghTask);
        racePool.execute(cdnTask);
        try {
            finished.await(MANIFEST_TIMEOUT_CONNECT_MS + MANIFEST_TIMEOUT_READ_MS + 500L, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        } finally {
            racePool.shutdownNow();
        }
        return winner.get();
    }

    private static UpdateInfo fetchSiteManifest(Context context, String baseUrl, String sourceLabel,
                                              boolean allowSystemTlsFallback, boolean forceDirectBypassVpn,
                                              int connectTimeoutMs, int readTimeoutMs,
                                              int currentCode, String currentName) throws Exception {
        String currentUrl = baseUrl + "?version_code=" + currentCode + "&version_name=" + currentName;

        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            URL url = new URL(currentUrl);
            if (!"https".equalsIgnoreCase(url.getProtocol())) {
                throw new SecurityException("Незащищенный протокол URL обновления: " + url.getProtocol());
            }
            if (!isTrustedSiteHost(url.getHost()) && !isGithubDownloadHost(url.getHost())) {
                throw new SecurityException("Попытка перенаправления на недоверенный хост: " + url.getHost());
            }

            HttpURLConnection conn = null;
            boolean isOrigin = isOriginSiteHost(url.getHost());
            boolean preferPinned = isOrigin;
            try {
                conn = openJsonConnection(context, url, preferPinned, forceDirectBypassVpn, connectTimeoutMs, readTimeoutMs);
                int code = conn.getResponseCode();
                if (code == HttpURLConnection.HTTP_MOVED_PERM
                        || code == HttpURLConnection.HTTP_MOVED_TEMP
                        || code == HttpURLConnection.HTTP_SEE_OTHER
                        || code == 307
                        || code == 308) {
                    String location = conn.getHeaderField("Location");
                    if (location == null || location.trim().isEmpty()) {
                        return null;
                    }
                    currentUrl = new URL(url, location.trim()).toString();
                    continue;
                }
                if (code != 200) {
                    AppLogger.w(TAG, "Источник " + sourceLabel + " вернул HTTP код: " + code);
                    return null;
                }
                return parseSiteManifestJson(readResponseBody(conn), sourceLabel, currentCode);
            } catch (SSLHandshakeException sslEx) {
                if (!preferPinned || !allowSystemTlsFallback || isOrigin) {
                    throw sslEx;
                }
                if (conn != null) {
                    try { conn.disconnect(); } catch (Exception ignored) {}
                }
                conn = openJsonConnection(context, url, false, forceDirectBypassVpn, connectTimeoutMs, readTimeoutMs);
                int code = conn.getResponseCode();
                if (code != 200) {
                    AppLogger.w(TAG, "Источник " + sourceLabel + " (system TLS) вернул HTTP код: " + code);
                    return null;
                }
                return parseSiteManifestJson(readResponseBody(conn), sourceLabel, currentCode);
            } finally {
                if (conn != null) {
                    try { conn.disconnect(); } catch (Exception ignored) {}
                }
            }
        }
        throw new IOException("Превышен лимит перенаправлений при проверке обновления");
    }

    private static HttpURLConnection openJsonConnection(Context context, URL url, boolean usePinnedTls,
                                                      boolean forceDirectBypassVpn,
                                                      int connectTimeoutMs, int readTimeoutMs) throws Exception {
        HttpURLConnection conn = null;
        boolean vpnAlive = !forceDirectBypassVpn && GoblinVpnService.isTunnelActuallyAlive(context);
        if (vpnAlive) {
            try {
                java.net.Proxy localHttpProxy = new java.net.Proxy(
                        java.net.Proxy.Type.HTTP,
                        new java.net.InetSocketAddress("127.0.0.1", GoblinVpnService.getLocalHttpProxyPort())
                );
                GoblinVpnService.installLocalProxyAuthenticator();
                conn = (HttpURLConnection) url.openConnection(localHttpProxy);
                conn.setInstanceFollowRedirects(false);
                conn.setConnectTimeout(connectTimeoutMs);
                conn.setReadTimeout(readTimeoutMs);
                conn.setRequestMethod("GET");
                conn.setRequestProperty("User-Agent", "GoblinVPN-Updater/" + getAppVersionName(context) + " (Android)");
                conn.setRequestProperty("Accept", "application/json");
                String proxyAuth = GoblinVpnService.getLocalProxyAuthHeader();
                if (proxyAuth != null && !proxyAuth.isEmpty()) {
                    conn.setRequestProperty("Proxy-Authorization", proxyAuth);
                }
                if (conn instanceof HttpsURLConnection && usePinnedTls) {
                    HttpsURLConnection httpsConn = (HttpsURLConnection) conn;
                    httpsConn.setHostnameVerifier(HttpsURLConnection.getDefaultHostnameVerifier());
                    httpsConn.setSSLSocketFactory(getPinnedSSLSocketFactory(false));
                }
                return conn;
            } catch (SSLHandshakeException sslEx) {
                if (conn != null) {
                    try { conn.disconnect(); } catch (Throwable ignored) {}
                }
                throw sslEx;
            } catch (Throwable ignored) {
                if (conn != null) {
                    try { conn.disconnect(); } catch (Throwable ignored2) {}
                }
                conn = null;
            }
        }
        conn = (HttpURLConnection) url.openConnection();
        conn.setInstanceFollowRedirects(false);
        conn.setConnectTimeout(connectTimeoutMs);
        conn.setReadTimeout(readTimeoutMs);
        conn.setRequestMethod("GET");
        conn.setRequestProperty("User-Agent", "GoblinVPN-Updater/" + getAppVersionName(context) + " (Android)");
        conn.setRequestProperty("Accept", "application/json");
        if (conn instanceof HttpsURLConnection) {
            HttpsURLConnection httpsConn = (HttpsURLConnection) conn;
            httpsConn.setHostnameVerifier(HttpsURLConnection.getDefaultHostnameVerifier());
            if (usePinnedTls) {
                try {
                    httpsConn.setSSLSocketFactory(getPinnedSSLSocketFactory(forceDirectBypassVpn));
                } catch (Exception pinEx) {
                    throw new SSLHandshakeException("Pinned TLS init failed: " + pinEx.getMessage());
                }
            } else {
                try {
                    httpsConn.setSSLSocketFactory(getProtectedSystemSSLSocketFactory(forceDirectBypassVpn));
                } catch (Throwable t) {
                    Log.w(TAG, "Socket protect setup skipped: " + t.getMessage());
                }
            }
        }
        return conn;
    }

    private static String readResponseBody(HttpURLConnection conn) throws IOException {
        BufferedReader reader = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8));
        StringBuilder sb = new StringBuilder();
        String line;
        while ((line = reader.readLine()) != null) {
            sb.append(line);
        }
        reader.close();
        return sb.toString();
    }

    private static UpdateInfo parseSiteManifestJson(String rawJson, String sourceLabel, int currentCode) throws Exception {
        JSONObject json = new JSONObject(rawJson);
        boolean ok = json.optBoolean("ok", true);
        if (!ok) return null;

        boolean hasUpdate = json.optBoolean("has_update", true);
        int versionCode = json.optInt("version_code", json.optInt("versionCode", 0));
        String versionName = json.optString("version_name", json.optString("versionName", ""));
        String apkUrl = json.optString("apk_url", json.optString("download_url", ""));
        String originApkUrl = json.optString("origin_apk_url", "");
        String githubAssetUrl = json.optString("github_url",
                json.optString("github_asset_url", json.optString("mirror_url", "")));
        long fileSize = json.optLong("file_size", json.optLong("size", 0L));
        String sha256 = json.optString("sha256", json.optString("hash", ""));
        String signature = json.optString("signature", json.optString("sig", ""));
        String releaseNotes = json.optString("release_notes", json.optString("changelog", ""));

        int minSupportedVersionCode = json.optInt("min_supported_version_code", json.optInt("min_version_code", 0));
        String minSupportedVersionName = json.optString("min_supported_version_name", json.optString("min_version_name", ""));
        boolean isBlocked = json.optBoolean("is_blocked", false);
        String blockMessage = json.optString("block_message", "");
        int maxVersionsBehind = json.optInt("max_versions_behind", 3);
        String policyMode = json.optString("policy_mode", "auto");

        if (minSupportedVersionCode > 0 && currentCode < minSupportedVersionCode) {
            isBlocked = true;
        }

        return new UpdateInfo(hasUpdate, versionCode, versionName, apkUrl, originApkUrl, githubAssetUrl, sourceLabel,
                fileSize, sha256, signature, releaseNotes,
                minSupportedVersionCode, minSupportedVersionName, isBlocked, blockMessage, maxVersionsBehind, policyMode);
    }

    private static UpdateInfo fetchGithubReleaseInfo(Context context, int currentCode, boolean forceDirectBypassVpn) {
        HttpURLConnection conn = null;
        try {
            String currentUrl = GITHUB_RELEASES_API_URL;
            int code = -1;
            for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
                URL url = new URL(currentUrl);
                if (!"https".equalsIgnoreCase(url.getProtocol()) || !isGithubDownloadHost(url.getHost())) {
                    throw new SecurityException("Недопустимый URL GitHub Releases API: " + currentUrl);
                }
                if (conn != null) {
                    try { conn.disconnect(); } catch (Exception ignored) {}
                }
                conn = openJsonConnection(context, url, false, forceDirectBypassVpn, MANIFEST_TIMEOUT_CONNECT_MS, MANIFEST_TIMEOUT_READ_MS);
                conn.setRequestProperty("Accept", "application/vnd.github+json");
                code = conn.getResponseCode();
                if (code == HttpURLConnection.HTTP_MOVED_PERM
                        || code == HttpURLConnection.HTTP_MOVED_TEMP
                        || code == HttpURLConnection.HTTP_SEE_OTHER
                        || code == 307
                        || code == 308) {
                    String location = conn.getHeaderField("Location");
                    if (location == null || location.trim().isEmpty()) {
                        return null;
                    }
                    currentUrl = new URL(url, location.trim()).toString();
                    continue;
                }
                break;
            }
            if (code != 200) {
                AppLogger.w(TAG, "GitHub Releases API вернул HTTP код: " + code);
                return null;
            }

            JSONObject rel = new JSONObject(readResponseBody(conn));
            String tagName = rel.optString("tag_name", "").trim();
            String releaseTitle = rel.optString("name", "").trim();
            String body = rel.optString("body", "");

            String versionName = normalizeVersionName(tagName);
            if (versionName.isEmpty()) {
                versionName = normalizeVersionName(releaseTitle);
            }

            JSONArray assets = rel.optJSONArray("assets");
            String assetUrl = "";
            String assetName = "";
            long assetSize = 0L;
            String assetDigestSha256 = "";

            if (assets != null) {
                for (int i = 0; i < assets.length(); i++) {
                    JSONObject asset = assets.optJSONObject(i);
                    if (asset == null) continue;
                    String name = asset.optString("name", "");
                    String dlUrl = asset.optString("browser_download_url", "");
                    if (name.toLowerCase(Locale.ROOT).endsWith(".apk") && !dlUrl.isEmpty()) {
                        assetName = name;
                        assetUrl = dlUrl;
                        assetSize = asset.optLong("size", 0L);
                        String digest = asset.optString("digest", "").trim();
                        if (digest.toLowerCase(Locale.ROOT).startsWith("sha256:")) {
                            assetDigestSha256 = digest.substring("sha256:".length()).trim().toLowerCase(Locale.ROOT);
                        }
                        if (name.toLowerCase(Locale.ROOT).contains("llazyrin")
                                || name.toLowerCase(Locale.ROOT).contains("goblin")) {
                            break;
                        }
                    }
                }
            }

            if (assetUrl.isEmpty()) {
                AppLogger.w(TAG, "GitHub Releases API: не найден .apk файл в последнем релизе");
                return null;
            }

            int versionCode = extractVersionCodeFromGithub(assetName, body, releaseTitle, tagName);
            String sha256 = !assetDigestSha256.isEmpty() ? assetDigestSha256 : extractSha256FromBody(body);
            long fileSize = assetSize > 0L ? assetSize : extractSizeFromBody(body);
            String signature = extractSignatureFromBody(body);
            boolean hasUpdate = versionCode > currentCode;

            AppLogger.i(TAG, "GitHub Releases API: v" + versionName + " (b" + versionCode + "), size=" + fileSize);
            return new UpdateInfo(
                    hasUpdate,
                    versionCode,
                    versionName,
                    assetUrl,
                    assetUrl,
                    "github",
                    fileSize,
                    sha256,
                    signature,
                    body,
                    0, "", false, "", 3, "auto"
            );
        } catch (Exception e) {
            AppLogger.w(TAG, "Ошибка запроса GitHub Releases API: " + e.getMessage());
            return null;
        } finally {
            if (conn != null) {
                try { conn.disconnect(); } catch (Exception ignored) {}
            }
        }
    }

    private static String normalizeVersionName(String raw) {
        if (raw == null) return "";
        String cleaned = raw.trim();
        if (cleaned.startsWith("v") || cleaned.startsWith("V")) {
            cleaned = cleaned.substring(1).trim();
        }
        Matcher m = Pattern.compile("(\\d+(?:\\.\\d+)+)").matcher(cleaned);
        if (m.find()) {
            return m.group(1);
        }
        return cleaned;
    }

    private static int extractVersionCodeFromGithub(String assetName, String body, String title, String tagName) {
        String[] candidates = new String[] {
                assetName != null ? assetName : "",
                body != null ? body : "",
                title != null ? title : "",
                tagName != null ? tagName : ""
        };
        Pattern[] patterns = new Pattern[] {
                Pattern.compile("(?i)_b(\\d+)\\.apk"),
                Pattern.compile("(?i)(?:version_code|versionCode|build[\\s_:#-]+)(\\d+)"),
                Pattern.compile("(?i)\\(build\\s+(\\d+)\\)"),
                Pattern.compile("(?i)[_-]b(\\d+)\\b")
        };
        for (String text : candidates) {
            if (text.isEmpty()) continue;
            for (Pattern p : patterns) {
                Matcher m = p.matcher(text);
                if (m.find()) {
                    try {
                        int vc = Integer.parseInt(m.group(1));
                        if (vc > 0) return vc;
                    } catch (NumberFormatException ignored) {}
                }
            }
        }
        return 0;
    }

    private static String extractSha256FromBody(String body) {
        if (body == null || body.isEmpty()) return "";
        Matcher explicit = Pattern.compile("(?i)(?:sha[-_]?256|hash|хеш)[^\\n0-9a-f]{0,32}([0-9a-f]{64})").matcher(body);
        if (explicit.find()) {
            return explicit.group(1).toLowerCase(Locale.ROOT);
        }
        Matcher anyHex = Pattern.compile("\\b([0-9a-fA-F]{64})\\b").matcher(body);
        if (anyHex.find()) {
            return anyHex.group(1).toLowerCase(Locale.ROOT);
        }
        return "";
    }

    private static long extractSizeFromBody(String body) {
        if (body == null || body.isEmpty()) return 0L;
        Matcher m = Pattern.compile("(?i)(?:file_size|size|размер)[\\s:=]+(\\d{6,})").matcher(body);
        if (m.find()) {
            try {
                return Long.parseLong(m.group(1));
            } catch (NumberFormatException ignored) {}
        }
        return 0L;
    }

    private static String extractSignatureFromBody(String body) {
        if (body == null || body.isEmpty()) return "";
        Matcher m = Pattern.compile("(?i)(?:signature|rsa_signature)[\\s:=]+([A-Za-z0-9+/=]{128,})").matcher(body);
        if (m.find()) {
            return m.group(1).trim();
        }
        return "";
    }

    private static boolean isTrustedSiteHost(String host) {
        if (host == null) return false;
        String lower = host.toLowerCase(Locale.ROOT);
        return TRUSTED_HOST.equals(lower) || lower.endsWith("." + TRUSTED_HOST);
    }

    private static boolean isOriginSiteHost(String host) {
        return host != null && TRUSTED_HOST.equalsIgnoreCase(host);
    }

    private static boolean isGithubDownloadHost(String host) {
        if (host == null) return false;
        String lower = host.toLowerCase(Locale.ROOT);
        return "github.com".equals(lower)
                || lower.endsWith(".github.com")
                || lower.endsWith(".githubusercontent.com");
    }

    private static boolean isValidSha256Hex(String sha) {
        return sha != null && sha.matches("^[0-9a-fA-F]{64}$");
    }

    private static boolean isManifestTrusted(UpdateInfo info) {
        if (info == null) return false;
        if ("github".equalsIgnoreCase(info.source)) {
            if (!info.signature.isEmpty()) {
                return verifyUpdateSignature(info);
            }
            return isValidSha256Hex(info.sha256) && !info.apkUrl.isEmpty();
        }
        return verifyUpdateSignature(info);
    }

    /**
     * Показывает Material 3 диалог подтверждения обновления.
     */
    /**
     * Системное уведомление в трей о критической блокировке устаревшей версии.
     */
    public static void showForceUpdateNotification(Context context, UpdateInfo info) {
        if (context == null || info == null) return;
        ensureUpdateChannelCreated(context);

        try {
            NotificationManager nm = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;

            Intent intent = new Intent(context, MainActivity.class);
            intent.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            intent.putExtra(EXTRA_CHECK_UPDATE, true);

            int pendingFlags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                pendingFlags |= PendingIntent.FLAG_IMMUTABLE;
            }

            PendingIntent pendingIntent = PendingIntent.getActivity(
                    context,
                    NOTIF_ID_UPDATE_TRAY,
                    intent,
                    pendingFlags
            );

            String title = "⛔ llazyrinVPN заблокирован: требуется обновление";
            String text = "Ваша версия устарела и отключена сервером. Нажмите для обязательного обновления до v" + info.versionName;

            Notification.Builder builder;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                builder = new Notification.Builder(context, UPDATE_CHANNEL_ID);
            } else {
                builder = new Notification.Builder(context);
                builder.setPriority(Notification.PRIORITY_MAX);
            }

            builder.setContentTitle(title)
                    .setContentText(text)
                    .setSmallIcon(R.drawable.ic_launcher)
                    .setContentIntent(pendingIntent)
                    .setAutoCancel(false)
                    .setOngoing(true);

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN) {
                String bigText = text + "\n\nМинимально поддерживаемая версия: v" + info.minSupportedVersionName +
                        (info.blockMessage != null && !info.blockMessage.isEmpty() ? "\n\n" + info.blockMessage : "");
                builder.setStyle(new Notification.BigTextStyle().bigText(bigText));
            }

            nm.notify(NOTIF_ID_UPDATE_TRAY, builder.build());
        } catch (Throwable t) {
            AppLogger.w(TAG, "showForceUpdateNotification: " + t.getMessage());
        }
    }

    /**
     * Полноэкранный блокирующий диалог (Force Update):
     * - Не закрывается по тапу вне диалога или кнопке назад (закрывает всё приложение).
     * - Блокирует использование VPN до установки актуальной версии.
     * - Предоставляет возможность прямого скачивания и обновления с прогресс-баром.
     */
    public static void showForceUpdateDialog(final Activity activity, final UpdateInfo info, final String currentVersionName) {
        if (activity == null || activity.isFinishing()) return;

        if (activeBlockDialog != null && activeBlockDialog.isShowing()) {
            return;
        }

        final Dialog dialog = new Dialog(activity);
        activeBlockDialog = dialog;
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.setContentView(R.layout.dialog_app_update);

        Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            window.setGravity(Gravity.BOTTOM);
            window.setWindowAnimations(android.R.style.Animation_InputMethod);
            window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            window.setDimAmount(0.88f);
            window.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        }

        dialog.setCancelable(false);
        dialog.setCanceledOnTouchOutside(false);
        dialog.setOnKeyListener(new DialogInterface.OnKeyListener() {
            @Override
            public boolean onKey(DialogInterface d, int keyCode, android.view.KeyEvent event) {
                if (keyCode == android.view.KeyEvent.KEYCODE_BACK) {
                    activity.finishAffinity();
                    return true;
                }
                return false;
            }
        });

        // Скрываем крестик закрытия
        View btnCloseUpdateDialog = dialog.findViewById(R.id.btnCloseUpdateDialog);
        if (btnCloseUpdateDialog != null) {
            btnCloseUpdateDialog.setVisibility(View.GONE);
        }

        // Заголовок ошибки блокировки
        TextView tvUpdateTitle = dialog.findViewById(R.id.tvUpdateTitle);
        if (tvUpdateTitle != null) {
            tvUpdateTitle.setText("⛔ Версия приложения устарела");
            tvUpdateTitle.setTextColor(0xFFEF4444);
        }

        TextView tvCurrentVersionBadge = dialog.findViewById(R.id.tvCurrentVersionBadge);
        TextView tvNewVersionBadge = dialog.findViewById(R.id.tvNewVersionBadge);
        TextView tvUpdateSize = dialog.findViewById(R.id.tvUpdateSize);
        TextView tvReleaseNotes = dialog.findViewById(R.id.tvReleaseNotes);

        final View layoutUpdateActions = dialog.findViewById(R.id.layoutUpdateActions);
        final View layoutDownloadProgress = dialog.findViewById(R.id.layoutDownloadProgress);
        final ProgressBar pbDownload = dialog.findViewById(R.id.pbDownload);
        final TextView tvDownloadStatus = dialog.findViewById(R.id.tvDownloadStatus);
        final TextView tvDownloadProgress = dialog.findViewById(R.id.tvDownloadProgress);
        final TextView tvDownloadDetail = dialog.findViewById(R.id.tvDownloadDetail);

        final TextView btnUpdateNow = dialog.findViewById(R.id.btnUpdateNow);
        final TextView btnUpdateLater = dialog.findViewById(R.id.btnUpdateLater);

        if (tvCurrentVersionBadge != null) {
            tvCurrentVersionBadge.setText("v" + currentVersionName + " (отключена)");
            tvCurrentVersionBadge.setTextColor(0xFFEF4444);
        }
        if (tvNewVersionBadge != null) {
            tvNewVersionBadge.setText("v" + info.versionName + " (требуется)");
        }
        if (tvUpdateSize != null) {
            if (info.fileSize > 0) {
                double sizeMb = (double) info.fileSize / (1024.0 * 1024.0);
                tvUpdateSize.setText(String.format(Locale.US, "%.1f МБ", sizeMb));
            } else {
                tvUpdateSize.setText("~74 МБ");
            }
        }

        if (tvReleaseNotes != null) {
            StringBuilder sb = new StringBuilder();
            if (info.blockMessage != null && !info.blockMessage.isEmpty()) {
                sb.append(info.blockMessage).append("\n\n");
            } else {
                sb.append("Администратор сервера ограничил поддержку старых версий для обеспечения безопасности туннелей.\n\n");
            }
            if (info.minSupportedVersionName != null && !info.minSupportedVersionName.isEmpty()) {
                sb.append("• Минимально поддерживаемая версия: v").append(info.minSupportedVersionName).append("\n");
            }
            if (info.maxVersionsBehind > 0 && "auto".equals(info.policyMode)) {
                sb.append("• Порог автоблокировки: отставание на ").append(info.maxVersionsBehind).append(" и более обновлений\n");
            }
            if (info.releaseNotes != null && !info.releaseNotes.isEmpty()) {
                sb.append("\nЧто нового в актуальной версии v").append(info.versionName).append(":\n").append(info.releaseNotes);
            }
            tvReleaseNotes.setText(sb.toString());
        }

        if (btnUpdateLater != null) {
            btnUpdateLater.setText("ВЫЙТИ");
            btnUpdateLater.setTextColor(0xFFEF4444);
            btnUpdateLater.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    activity.finishAffinity();
                }
            });
        }

        if (btnUpdateNow != null) {
            btnUpdateNow.setText("ОБНОВИТЬ СЕЙЧАС");
            btnUpdateNow.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    if (isDownloading) return;

                    if (layoutUpdateActions != null) layoutUpdateActions.setVisibility(View.GONE);
                    if (layoutDownloadProgress != null) layoutDownloadProgress.setVisibility(View.VISIBLE);

                    startDownloadAndInstall(activity, info, dialog, pbDownload, tvDownloadStatus, tvDownloadProgress, tvDownloadDetail);
                }
            });
        }

        try {
            dialog.show();
        } catch (Exception ignored) {}
    }

    public static void showUpdateDialog(final Activity activity, final UpdateInfo info, final String currentVersionName) {
        if (activity == null || activity.isFinishing()) return;

        if (activeUpdateDialog != null && activeUpdateDialog.isShowing()) {
            AppLogger.d(TAG, "showUpdateDialog: Update dialog already showing, skipping duplicate request");
            return;
        }

        final Dialog dialog = new Dialog(activity);
        activeUpdateDialog = dialog;
        dialog.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override
            public void onDismiss(DialogInterface d) {
                if (activeUpdateDialog == dialog) {
                    activeUpdateDialog = null;
                }
            }
        });
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.setContentView(R.layout.dialog_app_update);

        Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            window.setGravity(Gravity.BOTTOM);
            window.setWindowAnimations(android.R.style.Animation_InputMethod);
            window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            window.setDimAmount(0.70f);
            window.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        }

        TextView tvCurrentVersionBadge = dialog.findViewById(R.id.tvCurrentVersionBadge);
        TextView tvNewVersionBadge = dialog.findViewById(R.id.tvNewVersionBadge);
        TextView tvUpdateSize = dialog.findViewById(R.id.tvUpdateSize);
        TextView tvReleaseNotes = dialog.findViewById(R.id.tvReleaseNotes);

        final View layoutUpdateActions = dialog.findViewById(R.id.layoutUpdateActions);
        final View layoutDownloadProgress = dialog.findViewById(R.id.layoutDownloadProgress);
        final ProgressBar pbDownload = dialog.findViewById(R.id.pbDownload);
        final TextView tvDownloadStatus = dialog.findViewById(R.id.tvDownloadStatus);
        final TextView tvDownloadProgress = dialog.findViewById(R.id.tvDownloadProgress);
        final TextView tvDownloadDetail = dialog.findViewById(R.id.tvDownloadDetail);

        final TextView btnUpdateNow = dialog.findViewById(R.id.btnUpdateNow);
        final TextView btnUpdateLater = dialog.findViewById(R.id.btnUpdateLater);
        final View btnCloseUpdateDialog = dialog.findViewById(R.id.btnCloseUpdateDialog);

        if (tvCurrentVersionBadge != null) {
            tvCurrentVersionBadge.setText("v" + currentVersionName);
        }
        if (tvNewVersionBadge != null) {
            tvNewVersionBadge.setText("v" + info.versionName);
        }
        if (tvUpdateSize != null) {
            if (info.fileSize > 0) {
                double sizeMb = (double) info.fileSize / (1024.0 * 1024.0);
                tvUpdateSize.setText(String.format(Locale.US, "%.1f МБ", sizeMb));
            } else {
                tvUpdateSize.setText("~28 МБ");
            }
        }
        if (tvReleaseNotes != null && !info.releaseNotes.isEmpty()) {
            tvReleaseNotes.setText(info.releaseNotes);
        }

        View.OnClickListener dismissListener = new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (isDownloading) {
                    Toast.makeText(activity, "Загрузка обновления продолжается в фоне...", Toast.LENGTH_SHORT).show();
                }
                dialog.dismiss();
            }
        };

        if (btnCloseUpdateDialog != null) {
            btnCloseUpdateDialog.setOnClickListener(dismissListener);
        }
        if (btnUpdateLater != null) {
            btnUpdateLater.setOnClickListener(dismissListener);
        }

        if (btnUpdateNow != null) {
            btnUpdateNow.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    if (isDownloading) return;

                    // Переключаем диалог в режим загрузки (оставляем возможность свернуть диалог кнопкой закрытия/Назад)
                    if (layoutUpdateActions != null) layoutUpdateActions.setVisibility(View.GONE);
                    if (layoutDownloadProgress != null) layoutDownloadProgress.setVisibility(View.VISIBLE);
                    if (pbDownload != null) {
                        pbDownload.setIndeterminate(info == null || info.fileSize <= 0);
                        pbDownload.setProgress(0);
                    }
                    if (tvDownloadStatus != null) tvDownloadStatus.setText("Подготовка защищенного скачивания...");
                    if (tvDownloadProgress != null) tvDownloadProgress.setText("0%");

                    startDownloadAndInstall(activity, info, dialog, pbDownload, tvDownloadStatus, tvDownloadProgress, tvDownloadDetail);
                }
            });
        }

        try {
            dialog.show();
            if (dialog.getWindow() != null) {
                dialog.getWindow().setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
                dialog.getWindow().setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            }
        } catch (Exception ignored) {}
    }

    private static final class DownloadCandidate {
        final String url;
        final String label;
        final boolean forceDirectBypassVpn;
        volatile long latencyMs = Long.MAX_VALUE;
        volatile String resolvedUrl;

        DownloadCandidate(String url, String label, boolean forceDirectBypassVpn) {
            this.url = url;
            this.label = label;
            this.forceDirectBypassVpn = forceDirectBypassVpn;
            this.resolvedUrl = url;
        }
    }

    private static List<DownloadCandidate> buildDownloadCandidates(Context context, UpdateInfo finalInfo) {
        List<DownloadCandidate> list = new ArrayList<DownloadCandidate>();
        boolean vpnActive = GoblinVpnService.isTunnelActuallyAlive(context);
        if (finalInfo.githubAssetUrl != null && !finalInfo.githubAssetUrl.isEmpty()) {
            list.add(new DownloadCandidate(finalInfo.githubAssetUrl, "GitHub", true));
        }
        if (finalInfo.apkUrl != null && !finalInfo.apkUrl.isEmpty()) {
            list.add(new DownloadCandidate(finalInfo.apkUrl, "CDN", false));
        }
        if (vpnActive && finalInfo.githubAssetUrl != null && !finalInfo.githubAssetUrl.isEmpty()) {
            list.add(new DownloadCandidate(finalInfo.githubAssetUrl, "GitHub VPN", false));
        }
        if (finalInfo.originApkUrl != null && !finalInfo.originApkUrl.isEmpty()
                && !finalInfo.originApkUrl.equals(finalInfo.apkUrl)) {
            list.add(new DownloadCandidate(finalInfo.originApkUrl, "Origin", false));
        }
        return list;
    }

    private static void probeFastestDownloadOrder(final Context context, final List<DownloadCandidate> candidates) {
        if (candidates == null || candidates.size() <= 1) return;
        final int probeCount = Math.min(3, candidates.size());
        final CountDownLatch latch = new CountDownLatch(probeCount);
        final ExecutorService probePool = Executors.newFixedThreadPool(probeCount);

        for (int i = 0; i < probeCount; i++) {
            final DownloadCandidate cand = candidates.get(i);
            probePool.execute(new Runnable() {
                @Override
                public void run() {
                    HttpURLConnection probeConn = null;
                    long startedNs = System.nanoTime();
                    try {
                        URL startUrl = new URL(cand.url);
                        String host = startUrl.getHost();
                        boolean pinTls = isOriginSiteHost(host);
                        probeConn = openDownloadConnectionWithRedirects(
                                context, cand.url, pinTls, cand.forceDirectBypassVpn,
                                MAX_REDIRECTS, PROBE_TIMEOUT_CONNECT_MS, PROBE_TIMEOUT_READ_MS, true
                        );
                        int code = probeConn.getResponseCode();
                        if (code == HttpURLConnection.HTTP_OK || code == 206) {
                            cand.latencyMs = Math.max(1L, (System.nanoTime() - startedNs) / 1_000_000L);
                            cand.resolvedUrl = probeConn.getURL() != null ? probeConn.getURL().toString() : cand.url;
                            AppLogger.i(TAG, "Зеркало [" + cand.label + "] ответило за " + cand.latencyMs + " мс (HTTP " + code + ")");
                        }
                    } catch (Throwable t) {
                        AppLogger.d(TAG, "Проба зеркала [" + cand.label + "] не удалась: " + t.getMessage());
                    } finally {
                        if (probeConn != null) {
                            try { probeConn.disconnect(); } catch (Throwable ignored) {}
                        }
                        latch.countDown();
                    }
                }
            });
        }
        try {
            latch.await(PROBE_TIMEOUT_CONNECT_MS + PROBE_TIMEOUT_READ_MS + 400L, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        } finally {
            probePool.shutdownNow();
        }
        Collections.sort(candidates, new Comparator<DownloadCandidate>() {
            @Override
            public int compare(DownloadCandidate a, DownloadCandidate b) {
                return Long.compare(a.latencyMs, b.latencyMs);
            }
        });
    }

    private static String formatDownloadSpeed(long bytesPerSec) {
        if (bytesPerSec >= 1024L * 1024L) {
            return String.format(Locale.US, "%.1f МБ/с", bytesPerSec / (1024.0 * 1024.0));
        }
        return String.format(Locale.US, "%d КБ/с", Math.max(1L, bytesPerSec / 1024L));
    }

    /**
     * Загрузка APK с быстрым выбором самого быстрого зеркала, потоковым SHA-256 и контролем зависания.
     */
    private static void startDownloadAndInstall(final Activity activity, final UpdateInfo info, final Dialog dialog,
                                                final ProgressBar pbDownload, final TextView tvDownloadStatus,
                                                final TextView tvDownloadProgress, final TextView tvDownloadDetail) {
        isDownloading = true;

        DOWNLOAD_EXECUTOR.execute(new Runnable() {
            @Override
            public void run() {
                File cacheDir = activity.getCacheDir();
                final File targetApkFile = cacheDir != null ? new File(cacheDir, APK_FILE_NAME) : null;
                FileOutputStream fos = null;
                InputStream in = null;
                HttpURLConnection conn = null;

                try {
                    if (targetApkFile == null) {
                        throw new IOException("Недоступна директория кэша для сохранения APK");
                    }
                    // Не тратим время на повторный fetchUpdateInfo(), если манифест уже валиден и содержит SHA-256
                    UpdateInfo currentInfo = info;
                    if (currentInfo == null || !isManifestTrusted(currentInfo) || !isValidSha256Hex(currentInfo.sha256)) {
                        AppLogger.w(TAG, "Кэш обновления не содержит валидной подписи/хеша, запрашиваем свежий манифест...");
                        try {
                            UpdateInfo fresh = fetchUpdateInfo(activity);
                            if (fresh != null && isManifestTrusted(fresh)) {
                                currentInfo = fresh;
                            }
                        } catch (Exception e) {
                            AppLogger.w(TAG, "Не удалось обновить манифест на лету: " + e.getMessage());
                        }
                    }
                    final UpdateInfo finalInfo = currentInfo;

                    if (!isManifestTrusted(finalInfo)) {
                        throw new SecurityException("ОШИБКА БЕЗОПАСНОСТИ: Манифест обновления не содержит валидной подписи разработчика или SHA-256!");
                    }

                    final List<DownloadCandidate> candidates = buildDownloadCandidates(activity, finalInfo);
                    if (candidates.isEmpty()) {
                        throw new IOException("Отсутствует URL загрузки APK");
                    }

                    MAIN_HANDLER.post(new Runnable() {
                        @Override
                        public void run() {
                            if (isActivityAlive(activity) && tvDownloadStatus != null) {
                                tvDownloadStatus.setText("Выбор самого быстрого сервера...");
                            }
                        }
                    });
                    probeFastestDownloadOrder(activity, candidates);

                    MessageDigest digest = null;
                    Throwable lastDownloadError = null;
                    boolean downloadCompleted = false;

                    for (int attemptIdx = 0; attemptIdx < candidates.size(); attemptIdx++) {
                        final DownloadCandidate cand = candidates.get(attemptIdx);
                        final String targetUrl = (cand.resolvedUrl != null && !cand.resolvedUrl.isEmpty()) ? cand.resolvedUrl : cand.url;
                        final String candidateHost = new URL(targetUrl).getHost();
                        final boolean pinCandidateTls = isOriginSiteHost(candidateHost);

                        MAIN_HANDLER.post(new Runnable() {
                            @Override
                            public void run() {
                                if (isActivityAlive(activity) && tvDownloadStatus != null) {
                                    tvDownloadStatus.setText("Подключение (" + cand.label + ")...");
                                }
                            }
                        });

                        try {
                            if (targetApkFile.exists()) {
                                targetApkFile.delete();
                            }

                            conn = openDownloadConnectionWithRedirects(
                                    activity, targetUrl, pinCandidateTls, cand.forceDirectBypassVpn,
                                    MAX_REDIRECTS, DOWNLOAD_TIMEOUT_CONNECT_MS, DOWNLOAD_TIMEOUT_READ_MS, false
                            );
                            int responseCode = conn.getResponseCode();
                            if (responseCode != HttpURLConnection.HTTP_OK) {
                                throw new IOException("Сервер загрузки вернул код ответа: " + responseCode);
                            }

                            long contentLen = conn.getContentLength();
                            if (contentLen <= 0 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                                contentLen = conn.getContentLengthLong();
                            }
                            final long totalBytes = contentLen > 0 ? contentLen : finalInfo.fileSize;
                            MAIN_HANDLER.post(new Runnable() {
                                @Override
                                public void run() {
                                    if (isActivityAlive(activity) && pbDownload != null) {
                                        pbDownload.setIndeterminate(totalBytes <= 0);
                                    }
                                }
                            });

                            in = conn.getInputStream();
                            fos = new FileOutputStream(targetApkFile);

                            digest = MessageDigest.getInstance("SHA-256");

                            byte[] buffer = new byte[32768]; // 32KB буфер для высокой пропускной способности
                            int bytesRead;
                            long downloadedBytes = 0;
                            long lastUiTime = 0;
                            final long attemptStartMs = System.currentTimeMillis();
                            long speedWindowStartMs = attemptStartMs;
                            long speedWindowBytes = 0;
                            long lastFastAtMs = attemptStartMs;
                            long lastBytesPerSec = 0;

                            while ((bytesRead = in.read(buffer)) != -1) {
                                digest.update(buffer, 0, bytesRead);
                                fos.write(buffer, 0, bytesRead);

                                downloadedBytes += bytesRead;
                                speedWindowBytes += bytesRead;

                                long now = System.currentTimeMillis();
                                long windowMs = now - speedWindowStartMs;
                                if (windowMs >= 1000L) {
                                    lastBytesPerSec = (speedWindowBytes * 1000L) / Math.max(1L, windowMs);
                                    if (lastBytesPerSec >= STALL_MIN_BYTES_PER_SEC) {
                                        lastFastAtMs = now;
                                    }
                                    speedWindowStartMs = now;
                                    speedWindowBytes = 0;

                                    if ((now - attemptStartMs > STALL_GRACE_MS)
                                            && (now - lastFastAtMs >= STALL_LIMIT_MS)
                                            && (attemptIdx + 1 < candidates.size())) {
                                        throw new IOException("Низкая скорость (" + cand.label + ": " + formatDownloadSpeed(lastBytesPerSec) + "), переключаем зеркало...");
                                    }
                                }

                                boolean isDone = totalBytes > 0 && downloadedBytes >= totalBytes;
                                if (now - lastUiTime >= 150 || isDone) {
                                    lastUiTime = now;
                                    final int percent = totalBytes > 0 ? Math.min(100, (int) ((downloadedBytes * 100L) / totalBytes)) : 0;
                                    final long curBytes = downloadedBytes;
                                    final String speedLabel = lastBytesPerSec > 0
                                            ? ("Загрузка (" + cand.label + " • " + formatDownloadSpeed(lastBytesPerSec) + ")...")
                                            : ("Загрузка (" + cand.label + ")...");

                                    MAIN_HANDLER.post(new Runnable() {
                                        @Override
                                        public void run() {
                                            if (!isActivityAlive(activity)) return;
                                            if (tvDownloadStatus != null) tvDownloadStatus.setText(speedLabel);
                                            if (pbDownload != null && totalBytes > 0) pbDownload.setProgress(percent);
                                            if (tvDownloadProgress != null) {
                                                tvDownloadProgress.setText(totalBytes > 0 ? (percent + "%") : "•••");
                                            }
                                            if (tvDownloadDetail != null) {
                                                double curMb = (double) curBytes / (1024.0 * 1024.0);
                                                if (totalBytes > 0) {
                                                    double totMb = (double) totalBytes / (1024.0 * 1024.0);
                                                    tvDownloadDetail.setText(String.format(Locale.US, "%.1f / %.1f МБ", curMb, totMb));
                                                } else {
                                                    tvDownloadDetail.setText(String.format(Locale.US, "%.1f МБ", curMb));
                                                }
                                            }
                                        }
                                    });
                                }
                            }

                            fos.flush();
                            fos.close();
                            fos = null;

                            in.close();
                            in = null;
                            conn.disconnect();
                            conn = null;
                            downloadCompleted = true;
                            break;
                        } catch (SecurityException secEx) {
                            throw secEx;
                        } catch (Throwable attemptEx) {
                            lastDownloadError = attemptEx;
                            AppLogger.w(TAG, "Ошибка загрузки [" + cand.label + "] (" + targetUrl + "): " + attemptEx.getMessage());
                            try { if (fos != null) fos.close(); } catch (Throwable ignored) {}
                            fos = null;
                            try { if (in != null) in.close(); } catch (Throwable ignored) {}
                            in = null;
                            if (conn != null) {
                                try { conn.disconnect(); } catch (Throwable ignored) {}
                                conn = null;
                            }
                            if (targetApkFile.exists()) {
                                targetApkFile.delete();
                            }
                        }
                    }

                    if (!downloadCompleted || digest == null) {
                        if (lastDownloadError instanceof Exception) {
                            throw (Exception) lastDownloadError;
                        }
                        throw new IOException(lastDownloadError != null ? lastDownloadError.getMessage() : "Не удалось загрузить APK ни с одного источника");
                    }

                    // =========================================================================
                    // КРИТИЧЕСКАЯ ПРОВЕРКА ЦЕЛОСТНОСТИ И ПОДЛИННОСТИ (Anti-MITM / Anti-Tampering)
                    // =========================================================================
                    MAIN_HANDLER.post(new Runnable() {
                        @Override
                        public void run() {
                            if (isActivityAlive(activity) && tvDownloadStatus != null) {
                                tvDownloadStatus.setText("Проверка цифровой подписи и SHA-256...");
                            }
                        }
                    });

                    byte[] hashBytes = digest.digest();
                    StringBuilder sb = new StringBuilder();
                    for (byte b : hashBytes) {
                        sb.append(String.format("%02x", b));
                    }
                    final String calculatedSha256 = sb.toString().toLowerCase(Locale.ROOT).trim();
                    final String expectedSha256 = finalInfo.sha256 != null ? finalInfo.sha256.toLowerCase(Locale.ROOT).trim() : "";

                    AppLogger.i(TAG, "SHA-256 скачанного APK: " + calculatedSha256);
                    AppLogger.i(TAG, "SHA-256 ожидаемый:       " + expectedSha256);

                    // СТРОГАЯ ВАЛИДАЦИЯ ХЕША
                    if (expectedSha256.isEmpty() || !calculatedSha256.equalsIgnoreCase(expectedSha256)) {
                        // ОБНАРУЖЕНА ПОДМЕНА ИЛИ ПЕРЕХВАТ ТРАФИКА!
                        if (targetApkFile.exists()) {
                            targetApkFile.delete(); // МГНОВЕННОЕ УНИЧТОЖЕНИЕ СКОМПРОМЕТИРОВАННОГО ФАЙЛА
                        }

                        MAIN_HANDLER.post(new Runnable() {
                            @Override
                            public void run() {
                                isDownloading = false;
                                safeDismissDialog(activity, dialog);
                                showSecurityAlert(activity,
                                        "КРИТИЧЕСКАЯ ОШИБКА БЕЗОПАСНОСТИ: Хеш файла не совпал с официальным сервером! Обновление заблокировано для защиты устройства.\n\n" +
                                                "Ожидаемый хеш: " + expectedSha256 + "\n" +
                                                "Полученный хеш: " + calculatedSha256);
                            }
                        });
                        return;
                    }

                    // ПРОВЕРКА РАЗМЕРА ФАЙЛА
                    if (finalInfo.fileSize > 0 && targetApkFile.length() != finalInfo.fileSize) {
                        final long actualSize = targetApkFile.length();
                        if (targetApkFile.exists()) {
                            targetApkFile.delete();
                        }
                        MAIN_HANDLER.post(new Runnable() {
                            @Override
                            public void run() {
                                isDownloading = false;
                                safeDismissDialog(activity, dialog);
                                showSecurityAlert(activity, "ОШИБКА БЕЗОПАСНОСТИ: Размер файла (" +
                                        actualSize + " байт) не совпал с сервером (" + finalInfo.fileSize + " байт). Файл удален.");
                            }
                        });
                        return;
                    }

                    // =========================================================================
                    // КРИТИЧЕСКАЯ ПРОВЕРКА ПОДПИСИ И СЕРТИФИКАТА APK (Anti-Downgrade / Anti-Tampering)
                    // =========================================================================
                    MAIN_HANDLER.post(new Runnable() {
                        @Override
                        public void run() {
                            if (isActivityAlive(activity) && tvDownloadStatus != null) {
                                tvDownloadStatus.setText("Проверка сертификата разработчика и версии...");
                            }
                        }
                    });

                    if (!verifyApkPackageIntegrity(activity, targetApkFile, finalInfo, getAppVersionCode(activity))) {
                        if (targetApkFile.exists()) {
                            targetApkFile.delete(); // МГНОВЕННОЕ УНИЧТОЖЕНИЕ СКОМПРОМЕТИРОВАННОГО ФАЙЛА
                        }

                        MAIN_HANDLER.post(new Runnable() {
                            @Override
                            public void run() {
                                isDownloading = false;
                                safeDismissDialog(activity, dialog);
                                showSecurityAlert(activity, "🚨 КРИТИЧЕСКАЯ ОШИБКА БЕЗОПАСНОСТИ: APK-файл не прошел верификацию сертификата разработчика или версии пакета! Обновление заблокировано.");
                            }
                        });
                        return;
                    }

                    // Файл 100% подлинный и защищен
                    final File verifiedApk = targetApkFile;
                    MAIN_HANDLER.post(new Runnable() {
                        @Override
                        public void run() {
                            isDownloading = false;
                            safeDismissDialog(activity, dialog);
                            if (isActivityAlive(activity)) {
                                Toast.makeText(activity, "Хеш SHA-256 подтвержден. Запуск установки...", Toast.LENGTH_SHORT).show();
                                installApk(activity, verifiedApk);
                            }
                        }
                    });

                } catch (final Throwable e) {
                    AppLogger.e(TAG, "Ошибка загрузки обновления: " + e.getMessage(), e);
                    if (targetApkFile != null && targetApkFile.exists()) {
                        targetApkFile.delete();
                    }

                    MAIN_HANDLER.post(new Runnable() {
                        @Override
                        public void run() {
                            isDownloading = false;
                            safeDismissDialog(activity, dialog);
                            if (isActivityAlive(activity)) {
                                String msg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                                Toast.makeText(activity, "Не удалось загрузить обновление: " + msg, Toast.LENGTH_LONG).show();
                            }
                        }
                    });
                } finally {
                    isDownloading = false;
                    try { if (fos != null) fos.close(); } catch (Throwable ignored) {}
                    try { if (in != null) in.close(); } catch (Throwable ignored) {}
                    if (conn != null) {
                        try { conn.disconnect(); } catch (Throwable ignored) {}
                    }
                }
            }
        });
    }

    /**
     * Запуск системного PackageInstaller через безопасный AppFileProvider Intent.
     */
    public static void installApk(final Activity activity, final File apkFile) {
        if (activity == null || activity.isFinishing() || apkFile == null || !apkFile.exists()) {
            return;
        }

        // Проверка разрешения на установку из неизвестных источников для Android 8.0+ (API 26+)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            boolean canInstall = activity.getPackageManager().canRequestPackageInstalls();
            if (!canInstall) {
                pendingInstallFile = apkFile;

                new AlertDialog.Builder(activity, AlertDialog.THEME_DEVICE_DEFAULT_DARK)
                        .setTitle("🔒 Разрешение на установку")
                        .setMessage("Для завершения официального обновления llazyrinVPN разрешите установку приложений в настройках Android.")
                        .setPositiveButton("В настройки", new DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(DialogInterface dialog, int which) {
                                try {
                                    Intent intent = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES);
                                    intent.setData(Uri.parse("package:" + activity.getPackageName()));
                                    activity.startActivity(intent);
                                } catch (Exception e) {
                                    activity.startActivity(new Intent(Settings.ACTION_SECURITY_SETTINGS));
                                }
                            }
                        })
                        .setNegativeButton("Отмена", null)
                        .show();
                return;
            }
        }

        try {
            Intent intent = new Intent(Intent.ACTION_VIEW);
            Uri apkUri = AppFileProvider.getUriForFile(activity, apkFile);
            intent.setDataAndType(apkUri, "application/vnd.android.package-archive");
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);

            // Grant URI read permission explicitly to all matching resolver packages (Realme UI / ColorOS / HyperOS)
            try {
                java.util.List<android.content.pm.ResolveInfo> resolveInfoList = activity.getPackageManager()
                        .queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY);
                if (resolveInfoList != null) {
                    for (android.content.pm.ResolveInfo resolveInfo : resolveInfoList) {
                        if (resolveInfo.activityInfo != null && resolveInfo.activityInfo.packageName != null) {
                            activity.grantUriPermission(resolveInfo.activityInfo.packageName, apkUri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
                        }
                    }
                }
            } catch (Throwable t) {
                AppLogger.w(TAG, "grantUriPermission resolver scan: " + t.getMessage());
            }

            activity.startActivity(intent);
            try {
                ru.llazyrin.goblinvpn.nodes.update.UpdateCloudBannerNode bn =
                        ru.llazyrin.goblinvpn.nodes.NodeRegistry.getInstance(activity).getNode(
                                ru.llazyrin.goblinvpn.nodes.NodeId.SEAMLESS_UPDATE_BANNER,
                                ru.llazyrin.goblinvpn.nodes.update.UpdateCloudBannerNode.class);
                if (bn != null) {
                    bn.markRestartPending(true);
                }
            } catch (Throwable ignored) {}
        } catch (Exception e) {
            AppLogger.e(TAG, "Ошибка вызова PackageInstaller: " + e.getMessage());
            Toast.makeText(activity, "Ошибка запуска установщика: " + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private static boolean isActivityAlive(Activity activity) {
        if (activity == null || activity.isFinishing()) return false;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR1 && activity.isDestroyed()) {
            return false;
        }
        return true;
    }

    private static void safeDismissDialog(Activity activity, Dialog dialog) {
        if (dialog == null || !isActivityAlive(activity)) return;
        try {
            if (dialog.isShowing()) {
                dialog.dismiss();
            }
        } catch (Throwable ignored) {}
    }

    /**
     * Диалог критического предупреждения о нарушении безопасности / подмене файла.
     */
    private static void showSecurityAlert(Activity activity, String message) {
        if (!isActivityAlive(activity)) return;

        try {
            new AlertDialog.Builder(activity, AlertDialog.THEME_DEVICE_DEFAULT_DARK)
                    .setTitle("🚨 ОШИБКА БЕЗОПАСНОСТИ")
                    .setMessage(message)
                    .setPositiveButton("Понятно", null)
                    .setIcon(android.R.drawable.ic_dialog_alert)
                    .show();
        } catch (Throwable ignored) {}
    }

    public static int getAppVersionCode(Context context) {
        try {
            PackageInfo pInfo = context.getPackageManager().getPackageInfo(context.getPackageName(), 0);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                return (int) pInfo.getLongVersionCode();
            } else {
                return pInfo.versionCode;
            }
        } catch (Exception e) {
            return 21;
        }
    }

    public static String getAppVersionName(Context context) {
        try {
            return context.getPackageManager().getPackageInfo(context.getPackageName(), 0).versionName;
        } catch (Exception e) {
            return "2.6.2";
        }
    }

    /**
     * Создает SSLSocketFactory с Certificate Pinning и защитой от зацикливания сокетов через VPN.
     */
    public static SSLSocketFactory getPinnedSSLSocketFactory() throws Exception {
        return getPinnedSSLSocketFactory(false);
    }

    public static SSLSocketFactory getPinnedSSLSocketFactory(boolean forceDirectBypassVpn) throws Exception {
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init((java.security.KeyStore) null);

        X509TrustManager defaultTm = null;
        for (TrustManager tm : tmf.getTrustManagers()) {
            if (tm instanceof X509TrustManager) {
                defaultTm = (X509TrustManager) tm;
                break;
            }
        }

        final X509TrustManager finalDefaultTm = defaultTm;

        X509TrustManager pinningTm = new X509TrustManager() {
            @Override
            public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException {
                if (finalDefaultTm != null) {
                    finalDefaultTm.checkClientTrusted(chain, authType);
                }
            }

            @Override
            public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
                if (finalDefaultTm != null) {
                    finalDefaultTm.checkServerTrusted(chain, authType);
                }

                if (chain == null || chain.length == 0) {
                    throw new CertificateException("Empty certificate chain");
                }

                boolean pinnedMatch = false;
                try {
                    MessageDigest sha256 = MessageDigest.getInstance("SHA-256");
                    for (X509Certificate cert : chain) {
                        byte[] encoded = cert.getEncoded();
                        byte[] digest = sha256.digest(encoded);
                        StringBuilder hex = new StringBuilder();
                        for (byte b : digest) {
                            hex.append(String.format("%02x", b));
                        }
                        String certFingerprint = hex.toString();
                        for (String pin : PINNED_CERT_SHA256) {
                            if (pin.equalsIgnoreCase(certFingerprint)) {
                                pinnedMatch = true;
                                break;
                            }
                        }
                        if (pinnedMatch) break;
                    }
                } catch (Exception e) {
                    throw new CertificateException("Certificate pinning check failed: " + e.getMessage(), e);
                }

                if (!pinnedMatch) {
                    throw new CertificateException("Certificate pinning validation failed! Server certificate does not match pinned fingerprints.");
                }
            }

            @Override
            public X509Certificate[] getAcceptedIssuers() {
                return finalDefaultTm != null ? finalDefaultTm.getAcceptedIssuers() : new X509Certificate[0];
            }
        };

        SSLContext sslContext = SSLContext.getInstance("TLS");
        sslContext.init(null, new TrustManager[]{pinningTm}, new java.security.SecureRandom());
        return new ProtectedSSLSocketFactory(sslContext.getSocketFactory(), forceDirectBypassVpn);
    }

    /**
     * SSLSocketFactory со стандартным системным TrustManager (для CDN edge и GitHub Releases/objects.githubusercontent.com)
     * и защитой сокетов через GoblinVpnService.protectSocket(...) при отключенном VPN или принудительном обходе VPN.
     */
    public static SSLSocketFactory getProtectedSystemSSLSocketFactory() throws Exception {
        return getProtectedSystemSSLSocketFactory(false);
    }

    public static SSLSocketFactory getProtectedSystemSSLSocketFactory(boolean forceDirectBypassVpn) throws Exception {
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init((java.security.KeyStore) null);
        SSLContext sslContext = SSLContext.getInstance("TLS");
        sslContext.init(null, tmf.getTrustManagers(), new java.security.SecureRandom());
        return new ProtectedSSLSocketFactory(sslContext.getSocketFactory(), forceDirectBypassVpn);
    }

    private static HttpURLConnection openDownloadConnectionWithRedirects(Context context, String initialUrl,
                                                                       boolean usePinnedTls, boolean forceDirectBypassVpn,
                                                                       int maxRedirects, int connectTimeoutMs,
                                                                       int readTimeoutMs, boolean rangeZeroProbe) throws Exception {
        String currentUrl = initialUrl;
        for (int hop = 0; hop <= maxRedirects; hop++) {
            URL url = new URL(currentUrl);
            if (!"https".equalsIgnoreCase(url.getProtocol())) {
                throw new SecurityException("ОШИБКА БЕЗОПАСНОСТИ: URL загрузки должен использовать только HTTPS протокол!");
            }
            String host = url.getHost();
            boolean hostAllowed = usePinnedTls
                    ? isTrustedSiteHost(host)
                    : (isGithubDownloadHost(host) || isTrustedSiteHost(host));
            if (!hostAllowed) {
                throw new SecurityException("ОШИБКА БЕЗОПАСНОСТИ: Недоверенный домен загрузки: " + host);
            }

            HttpURLConnection conn = null;
            boolean vpnAlive = !forceDirectBypassVpn && ru.llazyrin.goblinvpn.service.GoblinVpnService.isTunnelActuallyAlive(context);
            if (vpnAlive) {
                try {
                    java.net.Proxy localHttpProxy = new java.net.Proxy(
                            java.net.Proxy.Type.HTTP,
                            new java.net.InetSocketAddress("127.0.0.1", GoblinVpnService.getLocalHttpProxyPort())
                    );
                    GoblinVpnService.installLocalProxyAuthenticator();
                    conn = (HttpURLConnection) url.openConnection(localHttpProxy);
                    conn.setInstanceFollowRedirects(false);
                    conn.setConnectTimeout(connectTimeoutMs);
                    conn.setReadTimeout(readTimeoutMs);
                    conn.setRequestProperty("User-Agent", "GoblinVPN-Updater/" + getAppVersionName(context) + " (Android)");
                    if (rangeZeroProbe) {
                        conn.setRequestProperty("Range", "bytes=0-0");
                    }
                    String proxyAuth = GoblinVpnService.getLocalProxyAuthHeader();
                    if (proxyAuth != null && !proxyAuth.isEmpty()) {
                        conn.setRequestProperty("Proxy-Authorization", proxyAuth);
                    }
                    if (conn instanceof HttpsURLConnection) {
                        HttpsURLConnection httpsConn = (HttpsURLConnection) conn;
                        httpsConn.setHostnameVerifier(HttpsURLConnection.getDefaultHostnameVerifier());
                        SSLSocketFactory sf = (isOriginSiteHost(host) || (usePinnedTls && isOriginSiteHost(host)))
                                ? getPinnedSSLSocketFactory(false)
                                : getProtectedSystemSSLSocketFactory(false);
                        httpsConn.setSSLSocketFactory(sf);
                    }
                    int proxyCode = conn.getResponseCode();
                    if (proxyCode > 0) {
                        // Reuse already opened proxied response flow below
                    }
                } catch (SSLHandshakeException sslEx) {
                    if (conn != null) {
                        try { conn.disconnect(); } catch (Throwable ignored) {}
                    }
                    throw sslEx;
                } catch (Throwable proxyErr) {
                    if (conn != null) {
                        try { conn.disconnect(); } catch (Throwable ignored) {}
                    }
                    conn = null;
                }
            }
            if (conn == null) {
                conn = (HttpURLConnection) url.openConnection();
                conn.setInstanceFollowRedirects(false);
                conn.setConnectTimeout(connectTimeoutMs);
                conn.setReadTimeout(readTimeoutMs);
                conn.setRequestProperty("User-Agent", "GoblinVPN-Updater/" + getAppVersionName(context) + " (Android)");
                if (rangeZeroProbe) {
                    conn.setRequestProperty("Range", "bytes=0-0");
                }
                if (conn instanceof HttpsURLConnection) {
                    HttpsURLConnection httpsConn = (HttpsURLConnection) conn;
                    httpsConn.setHostnameVerifier(HttpsURLConnection.getDefaultHostnameVerifier());
                    if (isOriginSiteHost(host)) {
                        try {
                            httpsConn.setSSLSocketFactory(getPinnedSSLSocketFactory(forceDirectBypassVpn));
                        } catch (Exception pinEx) {
                            throw new SSLHandshakeException("Pinned TLS init failed for " + host + ": " + pinEx.getMessage());
                        }
                    } else {
                        try {
                            httpsConn.setSSLSocketFactory(getProtectedSystemSSLSocketFactory(forceDirectBypassVpn));
                        } catch (Throwable t) {
                            Log.w(TAG, "Socket protect setup skipped: " + t.getMessage());
                        }
                    }
                }
            }

            int code = conn.getResponseCode();
            if (code == HttpURLConnection.HTTP_MOVED_PERM
                    || code == HttpURLConnection.HTTP_MOVED_TEMP
                    || code == HttpURLConnection.HTTP_SEE_OTHER
                    || code == 307
                    || code == 308) {
                String location = conn.getHeaderField("Location");
                conn.disconnect();
                if (location == null || location.trim().isEmpty()) {
                    throw new IOException("Редирект без Location (HTTP " + code + ")");
                }
                URL nextUrl = new URL(url, location.trim());
                currentUrl = nextUrl.toString();
                continue;
            }
            return conn;
        }
        throw new IOException("Превышен лимит перенаправлений при загрузке APK");
    }

    /**
     * Асимметричная криптографическая проверка подлинности манифеста релиза (RSA-2048 / SHA-256).
     * Предотвращает загрузку вредоносных обновлений даже при полной компрометации веб-сервера.
     */
    public static boolean verifyUpdateSignature(UpdateInfo info) {
        if (info == null || info.signature == null || info.signature.isEmpty()) {
            AppLogger.e(TAG, "Критическая ошибка: отсутствует цифровая подпись манифеста обновления!");
            return false;
        }
        try {
            String payload = "llazyrinVPN-Release:" + info.versionCode + ":" + info.versionName + ":" +
                    info.sha256.toLowerCase(Locale.ROOT).trim() + ":" + info.fileSize;
            byte[] data = payload.getBytes(StandardCharsets.UTF_8);

            String pubKeyClean = UPDATE_SIGNING_PUBLIC_KEY_PEM
                    .replace("-----BEGIN PUBLIC KEY-----", "")
                    .replace("-----END PUBLIC KEY-----", "")
                    .replaceAll("\\s+", "");
            byte[] keyBytes = Base64.decode(pubKeyClean, Base64.DEFAULT);
            X509EncodedKeySpec spec = new X509EncodedKeySpec(keyBytes);
            KeyFactory kf = KeyFactory.getInstance("RSA");
            PublicKey publicKey = kf.generatePublic(spec);

            Signature sig = Signature.getInstance("SHA256withRSA");
            sig.initVerify(publicKey);
            sig.update(data);

            byte[] sigBytes = Base64.decode(info.signature, Base64.DEFAULT);
            boolean verified = sig.verify(sigBytes);
            if (verified) {
                AppLogger.i(TAG, "✓ Цифровая подпись релиза успешно проверена (RSA-2048/SHA-256)");
            } else {
                AppLogger.e(TAG, "🚨 Цифровая подпись релиза НЕВЕРНА!");
            }
            return verified;
        } catch (Exception e) {
            AppLogger.e(TAG, "Ошибка проверки цифровой подписи: " + e.getMessage(), e);
            return false;
        }
    }

    /**
     * Глубокая инспекция APK перед установкой:
     * 1. Соответствие package name ("ru.llazyrin.goblinvpn").
     * 2. Защита от Downgrade (версия строго больше текущей установленной и равна версии в манифесте).
     * 3. Сверка сертификата разработчика APK с текущим запущенным приложением.
     */
    public static boolean verifyApkPackageIntegrity(Context context, File apkFile, UpdateInfo info, int currentVersionCode) {
        if (context == null || apkFile == null || !apkFile.exists()) {
            return false;
        }
        try {
            PackageManager pm = context.getPackageManager();
            int flags = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P)
                    ? PackageManager.GET_SIGNING_CERTIFICATES
                    : PackageManager.GET_SIGNATURES;

            PackageInfo downloadedInfo = pm.getPackageArchiveInfo(apkFile.getAbsolutePath(), flags);
            if (downloadedInfo == null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                downloadedInfo = pm.getPackageArchiveInfo(apkFile.getAbsolutePath(), PackageManager.GET_SIGNATURES);
            }
            if (downloadedInfo == null) {
                AppLogger.e(TAG, "verifyApkPackageIntegrity: getPackageArchiveInfo returned null (APK corrupt or invalid)");
                return false;
            }

            // 1. Проверка идентификатора пакета
            String expectedPackage = context.getPackageName();
            if (!expectedPackage.equals(downloadedInfo.packageName)) {
                AppLogger.e(TAG, "verifyApkPackageIntegrity: Несовпадение package name! Ожидалось " +
                        expectedPackage + ", получено " + downloadedInfo.packageName);
                return false;
            }

            // 2. Защита от Downgrade-атаки и проверка версии
            int downloadedVersionCode;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                downloadedVersionCode = (int) downloadedInfo.getLongVersionCode();
            } else {
                downloadedVersionCode = downloadedInfo.versionCode;
            }

            if (downloadedVersionCode <= currentVersionCode) {
                AppLogger.e(TAG, "verifyApkPackageIntegrity: Попытка даунгрейда заблокирована! Текущая: " +
                        currentVersionCode + ", в APK: " + downloadedVersionCode);
                return false;
            }

            if (info != null && info.versionCode > 0 && downloadedVersionCode != info.versionCode) {
                AppLogger.e(TAG, "verifyApkPackageIntegrity: Несовпадение версии APK с манифестом! В манифесте: " +
                        info.versionCode + ", в APK: " + downloadedVersionCode);
                return false;
            }

            // 3. Проверка совпадения сертификата разработчика с OFFICIAL_CERT_SHA256 и установленным приложением
            android.content.pm.Signature[] downloadedSigs = null;
            android.content.pm.Signature[] currentSigs = null;

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                PackageInfo currentInfo = pm.getPackageInfo(expectedPackage, PackageManager.GET_SIGNING_CERTIFICATES);
                if (downloadedInfo.signingInfo != null) {
                    downloadedSigs = downloadedInfo.signingInfo.hasMultipleSigners()
                            ? downloadedInfo.signingInfo.getApkContentsSigners()
                            : downloadedInfo.signingInfo.getSigningCertificateHistory();
                }
                if ((downloadedSigs == null || downloadedSigs.length == 0)) {
                    PackageInfo dlLegacy = pm.getPackageArchiveInfo(apkFile.getAbsolutePath(), PackageManager.GET_SIGNATURES);
                    if (dlLegacy != null) {
                        downloadedSigs = dlLegacy.signatures;
                    }
                }
                if (currentInfo != null && currentInfo.signingInfo != null) {
                    currentSigs = currentInfo.signingInfo.hasMultipleSigners()
                            ? currentInfo.signingInfo.getApkContentsSigners()
                            : currentInfo.signingInfo.getSigningCertificateHistory();
                } else {
                    PackageInfo curLegacy = pm.getPackageInfo(expectedPackage, PackageManager.GET_SIGNATURES);
                    currentSigs = curLegacy.signatures;
                }
            } else {
                PackageInfo currentInfo = pm.getPackageInfo(expectedPackage, PackageManager.GET_SIGNATURES);
                downloadedSigs = downloadedInfo.signatures;
                currentSigs = currentInfo.signatures;
            }

            if (!hasOfficialCertSha256(downloadedSigs)) {
                AppLogger.e(TAG, "verifyApkPackageIntegrity: Сертификат APK не соответствует OFFICIAL_CERT_SHA256!");
                return false;
            }
            if (currentSigs != null && currentSigs.length > 0 && !signaturesMatch(currentSigs, downloadedSigs)) {
                AppLogger.e(TAG, "verifyApkPackageIntegrity: Сертификат APK не совпадает с сертификатом установленного приложения!");
                return false;
            }

            AppLogger.i(TAG, "✓ Проверка целостности APK успешна (Package: " +
                    downloadedInfo.packageName + ", VersionCode: " + downloadedVersionCode + ")");
            return true;
        } catch (Exception e) {
            AppLogger.e(TAG, "verifyApkPackageIntegrity exception: " + e.getMessage(), e);
            return false;
        }
    }

    private static boolean hasOfficialCertSha256(android.content.pm.Signature[] sigs) {
        if (sigs == null || sigs.length == 0) {
            return false;
        }
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            for (android.content.pm.Signature sig : sigs) {
                if (sig == null) continue;
                byte[] digest = md.digest(sig.toByteArray());
                StringBuilder hex = new StringBuilder();
                for (byte b : digest) {
                    hex.append(String.format(Locale.ROOT, "%02x", b));
                }
                if (AppAuthManager.OFFICIAL_CERT_SHA256.equalsIgnoreCase(hex.toString())) {
                    return true;
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private static boolean signaturesMatch(android.content.pm.Signature[] sigs1, android.content.pm.Signature[] sigs2) {
        if (sigs1 == null || sigs2 == null || sigs1.length == 0 || sigs2.length == 0) {
            return false;
        }
        for (android.content.pm.Signature s1 : sigs1) {
            for (android.content.pm.Signature s2 : sigs2) {
                if (s1.equals(s2)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * SSLSocketFactory с защитой сокетов через GoblinVpnService.protectSocket(...)
     */
    private static class ProtectedSSLSocketFactory extends SSLSocketFactory {
        private final SSLSocketFactory delegate;
        private final boolean forceDirectBypassVpn;

        ProtectedSSLSocketFactory(SSLSocketFactory delegate, boolean forceDirectBypassVpn) {
            this.delegate = delegate;
            this.forceDirectBypassVpn = forceDirectBypassVpn;
        }

        private Socket protect(Socket socket) {
            // При принудительном обходе VPN (быстрое зеркало GitHub) всегда выводим сокет напрямую через Wi-Fi/LTE.
            // В обычном режиме при CONNECTED идём через защищённый VPN-туннель (для сетей с белыми списками).
            boolean isVpnConnected = ru.llazyrin.goblinvpn.service.GoblinVpnService.getCurrentState() == ru.llazyrin.goblinvpn.service.VpnState.CONNECTED;
            if (socket != null && (forceDirectBypassVpn || !isVpnConnected)) {
                try {
                    GoblinVpnService.protectSocket(socket);
                } catch (Throwable ignored) {}
            }
            return socket;
        }

        @Override
        public Socket createSocket() throws IOException {
            return protect(delegate.createSocket());
        }

        @Override
        public Socket createSocket(Socket s, String host, int port, boolean autoClose) throws IOException {
            return protect(delegate.createSocket(s, host, port, autoClose));
        }

        @Override
        public Socket createSocket(String host, int port) throws IOException {
            return protect(delegate.createSocket(host, port));
        }

        @Override
        public Socket createSocket(String host, int port, InetAddress localHost, int localPort) throws IOException {
            return protect(delegate.createSocket(host, port, localHost, localPort));
        }

        @Override
        public Socket createSocket(InetAddress host, int port) throws IOException {
            return protect(delegate.createSocket(host, port));
        }

        @Override
        public Socket createSocket(InetAddress address, int port, InetAddress localAddress, int localPort) throws IOException {
            return protect(delegate.createSocket(address, port, localAddress, localPort));
        }

        @Override
        public String[] getDefaultCipherSuites() {
            return delegate.getDefaultCipherSuites();
        }

        @Override
        public String[] getSupportedCipherSuites() {
            return delegate.getSupportedCipherSuites();
        }
    }
}
