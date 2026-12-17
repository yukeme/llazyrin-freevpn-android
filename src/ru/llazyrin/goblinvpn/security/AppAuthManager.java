package ru.llazyrin.goblinvpn.security;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.net.Uri;
import android.util.Base64;
import android.util.Log;
import android.webkit.CookieManager;
import android.webkit.WebStorage;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.PasswordAuthentication;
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
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLHandshakeException;

import libv2ray.CoreCallbackHandler;
import libv2ray.CoreController;
import libv2ray.Libv2ray;
import ru.llazyrin.goblinvpn.model.VpnServer;
import ru.llazyrin.goblinvpn.net.AppUpdateManager;
import ru.llazyrin.goblinvpn.net.AutoSwitchEngine;
import ru.llazyrin.goblinvpn.net.CommunityPoolManager;
import ru.llazyrin.goblinvpn.net.LocalHttpProxyBridge;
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
    private static final int DIRECT_RACE_CONNECT_MS = 1500;
    private static final int DIRECT_RACE_READ_MS = 2000;
    private static final long DIRECT_PREPICK_DELAY_MS = 900L;
    private static final long DIRECT_BLOCKED_TTL_MS = 180_000L;
    private static final long EPHEMERAL_IDLE_TTL_MS = 90_000L;
    private static final long OFFLINE_LEASE_MAX_MS = 7L * 24L * 3600_000L;
    private static final int PROXY_CONNECT_MS = 5000;
    private static final int PROXY_READ_MS = 8000;
    private static final String EPHEMERAL_CRED_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789";
    private static final Object AUTH_XRAY_LOCK = new Object();
    private static volatile boolean coreEnvReady = false;
    private static volatile long directOriginsBlockedUntilMs = 0L;
    private static volatile boolean lastApiCallUsedEphemeral = false;
    private static volatile String lastSuccessfulApiOrigin = "https://llazyrin.online";
    private static volatile VpnServer lastWorkingAuthNode = null;
    private static final long FAILED_AUTH_NODE_TTL_MS = 180_000L;
    private static final ConcurrentHashMap<String, Long> FAILED_AUTH_NODES = new ConcurrentHashMap<String, Long>();
    private static volatile CoreController ephemeralController = null;
    private static volatile LocalHttpProxyBridge ephemeralBridge = null;
    private static volatile int ephemeralPort = 0;
    private static volatile String ephemeralUser = null;
    private static volatile String ephemeralPass = null;
    private static volatile String ephemeralAuthHeader = null;
    private static volatile String ephemeralNodeKey = null;
    private static volatile long ephemeralExpiryElapsedMs = 0L;
    private static ScheduledFuture<?> ephemeralShutdownFuture = null;
    private static final ScheduledExecutorService EPHEMERAL_REAPER = Executors.newSingleThreadScheduledExecutor(new ThreadFactory() {
        @Override
        public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "AuthXrayReaper");
            t.setDaemon(true);
            return t;
        }
    });
    private static final AtomicBoolean prewarmInFlight = new AtomicBoolean(false);
    private static volatile boolean guestSessionActive = false;
    private static volatile String cachedJwt = null;
    private static volatile Boolean cachedApkSigValid = null;
    private static volatile JSONObject cachedEntitlement = null;
    private static volatile PublicKey cachedEntitlementPublicKey = null;
    private static volatile long lastSuccessfulBundleSyncMs = 0L;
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
    private static final String KEY_ENT_SYNC_ELAPSED_MS = "ent_sync_elapsed_ms";
    private static final String KEY_ENT_SYNC_WALL_SEC = "ent_sync_wall_sec";
    private static final String KEY_ENT_SYNC_BOOT_COUNT = "ent_sync_boot_count";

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
        public String authUrl = "";
        public String oauthState = "";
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
            cachedJwt = null;
            ed.remove(KEY_TOKEN).remove(KEY_TOKEN_ENC).apply();
            return;
        }
        cachedJwt = token;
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
        String mem = cachedJwt;
        if (mem != null && !mem.isEmpty()) {
            return mem;
        }
        SharedPreferences sp = prefs(ctx);
        String enc = sp.getString(KEY_TOKEN_ENC, "");
        if (enc != null && !enc.isEmpty()) {
            String decrypted = decryptJwtToken(ctx, enc);
            if (decrypted != null && !decrypted.isEmpty()) {
                cachedJwt = decrypted;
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
        Boolean cached = cachedApkSigValid;
        if (cached != null) {
            return cached.booleanValue();
        }
        boolean valid = false;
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
            if (certBytes != null) {
                MessageDigest md = MessageDigest.getInstance("SHA-256");
                byte[] digest = md.digest(certBytes);
                StringBuilder sb = new StringBuilder();
                for (byte b : digest) sb.append(String.format(Locale.ROOT, "%02x", b));
                valid = OFFICIAL_CERT_SHA256.equalsIgnoreCase(sb.toString());
            }
        } catch (Throwable t) {
            AppLogger.w(TAG, "Signature verification error: " + t.getMessage());
            valid = false;
        }
        cachedApkSigValid = Boolean.valueOf(valid);
        return valid;
    }

    private static PublicKey getEntitlementPublicKey() throws Exception {
        PublicKey cached = cachedEntitlementPublicKey;
        if (cached != null) {
            return cached;
        }
        String pem = ENTITLEMENT_PUBLIC_KEY_PEM
                .replace("-----BEGIN PUBLIC KEY-----", "")
                .replace("-----END PUBLIC KEY-----", "")
                .replaceAll("\\s+", "");
        byte[] keyBytes = Base64.decode(pem, Base64.DEFAULT);
        PublicKey pub = KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(keyBytes));
        cachedEntitlementPublicKey = pub;
        return pub;
    }

    private static boolean verifyRsaSha256WithEntitlementKey(String payload, String sigB64) {
        if (payload == null || payload.isEmpty() || sigB64 == null || sigB64.isEmpty()) {
            return false;
        }
        try {
            PublicKey pub = getEntitlementPublicKey();
            java.security.Signature sig = java.security.Signature.getInstance("SHA256withRSA");
            sig.initVerify(pub);
            sig.update(payload.getBytes(StandardCharsets.UTF_8));
            return sig.verify(Base64.decode(sigB64, Base64.DEFAULT));
        } catch (Throwable t) {
            AppLogger.e(TAG, "RSA signature check failed: " + t.getMessage());
            return false;
        }
    }

    public static boolean verifyEntitlementSignature(String payloadJson, String sigB64) {
        return verifyRsaSha256WithEntitlementKey(payloadJson, sigB64);
    }

    public static boolean verifyPolicySignature(int minSupportedVersionCode, boolean isBlocked, String sigB64) {
        if (sigB64 == null || sigB64.trim().isEmpty()) {
            return false;
        }
        String payload = "llazyrinVPN-Policy:" + minSupportedVersionCode + ":" + (isBlocked ? 1 : 0);
        return verifyRsaSha256WithEntitlementKey(payload, sigB64.trim());
    }

    private static int getBootCount(Context ctx) {
        if (ctx == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
            return -1;
        }
        try {
            return Settings.Global.getInt(ctx.getContentResolver(), Settings.Global.BOOT_COUNT, -1);
        } catch (Throwable t) {
            return -1;
        }
    }

    private static boolean validateEntitlementLeaseAndClock(Context ctx, JSONObject obj, SharedPreferences sp) {
        long nowWallSec = System.currentTimeMillis() / 1000L;
        long iatSec = obj.optLong("iat", 0L);
        long expSec = obj.optLong("exp", 0L);
        if (expSec > 0L && nowWallSec > expSec) {
            return false;
        }
        if (iatSec > 0L && (nowWallSec + 120L) < iatSec) {
            AppLogger.w(TAG, "Entitlement rejected: clock rollback detected against iat");
            return false;
        }
        long syncWallSec = sp.getLong(KEY_ENT_SYNC_WALL_SEC, 0L);
        if (syncWallSec > 0L && (nowWallSec + 120L) < syncWallSec) {
            AppLogger.w(TAG, "Entitlement rejected: clock rollback detected against syncWallSec");
            return false;
        }
        int syncBootCount = sp.getInt(KEY_ENT_SYNC_BOOT_COUNT, -1);
        long syncElapsedMs = sp.getLong(KEY_ENT_SYNC_ELAPSED_MS, 0L);
        if (syncBootCount >= 0 && syncElapsedMs > 0L) {
            int curBootCount = getBootCount(ctx);
            if (curBootCount == syncBootCount
                    && (SystemClock.elapsedRealtime() - syncElapsedMs) > OFFLINE_LEASE_MAX_MS) {
                AppLogger.w(TAG, "Entitlement offline lease (>24h) expired, server refresh required");
                return false;
            }
        }
        return true;
    }

    public static JSONObject getVerifiedEntitlement(Context ctx) {
        if (ctx == null) return null;
        if (!isApkSignatureValid(ctx)) {
            AppLogger.e(TAG, "APK tamper detected: invalid signing certificate!");
            cachedEntitlement = null;
            return null;
        }
        if (isGuestMode(ctx)) {
            return null;
        }
        SharedPreferences sp = prefs(ctx);
        JSONObject mem = cachedEntitlement;
        if (mem != null) {
            if (validateEntitlementLeaseAndClock(ctx, mem, sp)) {
                return mem;
            }
            cachedEntitlement = null;
            return null;
        }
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
            if (!validateEntitlementLeaseAndClock(ctx, obj, sp)) {
                return null;
            }
            cachedEntitlement = obj;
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

    public static synchronized boolean enterGuestMode(Context ctx) {
        if (ctx == null) return false;
        if (!isApkSignatureValid(ctx)) {
            return false;
        }
        if (prefs(ctx).getBoolean(KEY_IS_BANNED, false) || isAccountBanned(ctx)) {
            return false;
        }
        if (isLoggedInAndVerified(ctx)) {
            return false;
        }
        guestSessionActive = true;
        cachedEntitlement = null;
        return true;
    }

    public static synchronized void exitGuestMode() {
        guestSessionActive = false;
    }

    public static boolean isGuestMode(Context ctx) {
        if (!guestSessionActive || ctx == null) {
            return false;
        }
        if (prefs(ctx).getBoolean(KEY_IS_BANNED, false)) {
            return false;
        }
        return !isLoggedInAndVerified(ctx);
    }

    public static boolean isAccountBanned(Context ctx) {
        if (ctx == null) return false;
        if (prefs(ctx).getBoolean(KEY_IS_BANNED, false)) return true;
        if (isGuestMode(ctx)) return false;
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
        exitGuestMode();
        if (ctx == null) return;
        final Context appCtx = ctx.getApplicationContext();
        final String tok = getAuthToken(appCtx);
        cachedJwt = null;
        cachedEntitlement = null;
        lastSuccessfulBundleSyncMs = 0L;
        prefs(appCtx).edit()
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
                .remove(KEY_ENT_SYNC_ELAPSED_MS)
                .remove(KEY_ENT_SYNC_WALL_SEC)
                .remove(KEY_ENT_SYNC_BOOT_COUNT)
                .remove(KEY_IS_BANNED)
                .remove(KEY_BAN_REASON)
                .remove(KEY_PREM_HUMAN)
                .remove(KEY_DEVICES_JSON)
                .remove(KEY_REF_STATS_JSON)
                .remove(KEY_PENDING_EMAIL)
                .apply();
        MAIN.post(new Runnable() {
            @Override
            public void run() {
                try {
                    CookieManager cm = CookieManager.getInstance();
                    if (cm != null) {
                        cm.removeAllCookies(null);
                        cm.flush();
                    }
                } catch (Throwable ignored) {}
                try {
                    WebStorage ws = WebStorage.getInstance();
                    if (ws != null) {
                        ws.deleteAllData();
                    }
                } catch (Throwable ignored) {}
            }
        });
        if (tok != null && !tok.isEmpty()) {
            EXEC.execute(new Runnable() {
                @Override public void run() {
                    try { postJson(appCtx, "/auth/logout", new JSONObject(), tok); } catch (Exception ignored) {}
                }
            });
        }
    }

    public static void markBannedLocally(Context ctx, String reason) {
        exitGuestMode();
        cachedEntitlement = null;
        prefs(ctx).edit()
                .putBoolean(KEY_IS_BANNED, true)
                .putString(KEY_BAN_REASON, reason != null && !reason.isEmpty() ? reason : "Доступ закрыт администратором")
                .remove(KEY_ENT_JSON)
                .remove(KEY_ENT_SIG)
                .apply();
    }

    public static long getLastSuccessfulBundleSyncMs() {
        return lastSuccessfulBundleSyncMs;
    }

    private static void saveAccountBundle(Context ctx, JSONObject d, String newToken) {
        exitGuestMode();
        if (newToken != null && !newToken.isEmpty()) {
            saveAuthToken(ctx, newToken);
        }
        cachedEntitlement = null;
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
        ed.putLong(KEY_ENT_SYNC_ELAPSED_MS, SystemClock.elapsedRealtime());
        ed.putLong(KEY_ENT_SYNC_WALL_SEC, System.currentTimeMillis() / 1000L);
        ed.putInt(KEY_ENT_SYNC_BOOT_COUNT, getBootCount(ctx));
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
        lastSuccessfulBundleSyncMs = System.currentTimeMillis();
    }

    public static String formatUserFriendlyNetworkError(Throwable e, String context) {
        String ctxName = (context != null && !context.trim().isEmpty()) ? context.trim() : "auth";
        String detail = (e != null) ? (e.getClass().getSimpleName() + ": " + e.getMessage()) : "unknown";
        try {
            AppLogger.w(TAG, "Network error [" + ctxName + "]: " + detail);
        } catch (Throwable ignored) {}

        if ("login".equals(ctxName) || "google".equals(ctxName)) {
            return "Проблема со входом — не удалось связаться с сервером. Повторите попытку немного позднее.";
        }
        if ("register".equals(ctxName)) {
            return "Не удалось завершить регистрацию из-за сбоя связи. Повторите попытку немного позднее.";
        }
        return "Проблема с подключением к серверу. Проверьте интернет и повторите попытку немного позднее.";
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
                    } else if (res.httpCode >= 500 && res.message.trim().isEmpty()) {
                        res.message = formatUserFriendlyNetworkError(new IOException("HTTP " + res.httpCode), "register");
                    }
                } catch (Exception e) {
                    res.ok = false;
                    res.message = formatUserFriendlyNetworkError(e, "register");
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
                    } else if (!res.ok && res.httpCode >= 500 && (res.message == null || res.message.trim().isEmpty())) {
                        res.message = formatUserFriendlyNetworkError(new IOException("HTTP " + res.httpCode), "login");
                    }
                } catch (Exception e) {
                    res.ok = false;
                    res.message = formatUserFriendlyNetworkError(e, "login");
                }
                dispatch(cb, res);
            }
        });
    }

    public interface GoogleLoopbackCallback {
        void onResult(String state, String code, String error);
    }

    public static String generatePkceVerifier() {
        byte[] buf = new byte[32];
        new SecureRandom().nextBytes(buf);
        return Base64.encodeToString(buf, Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
    }

    public static String computePkceChallengeS256(String verifier) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] digest = md.digest(verifier.getBytes(StandardCharsets.US_ASCII));
        return Base64.encodeToString(digest, Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
    }

    public static final class GoogleLoopbackServer {
        private final ServerSocket serverSocket;
        private final String redirectUri;
        private final AtomicBoolean closed = new AtomicBoolean(false);

        public GoogleLoopbackServer(final GoogleLoopbackCallback callback) throws IOException {
            this.serverSocket = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"));
            this.serverSocket.setSoTimeout(180_000);
            this.redirectUri = "http://127.0.0.1:" + this.serverSocket.getLocalPort() + "/callback";
            Thread t = new Thread(new Runnable() {
                @Override
                public void run() {
                    runAcceptLoop(callback);
                }
            }, "GoogleOAuthLoopback");
            t.setDaemon(true);
            t.start();
        }

        public String getRedirectUri() {
            return redirectUri;
        }

        public void close() {
            if (closed.compareAndSet(false, true)) {
                try { serverSocket.close(); } catch (Throwable ignored) {}
            }
        }

        private void runAcceptLoop(GoogleLoopbackCallback callback) {
            try {
                while (!closed.get()) {
                    Socket sock = null;
                    try {
                        sock = serverSocket.accept();
                        sock.setSoTimeout(5000);
                        BufferedReader reader = new BufferedReader(
                                new InputStreamReader(sock.getInputStream(), StandardCharsets.US_ASCII));
                        String reqLine = reader.readLine();
                        String line;
                        while ((line = reader.readLine()) != null && !line.isEmpty()) {
                            // drain headers
                        }
                        String path = "/";
                        if (reqLine != null) {
                            String[] parts = reqLine.split(" ");
                            if (parts.length >= 2) {
                                path = parts[1];
                            }
                        }
                        if (!path.startsWith("/callback")) {
                            writeHttp(sock, "HTTP/1.1 404 Not Found\r\nConnection: close\r\nContent-Length: 0\r\n\r\n");
                            try { sock.close(); } catch (Throwable ignored) {}
                            continue;
                        }
                        Uri parsed = Uri.parse("http://127.0.0.1" + path);
                        final String state = parsed.getQueryParameter("state");
                        final String code = parsed.getQueryParameter("code");
                        final String error = parsed.getQueryParameter("error");

                        String html = "<!doctype html><html><head><meta charset='utf-8'>"
                                + "<meta name='viewport' content='width=device-width,initial-scale=1'>"
                                + "<title>llazyrinVPN</title>"
                                + "<style>body{background:#090F0C;color:#F8FAFC;font-family:sans-serif;text-align:center;padding:48px 20px;}"
                                + "a{display:inline-block;margin-top:18px;padding:12px 24px;border-radius:12px;background:#10B981;color:#052A15;font-weight:700;text-decoration:none;}</style>"
                                + "</head><body><h2>Вход через Google выполнен</h2>"
                                + "<p>Возвращаем вас в приложение llazyrinVPN...</p>"
                                + "<a href='llazyrinvpn://auth-google?local=1'>Вернуться в llazyrinVPN</a>"
                                + "<script>setTimeout(function(){window.location.replace('llazyrinvpn://auth-google?local=1');},50);</script>"
                                + "</body></html>";
                        byte[] htmlBytes = html.getBytes(StandardCharsets.UTF_8);
                        String resp = "HTTP/1.1 302 Found\r\n"
                                + "Location: llazyrinvpn://auth-google?local=1\r\n"
                                + "Cache-Control: no-store, private\r\n"
                                + "Content-Type: text/html; charset=utf-8\r\n"
                                + "Content-Length: " + htmlBytes.length + "\r\n"
                                + "Connection: close\r\n\r\n";
                        OutputStream os = sock.getOutputStream();
                        os.write(resp.getBytes(StandardCharsets.US_ASCII));
                        os.write(htmlBytes);
                        os.flush();
                        try { sock.close(); } catch (Throwable ignored) {}
                        close();
                        dispatchCallback(callback, state, code, error);
                        return;
                    } catch (java.net.SocketTimeoutException ste) {
                        close();
                        dispatchCallback(callback, "", "", "timeout");
                        return;
                    } catch (Throwable inner) {
                        if (sock != null) {
                            try { sock.close(); } catch (Throwable ignored) {}
                        }
                        if (closed.get()) {
                            return;
                        }
                    }
                }
            } finally {
                close();
            }
        }

        private void writeHttp(Socket s, String raw) {
            try {
                OutputStream os = s.getOutputStream();
                os.write(raw.getBytes(StandardCharsets.US_ASCII));
                os.flush();
            } catch (Throwable ignored) {}
        }

        private void dispatchCallback(final GoogleLoopbackCallback cb, final String state, final String code, final String error) {
            if (cb == null) return;
            MAIN.post(new Runnable() {
                @Override
                public void run() {
                    cb.onResult(state, code, error);
                }
            });
        }
    }

    public static void startGoogleAuth(final Context ctx, final String deviceModel, final String referralCode, final AuthCallback cb) {
        startGoogleAuth(ctx, deviceModel, referralCode, null, null, cb);
    }

    public static void startGoogleAuth(final Context ctx, final String deviceModel, final String referralCode,
                                       final String loopbackRedirectUri, final String codeChallenge, final AuthCallback cb) {
        EXEC.execute(new Runnable() {
            @Override
            public void run() {
                AuthResult res = new AuthResult();
                try {
                    String model = (deviceModel != null && !deviceModel.trim().isEmpty())
                            ? deviceModel.trim() : (Build.MANUFACTURER + " " + Build.MODEL);
                    JSONObject body = new JSONObject();
                    body.put("device_id", getDeviceId(ctx));
                    body.put("device_fingerprint", getDeviceFingerprint(ctx));
                    body.put("device_model", model);
                    body.put("referral_code", referralCode != null ? referralCode.trim() : "");
                    body.put("app_version", AppUpdateManager.getAppVersionName(ctx));
                    body.put("version_code", AppUpdateManager.getAppVersionCode(ctx));
                    if (loopbackRedirectUri != null && !loopbackRedirectUri.trim().isEmpty()
                            && codeChallenge != null && !codeChallenge.trim().isEmpty()) {
                        body.put("flow", "loopback");
                        body.put("redirect_uri", loopbackRedirectUri.trim());
                        body.put("code_challenge", codeChallenge.trim());
                        body.put("code_challenge_method", "S256");
                    }

                    JSONObject d = postJson(ctx, "/auth/google/start", body, null);
                    res.httpCode = d.optInt("_http", 500);
                    res.ok = d.optBoolean("ok", false);
                    res.errorCode = d.optString("error", "");
                    res.message = d.optString("message", "");
                    res.authUrl = d.optString("auth_url", "");
                    res.oauthState = d.optString("state", "");
                    res.isBanned = d.optBoolean("is_banned", false) || "ERR_ACCOUNT_BANNED".equals(res.errorCode);
                    res.banReason = d.optString("ban_reason", "");
                    if (res.isBanned) {
                        markBannedLocally(ctx, res.banReason);
                    } else if ("ERR_GOOGLE_NOT_CONFIGURED".equals(res.errorCode) && res.message.trim().isEmpty()) {
                        res.message = "Вход через Google временно недоступен";
                    } else if (res.ok && res.authUrl.trim().isEmpty()) {
                        res.ok = false;
                        if (res.message.trim().isEmpty()) {
                            res.message = formatUserFriendlyNetworkError(new IOException("Empty auth_url"), "google");
                        }
                    } else if (!res.ok && res.message.trim().isEmpty()) {
                        res.message = formatUserFriendlyNetworkError(new IOException("HTTP " + res.httpCode), "google");
                    }
                } catch (Exception e) {
                    res.ok = false;
                    res.message = formatUserFriendlyNetworkError(e, "google");
                }
                dispatch(cb, res);
            }
        });
    }

    public static void exchangeGoogleCode(final Context ctx, final String state, final String code,
                                          final String codeVerifier, final String deviceModel,
                                          final String referralCode, final AuthCallback cb) {
        EXEC.execute(new Runnable() {
            @Override
            public void run() {
                AuthResult res = new AuthResult();
                try {
                    if (code == null || code.trim().isEmpty() || state == null || state.trim().isEmpty()) {
                        res.ok = false;
                        res.errorCode = "ERR_INVALID_CODE";
                        res.message = "Не удалось завершить вход через Google. Повторите попытку.";
                        dispatch(cb, res);
                        return;
                    }
                    String model = (deviceModel != null && !deviceModel.trim().isEmpty())
                            ? deviceModel.trim() : (Build.MANUFACTURER + " " + Build.MODEL);
                    JSONObject body = new JSONObject();
                    body.put("state", state.trim());
                    body.put("code", code.trim());
                    body.put("code_verifier", codeVerifier != null ? codeVerifier.trim() : "");
                    body.put("device_id", getDeviceId(ctx));
                    body.put("device_fingerprint", getDeviceFingerprint(ctx));
                    body.put("device_model", model);
                    body.put("referral_code", referralCode != null ? referralCode.trim() : "");
                    body.put("app_version", AppUpdateManager.getAppVersionName(ctx));
                    body.put("version_code", AppUpdateManager.getAppVersionCode(ctx));

                    JSONObject d = postJson(ctx, "/auth/google/exchange-code", body, null);
                    parseResponseIntoResult(ctx, d, res);
                    if (!res.ok && res.httpCode >= 500 && (res.message == null || res.message.trim().isEmpty())) {
                        res.message = formatUserFriendlyNetworkError(new IOException("HTTP " + res.httpCode), "google");
                    }
                } catch (Exception e) {
                    res.ok = false;
                    res.message = formatUserFriendlyNetworkError(e, "google");
                }
                dispatch(cb, res);
            }
        });
    }

    public static void exchangeGoogleHandoff(final Context ctx, final String handoff, final String deviceModel, final AuthCallback cb) {
        EXEC.execute(new Runnable() {
            @Override
            public void run() {
                AuthResult res = new AuthResult();
                try {
                    if (handoff == null || handoff.trim().isEmpty()) {
                        res.ok = false;
                        res.errorCode = "ERR_INVALID_HANDOFF";
                        res.message = "Не удалось завершить вход через Google. Повторите попытку.";
                        dispatch(cb, res);
                        return;
                    }
                    String model = (deviceModel != null && !deviceModel.trim().isEmpty())
                            ? deviceModel.trim() : (Build.MANUFACTURER + " " + Build.MODEL);
                    JSONObject body = new JSONObject();
                    body.put("handoff", handoff.trim());
                    body.put("device_id", getDeviceId(ctx));
                    body.put("device_fingerprint", getDeviceFingerprint(ctx));
                    body.put("device_model", model);
                    body.put("app_version", AppUpdateManager.getAppVersionName(ctx));
                    body.put("version_code", AppUpdateManager.getAppVersionCode(ctx));

                    JSONObject d = postJson(ctx, "/auth/google/exchange", body, null);
                    parseResponseIntoResult(ctx, d, res);
                    if (!res.ok && res.httpCode >= 500 && (res.message == null || res.message.trim().isEmpty())) {
                        res.message = formatUserFriendlyNetworkError(new IOException("HTTP " + res.httpCode), "google");
                    }
                } catch (Exception e) {
                    res.ok = false;
                    res.message = formatUserFriendlyNetworkError(e, "google");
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
                    res.message = formatUserFriendlyNetworkError(e, "swap");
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
                    res.message = formatUserFriendlyNetworkError(e, "verify");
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
                    if (isGuestMode(ctx)) {
                        res.ok = false;
                        res.errorCode = "ERR_AUTH_REQUIRED";
                        res.message = "Необходимо авторизоваться";
                        dispatch(cb, res);
                        return;
                    }
                    String tok = getAuthToken(ctx);
                    if (tok == null || tok.isEmpty()) {
                        res.ok = false;
                        res.errorCode = "ERR_SESSION_INVALID";
                        res.message = "Необходимо авторизоваться";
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
                    res.message = formatUserFriendlyNetworkError(e, "bind");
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
                    if (!res.ok && res.httpCode >= 500 && res.message.trim().isEmpty()) {
                        res.message = formatUserFriendlyNetworkError(new IOException("HTTP " + res.httpCode), "verify");
                    }
                } catch (Exception e) {
                    res.ok = false;
                    res.message = formatUserFriendlyNetworkError(e, "verify");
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
                    if (!res.ok && res.httpCode >= 500 && res.message.trim().isEmpty()) {
                        res.message = formatUserFriendlyNetworkError(new IOException("HTTP " + res.httpCode), "forgot");
                    }
                } catch (Exception e) {
                    res.ok = false;
                    res.message = formatUserFriendlyNetworkError(e, "forgot");
                }
                dispatch(cb, res);
            }
        });
    }

    public static void syncEntitlement(final Context ctx) {
        syncEntitlement(ctx, null);
    }

    public static void syncEntitlement(final Context ctx, final AuthCallback cb) {
        EXEC.execute(new Runnable() {
            @Override
            public void run() {
                AuthResult res = new AuthResult();
                try {
                    if (isGuestMode(ctx)) {
                        res.ok = false;
                        res.errorCode = "ERR_AUTH_REQUIRED";
                        res.message = "Необходимо авторизоваться";
                        dispatch(cb, res);
                        return;
                    }
                    String tok = getAuthToken(ctx);
                    if (tok == null || tok.isEmpty()) {
                        res.ok = false;
                        res.errorCode = "ERR_SESSION_INVALID";
                        res.message = "Необходимо авторизоваться";
                        dispatch(cb, res);
                        return;
                    }
                    JSONObject d = getJson(ctx, "/account/entitlement", tok);
                    parseResponseIntoResult(ctx, d, res);
                } catch (Exception e) {
                    res.ok = false;
                    res.message = formatUserFriendlyNetworkError(e, "sync");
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
                    if (isGuestMode(ctx)) {
                        res.ok = false;
                        res.errorCode = "ERR_AUTH_REQUIRED";
                        res.message = "Необходимо авторизоваться";
                        dispatch(cb, res);
                        return;
                    }
                    String tok = getAuthToken(ctx);
                    if (tok == null || tok.isEmpty()) {
                        res.ok = false;
                        res.errorCode = "ERR_SESSION_INVALID";
                        res.message = "Необходимо авторизоваться";
                        dispatch(cb, res);
                        return;
                    }
                    JSONObject body = new JSONObject();
                    body.put("code", code);
                    body.put("device_id", getDeviceId(ctx));
                    JSONObject d = postJson(ctx, "/promo/redeem", body, tok);
                    parseResponseIntoResult(ctx, d, res);
                } catch (Exception e) {
                    res.ok = false;
                    res.message = formatUserFriendlyNetworkError(e, "promo");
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
                    if (isGuestMode(ctx)) {
                        res.ok = false;
                        res.errorCode = "ERR_AUTH_REQUIRED";
                        res.message = "Необходимо авторизоваться";
                        dispatch(cb, res);
                        return;
                    }
                    String tok = getAuthToken(ctx);
                    if (tok == null || tok.isEmpty()) {
                        res.ok = false;
                        res.errorCode = "ERR_SESSION_INVALID";
                        res.message = "Необходимо авторизоваться";
                        dispatch(cb, res);
                        return;
                    }
                    JSONObject body = new JSONObject();
                    body.put("device_id", deviceIdToRemove);
                    JSONObject d = postJson(ctx, "/account/devices/remove", body, tok);
                    res.httpCode = d.optInt("_http", 500);
                    res.ok = d.optBoolean("ok", false);
                    res.message = d.optString("message", d.optString("error", ""));
                } catch (Exception e) {
                    res.ok = false;
                    res.message = formatUserFriendlyNetworkError(e, "remove_device");
                }
                dispatch(cb, res);
            }
        });
    }

    public static void requestCabinetHandoff(final Context ctx, final HandoffCallback cb) {
        EXEC.execute(new Runnable() {
            @Override
            public void run() {
                final String fallbackUrl = getPreferredCabinetOrigin() + "/cabinet";
                try {
                    if (isGuestMode(ctx)) {
                        MAIN.post(new Runnable() {
                            @Override public void run() {
                                if (cb != null) cb.onResult(false, "https://llazyrin.online/login", "Необходимо авторизоваться");
                            }
                        });
                        return;
                    }
                    String tok = getAuthToken(ctx);
                    if (tok == null || tok.isEmpty()) {
                        MAIN.post(new Runnable() {
                            @Override public void run() {
                                if (cb != null) cb.onResult(false, "https://llazyrin.online/login", "Необходимо авторизоваться");
                            }
                        });
                        return;
                    }
                    JSONObject d = postJson(ctx, "/account/cabinet-handoff", new JSONObject(), tok);
                    final boolean ok = d.optBoolean("ok", false);
                    String rawUrl = d.optString("handoff_url", "");
                    if (ok && !rawUrl.isEmpty()
                            && !lastApiCallUsedEphemeral
                            && "https://cdn.llazyrin.online".equals(lastSuccessfulApiOrigin)
                            && rawUrl.startsWith("https://llazyrin.online/")) {
                        rawUrl = "https://cdn.llazyrin.online/" + rawUrl.substring("https://llazyrin.online/".length());
                    }
                    final String url = rawUrl;
                    final String msg = d.optString("message", d.optString("error", ""));
                    MAIN.post(new Runnable() {
                        @Override public void run() {
                            if (cb != null) {
                                cb.onResult(ok && !url.isEmpty(), (ok && !url.isEmpty()) ? url : fallbackUrl, msg);
                            }
                        }
                    });
                } catch (final Exception e) {
                    final String friendly = formatUserFriendlyNetworkError(e, "handoff");
                    MAIN.post(new Runnable() {
                        @Override public void run() {
                            if (cb != null) cb.onResult(false, fallbackUrl, friendly);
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
        if (!res.ok && res.httpCode >= 500 && (res.message == null || res.message.trim().isEmpty())) {
            res.message = formatUserFriendlyNetworkError(new IOException("HTTP " + res.httpCode), "auth");
        }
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
        } else if (!res.isBanned
                && d.has("entitlement_json")
                && d.has("entitlement_signature")
                && !d.optString("entitlement_json", "").isEmpty()) {
            saveAccountBundle(ctx, d, d.optString("token", ""));
            res.isPremium = isPremiumActive(ctx);
            res.adsEnabled = !res.isPremium;
            res.maxSessionSec = res.isPremium ? 0L : 10800L;
        }
    }

    private static JSONObject postJson(Context ctx, String path, JSONObject body, String bearer) throws Exception {
        return requestJson(ctx, "POST", path, body, bearer, DEFAULT_DIRECT_CONNECT_MS, DEFAULT_DIRECT_READ_MS, false);
    }

    private static JSONObject postJsonWithTimeouts(Context ctx, String path, JSONObject body, String bearer,
                                                   int directConnectTimeoutMs, int directReadTimeoutMs) throws Exception {
        return requestJson(ctx, "POST", path, body, bearer, directConnectTimeoutMs, directReadTimeoutMs, true);
    }

    private static JSONObject getJson(Context ctx, String path, String bearer) throws Exception {
        return requestJson(ctx, "GET", path, null, bearer, DEFAULT_DIRECT_CONNECT_MS, DEFAULT_DIRECT_READ_MS, false);
    }

    private static boolean isAllowedApiHost(String host) {
        if (host == null) return false;
        String lower = host.toLowerCase(Locale.ROOT);
        return "llazyrin.online".equals(lower)
                || "ru.llazyrin.online".equals(lower)
                || "cdn.llazyrin.online".equals(lower);
    }

    private static boolean hasWarmSession() {
        synchronized (AUTH_XRAY_LOCK) {
            return ephemeralController != null
                    && ephemeralBridge != null
                    && ephemeralBridge.isAlive()
                    && ephemeralPort > 0
                    && SystemClock.elapsedRealtime() < ephemeralExpiryElapsedMs;
        }
    }

    private static String generateRandomAlphaNum(SecureRandom rng, int length) {
        StringBuilder sb = new StringBuilder(length);
        for (int i = 0; i < length; i++) {
            sb.append(EPHEMERAL_CRED_ALPHABET.charAt(rng.nextInt(EPHEMERAL_CRED_ALPHABET.length())));
        }
        return sb.toString();
    }

    private static String buildBasicAuthHeader(String user, String pass) {
        if (user == null || pass == null || user.isEmpty() || pass.isEmpty()) {
            return "";
        }
        return "Basic " + Base64.encodeToString(
                (user + ":" + pass).getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP);
    }

    private static void scheduleEphemeralShutdownLocked() {
        if (ephemeralShutdownFuture != null) {
            try { ephemeralShutdownFuture.cancel(false); } catch (Throwable ignored) {}
            ephemeralShutdownFuture = null;
        }
        ephemeralExpiryElapsedMs = SystemClock.elapsedRealtime() + EPHEMERAL_IDLE_TTL_MS;
        ephemeralShutdownFuture = EPHEMERAL_REAPER.schedule(new Runnable() {
            @Override
            public void run() {
                synchronized (AUTH_XRAY_LOCK) {
                    if (ephemeralController != null
                            && SystemClock.elapsedRealtime() >= ephemeralExpiryElapsedMs) {
                        AppLogger.i(TAG, "Shutting down idle ephemeral Xray auth proxy (90s TTL expired)");
                        stopEphemeralSessionLocked();
                    }
                }
            }
        }, EPHEMERAL_IDLE_TTL_MS, TimeUnit.MILLISECONDS);
    }

    private static void stopEphemeralSessionLocked() {
        if (ephemeralShutdownFuture != null) {
            try { ephemeralShutdownFuture.cancel(false); } catch (Throwable ignored) {}
            ephemeralShutdownFuture = null;
        }
        if (ephemeralBridge != null) {
            try { ephemeralBridge.stop(); } catch (Throwable ignored) {}
            ephemeralBridge = null;
        }
        if (ephemeralController != null) {
            try { ephemeralController.stopLoop(); } catch (Throwable ignored) {}
            ephemeralController = null;
        }
        ephemeralPort = 0;
        ephemeralUser = null;
        ephemeralPass = null;
        ephemeralAuthHeader = null;
        ephemeralNodeKey = null;
        ephemeralExpiryElapsedMs = 0L;
    }

    public static int getEphemeralProxyPort() {
        synchronized (AUTH_XRAY_LOCK) {
            return (ephemeralController != null && ephemeralBridge != null && ephemeralBridge.isAlive() && ephemeralPort > 0)
                    ? ephemeralPort : -1;
        }
    }

    public static String getEphemeralProxyUser() {
        return ephemeralUser;
    }

    public static String getEphemeralProxyPass() {
        return ephemeralPass;
    }

    public static boolean wasLastApiCallViaEphemeral() {
        return lastApiCallUsedEphemeral;
    }

    public static boolean areDirectOriginsLikelyBlocked() {
        return SystemClock.elapsedRealtime() < directOriginsBlockedUntilMs;
    }

    public static String getPreferredCabinetOrigin() {
        return "https://cdn.llazyrin.online".equals(lastSuccessfulApiOrigin)
                ? "https://cdn.llazyrin.online"
                : "https://llazyrin.online";
    }

    public static void touchEphemeralSession() {
        synchronized (AUTH_XRAY_LOCK) {
            if (ephemeralController != null && ephemeralBridge != null && ephemeralBridge.isAlive()) {
                scheduleEphemeralShutdownLocked();
            }
        }
    }

    public static int ensureWarmEphemeralProxyForCabinet(Context ctx) {
        if (ctx == null) return -1;
        final Context appCtx = ctx.getApplicationContext();
        synchronized (AUTH_XRAY_LOCK) {
            if (hasWarmSession() && waitForLoopbackPort(ephemeralPort, 150L)) {
                try {
                    GoblinVpnService.installLocalProxyAuthenticator();
                    java.net.Proxy warmProxy = new java.net.Proxy(
                            java.net.Proxy.Type.HTTP,
                            new InetSocketAddress("127.0.0.1", ephemeralPort)
                    );
                    JSONObject probe = executeRequestJson(appCtx, "https://llazyrin.online", "GET", "/version/latest",
                            null, null, warmProxy, ephemeralAuthHeader, 3000, 4000);
                    if (probe.optInt("_http", 500) < 500) {
                        scheduleEphemeralShutdownLocked();
                        return ephemeralPort;
                    }
                } catch (Throwable ignored) {}
                stopEphemeralSessionLocked();
            }

            ensureXrayCoreEnvReady(appCtx);
            List<VpnServer> candidates = collectAuthProxyCandidates(appCtx);
            VpnServer activeVpn = GoblinVpnService.getCurrentServer();
            String excludeKey = activeVpn != null ? activeVpn.getServerKey() : null;
            if (excludeKey != null && candidates.size() > 1) {
                List<VpnServer> filtered = new ArrayList<VpnServer>(candidates.size());
                for (VpnServer s : candidates) {
                    if (s != null && !excludeKey.equalsIgnoreCase(s.getServerKey())) {
                        filtered.add(s);
                    }
                }
                if (!filtered.isEmpty()) {
                    candidates = filtered;
                }
            }
            List<VpnServer> ordered = pickFastAuthProxyNodes(candidates);
            if (!ordered.isEmpty()) {
                warmEphemeralSessionWithNodes(appCtx, ordered, true);
                if (hasWarmSession()) {
                    return ephemeralPort;
                }
            }
            return -1;
        }
    }

    public static PasswordAuthentication getEphemeralPasswordAuthentication(int port) {
        if (port <= 0) return null;
        String u = ephemeralUser;
        String p = ephemeralPass;
        int ep = ephemeralPort;
        if (ep > 0 && port == ep && u != null && p != null && !u.isEmpty() && !p.isEmpty()) {
            return new PasswordAuthentication(u, p.toCharArray());
        }
        return null;
    }

    private static LocalHttpProxyBridge.CredentialSupplier createEphemeralCredSupplier(
            final String user, final String pass, final String authHeader) {
        final LocalHttpProxyBridge.CredentialSnapshot snap =
                new LocalHttpProxyBridge.CredentialSnapshot(user, pass, authHeader);
        return new LocalHttpProxyBridge.CredentialSupplier() {
            @Override public String getUser() { return user; }
            @Override public String getPass() { return pass; }
            @Override public String getAuthHeader() { return authHeader; }
            @Override public LocalHttpProxyBridge.CredentialSnapshot getSnapshot() { return snap; }
        };
    }

    public static void stopEphemeralAuthProxy() {
        synchronized (AUTH_XRAY_LOCK) {
            stopEphemeralSessionLocked();
        }
    }

    public static void onNetworkStateChanged() {
        directOriginsBlockedUntilMs = 0L;
        lastWorkingAuthNode = null;
        FAILED_AUTH_NODES.clear();
        stopEphemeralAuthProxy();
    }

    private static boolean isAuthProxyCandidateUsable(VpnServer s) {
        if (s == null || s.getHost() == null) {
            return false;
        }
        String host = s.getHost().trim().toLowerCase(Locale.ROOT);
        if (host.isEmpty() || host.endsWith(".trycloudflare.com")) {
            return false;
        }
        String key = s.getServerKey();
        if (key != null) {
            Long blockedUntil = FAILED_AUTH_NODES.get(key);
            if (blockedUntil != null) {
                if (blockedUntil > SystemClock.elapsedRealtime()) {
                    return false;
                }
                FAILED_AUTH_NODES.remove(key, blockedUntil);
            }
        }
        return true;
    }

    private static void markAuthProxyNodeFailed(VpnServer node) {
        if (node == null) {
            return;
        }
        String key = node.getServerKey();
        if (key != null && !key.isEmpty()) {
            FAILED_AUTH_NODES.put(key, SystemClock.elapsedRealtime() + FAILED_AUTH_NODE_TTL_MS);
            VpnServer lw = lastWorkingAuthNode;
            if (lw != null && key.equals(lw.getServerKey())) {
                lastWorkingAuthNode = null;
            }
        }
    }

    public static void prewarmAuthTransportAsync(final Context ctx) {
        if (ctx == null) return;
        final Context appCtx = ctx.getApplicationContext();
        if (GoblinVpnService.isTunnelConnectedAndAlive(appCtx) || hasWarmSession()) {
            return;
        }
        if (!prewarmInFlight.compareAndSet(false, true)) {
            return;
        }
        EXEC.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    if (GoblinVpnService.isTunnelConnectedAndAlive(appCtx) || hasWarmSession()) {
                        return;
                    }
                    boolean directOk = probeDirectOriginsReachable(appCtx);
                    if (directOk) {
                        directOriginsBlockedUntilMs = 0L;
                        return;
                    }
                    directOriginsBlockedUntilMs = SystemClock.elapsedRealtime() + DIRECT_BLOCKED_TTL_MS;
                    if (GoblinVpnService.isTunnelConnectedAndAlive(appCtx) || hasWarmSession()) {
                        return;
                    }
                    ensureXrayCoreEnvReady(appCtx);
                    List<VpnServer> candidates = collectAuthProxyCandidates(appCtx);
                    List<VpnServer> ordered = pickFastAuthProxyNodes(candidates);
                    if (ordered.isEmpty()) {
                        return;
                    }
                    warmEphemeralSessionWithNodes(appCtx, ordered);
                } catch (Throwable t) {
                    AppLogger.d(TAG, "Auth transport prewarm skipped: " + t.getMessage());
                } finally {
                    prewarmInFlight.set(false);
                }
            }
        });
    }

    private static boolean probeDirectOriginsReachable(final Context ctx) {
        final CountDownLatch done = new CountDownLatch(API_ORIGINS.length);
        final AtomicBoolean reachable = new AtomicBoolean(false);
        for (int i = 0; i < API_ORIGINS.length; i++) {
            final String origin = API_ORIGINS[i];
            EXEC.execute(new Runnable() {
                @Override
                public void run() {
                    HttpURLConnection conn = null;
                    try {
                        URL url = new URL(origin + "/api/app/version/latest");
                        conn = (HttpURLConnection) url.openConnection();
                        conn.setInstanceFollowRedirects(false);
                        conn.setConnectTimeout(DIRECT_RACE_CONNECT_MS);
                        conn.setReadTimeout(DIRECT_RACE_CONNECT_MS);
                        conn.setRequestMethod("GET");
                        if (conn instanceof HttpsURLConnection) {
                            HttpsURLConnection httpsConn = (HttpsURLConnection) conn;
                            String host = url.getHost() != null ? url.getHost().toLowerCase(Locale.ROOT) : "";
                            httpsConn.setSSLSocketFactory("llazyrin.online".equals(host)
                                    ? AppUpdateManager.getPinnedSSLSocketFactory()
                                    : AppUpdateManager.getProtectedSystemSSLSocketFactory());
                            httpsConn.setHostnameVerifier(HttpsURLConnection.getDefaultHostnameVerifier());
                        }
                        int code = conn.getResponseCode();
                        if (code > 0 && code < 500) {
                            reachable.set(true);
                            while (done.getCount() > 0) {
                                done.countDown();
                            }
                        }
                    } catch (Throwable ignored) {
                    } finally {
                        if (conn != null) {
                            try { conn.disconnect(); } catch (Throwable ignored) {}
                        }
                        done.countDown();
                    }
                }
            });
        }
        try {
            done.await(DIRECT_RACE_CONNECT_MS + 100L, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
        return reachable.get();
    }

    private static void warmEphemeralSessionWithNodes(Context ctx, List<VpnServer> ordered) {
        warmEphemeralSessionWithNodes(ctx, ordered, false);
    }

    private static void warmEphemeralSessionWithNodes(Context ctx, List<VpnServer> ordered, boolean allowWhileVpnAlive) {
        if (ordered == null || ordered.isEmpty()) return;
        synchronized (AUTH_XRAY_LOCK) {
            if ((!allowWhileVpnAlive && GoblinVpnService.isTunnelConnectedAndAlive(ctx)) || hasWarmSession()) {
                return;
            }
            ensureXrayCoreEnvReady(ctx);
            SecureRandom rng = new SecureRandom();
            int maxTries = Math.min(5, ordered.size());
            for (int i = 0; i < maxTries; i++) {
                if (!allowWhileVpnAlive && GoblinVpnService.isTunnelConnectedAndAlive(ctx)) {
                    return;
                }
                VpnServer node = ordered.get(i);
                CoreController cc = null;
                LocalHttpProxyBridge bridge = null;
                boolean kept = false;
                boolean attemptFailed = false;
                try {
                    int socksPort = allocateFreeLoopbackPort();
                    int localPort = allocateFreeLoopbackPort();
                    if (localPort == socksPort) {
                        localPort = allocateFreeLoopbackPort();
                    }
                    String localUser = generateRandomAlphaNum(rng, 16);
                    String localPass = generateRandomAlphaNum(rng, 24);
                    String cfg = XrayConfigGenerator.generateLocalProxyConfig(node, 0, socksPort, localUser, localPass);
                    if (cfg == null || cfg.isEmpty()) {
                        attemptFailed = true;
                        continue;
                    }

                    cc = Libv2ray.newCoreController(new CoreCallbackHandler() {
                        @Override public long startup() { return 0; }
                        @Override public long shutdown() { return 0; }
                        @Override public long onEmitStatus(long code, String msg) { return 0; }
                    });
                    cc.startLoop(cfg, 0);

                    if (!waitForLoopbackPort(socksPort, 900L)) {
                        attemptFailed = true;
                        continue;
                    }

                    String authHeader = buildBasicAuthHeader(localUser, localPass);
                    bridge = new LocalHttpProxyBridge(
                            localPort,
                            socksPort,
                            createEphemeralCredSupplier(localUser, localPass, authHeader)
                    );
                    if (!bridge.start()) {
                        attemptFailed = true;
                        continue;
                    }
                    ephemeralPort = localPort;
                    ephemeralUser = localUser;
                    ephemeralPass = localPass;
                    ephemeralAuthHeader = authHeader;
                    GoblinVpnService.installLocalProxyAuthenticator();

                    java.net.Proxy epProxy = new java.net.Proxy(
                            java.net.Proxy.Type.HTTP,
                            new InetSocketAddress("127.0.0.1", localPort)
                    );
                    JSONObject probe = executeRequestJson(ctx, "https://llazyrin.online", "GET", "/version/latest",
                            null, null, epProxy, authHeader, 2500, 3500);
                    int code = probe.optInt("_http", 500);
                    if (code < 500) {
                        ephemeralController = cc;
                        ephemeralBridge = bridge;
                        ephemeralNodeKey = node.getServerKey();
                        lastWorkingAuthNode = node;
                        if (ephemeralNodeKey != null) {
                            FAILED_AUTH_NODES.remove(ephemeralNodeKey);
                        }
                        scheduleEphemeralShutdownLocked();
                        kept = true;
                        AppLogger.i(TAG, "⚡ Auth ephemeral Xray prewarmed via " + node.getHost() + ":" + node.getPort()
                                + " on :" + localPort);
                        return;
                    }
                    attemptFailed = true;
                } catch (Throwable t) {
                    attemptFailed = true;
                    AppLogger.d(TAG, "Prewarm ephemeral node " + node.getHost() + " failed: " + t.getMessage());
                } finally {
                    if (!kept) {
                        if (attemptFailed) {
                            markAuthProxyNodeFailed(node);
                        }
                        if (ephemeralController == null) {
                            ephemeralPort = 0;
                            ephemeralUser = null;
                            ephemeralPass = null;
                            ephemeralAuthHeader = null;
                        }
                        if (bridge != null) {
                            try { bridge.stop(); } catch (Throwable ignored) {}
                        }
                        if (cc != null) {
                            try { cc.stopLoop(); } catch (Throwable ignored) {}
                        }
                    }
                }
            }
        }
    }

    private static JSONObject requestJson(final Context ctx, final String method, final String path,
                                          final JSONObject body, final String bearer,
                                          int directConnectTimeoutMs, int directReadTimeoutMs,
                                          boolean shortTimeout) throws Exception {
        boolean vpnAlive = GoblinVpnService.isTunnelConnectedAndAlive(ctx);
        Exception lastErr = null;
        JSONObject lastServerErrorJson = null;

        if (vpnAlive) {
            GoblinVpnService.installLocalProxyAuthenticator();
            java.net.Proxy localHttpProxy = new java.net.Proxy(
                    java.net.Proxy.Type.HTTP,
                    new java.net.InetSocketAddress("127.0.0.1", GoblinVpnService.getLocalHttpProxyPort())
            );
            String vpnProxyAuth = GoblinVpnService.getLocalProxyAuthHeader();
            int pConn = shortTimeout ? directConnectTimeoutMs : PROXY_CONNECT_MS;
            int pRead = shortTimeout ? directReadTimeoutMs : PROXY_READ_MS;
            for (int i = 0; i < PROXY_API_ORIGINS.length; i++) {
                String origin = PROXY_API_ORIGINS[i];
                try {
                    JSONObject res = executeRequestJson(ctx, origin, method, path, body, bearer,
                            localHttpProxy, vpnProxyAuth, pConn, pRead);
                    int code = res.optInt("_http", 500);
                    if (code < 500) {
                        lastApiCallUsedEphemeral = false;
                        lastSuccessfulApiOrigin = origin;
                        return res;
                    }
                    lastServerErrorJson = res;
                    AppLogger.w(TAG, "API proxy origin " + origin + " returned HTTP " + code + ", trying fallback...");
                } catch (IOException proxyErr) {
                    lastErr = proxyErr;
                    AppLogger.w(TAG, "API proxy request failed on " + origin + ": " + proxyErr.getMessage());
                }
            }

            boolean anyDirectIoFail = false;
            boolean anyDirectHttpResponse = false;
            for (int i = 0; i < API_ORIGINS.length; i++) {
                String origin = API_ORIGINS[i];
                int connMs = (i == 0) ? directConnectTimeoutMs : (shortTimeout ? 1800 : 2000);
                int readMs = (i == 0) ? directReadTimeoutMs : (shortTimeout ? 2800 : 3000);
                try {
                    JSONObject res = executeRequestJson(ctx, origin, method, path, body, bearer,
                            null, null, connMs, readMs);
                    anyDirectHttpResponse = true;
                    int code = res.optInt("_http", 500);
                    if (code < 500) {
                        lastApiCallUsedEphemeral = false;
                        lastSuccessfulApiOrigin = origin;
                        return res;
                    }
                    lastServerErrorJson = res;
                } catch (IOException directErr) {
                    anyDirectIoFail = true;
                    lastErr = directErr;
                }
            }
            if (anyDirectIoFail && !anyDirectHttpResponse && lastServerErrorJson == null) {
                directOriginsBlockedUntilMs = SystemClock.elapsedRealtime() + DIRECT_BLOCKED_TTL_MS;
            }

            // Active VPN node itself may be tearing down TLS:443 to llazyrin.online: fall back to verified ephemeral Xray
            if (lastServerErrorJson == null) {
                try {
                    JSONObject bypassRes = executeViaEphemeralXrayProxy(ctx, method, path, body, bearer, null, true);
                    if (bypassRes != null) {
                        lastApiCallUsedEphemeral = true;
                        lastSuccessfulApiOrigin = "https://llazyrin.online";
                        return bypassRes;
                    }
                } catch (Exception bypassErr) {
                    lastErr = bypassErr;
                    AppLogger.w(TAG, "API ephemeral bypass while VPN active failed: " + bypassErr.getMessage());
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

        // VPN OFF: check negative cache before hitting blocked direct origins
        if (SystemClock.elapsedRealtime() < directOriginsBlockedUntilMs
                && (hasWarmSession() || lastWorkingAuthNode != null)) {
            try {
                JSONObject fastProxyRes = executeViaEphemeralXrayProxy(ctx, method, path, body, bearer, null);
                if (fastProxyRes != null) {
                    lastApiCallUsedEphemeral = true;
                    lastSuccessfulApiOrigin = "https://llazyrin.online";
                    return fastProxyRes;
                }
            } catch (Exception xrayErr) {
                lastErr = xrayErr;
                AppLogger.w(TAG, "Cached-block ephemeral Xray request failed: " + xrayErr.getMessage());
            }
        }

        // Parallel hedged direct race across llazyrin.online and cdn.llazyrin.online
        final int raceConnMs = Math.min(directConnectTimeoutMs, DIRECT_RACE_CONNECT_MS);
        final int raceReadMs = Math.min(directReadTimeoutMs, DIRECT_RACE_READ_MS);
        final AtomicReference<JSONObject> directWinner = new AtomicReference<JSONObject>(null);
        final AtomicReference<String> directWinnerOrigin = new AtomicReference<String>("https://llazyrin.online");
        final AtomicReference<JSONObject> directServerErr = new AtomicReference<JSONObject>(null);
        final AtomicReference<Exception> directErrRef = new AtomicReference<Exception>(null);
        final AtomicBoolean hadDirectIoError = new AtomicBoolean(false);
        final Object raceLock = new Object();
        final int[] remainingDirect = new int[] { API_ORIGINS.length };

        for (int i = 0; i < API_ORIGINS.length; i++) {
            final String origin = API_ORIGINS[i];
            EXEC.execute(new Runnable() {
                @Override
                public void run() {
                    try {
                        JSONObject res = executeRequestJson(ctx, origin, method, path, body, bearer,
                                null, null, raceConnMs, raceReadMs);
                        int code = res.optInt("_http", 500);
                        if (code < 500) {
                            if (directWinner.compareAndSet(null, res)) {
                                directWinnerOrigin.set(origin);
                            }
                        } else {
                            if (res.has("ok") || res.has("error") || res.has("message")) {
                                directServerErr.compareAndSet(null, res);
                            } else {
                                hadDirectIoError.set(true);
                                directErrRef.compareAndSet(null, new IOException("HTTP " + code + " from " + origin));
                            }
                            AppLogger.w(TAG, "API direct origin " + origin + " returned HTTP " + code);
                        }
                    } catch (IOException ioEx) {
                        hadDirectIoError.set(true);
                        directErrRef.compareAndSet(null, ioEx);
                        AppLogger.w(TAG, "API direct request failed on " + origin + ": " + ioEx.getMessage());
                    } catch (Exception ex) {
                        directErrRef.compareAndSet(null, ex);
                        AppLogger.w(TAG, "API direct request error on " + origin + ": " + ex.getMessage());
                    } finally {
                        synchronized (raceLock) {
                            remainingDirect[0]--;
                            raceLock.notifyAll();
                        }
                    }
                }
            });
        }

        final long startWaitMs = SystemClock.elapsedRealtime();
        final long prepickAtMs = startWaitMs + DIRECT_PREPICK_DELAY_MS;
        final long hardDeadlineMs = startWaitMs + raceReadMs + 200L;
        Future<List<VpnServer>> prePickedFuture = null;
        final AtomicBoolean directSucceededFlag = new AtomicBoolean(false);

        synchronized (raceLock) {
            while (directWinner.get() == null && remainingDirect[0] > 0) {
                long nowMs = SystemClock.elapsedRealtime();
                if (nowMs >= hardDeadlineMs) {
                    break;
                }
                if (prePickedFuture == null && nowMs >= prepickAtMs) {
                    if (!hasWarmSession()) {
                        prePickedFuture = EXEC.submit(new java.util.concurrent.Callable<List<VpnServer>>() {
                            @Override
                            public List<VpnServer> call() {
                                if (directSucceededFlag.get()) {
                                    return Collections.emptyList();
                                }
                                ensureXrayCoreEnvReady(ctx);
                                List<VpnServer> candidates = collectAuthProxyCandidates(ctx);
                                if (directSucceededFlag.get()) {
                                    return Collections.emptyList();
                                }
                                return pickFastAuthProxyNodes(candidates);
                            }
                        });
                    }
                }
                long nextWakeMs = (prePickedFuture == null) ? Math.min(prepickAtMs, hardDeadlineMs) : hardDeadlineMs;
                long waitMs = nextWakeMs - nowMs;
                if (waitMs > 0L) {
                    try {
                        raceLock.wait(waitMs);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
        }

        JSONObject winner = directWinner.get();
        if (winner != null) {
            directSucceededFlag.set(true);
            directOriginsBlockedUntilMs = 0L;
            lastApiCallUsedEphemeral = false;
            lastSuccessfulApiOrigin = directWinnerOrigin.get();
            return winner;
        }

        lastServerErrorJson = directServerErr.get();
        if (directErrRef.get() != null) {
            lastErr = directErrRef.get();
        }
        if (remainingDirect[0] > 0) {
            hadDirectIoError.set(true);
            if (lastErr == null) {
                lastErr = new IOException("Direct API origins timed out");
            }
        }

        if (lastServerErrorJson == null) {
            try {
                JSONObject proxyRes = executeViaEphemeralXrayProxy(ctx, method, path, body, bearer, prePickedFuture);
                if (proxyRes != null) {
                    if (hadDirectIoError.get()) {
                        directOriginsBlockedUntilMs = SystemClock.elapsedRealtime() + DIRECT_BLOCKED_TTL_MS;
                    }
                    lastApiCallUsedEphemeral = true;
                    lastSuccessfulApiOrigin = "https://llazyrin.online";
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
            GoblinVpnService.ensureCoreEnvInitialized(ctx.getApplicationContext());
            coreEnvReady = true;
        } catch (Throwable t) {
            AppLogger.w(TAG, "initCoreEnv for auth fallback: " + t.getMessage());
        }
    }

    private static boolean isLikelyRussianNode(VpnServer s) {
        if (s == null) return false;
        String meta = ((s.getCountry() != null ? s.getCountry() : "") + " "
                + (s.getRemark() != null ? s.getRemark() : "")).toLowerCase(Locale.ROOT);
        if (meta.contains("🇷🇺")
                || meta.contains("россия")
                || meta.contains("russia")
                || meta.contains("moscow")
                || meta.contains("москва")
                || meta.contains("ru #")
                || meta.contains("ru-")
                || meta.contains("[ru]")
                || meta.contains("(ru)")) {
            return true;
        }
        String host = s.getHost() != null ? s.getHost().trim().toLowerCase(Locale.ROOT) : "";
        String[] ruPrefixes = new String[] {
                "188.225.", "95.163.", "87.242.", "185.86.", "37.143.", "79.174.",
                "178.248.", "178.250.", "46.243.", "95.129.", "31.129.", "194.87.", "217.150."
        };
        for (int i = 0; i < ruPrefixes.length; i++) {
            if (host.startsWith(ruPrefixes[i])) {
                return true;
            }
        }
        return false;
    }

    private static void addPartitionedAuthCandidates(Map<String, VpnServer> foreignMap,
                                                     Map<String, VpnServer> ruRelayMap,
                                                     List<VpnServer> src,
                                                     int totalPoolCap) {
        if (src == null || src.isEmpty()) {
            return;
        }
        for (VpnServer s : src) {
            if ((foreignMap.size() + ruRelayMap.size()) >= totalPoolCap) {
                break;
            }
            if (!isAuthProxyCandidateUsable(s)) {
                continue;
            }
            String key = s.getServerKey();
            if (key == null || foreignMap.containsKey(key) || ruRelayMap.containsKey(key)) {
                continue;
            }
            if (isLikelyRussianNode(s)) {
                ruRelayMap.put(key, s);
            } else {
                foreignMap.put(key, s);
            }
        }
    }

    private static List<VpnServer> collectAuthProxyCandidates(Context ctx) {
        List<VpnServer> out = collectAuthProxyCandidatesInternal(ctx);
        if (out.size() < 3 && !FAILED_AUTH_NODES.isEmpty()) {
            FAILED_AUTH_NODES.clear();
            out = collectAuthProxyCandidatesInternal(ctx);
        }
        return out;
    }

    private static List<VpnServer> collectAuthProxyCandidatesInternal(Context ctx) {
        final int totalCap = 40;
        final int collectPoolCap = 96;
        Map<String, VpnServer> foreignMap = new LinkedHashMap<String, VpnServer>();
        Map<String, VpnServer> ruRelayMap = new LinkedHashMap<String, VpnServer>();
        boolean cellular = false;
        try {
            cellular = WhitelistPoolManager.isRunningOnCellular(ctx);
        } catch (Throwable ignored) {}

        try {
            MobileProvenConfigStorage proven = MobileProvenConfigStorage.getInstance(ctx);
            List<VpnServer> provenList = cellular ? proven.getProvenMobileServers(false) : proven.getProvenWifiServers();
            addPartitionedAuthCandidates(foreignMap, ruRelayMap, provenList, collectPoolCap);
        } catch (Throwable ignored) {}

        try {
            addPartitionedAuthCandidates(foreignMap, ruRelayMap,
                    AutoSwitchEngine.getInstance(ctx).getCandidateServersSnapshot(), collectPoolCap);
        } catch (Throwable ignored) {}

        try {
            List<String> vaultSeeds = GoblinSecurityVault.getBuiltinEmergencySeeds();
            if (vaultSeeds != null && !vaultSeeds.isEmpty()) {
                List<VpnServer> seedServers = new ArrayList<VpnServer>(vaultSeeds.size());
                for (String uri : vaultSeeds) {
                    VpnServer vs = VpnSubscriptionClient.parseVlessLine(uri);
                    if (vs != null) {
                        seedServers.add(vs);
                    }
                }
                addPartitionedAuthCandidates(foreignMap, ruRelayMap, seedServers, collectPoolCap);
            }
        } catch (Throwable ignored) {}

        try {
            addPartitionedAuthCandidates(foreignMap, ruRelayMap,
                    CommunityPoolManager.getInstance(ctx).getTopCommunityServers(), collectPoolCap);
        } catch (Throwable ignored) {}

        try {
            addPartitionedAuthCandidates(foreignMap, ruRelayMap,
                    WhitelistPoolManager.getInstance(ctx).getMobileBypassServerPool(ctx), collectPoolCap);
        } catch (Throwable ignored) {}

        if ((foreignMap.size() + ruRelayMap.size()) < 10) {
            try (InputStream is = ctx.getApplicationContext().getAssets().open(WhitelistPoolManager.MOBILE_CONFIGS_CACHE_FILE)) {
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                byte[] buf = new byte[4096];
                int n;
                while ((n = is.read(buf)) != -1) {
                    bos.write(buf, 0, n);
                }
                List<VpnServer> bundled = VpnSubscriptionClient.parseSubscriptionContent(bos.toString("UTF-8"));
                addPartitionedAuthCandidates(foreignMap, ruRelayMap, bundled, collectPoolCap);
            } catch (Throwable ignored) {}
        }

        if ((foreignMap.size() + ruRelayMap.size()) < 6) {
            try {
                String rawSub = VpnSubscriptionClient.downloadSubscription(VpnSubscriptionClient.PRIMARY_SUB_URL, 2500);
                List<VpnServer> subServers = VpnSubscriptionClient.parseSubscriptionContent(rawSub);
                addPartitionedAuthCandidates(foreignMap, ruRelayMap, subServers, collectPoolCap);
            } catch (Throwable ignored) {}
        }

        List<VpnServer> out = new ArrayList<VpnServer>(totalCap);
        List<VpnServer> foreignList = new ArrayList<VpnServer>(foreignMap.values());
        List<VpnServer> ruList = new ArrayList<VpnServer>(ruRelayMap.values());

        if (!cellular) {
            for (int i = 0; i < foreignList.size() && i < 32 && out.size() < totalCap; i++) {
                out.add(foreignList.get(i));
            }
            for (int i = 0; i < ruList.size() && out.size() < totalCap; i++) {
                out.add(ruList.get(i));
            }
            for (int i = 32; i < foreignList.size() && out.size() < totalCap; i++) {
                out.add(foreignList.get(i));
            }
        } else {
            int ruHead = Math.min(8, ruList.size());
            int fgHead = Math.min(8, foreignList.size());
            int maxHead = Math.max(ruHead, fgHead);
            for (int i = 0; i < maxHead && out.size() < totalCap; i++) {
                if (i < ruHead && out.size() < totalCap) {
                    out.add(ruList.get(i));
                }
                if (i < fgHead && out.size() < totalCap) {
                    out.add(foreignList.get(i));
                }
            }
            for (int i = ruHead; i < ruList.size() && out.size() < totalCap; i++) {
                out.add(ruList.get(i));
            }
            for (int i = fgHead; i < foreignList.size() && out.size() < totalCap; i++) {
                out.add(foreignList.get(i));
            }
        }

        return out;
    }

    private static final class ProbeNodeResult {
        final VpnServer node;
        final int rtt;

        ProbeNodeResult(VpnServer node, int rtt) {
            this.node = node;
            this.rtt = rtt;
        }
    }

    private static void runCloudflareProbeBatch(List<VpnServer> batch,
                                              final List<ProbeNodeResult> readyNodes,
                                              final List<VpnServer> tcpAliveNodes) {
        if (batch == null || batch.isEmpty()) return;
        final int probeCount = batch.size();
        final AtomicBoolean stopSignal = new AtomicBoolean(false);
        final CountDownLatch firstLatch = new CountDownLatch(1);
        final AtomicInteger remaining = new AtomicInteger(probeCount);
        final Object waitLock = new Object();
        ExecutorService probeExec = Executors.newFixedThreadPool(Math.min(probeCount, 16));

        for (int i = 0; i < probeCount; i++) {
            final VpnServer cand = batch.get(i);
            probeExec.execute(new Runnable() {
                @Override
                public void run() {
                    try {
                        if (stopSignal.get()) return;
                        int rtt = ServerPinger.measureCloudflareProxyDelay(cand, 2600, stopSignal);
                        if (rtt > 0) {
                            readyNodes.add(new ProbeNodeResult(cand, rtt));
                            firstLatch.countDown();
                            synchronized (waitLock) {
                                waitLock.notifyAll();
                            }
                            return;
                        }
                        if (!stopSignal.get()) {
                            Socket tcp = new Socket();
                            try {
                                tcp.connect(new InetSocketAddress(cand.getHost(), cand.getPort()), 900);
                                tcpAliveNodes.add(cand);
                            } finally {
                                try { tcp.close(); } catch (Throwable ignored) {}
                            }
                        }
                    } catch (Throwable ignored) {
                    } finally {
                        if (remaining.decrementAndGet() == 0) {
                            firstLatch.countDown();
                        }
                        synchronized (waitLock) {
                            waitLock.notifyAll();
                        }
                    }
                }
            });
        }

        final long startMs = SystemClock.elapsedRealtime();
        final long totalCapMs = 3000L;
        try {
            if (firstLatch.await(totalCapMs, TimeUnit.MILLISECONDS) && !readyNodes.isEmpty()) {
                long graceDeadlineMs = Math.min(startMs + totalCapMs, SystemClock.elapsedRealtime() + 250L);
                synchronized (waitLock) {
                    while (remaining.get() > 0) {
                        long remMs = graceDeadlineMs - SystemClock.elapsedRealtime();
                        if (remMs <= 0L) break;
                        waitLock.wait(remMs);
                    }
                }
            }
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        } finally {
            stopSignal.set(true);
            probeExec.shutdownNow();
        }
    }

    private static List<VpnServer> pickFastAuthProxyNodes(List<VpnServer> pool) {
        List<VpnServer> workPool = new ArrayList<VpnServer>();
        Set<String> seenKeys = new HashSet<String>();
        VpnServer preferred = lastWorkingAuthNode;
        if (isAuthProxyCandidateUsable(preferred) && seenKeys.add(preferred.getServerKey())) {
            workPool.add(preferred);
        }
        if (pool != null) {
            for (VpnServer s : pool) {
                if (isAuthProxyCandidateUsable(s) && seenKeys.add(s.getServerKey())) {
                    workPool.add(s);
                }
            }
        }
        if (workPool.isEmpty()) return Collections.emptyList();

        final List<ProbeNodeResult> readyNodes = Collections.synchronizedList(new ArrayList<ProbeNodeResult>());
        final List<VpnServer> tcpAliveNodes = Collections.synchronizedList(new ArrayList<VpnServer>());

        int batch1End = Math.min(16, workPool.size());
        runCloudflareProbeBatch(workPool.subList(0, batch1End), readyNodes, tcpAliveNodes);
        if (readyNodes.isEmpty() && workPool.size() > batch1End) {
            int batch2End = Math.min(32, workPool.size());
            runCloudflareProbeBatch(workPool.subList(batch1End, batch2End), readyNodes, tcpAliveNodes);
        }

        List<ProbeNodeResult> sortedReady;
        synchronized (readyNodes) {
            sortedReady = new ArrayList<ProbeNodeResult>(readyNodes);
        }
        Collections.sort(sortedReady, new Comparator<ProbeNodeResult>() {
            @Override
            public int compare(ProbeNodeResult a, ProbeNodeResult b) {
                return Integer.compare(a.rtt, b.rtt);
            }
        });

        List<VpnServer> out = new ArrayList<VpnServer>(sortedReady.size() + tcpAliveNodes.size());
        Set<String> outKeys = new HashSet<String>();
        for (ProbeNodeResult r : sortedReady) {
            if (r.node != null && outKeys.add(r.node.getServerKey())) {
                out.add(r.node);
            }
        }
        if (out.isEmpty()) {
            synchronized (tcpAliveNodes) {
                for (VpnServer s : tcpAliveNodes) {
                    if (s != null && !isLikelyRussianNode(s) && outKeys.add(s.getServerKey())) {
                        out.add(s);
                    }
                }
                for (VpnServer s : tcpAliveNodes) {
                    if (s != null && isLikelyRussianNode(s) && outKeys.add(s.getServerKey())) {
                        out.add(s);
                    }
                }
            }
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
        final long[] backoffMs = new long[] { 15L, 25L, 40L, 60L };
        long deadline = SystemClock.elapsedRealtime() + maxWaitMs;
        int attempt = 0;
        while (SystemClock.elapsedRealtime() < deadline) {
            Socket s = new Socket();
            try {
                s.connect(new InetSocketAddress("127.0.0.1", port), 100);
                return true;
            } catch (IOException ignored) {
                long remaining = deadline - SystemClock.elapsedRealtime();
                if (remaining <= 0L) {
                    break;
                }
                long sleepMs = Math.min(remaining, backoffMs[Math.min(attempt, backoffMs.length - 1)]);
                attempt++;
                try {
                    Thread.sleep(sleepMs);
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
                                                            JSONObject body, String bearer,
                                                            Future<List<VpnServer>> prePickedFuture) throws Exception {
        return executeViaEphemeralXrayProxy(ctx, method, path, body, bearer, prePickedFuture, false);
    }

    private static JSONObject executeViaEphemeralXrayProxy(Context ctx, String method, String path,
                                                            JSONObject body, String bearer,
                                                            Future<List<VpnServer>> prePickedFuture,
                                                            boolean forceBypassActiveVpn) throws Exception {
        synchronized (AUTH_XRAY_LOCK) {
            if (!forceBypassActiveVpn && GoblinVpnService.isTunnelConnectedAndAlive(ctx)) {
                GoblinVpnService.installLocalProxyAuthenticator();
                java.net.Proxy activeProxy = new java.net.Proxy(
                        java.net.Proxy.Type.HTTP,
                        new InetSocketAddress("127.0.0.1", GoblinVpnService.getLocalHttpProxyPort())
                );
                return executeRequestJson(ctx, "https://llazyrin.online", method, path, body, bearer,
                        activeProxy, GoblinVpnService.getLocalProxyAuthHeader(), PROXY_CONNECT_MS, PROXY_READ_MS);
            }

            if (hasWarmSession() && waitForLoopbackPort(ephemeralPort, 100L)) {
                String warmNodeKey = ephemeralNodeKey;
                try {
                    GoblinVpnService.installLocalProxyAuthenticator();
                    java.net.Proxy warmProxy = new java.net.Proxy(
                            java.net.Proxy.Type.HTTP,
                            new InetSocketAddress("127.0.0.1", ephemeralPort)
                    );
                    JSONObject warmRes = executeRequestJson(ctx, "https://llazyrin.online", method, path, body, bearer,
                            warmProxy, ephemeralAuthHeader, 4500, 7500);
                    int warmCode = warmRes.optInt("_http", 500);
                    if (warmCode < 500) {
                        scheduleEphemeralShutdownLocked();
                        AppLogger.i(TAG, "⚡ Reused warm ephemeral Xray auth proxy on :" + ephemeralPort + " (HTTP " + warmCode + ")");
                        return warmRes;
                    }
                } catch (Exception warmErr) {
                    AppLogger.w(TAG, "Warm ephemeral Xray session failed, rotating node: " + warmErr.getMessage());
                }
                if (warmNodeKey != null && !warmNodeKey.isEmpty()) {
                    FAILED_AUTH_NODES.put(warmNodeKey, SystemClock.elapsedRealtime() + FAILED_AUTH_NODE_TTL_MS);
                    VpnServer lw = lastWorkingAuthNode;
                    if (lw != null && warmNodeKey.equals(lw.getServerKey())) {
                        lastWorkingAuthNode = null;
                    }
                }
                stopEphemeralSessionLocked();
            } else if (ephemeralController != null) {
                stopEphemeralSessionLocked();
            }

            AppLogger.i(TAG, "⚡ Direct auth origins failed with VPN OFF; spinning up ephemeral Xray auth proxy...");
            ensureXrayCoreEnvReady(ctx);

            List<VpnServer> ordered = null;
            if (prePickedFuture != null) {
                try {
                    ordered = prePickedFuture.get(3400L, TimeUnit.MILLISECONDS);
                } catch (Throwable ignored) {}
            }
            if (ordered == null || ordered.isEmpty()) {
                List<VpnServer> candidates = collectAuthProxyCandidates(ctx);
                if (forceBypassActiveVpn) {
                    VpnServer activeVpn = GoblinVpnService.getCurrentServer();
                    String exKey = activeVpn != null ? activeVpn.getServerKey() : null;
                    if (exKey != null && candidates.size() > 1) {
                        List<VpnServer> filtered = new ArrayList<VpnServer>(candidates.size());
                        for (VpnServer s : candidates) {
                            if (s != null && !exKey.equalsIgnoreCase(s.getServerKey())) {
                                filtered.add(s);
                            }
                        }
                        if (!filtered.isEmpty()) candidates = filtered;
                    }
                }
                ordered = pickFastAuthProxyNodes(candidates);
            }
            if (ordered.isEmpty()) {
                throw new IOException("Нет доступных прокси-узлов для входа без VPN");
            }

            SecureRandom rng = new SecureRandom();
            Exception lastProxyErr = null;
            int maxTries = Math.min(6, ordered.size());
            for (int i = 0; i < maxTries; i++) {
                VpnServer node = ordered.get(i);
                CoreController cc = null;
                LocalHttpProxyBridge bridge = null;
                boolean kept = false;
                try {
                    int socksPort = allocateFreeLoopbackPort();
                    int localPort = allocateFreeLoopbackPort();
                    if (localPort == socksPort) {
                        localPort = allocateFreeLoopbackPort();
                    }
                    String localUser = generateRandomAlphaNum(rng, 16);
                    String localPass = generateRandomAlphaNum(rng, 24);
                    String cfg = XrayConfigGenerator.generateLocalProxyConfig(node, 0, socksPort, localUser, localPass);
                    if (cfg == null || cfg.isEmpty()) {
                        markAuthProxyNodeFailed(node);
                        continue;
                    }

                    cc = Libv2ray.newCoreController(new CoreCallbackHandler() {
                        @Override public long startup() { return 0; }
                        @Override public long shutdown() { return 0; }
                        @Override public long onEmitStatus(long code, String msg) { return 0; }
                    });
                    cc.startLoop(cfg, 0);

                    if (!waitForLoopbackPort(socksPort, 900L)) {
                        throw new IOException("Ephemeral Xray SOCKS5 inbound failed to bind :" + socksPort);
                    }

                    String authHeader = buildBasicAuthHeader(localUser, localPass);
                    bridge = new LocalHttpProxyBridge(
                            localPort,
                            socksPort,
                            createEphemeralCredSupplier(localUser, localPass, authHeader)
                    );
                    if (!bridge.start()) {
                        throw new IOException("Ephemeral LocalHttpProxyBridge failed to bind :" + localPort);
                    }
                    ephemeralPort = localPort;
                    ephemeralUser = localUser;
                    ephemeralPass = localPass;
                    ephemeralAuthHeader = authHeader;
                    GoblinVpnService.installLocalProxyAuthenticator();

                    java.net.Proxy epProxy = new java.net.Proxy(
                            java.net.Proxy.Type.HTTP,
                            new InetSocketAddress("127.0.0.1", localPort)
                    );
                    JSONObject res = executeRequestJson(ctx, "https://llazyrin.online", method, path, body, bearer,
                            epProxy, authHeader, 3500, 5500);
                    int code = res.optInt("_http", 500);
                    if (code < 500) {
                        ephemeralController = cc;
                        ephemeralBridge = bridge;
                        ephemeralNodeKey = node.getServerKey();
                        lastWorkingAuthNode = node;
                        if (ephemeralNodeKey != null) {
                            FAILED_AUTH_NODES.remove(ephemeralNodeKey);
                        }
                        scheduleEphemeralShutdownLocked();
                        kept = true;
                        AppLogger.i(TAG, "⚡ Auth ephemeral Xray fallback SUCCEEDED via " + node.getHost() + ":" + node.getPort() + " (HTTP " + code + ")");
                        return res;
                    }
                    lastProxyErr = new IOException("Origin returned HTTP " + code + " via " + node.getHost());
                    markAuthProxyNodeFailed(node);
                } catch (Exception ex) {
                    lastProxyErr = ex;
                    markAuthProxyNodeFailed(node);
                    AppLogger.w(TAG, "Auth ephemeral Xray attempt via " + node.getHost() + " failed: " + ex.getMessage());
                } finally {
                    if (!kept) {
                        if (ephemeralController == null) {
                            ephemeralPort = 0;
                            ephemeralUser = null;
                            ephemeralPass = null;
                            ephemeralAuthHeader = null;
                        }
                        if (bridge != null) {
                            try { bridge.stop(); } catch (Throwable ignored) {}
                        }
                        if (cc != null) {
                            try { cc.stopLoop(); } catch (Throwable ignored) {}
                        }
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
                                                 String bearer, java.net.Proxy proxy, String proxyAuthHeader,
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
            if (proxy != null && proxyAuthHeader != null && !proxyAuthHeader.isEmpty()) {
                conn.setRequestProperty("Proxy-Authorization", proxyAuthHeader);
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
