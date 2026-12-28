package top.niunaijun.blackbox.fake.device;

import android.content.Context;
import android.content.SharedPreferences;
import android.text.TextUtils;

import java.security.SecureRandom;
import java.util.Locale;

import top.niunaijun.blackbox.BlackBoxCore;
import top.niunaijun.blackbox.app.BActivityThread;
import top.niunaijun.blackbox.core.NativeCore;
import top.niunaijun.blackbox.utils.Md5Utils;
import top.niunaijun.blackbox.utils.Slog;

public final class DeviceSpoofManager {
    private static final String TAG = "DeviceSpoofManager";
    private static final String PREFS_NAME = "DeviceSpoofProfiles";

    private static final String KEY_MANUFACTURER = "manufacturer_";
    private static final String KEY_MODEL = "model_";
    private static final String KEY_BRAND = "brand_";
    private static final String KEY_DEVICE = "device_";
    private static final String KEY_PRODUCT = "product_";
    private static final String KEY_FINGERPRINT = "fingerprint_";
    private static final String KEY_SERIAL = "serial_";
    private static final String KEY_ANDROID_ID = "android_id_";
    private static final String KEY_BOARD="board_",KEY_HW="hardware_",KEY_DISPLAY="display_",KEY_BUILDID="buildid_",KEY_INCR="incremental_",KEY_BOOT="bootloader_";

    private DeviceSpoofManager() {
    }

    @SuppressWarnings("deprecation")
    private static SharedPreferences prefs() {
        return BlackBoxCore.getContext()
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE | Context.MODE_MULTI_PROCESS);
    }

    public static DeviceSpoofProfile getProfile(int userId) {
        DeviceSpoofProfile defaults = getDefaultProfile(userId);
        SharedPreferences prefs = prefs();
        return new DeviceSpoofProfile(
                valueOrDefault(prefs.getString(KEY_MANUFACTURER + userId, null), defaults.manufacturer),
                valueOrDefault(prefs.getString(KEY_BRAND + userId, null), defaults.brand),
                valueOrDefault(prefs.getString(KEY_MODEL + userId, null), defaults.model),
                valueOrDefault(prefs.getString(KEY_DEVICE + userId, null), defaults.device),
                valueOrDefault(prefs.getString(KEY_PRODUCT + userId, null), defaults.product),
                valueOrDefault(prefs.getString(KEY_FINGERPRINT + userId, null), defaults.fingerprint),
                valueOrDefault(prefs.getString(KEY_SERIAL + userId, null), defaults.serial),
                valueOrDefault(prefs.getString(KEY_ANDROID_ID + userId, null), defaults.androidId),
                valueOrDefault(prefs.getString(KEY_BOARD + userId, null), defaults.board),
                valueOrDefault(prefs.getString(KEY_HW + userId, null), defaults.hardware),
                valueOrDefault(prefs.getString(KEY_DISPLAY + userId, null), defaults.display),
                valueOrDefault(prefs.getString(KEY_BUILDID + userId, null), defaults.buildId),
                valueOrDefault(prefs.getString(KEY_INCR + userId, null), defaults.incremental),
                valueOrDefault(prefs.getString(KEY_BOOT + userId, null), defaults.bootloader)
        );
    }

    public static DeviceSpoofProfile getDefaultProfile(int userId) {
        return new DeviceSpoofProfile(
                "Google",
                "google",
                "Pixel 6",
                "oriole",
                "oriole",
                "google/oriole/oriole:12/SP1A.210812.015/7679548:user/release-keys",
                "1A2B3C4D5E6F",
                stableAndroidId("bbb_default_" + userId)
        );
    }

    public static DeviceSpoofProfile getSamsungPreset(int userId) {
        return new DeviceSpoofProfile(
                "Samsung",
                "samsung",
                "Galaxy S26+",
                "s26plus",
                "s26plus",
                "samsung/s26plus/s26plus:16/BBX1.260329.001/S26PLUS:user/release-keys",
                "S26PBBX260329",
                stableAndroidId("bbb_samsung_" + userId)
        );
    }

    // Nhan Ban Ao 1.2: catalog of REAL (manufacturer, model) pairs used by the
    // one-tap randomize button and by automatic identity assignment for new
    // spaces. Pairs are kept manufacturer-consistent on purpose: a mismatched
    // pair (e.g. manufacturer "Google" with a Galaxy model) is exactly the
    // kind of inconsistency apps check for.
    private static final String[][] REAL_DEVICES = {
            {"Google", "Pixel 6"},
            {"Google", "Pixel 6 Pro"},
            {"Google", "Pixel 7"},
            {"Google", "Pixel 7 Pro"},
            {"Google", "Pixel 8"},
            {"Google", "Pixel 8 Pro"},
            {"Google", "Pixel 9"},
            {"Google", "Pixel 9 Pro"},
            {"Samsung", "Galaxy S23"},
            {"Samsung", "Galaxy S23+"},
            {"Samsung", "Galaxy S24"},
            {"Samsung", "Galaxy S24 Ultra"},
            {"Samsung", "Galaxy S25"},
            {"Samsung", "Galaxy Z Flip 5"},
            {"Samsung", "Galaxy A54"},
            {"Samsung", "Galaxy A55"},
            {"Xiaomi", "Xiaomi 13"},
            {"Xiaomi", "Xiaomi 13 Pro"},
            {"Xiaomi", "Xiaomi 14"},
            {"Xiaomi", "Xiaomi 14 Pro"},
            {"Xiaomi", "Redmi Note 12"},
            {"Xiaomi", "Redmi Note 13 Pro"},
            {"Xiaomi", "POCO X6"},
            {"OPPO", "OPPO Find X6"},
            {"OPPO", "OPPO Reno 10"},
            {"OPPO", "OPPO Reno 11"},
            {"OPPO", "OPPO A78"},
            {"vivo", "vivo X90"},
            {"vivo", "vivo X100"},
            {"vivo", "vivo V29"},
            {"vivo", "iQOO 12"},
            {"OnePlus", "OnePlus 11"},
            {"OnePlus", "OnePlus 12"},
            {"realme", "realme 11 Pro"},
            {"realme", "realme GT 5"},
            {"HONOR", "HONOR 90"},
            {"HONOR", "HONOR Magic 6"},
    };

    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    /** True when the user already has a saved (custom or previously generated) identity. */
    public static boolean hasSavedProfile(int userId) {
        return prefs().contains(KEY_MANUFACTURER + userId);
    }

    /** A fresh random Android ID: 16 lowercase hex characters. */
    public static String randomAndroidId() {
        byte[] bytes = new byte[8];
        SECURE_RANDOM.nextBytes(bytes);
        StringBuilder sb = new StringBuilder(16);
        for (byte b : bytes) {
            sb.append(Character.forDigit((b >> 4) & 0xF, 16));
            sb.append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }

    /**
     * Generates a brand-new random identity for {@code userId} (real matched
     * manufacturer+model pair + fresh random Android ID), saves it as that
     * user's profile (same derivation as a manual save: brand/device/product/
     * fingerprint/serial are derived consistently), and returns the profile.
     */
    // 1.50: full coherent REAL device identities (codename/board/hardware/
    // fingerprint all match the model). Old generated profiles used slug
    // codenames + "BBX1.../BBB001" fingerprints - an instant virtual-device
    // tell for TikTok. {manufacturer,brand,model,device,product,board,hardware,fingerprint,bootloader}
    private static final String[][] REAL_PROFILES = {
        {"Google","google","Pixel 8","shiba","shiba","shiba","shiba","google/shiba/shiba:14/AP1A.240505.005/11403141:user/release-keys","shiba-14.0-11403141"},
        {"Google","google","Pixel 8 Pro","husky","husky","husky","husky","google/husky/husky:14/AP1A.240505.005/11403141:user/release-keys","husky-14.0-11403141"},
        {"Google","google","Pixel 7","panther","panther","panther","panther","google/panther/panther:14/AP1A.240305.019.A1/11445699:user/release-keys","panther-14.0-11445699"},
        {"Google","google","Pixel 7 Pro","cheetah","cheetah","cheetah","cheetah","google/cheetah/cheetah:14/AP1A.240305.019.A1/11445699:user/release-keys","cheetah-14.0-11445699"},
        {"samsung","samsung","SM-S921B","e1s","e1sxxx","universal2400","samsungexynos2400","samsung/e1sxxx/e1s:14/UP1A.231005.007/S921BXXU1AWM9:user/release-keys","S921BXXU1AWM9"},
        {"samsung","samsung","SM-S911B","dm1q","dm1qxxx","kalama","qcom","samsung/dm1qxxx/dm1q:14/UP1A.231005.007/S911BXXS3CXA2:user/release-keys","S911BXXS3CXA2"},
        {"samsung","samsung","SM-A546B","a54x","a54xnsxx","s5e8835","samsungexynos1380","samsung/a54xnsxx/a54x:14/UP1A.231005.007/A546BXXU7CXD2:user/release-keys","A546BXXU7CXD2"},
        {"Xiaomi","Xiaomi","23127PN0CG","houji","houji","kalama","qcom","Xiaomi/houji/houji:14/UKQ1.230804.001/V816.0.28.0.UNCMIXM:user/release-keys","unknown"},
        {"Xiaomi","Redmi","23090RA98G","marble","marble","taro","qcom","Redmi/marble_global/marble:14/UKQ1.230804.001/V816.0.7.0.UMRMIXM:user/release-keys","unknown"},
        {"OnePlus","OnePlus","CPH2581","OP595DL1","CPH2581","kalama","qcom","OnePlus/CPH2581/OP595DL1:14/UKQ1.230924.001/R.1a2b3c:user/release-keys","unknown"},
    };
    public static boolean isFakeLookingProfile(DeviceSpoofProfile p) {
        return p == null || p.fingerprint == null || p.fingerprint.contains("BBX") || p.fingerprint.contains("BBB")
            || "1A2B3C4D5E6F".equals(p.serial);
    }
    public static DeviceSpoofProfile generateRandomProfile(int userId) {
        String[] d = REAL_PROFILES[SECURE_RANDOM.nextInt(REAL_PROFILES.length)];
        String serial = randomSerial();
        DeviceSpoofProfile profile = new DeviceSpoofProfile(d[0],d[1],d[2],d[3],d[4],d[7],serial,randomAndroidId(),
            d[5],d[6],d[7].split(":")[1].split("/")[1],d[7].split(":")[1].split("/")[1],d[7].split(":")[1].split("/")[2].split(":")[0],d[8]);
        saveFullProfile(userId, profile);
        return profile;
    }
    private static String randomSerial() {
        String chars = "0123456789ABCDEFGHJKLMNPRSTUVWXYZ";
        StringBuilder sb = new StringBuilder(12);
        for (int i=0;i<12;i++) sb.append(chars.charAt(SECURE_RANDOM.nextInt(chars.length())));
        return sb.toString();
    }

    public static void saveUserProfile(int userId, String manufacturer, String model, String androidId) {
        DeviceSpoofProfile profile = buildCustomProfile(userId, manufacturer, model, androidId);
        prefs().edit()
                .putString(KEY_MANUFACTURER + userId, profile.manufacturer)
                .putString(KEY_BRAND + userId, profile.brand)
                .putString(KEY_MODEL + userId, profile.model)
                .putString(KEY_DEVICE + userId, profile.device)
                .putString(KEY_PRODUCT + userId, profile.product)
                .putString(KEY_FINGERPRINT + userId, profile.fingerprint)
                .putString(KEY_SERIAL + userId, profile.serial)
                .putString(KEY_ANDROID_ID + userId, profile.androidId)
                .commit();
    }

    /** 1.13: restore an exact saved profile (session backup). */
    public static void saveFullProfile(int userId, DeviceSpoofProfile profile) {
        if (profile == null) {
            return;
        }
        prefs().edit()
                .putString(KEY_MANUFACTURER + userId, profile.manufacturer)
                .putString(KEY_BRAND + userId, profile.brand)
                .putString(KEY_MODEL + userId, profile.model)
                .putString(KEY_DEVICE + userId, profile.device)
                .putString(KEY_PRODUCT + userId, profile.product)
                .putString(KEY_FINGERPRINT + userId, profile.fingerprint)
                .putString(KEY_SERIAL + userId, profile.serial)
                .putString(KEY_ANDROID_ID + userId, profile.androidId)
                .putString(KEY_BOARD + userId, profile.board)
                .putString(KEY_HW + userId, profile.hardware)
                .putString(KEY_DISPLAY + userId, profile.display)
                .putString(KEY_BUILDID + userId, profile.buildId)
                .putString(KEY_INCR + userId, profile.incremental)
                .putString(KEY_BOOT + userId, profile.bootloader)
                .commit();
    }

    public static void resetToDefaults(int userId) {
        prefs().edit()
                .remove(KEY_MANUFACTURER + userId)
                .remove(KEY_BRAND + userId)
                .remove(KEY_MODEL + userId)
                .remove(KEY_DEVICE + userId)
                .remove(KEY_PRODUCT + userId)
                .remove(KEY_FINGERPRINT + userId)
                .remove(KEY_SERIAL + userId)
                .remove(KEY_ANDROID_ID + userId)
                .commit();
    }

    public static void applyToCurrentProcess(int userId) {
        try {
            DeviceSpoofProfile profile = getProfile(userId);
            DeviceBuildSpoofer.apply(profile);
            NativeCore.setDeviceSpoof(
                    profile.manufacturer,
                    profile.brand,
                    profile.model,
                    profile.device,
                    profile.product,
                    profile.fingerprint,
                    profile.serial
            );
            Slog.d(TAG, "Applied device spoof for user " + userId + ": " + profile.manufacturer + " " + profile.model);
        } catch (Throwable e) {
            Slog.w(TAG, "Failed to apply device spoof for user " + userId + ": " + e.getMessage());
        }
    }

    public static String getAndroidIdForCurrentUser() {
        int userId;
        try {
            userId = BActivityThread.getUserId();
        } catch (Throwable e) {
            userId = 0;
        }
        return getProfile(userId).androidId;
    }

    public static boolean isValidAndroidId(String value) {
        return !TextUtils.isEmpty(value) && value.matches("(?i)[0-9a-f]{16}");
    }

    private static DeviceSpoofProfile buildCustomProfile(int userId, String manufacturer, String model, String androidId) {
        String safeManufacturer = normalizeManufacturer(manufacturer);
        String safeBrand = normalizeBrand(safeManufacturer);
        String safeModel = normalizeModel(model);
        String safeDevice = slugify(safeModel);
        String safeProduct = safeDevice;
        String safeFingerprint = safeBrand + "/" + safeProduct + "/" + safeDevice + ":16/BBX1.260329.001/BBB001:user/release-keys";
        String safeSerial = stableSerial(safeManufacturer + "_" + safeModel + "_" + userId);
        String safeAndroidId = normalizeAndroidId(androidId, "bbb_custom_" + userId + "_" + safeDevice);
        return new DeviceSpoofProfile(
                safeManufacturer,
                safeBrand,
                safeModel,
                safeDevice,
                safeProduct,
                safeFingerprint,
                safeSerial,
                safeAndroidId
        );
    }

    private static String normalizeManufacturer(String manufacturer) {
        if (TextUtils.isEmpty(manufacturer)) {
            return "Google";
        }
        String trimmed = manufacturer.trim();
        if (trimmed.length() == 1) {
            return trimmed.toUpperCase(Locale.US);
        }
        return trimmed.substring(0, 1).toUpperCase(Locale.US) + trimmed.substring(1);
    }

    private static String normalizeBrand(String manufacturer) {
        return slugify(manufacturer);
    }

    private static String normalizeModel(String model) {
        if (TextUtils.isEmpty(model)) {
            return "Pixel 6";
        }
        return model.trim();
    }

    private static String normalizeAndroidId(String androidId, String seed) {
        if (!TextUtils.isEmpty(androidId)) {
            String normalized = androidId.trim().toLowerCase(Locale.US);
            if (isValidAndroidId(normalized)) {
                return normalized;
            }
        }
        return stableAndroidId(seed);
    }

    private static String stableAndroidId(String seed) {
        String hash = Md5Utils.md5(seed);
        if (TextUtils.isEmpty(hash)) {
            return "0f0f0f0f0f0f0f0f";
        }
        String normalized = hash.toLowerCase(Locale.US);
        return normalized.length() >= 16 ? normalized.substring(0, 16) : String.format(Locale.US, "%1$-16s", normalized).replace(' ', '0');
    }

    private static String stableSerial(String seed) {
        String hash = Md5Utils.md5(seed);
        if (TextUtils.isEmpty(hash)) {
            return "BBB000000000";
        }
        String normalized = hash.toUpperCase(Locale.US);
        return normalized.length() >= 12 ? normalized.substring(0, 12) : String.format(Locale.US, "%1$-12s", normalized).replace(' ', '0');
    }

    private static String valueOrDefault(String value, String fallback) {
        return TextUtils.isEmpty(value) ? fallback : value;
    }

    private static String slugify(String input) {
        if (TextUtils.isEmpty(input)) {
            return "device";
        }
        String normalized = input.toLowerCase(Locale.US).replaceAll("[^a-z0-9]+", "");
        return TextUtils.isEmpty(normalized) ? "device" : normalized;
    }
}
