package io.github.dongshull.caro.byd;

/**
 * 比亚迪原生来电浮窗（com.byd.bluetoothcall）的包级悬浮窗权限租约状态机：
 * - 仅修改单个包（非 UID 级）的 SYSTEM_ALERT_WINDOW 模式为 MODE_IGNORED；
 * - 宿主需每 2 秒发送递增序号的 PING 心跳，超时 10 秒未收到心跳（如进程闪退/强杀）自动恢复原始值；
 * - 若外部已更改该模式则立即让出，绝不覆盖用户手动设置。
 */
public final class BydCallPopupLease {
    public interface Ops {
        int query() throws Exception;
        void set(int mode) throws Exception;
    }

    public interface Clock {
        long nowMillis();
    }

    public interface Reporter {
        void report(String status);
    }

    private final Ops ops;
    private final Clock clock;
    private final Reporter reporter;
    private final long createdAt;
    private Integer original;
    private Integer current;

    private int readMode() throws Exception {
        current = ops.query();
        return current;
    }

    synchronized String modes() {
        return "original=" + original + " current=" + current;
    }
    private boolean started, owned, stopping, done;
    private long sequence, heartbeatAt, queryAt, retryAt;
    private int restoreAttempts;

    public BydCallPopupLease(Ops ops, Clock clock, Reporter reporter) {
        this.ops = ops;
        this.clock = clock;
        this.reporter = reporter;
        this.createdAt = clock.nowMillis();
    }

    public synchronized void accept(String line) {
        tick();
        if (done) return;
        if (line == null || !line.matches("[1-9][0-9]{0,14} (START|PING|STOP)")) {
            stop();
            return;
        }
        String[] parts = line.split(" ");
        long incoming = Long.parseLong(parts[0]);
        if ("STOP".equals(parts[1])) {
            sequence = Math.max(sequence, incoming);
            stop();
            return;
        }
        if (incoming <= sequence) return; // 未变化的文件内容不视为新心跳。
        sequence = incoming;
        if ("START".equals(parts[1]) && incoming == 1 && !started) {
            start();
        } else if ("PING".equals(parts[1]) && owned && !stopping) {
            heartbeatAt = clock.nowMillis();
            reporter.report("HIDDEN");
        } else {
            stop();
        }
    }

    private void start() {
        started = true;
        try {
            original = readMode();
            if (original < 0 || original > 4) throw new IllegalStateException();
        } catch (Exception error) {
            done = true;
            reporter.report("ERROR QUERY_FAILED");
            return;
        }
        if (original == 1) {
            done = true;
            reporter.report("ALREADY_HIDDEN");
            return;
        }
        owned = true;
        try {
            ops.set(1); // AppOpsManager.MODE_IGNORED，仅包级生效。
            if (readMode() != 1) throw new IllegalStateException();
            heartbeatAt = queryAt = clock.nowMillis();
            reporter.report("HIDDEN");
        } catch (Exception error) {
            stop();
        }
    }

    public synchronized void tick() {
        if (done) return;
        long now = clock.nowMillis();
        if (stopping) {
            if (now >= retryAt) restore();
        } else if (!started && now - createdAt >= 10_000L) {
            stop();
        } else if (owned) {
            if (now - heartbeatAt >= 10_000L) {
                stop();
            } else if (now - queryAt >= 2_000L) {
                queryAt = now;
                try {
                    if (readMode() != 1) finish("EXTERNAL_CHANGE");
                } catch (Exception error) {
                    stop();
                }
            }
        }
    }

    public synchronized void stop() {
        if (done || stopping) return;
        if (!owned) {
            finish("CANCELLED");
            return;
        }
        stopping = true;
        restore();
    }

    private void restore() {
        restoreAttempts++;
        try {
            if (readMode() != 1) {
                finish("EXTERNAL_CHANGE");
                return;
            }
            ops.set(original);
            if (readMode() != original) throw new IllegalStateException();
            finish("RESTORED");
        } catch (Exception error) {
            if (restoreAttempts >= 4) {
                finish("ERROR RESTORE_FAILED");
            } else {
                retryAt = clock.nowMillis() + (1L << (restoreAttempts - 1)) * 1_000L;
            }
        }
    }

    private void finish(String status) {
        owned = false;
        done = true;
        reporter.report(status);
    }

    public synchronized boolean finished() {
        return done;
    }

    public synchronized long sequence() {
        return sequence;
    }
}
