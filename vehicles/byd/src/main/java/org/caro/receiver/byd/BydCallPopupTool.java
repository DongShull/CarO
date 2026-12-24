package org.caro.receiver.byd;

import android.annotation.SuppressLint;
import android.annotation.TargetApi;
import android.app.AppOpsManager;
import android.content.Context;
import android.os.Build;
import android.os.Looper;
import android.os.SystemClock;
import android.system.Os;
import android.system.OsConstants;
import java.io.File;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * 经本机网络 ADB（uid=2000 shell 身份）脱离运行的独立小程序：
 * 只操作固定包 com.byd.bluetoothcall 的 SYSTEM_ALERT_WINDOW，并由 10 秒心跳租约兜底自动还原。
 */
public final class BydCallPopupTool {
    public static final String DIRECTORY = "/data/local/tmp/caro-call-popup";
    public static final String PACKAGE = "com.byd.bluetoothcall";

    private final String base;
    private BydCallPopupLease lease;
    private String lastStatus = "READY";

    private BydCallPopupTool(String token) {
        this.base = DIRECTORY + "/" + token;
    }

    public static void main(String[] args) {
        if (args.length != 1 || !args[0].matches("[a-f0-9]{32}") ||
                (android.os.Process.myUid() != 2000 && android.os.Process.myUid() != 0) || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return;
        }
        BydCallPopupTool tool = new BydCallPopupTool(args[0]);
        try {
            Os.umask(0077);
            if (!new File(DIRECTORY).exists()) Os.mkdir(DIRECTORY, 0700);
            if (Os.lstat(DIRECTORY).st_uid != 2000 || !OsConstants.S_ISDIR(Os.lstat(DIRECTORY).st_mode) ||
                    (Os.lstat(DIRECTORY).st_mode & 0077) != 0) {
                throw new IOException();
            }
            FileDescriptor fd = Os.open(
                    DIRECTORY + "/active.lock",
                    OsConstants.O_CREAT | OsConstants.O_RDWR | OsConstants.O_NOFOLLOW | OsConstants.O_CLOEXEC,
                    0600);
            try (FileOutputStream file = new FileOutputStream(fd)) {
                if (Os.fstat(fd).st_uid != 2000 || !OsConstants.S_ISREG(Os.fstat(fd).st_mode)) {
                    throw new IOException();
                }
                try (FileLock lock = file.getChannel().tryLock()) {
                    if (lock == null) {
                        tool.report("ERROR BUSY");
                    } else {
                        tool.run();
                    }
                }
            }
        } catch (Exception | LinkageError error) {
            if (!"RESTORED".equals(tool.lastStatus) && !"ERROR RESTORE_FAILED".equals(tool.lastStatus)) {
                try {
                    tool.report("ERROR HELPER_FAILED");
                } catch (Exception ignored) {
                }
            }
        }
        System.exit(0);
    }

    @TargetApi(Build.VERSION_CODES.Q)
    private void report(String status) {
        lastStatus = status;
        String line = (lease == null ? 0 : lease.sequence()) + " " + status + (lease == null || "READY".equals(status) ? "" : "|" + lease.modes()) + "\n";
        try {
            FileDescriptor fd = Os.open(
                    base + ".status.tmp",
                    OsConstants.O_CREAT | OsConstants.O_TRUNC | OsConstants.O_WRONLY | OsConstants.O_NOFOLLOW | OsConstants.O_CLOEXEC,
                    0600);
            try (FileOutputStream out = new FileOutputStream(fd)) {
                out.write(line.getBytes(StandardCharsets.US_ASCII));
            }
            Os.rename(base + ".status.tmp", base + ".status");
        } catch (Exception error) {
            throw new IllegalStateException("STATUS_WRITE_FAILED", error);
        }
    }

    @TargetApi(Build.VERSION_CODES.Q)
    @SuppressLint("PrivateApi")
    private void run() throws Exception {
        Looper.prepareMainLooper();
        Class<?> activityThread = Class.forName("android.app.ActivityThread");
        Object thread = activityThread.getMethod("systemMain").invoke(null);
        Context system = (Context) activityThread.getMethod("getSystemContext").invoke(thread);
        Context shell = system.createPackageContext("com.android.shell", 0);
        lease = new BydCallPopupLease(new PackageOps(shell), SystemClock::elapsedRealtime, this::report, new OriginalStoreFile());
        Runnable restore = () -> {
            lease.stop();
            long deadline = SystemClock.elapsedRealtime() + 10_000L;
            while (!lease.finished() && SystemClock.elapsedRealtime() < deadline) {
                SystemClock.sleep(100L);
                lease.tick();
            }
        };
        Thread hook = new Thread(restore, "caro-call-popup-restore");
        Runtime.getRuntime().addShutdownHook(hook);
        try {
            report("READY");
            while (!lease.finished()) {
                lease.tick();
                File command = new File(base + ".control");
                if (!lease.finished() && command.exists()) {
                    if (Os.lstat(command.getPath()).st_uid != 2000 ||
                            !OsConstants.S_ISREG(Os.lstat(command.getPath()).st_mode)) {
                        throw new IOException();
                    }
                    FileDescriptor fd = Os.open(
                            command.getPath(),
                            OsConstants.O_RDONLY | OsConstants.O_NOFOLLOW | OsConstants.O_CLOEXEC,
                            0);
                    try (FileInputStream in = new FileInputStream(fd)) {
                        StringBuilder line = new StringBuilder();
                        int c;
                        while ((c = in.read()) != -1 && c != '\n' && line.length() <= 128) {
                            line.append((char) c);
                        }
                        if (line.length() > 128 || c != '\n' || in.read() != -1) {
                            throw new IOException();
                        }
                        lease.accept(line.toString());
                    }
                }
                if (!lease.finished()) SystemClock.sleep(250L);
            }
        } finally {
            restore.run();
            Runtime.getRuntime().removeShutdownHook(hook);
        }
    }

    /** 只读包级原始 AppOp 模式；无条目按 MODE_DEFAULT 处理，绝不推断为 ALLOWED。 */
    @SuppressLint("PrivateApi")
    private static final class PackageOps implements BydCallPopupLease.Ops {
        private final AppOpsManager manager;
        private final int uid;
        private final int op;
        private final Method getOps;
        private final Method setMode;

        PackageOps(Context shell) throws Exception {
            uid = shell.getPackageManager().getApplicationInfo(PACKAGE, 0).uid;
            manager = shell.getSystemService(AppOpsManager.class);
            if (manager == null) throw new IOException();
            op = AppOpsManager.class.getField("OP_SYSTEM_ALERT_WINDOW").getInt(null);
            getOps = AppOpsManager.class.getMethod("getOpsForPackage", int.class, String.class, int[].class);
            setMode = AppOpsManager.class.getMethod("setMode", int.class, int.class, String.class, int.class);
        }

        @Override
        public int query() throws Exception {
            List<?> packages = (List<?>) getOps.invoke(manager, uid, PACKAGE, new int[]{op});
            if (packages != null) {
                for (Object entry : packages) {
                    List<?> ops = (List<?>) entry.getClass().getMethod("getOps").invoke(entry);
                    for (Object item : ops) {
                        if ((Integer) item.getClass().getMethod("getOp").invoke(item) == op) {
                            return (Integer) item.getClass().getMethod("getMode").invoke(item);
                        }
                    }
                }
            }
            return AppOpsManager.MODE_DEFAULT;
        }

        @Override
        public void set(int mode) throws Exception {
            setMode.invoke(manager, op, uid, PACKAGE, mode);
        }
    }

    /**
     * 原始模式账本（DIRECTORY/original.mode，uid 2000、0600、无符号链接）：
     * 接管前写入、成功还原后销毁；助手被 SIGKILL 后账本仍在，下个租约据此识别并还原遗留的 MODE_IGNORED。
     * 读写任何异常都不向上传播（read 返回 null、clear 吞掉），账本故障只退化为「遗留不可识别」，不影响租约主链路。
     */
    private static final class OriginalStoreFile implements BydCallPopupLease.OriginalStore {
        private static final String PATH = DIRECTORY + "/original.mode";

        @Override
        public Integer read() {
            try {
                FileDescriptor fd = Os.open(
                        PATH,
                        OsConstants.O_RDONLY | OsConstants.O_NOFOLLOW | OsConstants.O_CLOEXEC,
                        0);
                try (FileInputStream in = new FileInputStream(fd)) {
                    if (Os.fstat(fd).st_uid != 2000 || !OsConstants.S_ISREG(Os.fstat(fd).st_mode)) {
                        return null;
                    }
                    byte[] buf = new byte[8];
                    int n = in.read(buf);
                    if (n <= 0) return null;
                    String text = new String(buf, 0, n, StandardCharsets.US_ASCII).trim();
                    if (!text.matches("[0-4]")) return null;
                    return Integer.valueOf(text);
                }
            } catch (Exception error) {
                return null;
            }
        }

        @Override
        public void write(int value) throws Exception {
            FileDescriptor fd = Os.open(
                    PATH,
                    OsConstants.O_CREAT | OsConstants.O_TRUNC | OsConstants.O_WRONLY | OsConstants.O_NOFOLLOW | OsConstants.O_CLOEXEC,
                    0600);
            try (FileOutputStream out = new FileOutputStream(fd)) {
                out.write(String.valueOf(value).getBytes(StandardCharsets.US_ASCII));
            }
        }

        @Override
        public void clear() {
            try {
                // android.system.Os 没有 unlink：目录是本 uid 的 0700 私有目录，File.delete 即 unlink(2)，
                // 文件本就不存在时返回 false，无需处理。
                new File(PATH).delete();
            } catch (Exception error) {
                // 不存在即已清，忽略。
            }
        }
    }
}
