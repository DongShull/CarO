package io.github.dongshull.caro.adb;

import android.os.IBinder;
import android.util.Base64;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;

/**
 * 经本机网络 ADB（com.android.shell，UID 2000）按需读取车机真实蓝牙 MAC 与系统热点配置的小程序：
 * {@code CLASSPATH=<CarO 安装包> app_process /system/bin io.github.dongshull.caro.adb.DeviceAdbReadMain bt|softap}。
 *
 * <p>AOSP {@code packages/Shell/AndroidManifest.xml} 原生授予 shell 身份 {@code LOCAL_MAC_ADDRESS}、
 * {@code BLUETOOTH_PRIVILEGED}、{@code NETWORK_SETTINGS} 与 {@code OVERRIDE_WIFI_CONFIG}，因此：
 * <ul>
 *   <li>{@code bt}：读取车机芯片真实蓝牙硬件地址（兼容 Android 6～15，含 Android 12+ {@code AttributionSource} 参数）；</li>
 *   <li>{@code softap}：读取系统已保存热点名称、密码与频段（Android 11+ {@code getSoftApConfiguration}、
 *       Android 6～10 {@code getWifiApConfiguration}），SSID 与密码经单行 Base64 输出，仅在 CarO 进程内存中消费，绝不写日志。</li>
 * </ul>
 * 5 秒内未完成自动退出，不常驻后台。
 */
public final class DeviceAdbReadMain {
    public static final String HEADER = "CARO_DEV_READ";
    public static final String CMD_BT = "bt";
    public static final String CMD_SOFTAP = "softap";

    private static final long DEADLINE_MS = 5_000L;
    private static final int SHELL_UID = 2000;
    private static final int ROOT_UID = 0;
    private static final String SHELL_PACKAGE = "com.android.shell";
    /** SoftApConfiguration.BAND_5GHZ = 1 << 1 */
    private static final int BAND_5GHZ = 2;

    private DeviceAdbReadMain() {
    }

    public static void main(String[] args) {
        Thread deadline = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    Thread.sleep(DEADLINE_MS);
                } catch (InterruptedException ignored) {
                    return;
                }
                System.exit(2);
            }
        }, "caro-dev-read-deadline");
        deadline.setDaemon(true);
        deadline.start();

        String line = HEADER + "|NONE|-";
        try {
            int uid = android.os.Process.myUid();
            if (uid != SHELL_UID && uid != ROOT_UID) {
                line = HEADER + "|DENIED|-";
            } else if (args.length == 1 && CMD_BT.equals(args[0])) {
                line = readBluetooth(uid);
            } else if (args.length == 1 && CMD_SOFTAP.equals(args[0])) {
                line = readSoftAp();
            } else {
                line = HEADER + "|FAILED|args";
            }
        } catch (InvocationTargetException e) {
            if (e.getTargetException() instanceof SecurityException) {
                line = HEADER + "|DENIED|-";
            } else {
                line = HEADER + "|FAILED|" + e.getTargetException().getClass().getSimpleName();
            }
        } catch (SecurityException e) {
            line = HEADER + "|DENIED|-";
        } catch (Throwable t) {
            line = HEADER + "|FAILED|" + t.getClass().getSimpleName();
        }
        System.out.println(line);
        System.exit(0);
    }

    private static String readBluetooth(int uid) throws Exception {
        Object btMgr = service("bluetooth_manager", "android.bluetooth.IBluetoothManager$Stub");
        if (btMgr == null) {
            return HEADER + "|NONE|no_service";
        }
        Object attr = buildAttributionSource(uid);
        String mac = invokeGetAddress(btMgr, attr);
        if (isUsableMac(mac)) {
            return HEADER + "|BT|" + mac.trim();
        }
        // 部分系统 IBluetoothManager 不直接暴露 getAddress，回退到已注册的 IBluetooth 实例。
        Object bt = invokeGetBluetooth(btMgr);
        if (bt != null) {
            mac = invokeGetAddress(bt, attr);
            if (isUsableMac(mac)) {
                return HEADER + "|BT|" + mac.trim();
            }
        }
        return HEADER + "|NONE|-";
    }

    private static String invokeGetAddress(Object target, Object attr) {
        String[] methodNames = new String[]{"getAddress", "getAddressWithAttribution"};
        for (String name : methodNames) {
            for (Method m : target.getClass().getMethods()) {
                if (!name.equals(m.getName())) continue;
                Class<?>[] params = m.getParameterTypes();
                try {
                    Object res = null;
                    if (params.length == 0) {
                        res = m.invoke(target);
                    } else if (params.length == 1 && attr != null && params[0].isInstance(attr)) {
                        res = m.invoke(target, attr);
                    } else if (params.length == 1 && params[0] == String.class) {
                        res = m.invoke(target, SHELL_PACKAGE);
                    }
                    if (res instanceof String && isUsableMac((String) res)) {
                        return (String) res;
                    }
                } catch (Throwable ignored) {
                    // 尝试下一个重载签名
                }
            }
        }
        return null;
    }

    private static Object invokeGetBluetooth(Object btMgr) {
        for (Method m : btMgr.getClass().getMethods()) {
            if (!"registerAdapter".equals(m.getName()) && !"getBluetooth".equals(m.getName())) continue;
            Class<?>[] params = m.getParameterTypes();
            if (params.length == 1) {
                try {
                    Object res = m.invoke(btMgr, new Object[]{null});
                    if (res != null) return res;
                } catch (Throwable ignored) {
                    // 忽略
                }
            } else if (params.length == 0) {
                try {
                    Object res = m.invoke(btMgr);
                    if (res != null) return res;
                } catch (Throwable ignored) {
                    // 忽略
                }
            }
        }
        return null;
    }

    private static Object buildAttributionSource(int uid) {
        try {
            Class<?> builderClass = Class.forName("android.content.AttributionSource$Builder");
            Object builder = builderClass.getConstructor(int.class).newInstance(uid);
            Method setPkg = builderClass.getMethod("setPackageName", String.class);
            setPkg.invoke(builder, SHELL_PACKAGE);
            return builderClass.getMethod("build").invoke(builder);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String readSoftAp() throws Exception {
        Object wifi = service("wifi", "android.net.wifi.IWifiManager$Stub");
        if (wifi == null) {
            return HEADER + "|NONE|no_service";
        }
        // 1. Android 11–15: IWifiManager.getSoftApConfiguration()
        Method getSoftAp = findNoArg(wifi, "getSoftApConfiguration");
        if (getSoftAp != null) {
            Object cfg = getSoftAp.invoke(wifi);
            if (cfg != null) {
                String ssid = extractSoftApSsid(cfg);
                String pass = extractStringMethod(cfg, "getPassphrase");
                String band = extractSoftApBand(cfg);
                if (ssid != null && !ssid.isEmpty()) {
                    return formatSoftAp(ssid, pass == null ? "" : pass, band);
                }
            }
        }
        // 2. Android 6–10: IWifiManager.getWifiApConfiguration()
        Method getLegacy = findNoArg(wifi, "getWifiApConfiguration");
        if (getLegacy != null) {
            Object cfg = getLegacy.invoke(wifi);
            if (cfg != null) {
                String ssid = stripQuotes(extractStringField(cfg, "SSID"));
                String pass = extractStringField(cfg, "preSharedKey");
                int apBand = extractIntField(cfg, "apBand", 1);
                String band = (apBand == 0) ? "2" : "5";
                if (ssid != null && !ssid.isEmpty()) {
                    return formatSoftAp(ssid, pass == null ? "" : pass, band);
                }
            }
        }
        return HEADER + "|NONE|-";
    }

    private static String extractSoftApSsid(Object cfg) {
        // Android 13+: getWifiSsid() -> getBytes()
        try {
            Method getWifiSsid = findNoArg(cfg, "getWifiSsid");
            if (getWifiSsid != null) {
                Object wifiSsid = getWifiSsid.invoke(cfg);
                if (wifiSsid != null) {
                    Method getBytes = findNoArg(wifiSsid, "getBytes");
                    if (getBytes != null) {
                        Object bytes = getBytes.invoke(wifiSsid);
                        if (bytes instanceof byte[] && ((byte[]) bytes).length > 0) {
                            return new String((byte[]) bytes, StandardCharsets.UTF_8);
                        }
                    }
                    String str = stripQuotes(wifiSsid.toString());
                    if (str != null && !str.isEmpty()) return str;
                }
            }
        } catch (Throwable ignored) {
            // 回退到 getSsid()
        }
        return stripQuotes(extractStringMethod(cfg, "getSsid"));
    }

    private static String extractSoftApBand(Object cfg) {
        try {
            Method getBands = findNoArg(cfg, "getBands");
            if (getBands != null) {
                Object raw = getBands.invoke(cfg);
                if (raw instanceof int[]) {
                    int[] bands = (int[]) raw;
                    for (int b : bands) {
                        if ((b & BAND_5GHZ) != 0) return "5";
                    }
                    if (bands.length > 0) return "2";
                }
            }
        } catch (Throwable ignored) {
            // 回退到 getBand()
        }
        try {
            Method getBand = findNoArg(cfg, "getBand");
            if (getBand != null) {
                Object raw = getBand.invoke(cfg);
                if (raw instanceof Integer) {
                    int b = (Integer) raw;
                    return (b & BAND_5GHZ) != 0 ? "5" : "2";
                }
            }
        } catch (Throwable ignored) {
            // 默认 5 GHz
        }
        return "5";
    }

    private static String formatSoftAp(String ssid, String pass, String band) {
        String b64Ssid = Base64.encodeToString(ssid.getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP);
        String b64Pass = Base64.encodeToString(pass.getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP);
        return HEADER + "|SOFTAP|" + b64Ssid + "|" + b64Pass + "|" + band;
    }

    private static boolean isUsableMac(String raw) {
        if (raw == null) return false;
        String s = raw.trim().toUpperCase(java.util.Locale.US);
        if (s.length() != 17) return false;
        if ("02:00:00:00:00:00".equals(s) || "00:00:00:00:00:00".equals(s) || "FF:FF:FF:FF:FF:FF".equals(s)) {
            return false;
        }
        for (int i = 0; i < 17; i++) {
            char c = s.charAt(i);
            if ((i + 1) % 3 == 0) {
                if (c != ':') return false;
            } else if (!((c >= '0' && c <= '9') || (c >= 'A' && c <= 'F'))) {
                return false;
            }
        }
        return true;
    }

    private static String stripQuotes(String raw) {
        if (raw == null) return null;
        String s = raw.trim();
        if (s.length() >= 2 && s.startsWith("\"") && s.endsWith("\"")) {
            return s.substring(1, s.length() - 1);
        }
        return s;
    }

    private static String extractStringMethod(Object target, String name) {
        try {
            Method m = findNoArg(target, name);
            if (m == null) return null;
            Object v = m.invoke(target);
            return v instanceof String ? (String) v : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String extractStringField(Object target, String name) {
        try {
            Field f = target.getClass().getField(name);
            Object v = f.get(target);
            return v instanceof String ? (String) v : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static int extractIntField(Object target, String name, int fallback) {
        try {
            Field f = target.getClass().getField(name);
            return f.getInt(target);
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    private static Object service(String name, String stub) throws Exception {
        Object binder = Class.forName("android.os.ServiceManager").getMethod("getService", String.class).invoke(null, name);
        if (!(binder instanceof IBinder)) return null;
        return Class.forName(stub).getMethod("asInterface", IBinder.class).invoke(null, binder);
    }

    private static Method findNoArg(Object target, String name) {
        for (Method m : target.getClass().getMethods()) {
            if (name.equals(m.getName()) && m.getParameterTypes().length == 0) return m;
        }
        return null;
    }
}
