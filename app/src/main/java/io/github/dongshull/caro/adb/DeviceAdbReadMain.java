package io.github.dongshull.caro.adb;

import android.os.IBinder;
import java.lang.reflect.Method;

/** 历史 DeviceAdbReadMain 的只读蓝牙子命令，仅供已授权本机 shell 调用。 */
public final class DeviceAdbReadMain {
    public static final String HEADER = "CARO_DEV_READ";
    public static final String CMD_BT = "bt";
    private static final int SHELL_UID = 2000;
    private static final String SHELL_PACKAGE = "com.android.shell";

    private DeviceAdbReadMain() {}

    public static void main(String[] args) {
        Thread deadline = new Thread(() -> {
            try {
                Thread.sleep(2500);
                System.exit(2);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }, "caro-bt-read-deadline");
        deadline.setDaemon(true);
        deadline.start();
        String line = HEADER + "|NONE|-";
        try {
            if (android.os.Process.myUid() != SHELL_UID) {
                line = HEADER + "|DENIED|-";
            } else if (args.length == 1 && CMD_BT.equals(args[0])) {
                line = readBluetooth(SHELL_UID);
            }
        } catch (ReflectiveOperationException | RuntimeException ignored) {
            line = HEADER + "|FAILED|-";
        } catch (Exception ignored) {
            line = HEADER + "|FAILED|-";
        }
        // 标准输出是 ADB 请求的返回值，不进入应用日志。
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
            if (!"getBluetooth".equals(m.getName())) continue;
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

    private static Object service(String name, String stub) throws Exception {
        Object binder = Class.forName("android.os.ServiceManager").getMethod("getService", String.class).invoke(null, name);
        if (!(binder instanceof IBinder)) return null;
        return Class.forName(stub).getMethod("asInterface", IBinder.class).invoke(null, binder);
    }

}
