package org.caro.receiver.byd;

/**
 * 比亚迪原生来电浮窗（com.byd.bluetoothcall）的包级悬浮窗权限租约状态机：
 * - 仅修改单个包（非 UID 级）的 SYSTEM_ALERT_WINDOW 模式为 MODE_IGNORED；
 * - 宿主需每 2 秒发送递增序号的 PING 心跳，超时 10 秒未收到心跳（如进程闪退/强杀）自动恢复原始值；
 * - 若外部已更改该模式则立即让出，绝不覆盖用户手动设置；
 * - 原始模式在接管前先写进 [OriginalStore] 账本（先记账再改模式）：助手进程被 SIGKILL 无机会还原时，
 *   模式会遗留在 MODE_IGNORED 且 appops 跨重启持久——下个租约 START 时发现「当前=1、账本≠1」即判定
 *   为遗留，先按账本还原再重新接管；没有账本记录的 1 才视为用户手动设置（ALREADY_HIDDEN，不动）。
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

    /** 原始模式账本（由宿主落到助手可读写、跨重启持久的存储）；null 表示不记账，遗留场景退化为不可识别。 */
    public interface OriginalStore {
        /** 读取账本记录；无记录或内容不可信返回 null。 */
        Integer read() throws Exception;
        void write(int value) throws Exception;
        void clear() throws Exception;
    }

    private final Ops ops;
    private final Clock clock;
    private final Reporter reporter;
    private final OriginalStore originals;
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
        this(ops, clock, reporter, null);
    }

    public BydCallPopupLease(Ops ops, Clock clock, Reporter reporter, OriginalStore originals) {
        this.ops = ops;
        this.clock = clock;
        this.reporter = reporter;
        this.originals = originals;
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
            recoverLeftover();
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
            if (originals != null) originals.write(original); // 先记账再改模式：两步之间被杀，下个租约可按账还原。
            ops.set(1); // AppOpsManager.MODE_IGNORED，仅包级生效。
            if (readMode() != 1) throw new IllegalStateException();
            heartbeatAt = queryAt = clock.nowMillis();
            reporter.report("HIDDEN");
        } catch (Exception error) {
            stop();
        }
    }

    /**
     * 清理上一个被杀助手遗留的 MODE_IGNORED：账本有记录（≠1）且当前模式为 1 时，按账还原并清账。
     * 当前模式不是 1 说明记录已过时（被外部改走），仅清账不动模式。还原失败抛异常按 QUERY_FAILED 终止本租约。
     */
    private void recoverLeftover() throws Exception {
        if (originals == null) return;
        Integer recorded = originals.read();
        if (recorded == null || recorded < 0 || recorded > 4 || recorded == 1) return;
        if (readMode() != 1) {
            originals.clear();
            return;
        }
        ops.set(recorded);
        if (readMode() != recorded) throw new IllegalStateException("LEFTOVER_RESTORE_FAILED");
        originals.clear();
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
                    if (readMode() != 1) {
                        if (originals != null) originals.clear(); // 模式被外部改走，账本作废。
                        finish("EXTERNAL_CHANGE");
                    }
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
                if (originals != null) originals.clear();
                finish("EXTERNAL_CHANGE");
                return;
            }
            ops.set(original);
            if (readMode() != original) throw new IllegalStateException();
            if (originals != null) originals.clear(); // 还原完成，账本作废；还原失败时保留账本，下个租约仍可按账补救。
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
