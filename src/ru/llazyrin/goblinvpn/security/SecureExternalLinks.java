package ru.llazyrin.goblinvpn.security;

import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.util.Log;
import android.widget.Toast;

/**
 * SecureExternalLinks - Anti-fraud, anti-phishing, anti-intent-hijacking gatekeeper
 * for official project links (Donation via SBP, GitHub repository, Telegram channel).
 *
 * Verifies exact protocol, host, and path before dispatching any Intent.ACTION_VIEW.
 * Disallows external URL overrides or dynamic query tampering.
 */
public final class SecureExternalLinks {
    private static final String TAG = "SecureExternalLinks";

    // Strictly immutable project constants
    public static final String DONATE_SBP_URL = "https://finance.ozon.ru/apps/sbp/ozonbankpay/019ec4d3-e2db-744e-b502-5d4962db692e";
    public static final String GITHUB_REPO_URL = "https://github.com/yukeme/llazyrin-freevpn-android";
    public static final String TELEGRAM_CHANNEL_URL = "https://t.me/llazyrin";

    private SecureExternalLinks() {
        // Utility class
    }

    /**
     * Opens official SBP donate link with strict origin/path verification.
     */
    public static void openDonate(Context context) {
        if (context == null) return;
        try {
            Uri uri = Uri.parse(DONATE_SBP_URL);
            if (!"https".equalsIgnoreCase(uri.getScheme())) {
                Toast.makeText(context, "Ошибка безопасности: некорректный протокол", Toast.LENGTH_SHORT).show();
                return;
            }
            if (!"finance.ozon.ru".equalsIgnoreCase(uri.getHost())) {
                Toast.makeText(context, "Ошибка безопасности: неверный хост СБП", Toast.LENGTH_SHORT).show();
                return;
            }
            if (!"/apps/sbp/ozonbankpay/019ec4d3-e2db-744e-b502-5d4962db692e".equals(uri.getPath())) {
                Toast.makeText(context, "Ошибка безопасности: подмена платежного пути", Toast.LENGTH_SHORT).show();
                return;
            }

            Intent intent = new Intent(Intent.ACTION_VIEW, uri);
            intent.addCategory(Intent.CATEGORY_BROWSABLE);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(intent);
        } catch (Exception e) {
            Log.e(TAG, "Failed to launch secure donate intent", e);
            Toast.makeText(context, "Не удалось открыть банковское приложение или браузер", Toast.LENGTH_SHORT).show();
        }
    }

    /**
     * Opens official GitHub repository with strict origin/path verification.
     */
    public static void openGitHub(Context context) {
        if (context == null) return;
        try {
            Uri uri = Uri.parse(GITHUB_REPO_URL);
            if (!"https".equalsIgnoreCase(uri.getScheme())) return;
            if (!"github.com".equalsIgnoreCase(uri.getHost())) return;
            if (!"/yukeme/llazyrin-freevpn-android".equals(uri.getPath())) return;

            Intent intent = new Intent(Intent.ACTION_VIEW, uri);
            intent.addCategory(Intent.CATEGORY_BROWSABLE);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(intent);
        } catch (Exception e) {
            Log.e(TAG, "Failed to launch secure GitHub intent", e);
            Toast.makeText(context, "Не удалось открыть браузер", Toast.LENGTH_SHORT).show();
        }
    }

    /**
     * Opens official Telegram channel with strict origin verification.
     */
    public static void openTelegram(Context context) {
        if (context == null) return;
        try {
            Uri uri = Uri.parse(TELEGRAM_CHANNEL_URL);
            if (!"https".equalsIgnoreCase(uri.getScheme())) return;
            if (!"t.me".equalsIgnoreCase(uri.getHost())) return;
            if (!"/llazyrin".equals(uri.getPath())) return;

            Intent intent = new Intent(Intent.ACTION_VIEW, uri);
            intent.addCategory(Intent.CATEGORY_BROWSABLE);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(intent);
        } catch (Exception e) {
            Log.e(TAG, "Failed to launch secure Telegram intent", e);
            Toast.makeText(context, "Не удалось открыть Telegram", Toast.LENGTH_SHORT).show();
        }
    }
}
