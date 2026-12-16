package ru.llazyrin.goblinvpn.security;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.spec.X509EncodedKeySpec;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLHandshakeException;

import go.Seq;
import libv2ray.CoreCallbackHandler;
import libv2ray.CoreController;
import libv2ray.Libv2ray;
import ru.llazyrin.goblinvpn.model.VpnServer;
import ru.llazyrin.goblinvpn.net.AppUpdateManager;
import ru.llazyrin.goblinvpn.net.CommunityPoolManager;
import ru.llazyrin.goblinvpn.net.ServerPinger;
import ru.llazyrin.goblinvpn.net.VpnSubscriptionClient;
import ru.llazyrin.goblinvpn.net.WhitelistPoolManager;
import ru.llazyrin.goblinvpn.net.XrayConfigGenerator;
import ru.llazyrin.goblinvpn.service.AppLogger;
import ru.llazyrin.goblinvpn.service.GoblinVpnService;

/**
 * AppAuthManager — Центральный клиент аккаунта, RSA-подписанной подписки,
 * защиты от подделки APK и управления лимитом устройств (до 3-х на аккаунт).
 */
public class AppAuthManager {
    private static final String TAG = "AppAuthManager";
    private static final String BASE_API = "https://llazyrin.online/api/app";
    private static final String[] API_ORIGINS = new String[] {
            "https://llazyrin.online",
            "https://cdn.llazyrin.online"
    };
    private static final String[] PROXY_API_ORIGINS = new String[] {
            "https://llazyrin.online",
            "https://cdn.llazyrin.online"
    };
    private static final int DEFAULT_DIRECT_CONNECT_MS = 2500;
    private static final int DEFAULT_DIRECT_READ_MS = 3500;
    private static final int HANDOFF_DIRECT_CONNECT_MS = 2500;
    private static final int HANDOFF_DIRECT_READ_MS = 3500;
    private static final int PROXY_CONNECT_MS = 5000;
    private static final int PROXY_READ_MS = 8000;
    private static final Object AUTH_XRAY_LOCK = new Object();
    private static volatile boolean coreEnvReady = false;
    private static final String PREF_NAME = "goblin_account_vault";
    private static final String PREF_OWN_REFS = "goblin_own_refs";
    private static final String KEY_KNOWN_OWN_REFS = "known_own_ref_codes";

    private static final String KEY_TOKEN = "jwt_token";
    private static final String KEY_TOKEN_ENC = "jwt_token_enc";
    private static final String KEYSTORE_ALIAS = "llazyrin_jwt_aes_key_v1";
    private static final String KEY_CURRENT_DEVICE_BOUND = "current_device_bound";
    private static final String KEY_ACCOUNT_ID = "account_id";
    private static final String KEY_EMAIL = "email";
    private static final String KEY_EMAIL_VERIFIED = "email_verified";
    private static final String KEY_REF_CODE = "referral_code";
    private static final String KEY_REF_URL = "referral_url";
    private static final String KEY_ENT_JSON = "entitlement_json";
    private static final String KEY_ENT_SIG = "entitlement_signature";
    private static final String KEY_IS_BANNED = "is_banned";
    private static final String KEY_BAN_REASON = "ban_reason";
    private static final String KEY_PREM_HUMAN = "premium_until_human";
    private static final String KEY_DEVICES_JSON = "devices_json";
    private static final String KEY_REF_STATS_JSON = "referral_stats_json";
    private static final String KEY_DEVICE_ID = "stable_device_id";
    private static final String KEY_PENDING_EMAIL = "pending_verify_email";
    private static final String KEY_BONUS_DAYS = "days_per_paid_referral";

    public static final String OFFICIAL_CERT_SHA256 =
            "04f156e07d3e025be7f6ee0993646b18f85bb6c6736cbbe424af6ba223f968cb";

    public static final String ENTITLEMENT_PUBLIC_KEY_PEM =
            "-----BEGIN PUBLIC KEY-----\n" +
            "MIIBIjANBgkqhkiG9w0BAQEFAAOCAQ8AMIIBCgKCAQEAw58qX8K2kpG29WNibXaV\n" +
            "6NmB5HtI6OiPKowt4fXmMmyPsa7ADAt2LjOCSVAhA5yb9c86VPXstzcncZEetrbq\n" +
            "NiaOlGAWhTVjmBv1FbKmCzbSXbngVxurCN4VbhIOyvVCsM0LjnJvZmS7t0USHZ+m\n" +
            "oYrfnLZz+fFmFONpYYZBW4nGdPKw+rg72SUemrwqXGjmfwUoxoAizPFtMjcS7hwg\n" +
            "I19490bKCsCZVvycoAwbmvuwjG1Q/W7NnwKOP3xFKWyBLy5OnjsONgSOlIsUDwIH\n" +
            "repa0MSGmMC2e4ZRL/wGwb+6jhHNcgKke0jj2bE9yf7a23bdSlzCElYXfO58GihP\n" +
            "EQIDAQAB\n" +
            "-----END PUBLIC KEY-----";

    public static final long FREE_SESSION_LIMIT_MS = 3L * 3600L * 1000L; // 3 hours

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ExecutorService EXEC = Executors.newCachedThreadPool();

    public static class AuthResult {
        public boolean ok;
        public int httpCode;
        public String errorCode = "";
        public String message = "";
        public boolean requiresVerification;
        public boolean isBanned;
        public String banReason = "";
        public boolean isPremium;
        public boolean adsEnabled = true;
        public long maxSessionSec = 10800L;
        public String swapToken = "";
        public JSONArray devices;
    }

    public interface AuthCallback {
        void onResult(AuthResult result);
    }

    public interface HandoffCallback {
        void onResult(boolean ok, String url, String error);
    }

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
    }

    private static SharedPreferences ownRefsPrefs(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(PREF_OWN_REFS, Context.MODE_PRIVATE);
    }

    public static String getDeviceFingerprint(Context ctx) {
        String aid = "";
        try {
            if (ctx != null) {
                String s = Settings.Secure.getString(ctx.getContentResolver(), Settings.Secure.ANDROID_ID);
                if (s != null) aid = s;
            }
        } catch (Exception ignored) {}
        String fp = Build.FINGERPRINT != null ? Build.FINGERPRINT : "";
        return sha256Hex(aid + ":" + fp + ":llz_fp_v1");
    }

    public static boolean isCurrentDeviceBound(Context ctx) {
        if (ctx == null) return false;
        return prefs(ctx).getBoolean(KEY_CURRENT_DEVICE_BOUND, true);
    }

    private static void recordOwnReferralCode(Context ctx, String code) {
        if (ctx == null || code == null) return;
        String norm = code.trim().toLowerCase(Locale.ROOT);
        if (norm.isEmpty()) return;
        try {
            SharedPreferences sp = ownRefsPrefs(ctx);
            Set<String> existing = sp.getStringSet(KEY_KNOWN_OWN_REFS, null);
            Set<String> copy = (existing != null) ? new HashSet<>(existing) : new HashSet<String>();
            if (copy.add(norm)) {
                sp.edit().putStringSet(KEY_KNOWN_OWN_REFS, copy).apply();
            }
        } catch (Exception ignored) {}
    }

    public static boolean isOwnReferralCode(Context ctx, String code) {
        if (ctx == null || code == null) return false;
        String norm = code.trim().toLowerCase(Locale.ROOT);
        if (norm.isEmpty()) return false;
        String current = getReferralCode(ctx);
        if (current != null && current.trim().equalsIgnoreCase(norm)) {
            return true;
        }
        try {
            Set<String> known = ownRefsPrefs(ctx).getStringSet(KEY_KNOWN_OWN_REFS, null);
            return known != null && known.contains(norm);
        } catch (Exception e) {
            return false;
        }
    }

    private static synchronized void saveAuthToken(Context ctx, String token) {
        if (ctx == null) return;
        SharedPreferences.Editor ed = prefs(ctx).edit();
        if (token == null || token.isEmpty()) {
            ed.remove(KEY_TOKEN).remove(KEY_TOKEN_ENC).apply();
            return;
        }
        String encrypted = encryptJwtToken(ctx, token);
        if (encrypted != null && !encrypted.isEmpty()) {
            ed.putString(KEY_TOKEN_ENC, encrypted).remove(KEY_TOKEN).apply();
        } else {
            // Should never happen because fallback AES-GCM is pure JCA, avoid leaving plaintext if possible
            String fb = encryptJwtFallback(ctx, token);
            if (fb != null) {
                ed.putString(KEY_TOKEN_ENC, fb).remove(KEY_TOKEN).apply();
            } else {
                ed.putString(KEY_TOKEN, token).apply();
            }
        }
    }

    public static synchronized String getAuthToken(Context ctx) {
        if (ctx == null) return "";
        SharedPreferences sp = prefs(ctx);
        String enc = sp.getString(KEY_TOKEN_ENC, "");
        if (enc != null && !enc.isEmpty()) {
            String decrypted = decryptJwtToken(ctx, enc);
            if (decrypted != null && !decrypted.isEmpty()) {
                return decrypted;
            }
            // Corrupted/invalidated keystore entry: clear stale ciphertext
            sp.edit().remove(KEY_TOKEN_ENC).apply();
        }
        String legacy = sp.getString(KEY_TOKEN, "");
        if (legacy != null && !legacy.isEmpty()) {
            saveAuthToken(ctx, legacy);
            return legacy;
        }
        return "";
    }

    private static String encryptJwtToken(Context ctx, String plaintext) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            try {
                SecretKey key = getOrCreateKeystoreAesKey();
                if (key != null) {
                    Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
                    cipher.init(Cipher.ENCRYPT_MODE, key);
                    byte[] iv = cipher.getIV();
                    byte[] ct = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
                    return "ks1:" + Base64.encodeToString(iv, Base64.NO_WRAP)
                            + ":" + Base64.encodeToString(ct, Base64.NO_WRAP);
                }
            } catch (Throwable t) {
                Log.w(TAG, "Keystore JWT encryption failed, falling back: " + t.getMessage());
            }
        }
        return encryptJwtFallback(ctx, plaintext);
    }

    private static String decryptJwtToken(Context ctx, String stored) {
        if (stored == null || stored.isEmpty()) return "";
        try {
            if (stored.startsWith("ks1:") && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                String[] parts = stored.split(":", 3);
                if (parts.length == 3) {
                    SecretKey key = getExistingKeystoreAesKey();
                    if (key != null) {
                        byte[] iv = Base64.decode(parts[1], Base64.NO_WRAP);
                        byte[] ct = Base64.decode(parts[2], Base64.NO_WRAP);
                        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
                        cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, iv));
                        return new String(cipher.doFinal(ct), StandardCharsets.UTF_8);
                    }
                }
            } else if (stored.startsWith("fb1:")) {
                String[] parts = stored.split(":", 3);
                if (parts.length == 3) {
                    byte[] iv = Base64.decode(parts[1], Base64.NO_WRAP);
                    byte[] ct = Base64.decode(parts[2], Base64.NO_WRAP);
                    SecretKeySpec key = deriveFallbackAesKey(ctx);
                    Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
                    cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, iv));
                    return new String(cipher.doFinal(ct), StandardCharsets.UTF_8);
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "JWT decryption failed: " + t.getMessage());
        }
        return "";
    }

    private static SecretKey getExistingKeystoreAesKey() throws Exception {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        if (!ks.containsAlias(KEYSTORE_ALIAS)) {
            return null;
        }
        return (SecretKey) ks.getKey(KEYSTORE_ALIAS, null);
    }

    private static SecretKey getOrCreateKeystoreAesKey() throws Exception {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            return null;
        }
        SecretKey existing = getExistingKeystoreAesKey();
        if (existing != null) {
            return existing;
        }
        KeyGenerator kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        KeyGenParameterSpec spec = new KeyGenParameterSpec.Builder(
                KEYSTORE_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setRandomizedEncryptionRequired(true)
                .build();
        kg.init(spec);
        return kg.generateKey();
    }

    private static String encryptJwtFallback(Context ctx, String plaintext) {
        try {
            byte[] iv = new byte[12];
            new SecureRandom().nextBytes(iv);
            SecretKeySpec key = deriveFallbackAesKey(ctx);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(128, iv));
            byte[] ct = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
            return "fb1:" + Base64.encodeToString(iv, Base64.NO_WRAP)
                    + ":" + Base64.encodeToString(ct, Base64.NO_WRAP);
        } catch (Throwable t) {
            Log.w(TAG, "Fallback JWT encryption failed: " + t.getMessage());
            return null;
        }
    }

    private static SecretKeySpec deriveFallbackAesKey(Context ctx) throws Exception {
        String aid = "";
        try {
            if (ctx != null) {
                String s = Settings.Secure.getString(ctx.getContentResolver(), Settings.Secure.ANDROID_ID);
                if (s != null) aid = s;
            }
        } catch (Exception ignored) {}
        String pkg = ctx != null ? ctx.getPackageName() : "ru.llazyrin.goblinvpn";
        String material = "llz_fb_jwt_v1:" + aid + ":" + pkg + ":" + OFFICIAL_CERT_SHA256;
        byte[] keyBytes = MessageDigest.getInstance("SHA-256")
                .digest(material.getBytes(StandardCharsets.UTF_8));
        return new SecretKeySpec(keyBytes, "AES");
    }

    public static synchronized String getDeviceId(Context ctx) {
        SharedPreferences sp = prefs(ctx);
        String existing = sp.getString(KEY_DEVICE_ID, "");
        if (existing != null && !existing.isEmpty()) {
            return existing;
        }
        String raw = "";
        try {
            String aid = Settings.Secure.getString(ctx.getContentResolver(), Settings.Secure.ANDROID_ID);
            raw = (aid != null ? aid : "") + ":" + Build.MODEL + ":" + UUID.randomUUID().toString();
        } catch (Exception e) {
            raw = UUID.randomUUID().toString();
        }
        String hashed = "and-" + sha256Hex(raw).substring(0, 24);
        sp.edit().putString(KEY_DEVICE_ID, hashed).apply();
        return hashed;
    }

    public static boolean isApkSignatureValid(Context ctx) {
        if (ctx == null) return false;
        try {
            PackageManager pm = ctx.getPackageManager();
            String pkg = ctx.getPackageName();
            byte[] certBytes = null;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                PackageInfo pi = pm.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES);
                if (pi.signingInfo != null) {
                    Signature[] sigs = pi.signingInfo.hasMultipleSigners()
                            ? pi.signingInfo.getApkContentsSigners()
                            : pi.signingInfo.getSigningCertificateHistory();
                    if (sigs != null && sigs.length > 0) {
                        certBytes = sigs[0].toByteArray();
                    }
                }
            } else {
                PackageInfo pi = pm.getPackageInfo(pkg, PackageManager.GET_SIGNATURES);
                if (pi.signatures != null && pi.signatures.length > 0) {
                    certBytes = pi.signatures[0].toByteArray();
                }
            }
            if (certBytes == null) return false;
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(certBytes);
            StringBuilder sb = new StringBuilder();
            for (byte b : digest) sb.append(String.format("%02x", b));
            return OFFICIAL_CERT_SHA256.equalsIgnoreCase(sb.toString());
        } catch (Throwable t) {
            AppLogger.w(TAG, "Signature verification error: " + t.getMessage());
            return false;
        }
    }

    public static boolean verifyEntitlementSignature(String payloadJson, String sigB64) {
        if (payloadJson == null || payloadJson.isEmpty() || sigB64 == null || sigB64.isEmpty()) {
            return false;
        }
        try {
            String pem = ENTITLEMENT_PUBLIC_KEY_PEM
                    .replace("-----BEGIN PUBLIC KEY-----", "")
                    .replace("-----END PUBLIC KEY-----", "")
                    .replaceAll("\\s+", "");
            byte[] keyBytes = Base64.decode(pem, Base64.DEFAULT);
            PublicKey pub = KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(keyBytes));
            java.security.Signature sig = java.security.Signature.getInstance("SHA256withRSA");
            sig.initVerify(pub);
            sig.update(payloadJson.getBytes(StandardCharsets.UTF_8));
            return sig.verify(Base64.decode(sigB64, Base64.DEFAULT));
        } catch (Throwable t) {
            AppLogger.e(TAG, "RSA entitlement check failed: " + t.getMessage());
            return false;
        }
    }

    public static JSONObject getVerifiedEntitlement(Context ctx) {
        if (ctx == null) return null;
        if (!isApkSignatureValid(ctx)) {
            AppLogger.e(TAG, "APK tamper detected: invalid signing certificate!");
            return null;
        }
        SharedPreferences sp = prefs(ctx);
        String jsonStr = sp.getString(KEY_ENT_JSON, "");
        String sigStr = sp.getString(KEY_ENT_SIG, "");
        if (!verifyEntitlementSignature(jsonStr, sigStr)) {
            return null;
        }
        try {
            JSONObject obj = new JSONObject(jsonStr);
            int expectedUid = sp.getInt(KEY_ACCOUNT_ID, 0);
            String expectedDid = getDeviceId(ctx);
            if (obj.optInt("uid", -1) != expectedUid) return null;
            if (!expectedDid.equals(obj.optString("did", ""))) return null;
            long expSec = obj.optLong("exp", 0L);
            if (expSec > 0 && (System.currentTimeMillis() / 1000L) > expSec) {
                return null;
            }
            return obj;
        } catch (Exception e) {
            return null;
        }
    }

    public static boolean isLoggedInAndVerified(Context ctx) {
        if (ctx == null) return false;
        SharedPreferences sp = prefs(ctx);
        String tok = getAuthToken(ctx);
        boolean verified = sp.getBoolean(KEY_EMAIL_VERIFIED, false);
        return tok != null && !tok.isEmpty() && verified;
    }

    public static boolean isAccountBanned(Context ctx) {
        if (ctx == null) return false;
        if (prefs(ctx).getBoolean(KEY_IS_BANNED, false)) return true;
        JSONObject ent = getVerifiedEntitlement(ctx);
        return ent != null && ent.optInt("ban", 0) == 1;
    }

    public static String getBanReason(Context ctx) {
        return prefs(ctx).getString(KEY_BAN_REASON, "Нарушение правил сервиса");
    }

    public static boolean isPremiumActive(Context ctx) {
        JSONObject ent = getVerifiedEntitlement(ctx);
        if (ent == null) return false;
        if (ent.optInt("ban", 0) == 1 || ent.optInt("ev", 0) != 1) return false;
        return ent.optInt("prem", 0) == 1;
    }

    public static long getMaxSessionLimitMs(Context ctx) {
        return isPremiumActive(ctx) ? 0L : FREE_SESSION_LIMIT_MS;
    }

    public static boolean shouldShowAds(Context ctx) {
        return !isPremiumActive(ctx);
    }

    public static int getAccountId(Context ctx) { return prefs(ctx).getInt(KEY_ACCOUNT_ID, 0); }
    public static String getEmail(Context ctx) { return prefs(ctx).getString(KEY_EMAIL, ""); }
    public static String getPendingVerifyEmail(Context ctx) { return prefs(ctx).getString(KEY_PENDING_EMAIL, ""); }
    public static void setPendingVerifyEmail(Context ctx, String email) { prefs(ctx).edit().putString(KEY_PENDING_EMAIL, email != null ? email : "").apply(); }
    public static String getReferralCode(Context ctx) { return prefs(ctx).getString(KEY_REF_CODE, ""); }
    public static String getReferralUrl(Context ctx) { return prefs(ctx).getString(KEY_REF_URL, ""); }
    public static String getPremiumUntilHuman(Context ctx) { return prefs(ctx).getString(KEY_PREM_HUMAN, ""); }
    public static int getBonusDaysPerReferral(Context ctx) { return prefs(ctx).getInt(KEY_BONUS_DAYS, 7); }

    public static List<String> getDevicesSummary(Context ctx) {
        List<String> list = new ArrayList<>();
        try {
            JSONArray arr = new JSONArray(prefs(ctx).getString(KEY_DEVICES_JSON, "[]"));
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                list.add("Слот #" + o.optInt("slot_index", i + 1) + ": " + o.optString("device_model", "Android"));
            }
        } catch (Exception ignored) {}
        return list;
    }

    public static String getDevicesJson(Context ctx) {
        return prefs(ctx).getString(KEY_DEVICES_JSON, "[]");
    }

    public static JSONObject getReferralStats(Context ctx) {
        try {
            return new JSONObject(prefs(ctx).getString(KEY_REF_STATS_JSON, "{}"));
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    public static void logout(Context ctx) {
        if (ctx == null) return;
        final String tok = getAuthToken(ctx);
        prefs(ctx).edit()
                .remove(KEY_TOKEN)
                .remove(KEY_TOKEN_ENC)
                .remove(KEY_CURRENT_DEVICE_BOUND)
                .remove(KEY_ACCOUNT_ID)
                .remove(KEY_EMAIL)
                .remove(KEY_EMAIL_VERIFIED)
                .remove(KEY_REF_CODE)
                .remove(KEY_REF_URL)
                .remove(KEY_ENT_JSON)
                .remove(KEY_ENT_SIG)
                .remove(KEY_IS_BANNED)
                .remove(KEY_BAN_REASON)
                .remove(KEY_PREM_HUMAN)
                .remove(KEY_DEVICES_JSON)
                .remove(KEY_REF_STATS_JSON)
                .remove(KEY_PENDING_EMAIL)
                .apply();
        if (tok != null && !tok.isEmpty()) {
            EXEC.execute(new Runnable() {
                @Override public void run() {
                    try { postJson(ctx, "/auth/logout", new JSONObject(), tok); } catch (Exception ignored) {}
                }
            });
        }
    }

    public static void markBannedLocally(Context ctx, String reason) {
        prefs(ctx).edit()
                .putBoolean(KEY_IS_BANNED, true)
                .putString(KEY_BAN_REASON, reason != null && !reason.isEmpty() ? reason : "Доступ закрыт администратором")
                .remove(KEY_ENT_JSON)
                .remove(KEY_ENT_SIG)
                .apply();
    }

    private static void saveAccountBundle(Context ctx, JSONObject d, String newToken) {
        if (newToken != null && !newToken.isEmpty()) {
            saveAuthToken(ctx, newToken);
        }
        SharedPreferences.Editor ed = prefs(ctx).edit();
        if (d.has("account_id")) ed.putInt(KEY_ACCOUNT_ID, d.optInt("account_id", 0));
        if (d.has("email")) ed.putString(KEY_EMAIL, d.optString("email", ""));
        if (d.has("email_verified")) ed.putBoolean(KEY_EMAIL_VERIFIED, d.optBoolean("email_verified", false));
        if (d.has("referral_code")) {
            String rc = d.optString("referral_code", "");
            ed.putString(KEY_REF_CODE, rc);
            recordOwnReferralCode(ctx, rc);
        }
        if (d.has("referral_url")) ed.putString(KEY_REF_URL, d.optString("referral_url", ""));
        if (d.has("entitlement_json")) ed.putString(KEY_ENT_JSON, d.optString("entitlement_json", ""));
        if (d.has("entitlement_signature")) ed.putString(KEY_ENT_SIG, d.optString("entitlement_signature", ""));
        ed.putBoolean(KEY_IS_BANNED, d.optBoolean("is_banned", false));
        ed.putString(KEY_BAN_REASON, d.optString("ban_reason", ""));
        ed.putString(KEY_PREM_HUMAN, d.optString("premium_until_human", ""));
        ed.putInt(KEY_BONUS_DAYS, d.optInt("days_per_paid_referral", 7));
        JSONArray devicesArr = d.optJSONArray("devices");
        if (devicesArr != null) {
            ed.putString(KEY_DEVICES_JSON, devicesArr.toString());
        }
        if (d.has("current_device_bound")) {
            ed.putBoolean(KEY_CURRENT_DEVICE_BOUND, d.optBoolean("current_device_bound", true));
        } else if (devicesArr != null) {
            String myId = getDeviceId(ctx);
            boolean bound = false;
            for (int i = 0; i < devicesArr.length(); i++) {
                JSONObject devObj = devicesArr.optJSONObject(i);
                if (devObj != null && myId.equals(devObj.optString("device_id", ""))) {
                    bound = true;
                    break;
                }
            }
            ed.putBoolean(KEY_CURRENT_DEVICE_BOUND, bound);
        }
        if (d.optJSONObject("referral_stats") != null) ed.putString(KEY_REF_STATS_JSON, d.optJSONObject("referral_stats").toString());
        if (d.optBoolean("email_verified", false)) ed.remove(KEY_PENDING_EMAIL);
        ed.apply();
    }

    public static void register(final Context ctx, final String email, final String password, final String confirmPassword,
                                final String referralCode, final boolean privacyAccepted, final boolean marketingConsent,
                                final AuthCallback cb) {
        EXEC.execute(new Runnable() {
            @Override
            public void run() {
                AuthResult res = new AuthResult();
                try {
                    JSONObject body = new JSONObject();
                    body.put("email", email);
                    body.put("password", password);
                    body.put("confirm_password", confirmPassword);
                    body.put("referral_code", referralCode != null ? referralCode : "");
                    body.put("privacy_accepted", privacyAccepted);
                    body.put("marketing_consent", marketingConsent);
                    body.put("device_id", getDeviceId(ctx));
                    body.put("device_fingerprint", getDeviceFingerprint(ctx));
                    body.put("device_model", Build.MANUFACTURER + " " + Build.MODEL);
                    body.put("app_version", AppUpdateManager.getAppVersionName(ctx));
                    body.put("version_code", AppUpdateManager.getAppVersionCode(ctx));

                    JSONObject d = postJson(ctx, "/auth/register", body, null);
                    res.httpCode = d.optInt("_http", 500);
                    res.ok = d.optBoolean("ok", false);
                    res.errorCode = d.optString("error", "");
                    res.message = d.optString("message", "");
                    res.requiresVerification = d.optBoolean("requires_verification", res.ok);
                    if (res.ok) {
                        setPendingVerifyEmail(ctx, email);
                    }
                } catch (Exception e) {
                    res.ok = false;
                    res.message = "Ошибка сети: " + e.getMessage();
                }
                dispatch(cb, res);
            }
        });
    }

    public static void login(final Context ctx, final String email, final String password, final AuthCallback cb) {
        EXEC.execute(new Runnable() {
            @Override
            public void run() {
                AuthResult res = new AuthResult();
                try {
                    JSONObject body = new JSONObject();
                    body.put("email", email);
                    body.put("password", password);
                    body.put("device_id", getDeviceId(ctx));
                    body.put("device_fingerprint", getDeviceFingerprint(ctx));
                    body.put("device_model", Build.MANUFACTURER + " " + Build.MODEL);
                    body.put("app_version", AppUpdateManager.getAppVersionName(ctx));
                    body.put("version_code", AppUpdateManager.getAppVersionCode(ctx));

                    JSONObject d = postJson(ctx, "/auth/login", body, null);
                    parseResponseIntoResult(ctx, d, res);
                    if ("ERR_EMAIL_NOT_VERIFIED".equals(res.errorCode)) {
                        res.requiresVerification = true;
                        setPendingVerifyEmail(ctx, email);
                    }
                } catch (Exception e) {
                    res.ok = false;
                    res.message = "Ошибка сети: " + e.getMessage();
                }
                dispatch(cb, res);
            }
        });
    }

    public static void swapDevice(final Context ctx, final String swapToken, final int slotIndex, final String deviceIdToRemove, final AuthCallback cb) {
        EXEC.execute(new Runnable() {
            @Override
            public void run() {
                AuthResult res = new AuthResult();
                try {
                    JSONObject body = new JSONObject();
                    body.put("swap_token", swapToken);
                    if (slotIndex > 0) body.put("slot_index", slotIndex);
                    if (deviceIdToRemove != null && !deviceIdToRemove.isEmpty()) body.put("device_id_to_remove", deviceIdToRemove);
                    body.put("device_id", getDeviceId(ctx));
                    body.put("device_fingerprint", getDeviceFingerprint(ctx));
                    body.put("device_model", Build.MANUFACTURER + " " + Build.MODEL);
                    body.put("app_version", AppUpdateManager.getAppVersionName(ctx));
                    body.put("version_code", AppUpdateManager.getAppVersionCode(ctx));
                    JSONObject d = postJson(ctx, "/auth/swap-device", body, null);
                    parseResponseIntoResult(ctx, d, res);
                } catch (Exception e) {
                    res.ok = false;
                    res.message = "Ошибка сети: " + e.getMessage();
                }
                dispatch(cb, res);
            }
        });
    }

    public static void verifyEmailCode(final Context ctx, final String email, final String code, final AuthCallback cb) {
        EXEC.execute(new Runnable() {
            @Override
            public void run() {
                AuthResult res = new AuthResult();
                try {
                    JSONObject body = new JSONObject();
                    body.put("email", email);
                    body.put("code", code);
                    body.put("device_id", getDeviceId(ctx));
                    body.put("device_fingerprint", getDeviceFingerprint(ctx));
                    body.put("device_model", Build.MANUFACTURER + " " + Build.MODEL);
                    body.put("app_version", AppUpdateManager.getAppVersionName(ctx));
                    body.put("version_code", AppUpdateManager.getAppVersionCode(ctx));
                    JSONObject d = postJson(ctx, "/auth/verify-code", body, null);
                    parseResponseIntoResult(ctx, d, res);
                    if (res.ok) {
                        setPendingVerifyEmail(ctx, "");
                    }
                } catch (Exception e) {
                    res.ok = false;
                    res.message = "Ошибка сети: " + e.getMessage();
                }
                dispatch(cb, res);
            }
        });
    }

    public static void bindCurrentDevice(final Context ctx, final AuthCallback cb) {
        EXEC.execute(new Runnable() {
            @Override
            public void run() {
                AuthResult res = new AuthResult();
                try {
                    String tok = getAuthToken(ctx);
                    if (tok == null || tok.isEmpty()) {
                        res.ok = false;
                        res.errorCode = "ERR_SESSION_INVALID";
                        dispatch(cb, res);
                        return;
                    }
                    JSONObject body = new JSONObject();
                    body.put("device_id", getDeviceId(ctx));
                    body.put("device_fingerprint", getDeviceFingerprint(ctx));
                    body.put("device_model", Build.MANUFACTURER + " " + Build.MODEL);
                    body.put("app_version", AppUpdateManager.getAppVersionName(ctx));
                    body.put("version_code", AppUpdateManager.getAppVersionCode(ctx));
                    JSONObject d = postJson(ctx, "/account/devices/bind", body, tok);
                    parseResponseIntoResult(ctx, d, res);
                    if (res.ok && !d.has("current_device_bound")) {
                        prefs(ctx).edit().putBoolean(KEY_CURRENT_DEVICE_BOUND, true).apply();
                    }
                } catch (Exception e) {
                    res.ok = false;
                    res.message = "Ошибка сети: " + e.getMessage();
                }
                dispatch(cb, res);
            }
        });
    }

    public static void resendVerification(final Context ctx, final String email, final AuthCallback cb) {
        EXEC.execute(new Runnable() {
            @Override
            public void run() {
                AuthResult res = new AuthResult();
                try {
                    JSONObject body = new JSONObject();
                    body.put("email", email);
                    JSONObject d = postJson(ctx, "/auth/resend-verification", body, null);
                    res.httpCode = d.optInt("_http", 500);
                    res.ok = d.optBoolean("ok", false);
                    res.message = d.optString("message", "");
                } catch (Exception e) {
                    res.ok = false;
                    res.message = "Ошибка сети: " + e.getMessage();
                }
                dispatch(cb, res);
            }
        });
    }

    public static void forgotPassword(final Context ctx, final String email, final AuthCallback cb) {
        EXEC.execute(new Runnable() {
            @Override
            public void run() {
                AuthResult res = new AuthResult();
                try {
                    JSONObject body = new JSONObject();
                    body.put("email", email);
                    JSONObject d = postJson(ctx, "/auth/forgot-password", body, null);
                    res.httpCode = d.optInt("_http", 500);
                    res.ok = d.optBoolean("ok", false);
                    res.message = d.optString("message", "");
                } catch (Exception e) {
                    res.ok = false;
                    res.message = "Ошибка сети: " + e.getMessage();
                }
                dispatch(cb, res);
            }
        });
    }

    public static void syncEntitlement(final Context ctx, final AuthCallback cb) {
        EXEC.execute(new Runnable() {
            @Override
            public void run() {
                AuthResult res = new AuthResult();
                try {
                    String tok = getAuthToken(ctx);
                    if (tok == null || tok.isEmpty()) {
                        res.ok = false;
                        res.errorCode = "ERR_SESSION_INVALID";
                        dispatch(cb, res);
                        return;
                    }
                    JSONObject d = getJson(ctx, "/account/entitlement", tok);
                    parseResponseIntoResult(ctx, d, res);
                } catch (Exception e) {
                    res.ok = false;
                    res.message = e.getMessage();
                }
                dispatch(cb, res);
            }
        });
    }

    public static void redeemPromo(final Context ctx, final String code, final AuthCallback cb) {
        EXEC.execute(new Runnable() {
            @Override
            public void run() {
                AuthResult res = new AuthResult();
                try {
                    JSONObject body = new JSONObject();
                    body.put("code", code);
                    body.put("device_id", getDeviceId(ctx));
                    JSONObject d = postJson(ctx, "/promo/redeem", body, getAuthToken(ctx));
                    parseResponseIntoResult(ctx, d, res);
                } catch (Exception e) {
                    res.ok = false;
                    res.message = "Ошибка сети: " + e.getMessage();
                }
                dispatch(cb, res);
            }
        });
    }

    public static void removeDevice(final Context ctx, final String deviceIdToRemove, final AuthCallback cb) {
        EXEC.execute(new Runnable() {
            @Override
            public void run() {
                AuthResult res = new AuthResult();
                try {
                    JSONObject body = new JSONObject();
                    body.put("device_id", deviceIdToRemove);
                    JSONObject d = postJson(ctx, "/account/devices/remove", body, getAuthToken(ctx));
                    res.httpCode = d.optInt("_http", 500);
                    res.ok = d.optBoolean("ok", false);
                    res.message = d.optString("message", d.optString("error", ""));
                } catch (Exception e) {
                    res.ok = false;
                    res.message = "Ошибка сети: " + e.getMessage();
                }
                dispatch(cb, res);
            }
        });
    }

    public static void requestCabinetHandoff(final Context ctx, final HandoffCallback cb) {
        EXEC.execute(new Runnable() {
            @Override
            public void run() {
                final String fallbackUrl = "https://llazyrin.online/cabinet";
                try {
                    String tok = getAuthToken(ctx);
                    if (tok == null || tok.isEmpty()) {
                        MAIN.post(new Runnable() {
                            @Override public void run() {
                                if (cb != null) cb.onResult(false, "https://llazyrin.online/login", "Требуется вход");
                            }
                        });
                        return;
                    }
                    JSONObject d = postJsonWithTimeouts(ctx, "/account/cabinet-handoff", new JSONObject(), tok,
                            HANDOFF_DIRECT_CONNECT_MS, HANDOFF_DIRECT_READ_MS);
                    final boolean ok = d.optBoolean("ok", false);
                    final String url = d.optString("handoff_url", "");
                    final String msg = d.optString("message", d.optString("error", ""));
                    MAIN.post(new Runnable() {
                        @Override public void run() {
                            if (cb != null) {
                                cb.onResult(ok && !url.isEmpty(), (ok && !url.isEmpty()) ? url : fallbackUrl, msg);
                            }
                        }
                    });
                } catch (final Exception e) {
                    MAIN.post(new Runnable() {
                        @Override public void run() {
                            if (cb != null) cb.onResult(false, fallbackUrl, e.getMessage());
                        }
                    });
                }
            }
        });
    }

    private static void parseResponseIntoResult(Context ctx, JSONObject d, AuthResult res) {
        res.httpCode = d.optInt("_http", 500);
        res.ok = d.optBoolean("ok", false);
        res.errorCode = d.optString("error", "");
        res.message = d.optString("message", res.errorCode);
        res.isBanned = d.optBoolean("is_banned", false) || "ERR_ACCOUNT_BANNED".equals(res.errorCode);
        res.banReason = d.optString("ban_reason", "");
        res.swapToken = d.optString("swap_token", "");
        res.devices = d.optJSONArray("devices");

        if (res.isBanned) {
            markBannedLocally(ctx, res.banReason);
            return;
        }
        if ("ERR_SESSION_INVALID".equals(res.errorCode) || "ERR_DEVICE_REVOKED".equals(res.errorCode)) {
            logout(ctx);
            return;
        }
        if (res.ok) {
            saveAccountBundle(ctx, d, d.optString("token", ""));
            res.isPremium = isPremiumActive(ctx);
            res.adsEnabled = !res.isPremium;
            res.maxSessionSec = res.isPremium ? 0L : 10800L;
        }
    }

    private static JSONObject postJson(Context ctx, String path, JSONObject body, String bearer) throws Exception {
        return requestJson(ctx, "POST", path, body, bearer, DEFAULT_DIRECT_CONNECT_MS, DEFAULT_DIRECT_READ_MS);
    }

    private static JSONObject postJsonWithTimeouts(Context ctx, String path, JSONObject body, String bearer,
                                                   int directConnectTimeoutMs, int directReadTimeoutMs) throws Exception {
        return requestJson(ctx, "POST", path, body, bearer, directConnectTimeoutMs, directReadTimeoutMs);
    }

    private static JSONObject getJson(Context ctx, String path, String bearer) throws Exception {
        return requestJson(ctx, "GET", path, null, bearer, DEFAULT_DIRECT_CONNECT_MS, DEFAULT_DIRECT_READ_MS);
    }

    private static boolean isAllowedApiHost(String host) {
        if (host == null) return false;
        String lower = host.toLowerCase(Locale.ROOT);
        return "llazyrin.online".equals(lower)
                || "ru.llazyrin.online".equals(lower)
                || "cdn.llazyrin.online".equals(lower);
    }

    private static JSONObject requestJson(Context ctx, String method, String path, JSONObject body, String bearer,
                                          int directConnectTimeoutMs, int directReadTimeoutMs) throws Exception {
        boolean vpnAlive = GoblinVpnService.isTunnelActuallyAlive(ctx);
        Exception lastErr = null;
        JSONObject lastServerErrorJson = null;

        if (vpnAlive) {
            GoblinVpnService.installLocalProxyAuthenticator();
            java.net.Proxy localHttpProxy = new java.net.Proxy(
                    java.net.Proxy.Type.HTTP,
                    new java.net.InetSocketAddress("127.0.0.1", GoblinVpnService.getLocalHttpProxyPort())
            );
            int pConn = (directConnectTimeoutMs <= HANDOFF_DIRECT_CONNECT_MS) ? directConnectTimeoutMs : PROXY_CONNECT_MS;
            int pRead = (directConnectTimeoutMs <= HANDOFF_DIRECT_CONNECT_MS) ? directReadTimeoutMs : PROXY_READ_MS;
            for (int i = 0; i < PROXY_API_ORIGINS.length; i++) {
                String origin = PROXY_API_ORIGINS[i];
                try {
                    JSONObject res = executeRequestJson(ctx, origin, method, path, body, bearer, localHttpProxy, pConn, pRead);
                    int code = res.optInt("_http", 500);
                    if (code < 500) {
                        return res;
                    }
                    lastServerErrorJson = res;
                    AppLogger.w(TAG, "API proxy origin " + origin + " returned HTTP " + code + ", trying fallback...");
                } catch (IOException proxyErr) {
                    lastErr = proxyErr;
                    AppLogger.w(TAG, "API proxy request failed on " + origin + ": " + proxyErr.getMessage());
                }
            }
        }

        for (int i = 0; i < API_ORIGINS.length; i++) {
            String origin = API_ORIGINS[i];
            int connMs;
            int readMs;
            if (i == 0) {
                connMs = directConnectTimeoutMs;
                readMs = directReadTimeoutMs;
            } else if (i == 1) {
                connMs = (directConnectTimeoutMs <= HANDOFF_DIRECT_CONNECT_MS) ? 1800 : 2000;
                readMs = (directReadTimeoutMs <= HANDOFF_DIRECT_READ_MS) ? 2800 : 3000;
            } else {
                connMs = (directConnectTimeoutMs <= HANDOFF_DIRECT_CONNECT_MS) ? 2000 : 2500;
                readMs = (directReadTimeoutMs <= HANDOFF_DIRECT_READ_MS) ? 3000 : 3500;
            }
            try {
                JSONObject res = executeRequestJson(ctx, origin, method, path, body, bearer, null, connMs, readMs);
                int code = res.optInt("_http", 500);
                if (code < 500) {
                    return res;
                }
                lastServerErrorJson = res;
                AppLogger.w(TAG, "API direct origin " + origin + " returned HTTP " + code + ", trying fallback...");
            } catch (IOException directErr) {
                lastErr = directErr;
                AppLogger.w(TAG, "API direct request failed on " + origin + ": " + directErr.getMessage());
            }
        }

        if (!vpnAlive && lastServerErrorJson == null) {
            try {
                JSONObject proxyRes = executeViaEphemeralXrayProxy(ctx, method, path, body, bearer);
                if (proxyRes != null) {
                    return proxyRes;
                }
            } catch (Exception xrayErr) {
                lastErr = xrayErr;
                AppLogger.w(TAG, "Auth ephemeral Xray fallback failed: " + xrayErr.getMessage());
            }
        }

        if (lastServerErrorJson != null) {
            return lastServerErrorJson;
        }
        if (lastErr != null) {
            throw lastErr;
        }
        throw new IOException("All API origins failed");
    }

    private static void ensureXrayCoreEnvReady(Context ctx) {
        if (coreEnvReady || ctx == null) return;
        try {
            Context appCtx = ctx.getApplicationContext();
            Seq.setContext(appCtx);
            Libv2ray.initCoreEnv(appCtx.getFilesDir().getAbsolutePath(), "");
            coreEnvReady = true;
        } catch (Throwable t) {
            AppLogger.w(TAG, "initCoreEnv for auth fallback: " + t.getMessage());
        }
    }

    private static List<VpnServer> collectAuthProxyCandidates(Context ctx) {
        Map<String, VpnServer> dedup = new LinkedHashMap<String, VpnServer>();
        boolean cellular = false;
        try {
            cellular = WhitelistPoolManager.isRunningOnCellular(ctx);
        } catch (Throwable ignored) {}

        try {
            MobileProvenConfigStorage proven = MobileProvenConfigStorage.getInstance(ctx);
            List<VpnServer> provenList = cellular ? proven.getProvenMobileServers(false) : proven.getProvenWifiServers();
            if (provenList != null) {
                for (VpnServer s : provenList) {
                    if (s != null && s.getHost() != null && dedup.size() < 16) {
                        dedup.put(s.getServerKey(), s);
                    }
                }
            }
        } catch (Throwable ignored) {}

        try {
            List<VpnServer> wl = WhitelistPoolManager.getInstance(ctx).getMobileBypassServerPool(ctx);
            if (wl != null) {
                for (VpnServer s : wl) {
                    if (s != null && s.getHost() != null && dedup.size() < 16 && !dedup.containsKey(s.getServerKey())) {
                        dedup.put(s.getServerKey(), s);
                    }
                }
            }
        } catch (Throwable ignored) {}

        try {
            List<VpnServer> top = CommunityPoolManager.getInstance(ctx).getTopCommunityServers();
            if (top != null) {
                for (VpnServer s : top) {
                    if (s != null && s.getHost() != null && dedup.size() < 16 && !dedup.containsKey(s.getServerKey())) {
                        dedup.put(s.getServerKey(), s);
                    }
                }
            }
        } catch (Throwable ignored) {}

        if (dedup.size() < 6) {
            try (InputStream is = ctx.getApplicationContext().getAssets().open(WhitelistPoolManager.MOBILE_CONFIGS_CACHE_FILE)) {
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                byte[] buf = new byte[4096];
                int n;
                while ((n = is.read(buf)) != -1) {
                    bos.write(buf, 0, n);
                }
                List<VpnServer> bundled = VpnSubscriptionClient.parseSubscriptionContent(bos.toString("UTF-8"));
                if (bundled != null) {
                    for (VpnServer s : bundled) {
                        if (s != null && s.getHost() != null && dedup.size() < 16 && !dedup.containsKey(s.getServerKey())) {
                            dedup.put(s.getServerKey(), s);
                        }
                    }
                }
            } catch (Throwable ignored) {}
        }

        if (dedup.size() < 4) {
            try {
                String rawSub = VpnSubscriptionClient.downloadSubscription(VpnSubscriptionClient.PRIMARY_SUB_URL, 2500);
                List<VpnServer> subServers = VpnSubscriptionClient.parseSubscriptionContent(rawSub);
                if (subServers != null) {
                    for (VpnServer s : subServers) {
                        if (s != null && s.getHost() != null && dedup.size() < 16 && !dedup.containsKey(s.getServerKey())) {
                            dedup.put(s.getServerKey(), s);
                        }
                    }
                }
            } catch (Throwable ignored) {}
        }

        return new ArrayList<VpnServer>(dedup.values());
    }

    private static List<VpnServer> pickFastAuthProxyNodes(List<VpnServer> pool) {
        if (pool == null || pool.isEmpty()) return Collections.emptyList();
        final int probeCount = Math.min(8, pool.size());
        final List<VpnServer> readyNodes = Collections.synchronizedList(new ArrayList<VpnServer>());
        final List<VpnServer> tcpAliveNodes = Collections.synchronizedList(new ArrayList<VpnServer>());
        final AtomicBoolean stopSignal = new AtomicBoolean(false);
        final CountDownLatch enoughLatch = new CountDownLatch(3);
        final CountDownLatch allLatch = new CountDownLatch(probeCount);
        ExecutorService probeExec = Executors.newFixedThreadPool(Math.min(probeCount, 8));

        for (int i = 0; i < probeCount; i++) {
            final VpnServer cand = pool.get(i);
            probeExec.execute(new Runnable() {
                @Override
                public void run() {
                    try {
                        if (stopSignal.get()) return;
                        int rtt = ServerPinger.measureRealProxyDelay(cand, 2200, stopSignal);
                        if (rtt > 0) {
                            readyNodes.add(cand);
                            enoughLatch.countDown();
                            return;
                        }
                        if (!stopSignal.get()) {
                            Socket tcp = new Socket();
                            try {
                                tcp.connect(new InetSocketAddress(cand.getHost(), cand.getPort()), 1100);
                                tcpAliveNodes.add(cand);
                            } finally {
                                try { tcp.close(); } catch (Throwable ignored) {}
                            }
                        }
                    } catch (Throwable ignored) {
                    } finally {
                        allLatch.countDown();
                    }
                }
            });
        }

        try {
            if (!enoughLatch.await(2400L, TimeUnit.MILLISECONDS)) {
                allLatch.await(300L, TimeUnit.MILLISECONDS);
            }
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        } finally {
            stopSignal.set(true);
            probeExec.shutdownNow();
        }

        List<VpnServer> out = new ArrayList<VpnServer>(readyNodes);
        if (out.isEmpty()) {
            out.addAll(tcpAliveNodes);
        }
        return out;
    }

    private static int allocateFreeLoopbackPort() throws IOException {
        try (ServerSocket ss = new ServerSocket(0)) {
            ss.setReuseAddress(true);
            return ss.getLocalPort();
        }
    }

    private static boolean waitForLoopbackPort(int port, long maxWaitMs) {
        long deadline = System.currentTimeMillis() + maxWaitMs;
        while (System.currentTimeMillis() < deadline) {
            Socket s = new Socket();
            try {
                s.connect(new InetSocketAddress("127.0.0.1", port), 120);
                return true;
            } catch (IOException ignored) {
                try {
                    Thread.sleep(75L);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            } finally {
                try { s.close(); } catch (Throwable ignored) {}
            }
        }
        return false;
    }

    private static JSONObject executeViaEphemeralXrayProxy(Context ctx, String method, String path,
                                                            JSONObject body, String bearer) throws Exception {
        synchronized (AUTH_XRAY_LOCK) {
            if (GoblinVpnService.isTunnelActuallyAlive(ctx)) {
                GoblinVpnService.installLocalProxyAuthenticator();
                java.net.Proxy activeProxy = new java.net.Proxy(
                        java.net.Proxy.Type.HTTP,
                        new InetSocketAddress("127.0.0.1", GoblinVpnService.getLocalHttpProxyPort())
                );
                return executeRequestJson(ctx, "https://llazyrin.online", method, path, body, bearer, activeProxy, PROXY_CONNECT_MS, PROXY_READ_MS);
            }

            AppLogger.i(TAG, "⚡ Direct auth origins timed out with VPN OFF; spinning up ephemeral Xray auth proxy...");
            ensureXrayCoreEnvReady(ctx);

            List<VpnServer> candidates = collectAuthProxyCandidates(ctx);
            List<VpnServer> ordered = pickFastAuthProxyNodes(candidates);
            if (ordered.isEmpty()) {
                throw new IOException("Нет доступных прокси-узлов для входа без VPN");
            }

            Exception lastProxyErr = null;
            int maxTries = Math.min(3, ordered.size());
            for (int i = 0; i < maxTries; i++) {
                VpnServer node = ordered.get(i);
                CoreController cc = null;
                try {
                    int localPort = allocateFreeLoopbackPort();
                    String cfg = XrayConfigGenerator.generateLocalProxyConfig(node, localPort);
                    if (cfg == null || cfg.isEmpty()) continue;

                    cc = Libv2ray.newCoreController(new CoreCallbackHandler() {
                        @Override public long startup() { return 0; }
                        @Override public long shutdown() { return 0; }
                        @Override public long onEmitStatus(long code, String msg) { return 0; }
                    });
                    cc.startLoop(cfg, 0);

                    if (!waitForLoopbackPort(localPort, 900L)) {
                        throw new IOException("Ephemeral Xray HTTP inbound failed to bind :" + localPort);
                    }

                    java.net.Proxy epProxy = new java.net.Proxy(
                            java.net.Proxy.Type.HTTP,
                            new InetSocketAddress("127.0.0.1", localPort)
                    );
                    JSONObject res = executeRequestJson(ctx, "https://llazyrin.online", method, path, body, bearer, epProxy, 4500, 7500);
                    int code = res.optInt("_http", 500);
                    if (code < 500) {
                        AppLogger.i(TAG, "⚡ Auth ephemeral Xray fallback SUCCEEDED via " + node.getHost() + ":" + node.getPort() + " (HTTP " + code + ")");
                        return res;
                    }
                    lastProxyErr = new IOException("Origin returned HTTP " + code + " via " + node.getHost());
                } catch (Exception ex) {
                    lastProxyErr = ex;
                    AppLogger.w(TAG, "Auth ephemeral Xray attempt via " + node.getHost() + " failed: " + ex.getMessage());
                } finally {
                    if (cc != null) {
                        try { cc.stopLoop(); } catch (Throwable ignored) {}
                    }
                }
            }
            if (lastProxyErr != null) {
                throw lastProxyErr;
            }
            return null;
        }
    }

    private static JSONObject executeRequestJson(Context ctx, String originBase, String method, String path, JSONObject body,
                                                 String bearer, java.net.Proxy proxy,
                                                 int connectTimeoutMs, int readTimeoutMs) throws Exception {
        String currentUrl = originBase + "/api/app" + path;
        String currentMethod = method;
        JSONObject currentBody = body;

        for (int redirect = 0; redirect < 4; redirect++) {
            URL url = new URL(currentUrl);
            if (!"https".equalsIgnoreCase(url.getProtocol())) {
                throw new SecurityException("Insecure protocol rejected for API request: " + url.getProtocol());
            }
            String host = url.getHost() != null ? url.getHost().toLowerCase(Locale.ROOT) : "";
            if (!isAllowedApiHost(host)) {
                throw new SecurityException("Untrusted API host rejected: " + host);
            }

            HttpURLConnection conn = (proxy != null)
                    ? (HttpURLConnection) url.openConnection(proxy)
                    : (HttpURLConnection) url.openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(connectTimeoutMs);
            conn.setReadTimeout(readTimeoutMs);
            conn.setRequestMethod(currentMethod);
            conn.setRequestProperty("Accept", "application/json");
            conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
            conn.setRequestProperty("X-App-Platform", "android");
            conn.setRequestProperty("X-App-Version-Code", String.valueOf(AppUpdateManager.getAppVersionCode(ctx)));
            conn.setRequestProperty("X-Device-Id", getDeviceId(ctx));
            conn.setRequestProperty("User-Agent", "llazyrinVPN/" + AppUpdateManager.getAppVersionName(ctx) + " (Android)");
            if (proxy != null) {
                String proxyAuth = GoblinVpnService.getLocalProxyAuthHeader();
                if (proxyAuth != null && !proxyAuth.isEmpty()) {
                    conn.setRequestProperty("Proxy-Authorization", proxyAuth);
                }
            }
            if (bearer != null && !bearer.isEmpty()) {
                conn.setRequestProperty("Authorization", "Bearer " + bearer);
            }
            if (!(conn instanceof HttpsURLConnection)) {
                throw new SecurityException("Expected HttpsURLConnection for API request");
            }
            HttpsURLConnection httpsConn = (HttpsURLConnection) conn;
            try {
                if ("llazyrin.online".equals(host)) {
                    httpsConn.setSSLSocketFactory(AppUpdateManager.getPinnedSSLSocketFactory());
                } else {
                    httpsConn.setSSLSocketFactory(AppUpdateManager.getProtectedSystemSSLSocketFactory());
                }
                httpsConn.setHostnameVerifier(HttpsURLConnection.getDefaultHostnameVerifier());
            } catch (Exception tlsEx) {
                throw new SSLHandshakeException("TLS pinning initialization failed: " + tlsEx.getMessage());
            }
            if (currentBody != null && !"GET".equalsIgnoreCase(currentMethod)) {
                conn.setDoOutput(true);
                byte[] bytes = currentBody.toString().getBytes(StandardCharsets.UTF_8);
                try (OutputStream os = conn.getOutputStream()) {
                    os.write(bytes);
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
                    throw new SecurityException("API redirect missing Location header");
                }
                URL nextUrl = new URL(url, location.trim());
                if (!"https".equalsIgnoreCase(nextUrl.getProtocol())) {
                    throw new SecurityException("Insecure API redirect rejected: " + nextUrl);
                }
                String nextHost = nextUrl.getHost() != null ? nextUrl.getHost().toLowerCase(Locale.ROOT) : "";
                if (!isAllowedApiHost(nextHost)) {
                    throw new SecurityException("Untrusted API redirect host rejected: " + nextHost);
                }
                if (code == HttpURLConnection.HTTP_SEE_OTHER) {
                    currentMethod = "GET";
                    currentBody = null;
                }
                currentUrl = nextUrl.toString();
                continue;
            }

            InputStream is = (code >= 200 && code < 400) ? conn.getInputStream() : conn.getErrorStream();
            StringBuilder sb = new StringBuilder();
            if (is != null) {
                try (BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) sb.append(line);
                }
            }
            conn.disconnect();
            JSONObject out;
            try {
                out = new JSONObject(sb.length() > 0 ? sb.toString() : "{}");
            } catch (Exception e) {
                out = new JSONObject();
            }
            out.put("_http", code);
            return out;
        }
        throw new SecurityException("Too many redirects for API request");
    }

    private static void dispatch(final AuthCallback cb, final AuthResult res) {
        if (cb == null) return;
        MAIN.post(new Runnable() {
            @Override public void run() { cb.onResult(res); }
        });
    }

    private static String sha256Hex(String input) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : d) sb.append(String.format(Locale.ROOT, "%02x", b));
            return sb.toString();
        } catch (Exception e) {
            return Long.toHexString(System.nanoTime());
        }
    }
}
