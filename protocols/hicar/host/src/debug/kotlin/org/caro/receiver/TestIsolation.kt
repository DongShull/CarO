package org.caro.receiver

import org.caro.receiver.protocol.hicar.host.BuildConfig

import android.os.Handler
import android.os.Looper
import android.os.Process
import android.widget.Toast
import org.caro.receiver.platform.log.Log
import org.caro.receiver.wifi.AdbSwitchResult
import org.caro.receiver.wifi.LocalAdbChannel
import org.caro.receiver.vehicle.api.AdbChannelResult
import java.util.concurrent.Executors

/** Only a package enabled before the test may be restored by this process. */
internal object TestIsolation {
    private val PACKAGE = BuildConfig.APPLICATION_ID.removeSuffix(".debug").removeSuffix(".beta")
    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val pid = Process.myPid()
    private val user = Process.myUid() / 100000
    private val marker = "/data/local/tmp/caro-debug-$user.owner"
    @Volatile private var wanted = false

    fun start(app: CaroApp) {
        if (!BuildConfig.DEBUG || wanted || app.packageName == PACKAGE) return
        wanted = true
        notify(app, "测试版需开启本机 ADB 5555，请允许本次调试，勿勾选始终允许。退出后恢复正式版。")
        worker.execute { change(app, true) }
    }

    fun stop(app: CaroApp) {
        if (!wanted) return
        wanted = false
        worker.execute { change(app, false) }
    }

    private fun change(app: CaroApp, entering: Boolean) {
        val result = runCatching {
            val outcome = LocalAdbChannel.shared(app).run(ask = entering) { adb ->
                if (entering && !wanted) return@run AdbSwitchResult.DONE
                val output = adb.shell(if (entering) acquire() else restore()).trim()
                Log.i("CarO-Test", "进入=$entering $output")
                if (output.endsWith("OK")) AdbSwitchResult.DONE else AdbSwitchResult.FAILED
            }
            when (outcome) {
                is AdbChannelResult.Ok -> outcome.value
                AdbChannelResult.AdbOff -> AdbSwitchResult.ADB_OFF
                AdbChannelResult.NotApproved -> AdbSwitchResult.NOT_APPROVED
                AdbChannelResult.TlsOnly -> AdbSwitchResult.TLS_ONLY
                is AdbChannelResult.Failed -> AdbSwitchResult.FAILED
            }
        }.getOrNull()
        if (result != AdbSwitchResult.DONE) {
            if (entering) wanted = false
            notify(app, if (entering) "正式版隔离未确认 ($result)，请检查本机 ADB 授权并重新打开测试版"
                else "恢复未确认，请在系统应用设置启用 CarO 正式版")
        }
    }

    private fun notify(app: CaroApp, message: String) {
        Log.i("CarO-Test", message)
        main.post { Toast.makeText(app, message, Toast.LENGTH_LONG).show() }
    }

    // The detached shell also restores after a crash. A subsequent launch takes over a stale lease.
    private fun acquire() = """
        if [ ! -f $marker ]; then
          pm list packages -e --user $user $PACKAGE | grep -Fxq package:$PACKAGE || { echo "absent or disabled OK"; exit; }
        fi
        echo $pid > $marker || exit 1
        nohup setsid sh -c 'while [ -d /proc/$pid ] && [ "$(cat $marker)" = "$pid" ]; do sleep 2; done; ${restore()}' </dev/null >/dev/null 2>&1 &
        pm disable-user --user $user $PACKAGE
        am force-stop --user $user $PACKAGE
        pm list packages -d --user $user $PACKAGE | grep -Fxq package:$PACKAGE && echo OK
    """.trimIndent()

    private fun restore() = """
        if [ "$(cat $marker 2>/dev/null)" = "$pid" ]; then
          pm enable --user $user $PACKAGE
          pm list packages -e --user $user $PACKAGE | grep -Fxq package:$PACKAGE || exit 1
          rm -f $marker
        fi
        echo OK
    """.trimIndent()
}
