package io.github.dongshull.caro.wifi;

import android.os.Bundle;
import android.os.IBinder;
import android.os.ResultReceiver;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 车机系统热点开关的命令行入口。由 CarO 经车机本机的网络 ADB、以 shell 身份运行：
 * {@code CLASSPATH=<CarO 安装包> app_process /system/bin io.github.dongshull.caro.wifi.HotspotSwitchMain start|stop|check}。
 * 普通应用开不了系统热点；shell 身份有共享网络要查的权限。
 *
 * <p>开热点走系统的「WiFi 共享网络」（tethering 类型 0），用的是车机设置里保存的热点名称、密码和频段，不改热点设置：
 * <ul>
 *   <li>安卓 8～10：{@code IConnectivityManager.startTethering(int, ResultReceiver, boolean, String)} 和
 *       {@code stopTethering(int, String)}；</li>
 *   <li>安卓 11～15：回退至 {@code IWifiManager.getSoftApConfiguration()} 读取车机已保存的热点配置，经
 *       {@code cmd wifi start-softap} 启动、{@code IWifiManager.stopSoftAp()} / {@code cmd wifi stop-softap} 关闭。</li>
 * </ul>
 * 按名字和参数形状找方法，不依赖接口编号。
 *
 * <p>start：热点已经开着（或正在开）就不动它，报 ALREADY_ON；否则请求打开，等到系统报热点已开、共享网卡也出来了才报 DONE
 * （网卡地址那时已经配好，调用方马上就能认出热点网卡）。stop：请求关掉（没开着时系统什么都不做）。check 只找接口、不改动。
 * 绝不向标准输出打印热点名称和密码。
 *
 * <p>输出一行：{@code CARO_HOTSPOT_SWITCH|结果|说明}。结果：DONE、ALREADY_ON、READY（check：接口都在）、
 * UNSUPPORTED（这台系统没有这些接口）、DENIED（系统拒绝了调用方）、FAILED（其他错误、没开成）。
 * 10 秒内没完成就自行退出，不留有权限的进程。
 */
public final class HotspotSwitchMain {
    public static final String HEADER = "CARO_HOTSPOT_SWITCH";
    public static final String START = "start";
    public static final String STOP = "stop";
    public static final String CHECK = "check";

    private static final long DEADLINE_MS = 10_000L;
    private static final long RESULT_WAIT_MS = 3_000L;
    private static final long ENABLE_WAIT_MS = 6_000L;
    private static final long DISABLE_WAIT_MS = 6_000L;
    private static final long POLL_MS = 200L;
    private static final int SHELL_UID = 2000;
    private static final int ROOT_UID = 0;
    private static final String SHELL_PACKAGE = "com.android.shell";
    private static final int TETHERING_WIFI = 0;
    /** 系统热点状态：10 正在关、11 关着、12 正在开、13 开着、14 出错。 */
    static final int AP_DISABLING = 10;
    static final int AP_DISABLED = 11;
    private static final int AP_ENABLING = 12;
    static final int AP_ENABLED = 13;
    private static final int AP_FAILED = 14;
    private static final int NO_ANSWER = Integer.MIN_VALUE;

    interface IntSupplierWithException {
        int get() throws Exception;
    }

    interface CommandRunner {
        int run(String... command) throws Exception;
    }

    private HotspotSwitchMain() {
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
        }, "caro-hotspot-switch-deadline");
        deadline.setDaemon(true);
        deadline.start();

        String result;
        String detail = "-";
        try {
            int uid = android.os.Process.myUid();
            if (uid != SHELL_UID && uid != ROOT_UID) {
                result = "DENIED";
            } else if (args.length != 1 || !(START.equals(args[0]) || STOP.equals(args[0]) || CHECK.equals(args[0]))) {
                result = "FAILED";
            } else {
                Object wifi = service("wifi", "android.net.wifi.IWifiManager$Stub");
                Object connectivity = service("connectivity", "android.net.IConnectivityManager$Stub");
                Method state = wifi == null ? null : find(wifi, "getWifiApEnabledState");
                Method tethered = connectivity == null ? null : find(connectivity, "getTetheredIfaces");
                Method start4 = connectivity == null ? null
                    : find(connectivity, "startTethering", int.class, ResultReceiver.class, boolean.class, String.class);
                Method start3 = (connectivity == null || start4 != null) ? null
                    : find(connectivity, "startTethering", int.class, ResultReceiver.class, boolean.class);
                Method start = start4 != null ? start4 : start3;
                Method stop2 = connectivity == null ? null : find(connectivity, "stopTethering", int.class, String.class);
                Method stop1 = (connectivity == null || stop2 != null) ? null : find(connectivity, "stopTethering", int.class);
                Method stop = stop2 != null ? stop2 : stop1;
                boolean legacySupported = state != null && tethered != null && start != null && stop != null;
                Method getSoftAp = wifi == null ? null : find(wifi, "getSoftApConfiguration");
                Method stopSoftAp = wifi == null ? null : find(wifi, "stopSoftAp");
                boolean modernSupported = !legacySupported && state != null && getSoftAp != null;

                if (!legacySupported && !modernSupported) {
                    result = "UNSUPPORTED";
                } else if (CHECK.equals(args[0])) {
                    result = "READY";
                    detail = legacySupported ? "tethering" : "softap";
                } else if (STOP.equals(args[0])) {
                    String[] outcome = legacySupported
                        ? stopLegacy(wifi, state, connectivity, stop)
                        : stopModern(wifi, state, stopSoftAp);
                    result = outcome[0];
                    detail = outcome[1];
                } else if (legacySupported) {
                    String[] outcome = start(wifi, state, connectivity, tethered, start);
                    result = outcome[0];
                    detail = outcome[1];
                } else {
                    String[] outcome = startModern(wifi, state, getSoftAp);
                    result = outcome[0];
                    detail = outcome[1];
                }
            }
        } catch (InvocationTargetException e) {
            result = e.getTargetException() instanceof SecurityException ? "DENIED" : "FAILED";
        } catch (Throwable t) {
            result = "FAILED";
        }
        System.out.println(HEADER + "|" + result + "|" + detail);
        System.exit(0);
    }

    /** 返回 {结果, 说明}。 */
    private static String[] start(Object wifi, Method state, Object connectivity, Method tethered, Method start) throws Exception {
        int before = (Integer) state.invoke(wifi);
        if (before == AP_ENABLED || before == AP_ENABLING) {
            return new String[]{"ALREADY_ON", "state=" + before};
        }
        final AtomicInteger code = new AtomicInteger(NO_ANSWER);
        final CountDownLatch answered = new CountDownLatch(1);
        ResultReceiver receiver = new ResultReceiver(null) {
            @Override
            protected void onReceiveResult(int resultCode, Bundle resultData) {
                code.set(resultCode);
                answered.countDown();
            }
        };
        if (start.getParameterTypes().length == 4) {
            start.invoke(connectivity, TETHERING_WIFI, receiver, false, SHELL_PACKAGE);
        } else {
            start.invoke(connectivity, TETHERING_WIFI, receiver, false);
        }
        answered.await(RESULT_WAIT_MS, TimeUnit.MILLISECONDS);
        // 0 是成功；没回结果时照样看热点状态。
        if (code.get() != NO_ANSWER && code.get() != 0) return new String[]{"FAILED", "code=" + code.get()};
        long until = System.currentTimeMillis() + ENABLE_WAIT_MS;
        int now = before;
        while (System.currentTimeMillis() < until) {
            now = (Integer) state.invoke(wifi);
            if (now == AP_FAILED) return new String[]{"FAILED", "state=" + now};
            String[] ifaces = (String[]) tethered.invoke(connectivity);
            if (now == AP_ENABLED && ifaces != null && ifaces.length > 0) return new String[]{"DONE", "state=" + now};
            Thread.sleep(POLL_MS);
        }
        return new String[]{"FAILED", "timeout state=" + now};
    }

    /** Android 11～15：读取车机已保存 SoftApConfiguration，经 cmd wifi start-softap 启动热点（绝不打印凭据）。 */
    private static String[] startModern(Object wifi, Method state, Method getSoftAp) throws Exception {
        int before = (Integer) state.invoke(wifi);
        if (before == AP_ENABLED || before == AP_ENABLING) {
            return new String[]{"ALREADY_ON", "state=" + before};
        }
        Object cfg = getSoftAp.invoke(wifi);
        if (cfg == null) {
            return new String[]{"UNSUPPORTED", "no_softap_cfg"};
        }
        String ssid = extractSoftApSsid(cfg);
        if (ssid == null || ssid.isEmpty()) {
            return new String[]{"FAILED", "empty_ssid"};
        }
        String pass = extractStringMethod(cfg, "getPassphrase");
        String band = extractSoftApBand(cfg);
        java.util.List<String> cmd = new java.util.ArrayList<String>();
        cmd.add("cmd");
        cmd.add("wifi");
        cmd.add("start-softap");
        cmd.add(ssid);
        if (pass != null && !pass.isEmpty()) {
            cmd.add("wpa2");
            cmd.add(pass);
        } else {
            cmd.add("open");
        }
        cmd.add("-b");
        cmd.add(band);
        Process proc = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        drainQuietly(proc.getInputStream());
        int exit = proc.waitFor();
        if (exit != 0) {
            return new String[]{"FAILED", "cmd_exit=" + exit};
        }
        long until = System.currentTimeMillis() + ENABLE_WAIT_MS;
        int now = before;
        while (System.currentTimeMillis() < until) {
            now = (Integer) state.invoke(wifi);
            if (now == AP_FAILED) return new String[]{"FAILED", "state=" + now};
            if (now == AP_ENABLED) {
                Thread.sleep(400L);
                return new String[]{"DONE", "state=" + now};
            }
            Thread.sleep(POLL_MS);
        }
        return new String[]{"FAILED", "timeout state=" + now};
    }

    private static String[] stopLegacy(Object wifi, Method state, Object connectivity, Method stop) throws Exception {
        return stopLegacy(wifi, state, connectivity, stop, DISABLE_WAIT_MS, POLL_MS);
    }

    static String[] stopLegacy(
        final Object wifi,
        final Method state,
        Object connectivity,
        Method stop,
        long waitMs,
        long pollMs
    ) throws Exception {
        int before = (Integer) state.invoke(wifi);
        if (before == AP_DISABLED) {
            return new String[]{"DONE", "state=" + before};
        }
        if (stop.getParameterTypes().length == 2) {
            stop.invoke(connectivity, TETHERING_WIFI, SHELL_PACKAGE);
        } else {
            stop.invoke(connectivity, TETHERING_WIFI);
        }
        return awaitDisabled(new IntSupplierWithException() {
            @Override
            public int get() throws Exception {
                return (Integer) state.invoke(wifi);
            }
        }, waitMs, pollMs);
    }

    private static String[] stopModern(Object wifi, Method state, Method stopSoftAp) throws Exception {
        return stopModern(wifi, state, stopSoftAp, new CommandRunner() {
            @Override
            public int run(String... command) throws Exception {
                Process proc = new ProcessBuilder(command).redirectErrorStream(true).start();
                drainQuietly(proc.getInputStream());
                return proc.waitFor();
            }
        }, DISABLE_WAIT_MS, POLL_MS);
    }

    static String[] stopModern(
        final Object wifi,
        final Method state,
        Method stopSoftAp,
        CommandRunner cmdRunner,
        long waitMs,
        long pollMs
    ) throws Exception {
        int before = (Integer) state.invoke(wifi);
        if (before == AP_DISABLED) {
            return new String[]{"DONE", "state=" + before};
        }
        boolean stoppedByBinder = false;
        if (stopSoftAp != null) {
            try {
                Object ok = stopSoftAp.invoke(wifi);
                if (!(ok instanceof Boolean) || (Boolean) ok) {
                    stoppedByBinder = true;
                }
            } catch (Throwable ignored) {
                // 回退到 cmd wifi stop-softap
            }
        }
        if (!stoppedByBinder) {
            int exit = cmdRunner.run("cmd", "wifi", "stop-softap");
            if (exit != 0) {
                int now = (Integer) state.invoke(wifi);
                if (now == AP_DISABLED) {
                    return new String[]{"DONE", "state=" + now};
                }
                return new String[]{"FAILED", "cmd_exit=" + exit + " state=" + now};
            }
        }
        return awaitDisabled(new IntSupplierWithException() {
            @Override
            public int get() throws Exception {
                return (Integer) state.invoke(wifi);
            }
        }, waitMs, pollMs);
    }

    static String[] awaitDisabled(IntSupplierWithException readState, long waitMs, long pollMs) throws Exception {
        long deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(waitMs);
        int now = readState.get();
        while (true) {
            if (now == AP_DISABLED) {
                return new String[]{"DONE", "state=" + now};
            }
            long remainingNs = deadlineNs - System.nanoTime();
            if (remainingNs <= 0L) {
                return new String[]{"FAILED", "timeout state=" + now};
            }
            long sleepMs = Math.min(pollMs, Math.max(1L, TimeUnit.NANOSECONDS.toMillis(remainingNs)));
            Thread.sleep(sleepMs);
            now = readState.get();
        }
    }

    private static void drainQuietly(java.io.InputStream in) {
        if (in == null) return;
        byte[] buf = new byte[256];
        try {
            while (in.read(buf) != -1) {
                // 丢弃输出，既防止管道缓冲区阻塞也绝不打印任何凭据
            }
        } catch (Throwable ignored) {
            // 忽略
        }
    }

    private static String extractSoftApSsid(Object cfg) {
        try {
            Method getWifiSsid = find(cfg, "getWifiSsid");
            if (getWifiSsid != null) {
                Object wifiSsid = getWifiSsid.invoke(cfg);
                if (wifiSsid != null) {
                    Method getBytes = find(wifiSsid, "getBytes");
                    if (getBytes != null) {
                        Object bytes = getBytes.invoke(wifiSsid);
                        if (bytes instanceof byte[] && ((byte[]) bytes).length > 0) {
                            return new String((byte[]) bytes, java.nio.charset.StandardCharsets.UTF_8);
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
            Method getBands = find(cfg, "getBands");
            if (getBands != null) {
                Object raw = getBands.invoke(cfg);
                if (raw instanceof int[]) {
                    int[] bands = (int[]) raw;
                    for (int b : bands) {
                        if ((b & 2) != 0) return "5";
                    }
                    if (bands.length > 0) return "2";
                }
            }
        } catch (Throwable ignored) {
            // 回退到 getBand()
        }
        try {
            Method getBand = find(cfg, "getBand");
            if (getBand != null) {
                Object raw = getBand.invoke(cfg);
                if (raw instanceof Integer) {
                    return (((Integer) raw) & 2) != 0 ? "5" : "2";
                }
            }
        } catch (Throwable ignored) {
            // 默认 5 GHz
        }
        return "5";
    }

    private static String extractStringMethod(Object target, String name) {
        try {
            Method m = find(target, name);
            if (m == null) return null;
            Object v = m.invoke(target);
            return v instanceof String ? (String) v : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String stripQuotes(String raw) {
        if (raw == null) return null;
        String s = raw.trim();
        if (s.length() >= 2 && s.startsWith("\"") && s.endsWith("\"")) {
            return s.substring(1, s.length() - 1);
        }
        return s;
    }

    private static Object service(String name, String stub) throws Exception {
        Object binder = Class.forName("android.os.ServiceManager").getMethod("getService", String.class).invoke(null, name);
        if (!(binder instanceof IBinder)) return null;
        return Class.forName(stub).getMethod("asInterface", IBinder.class).invoke(null, binder);
    }

    private static Method find(Object target, String name, Class<?>... types) {
        for (Method m : target.getClass().getMethods()) {
            if (name.equals(m.getName()) && java.util.Arrays.equals(m.getParameterTypes(), types)) return m;
        }
        return null;
    }
}
