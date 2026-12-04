package io.github.gcbond.openhc

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import io.github.gcbond.openhc.host.HotPatchModuleUi
import io.github.gcbond.openhc.host.HotPatchUiState
import io.github.gcbond.openhc.host.R
import io.github.gcbond.openhc.host.formatPatchVersion
import io.github.gcbond.openhc.hotpatch.HotPatchManager
import io.github.gcbond.openhc.net.HostNetworkKind
import io.github.gcbond.openhc.net.HostNetworkMonitor
import io.github.gcbond.openhc.settings.AppSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * 超轻主壳内置原生引导与热更下载中心（零 Jetpack Compose 依赖）：
 * 仅在首次安装未下载 `ui-v*.hcp` 核心界面包，或界面补丁连续异常被看门狗隔离救砖时呈现；
 * 支持按需勾选下载「核心界面包（ui）」「华为 HiCar（hicar）」「Apple CarPlay（carplay）」及未来新协议，
 * 下载验签落槽后一键重启即直达完整 CarO 旗舰车机界面。
 */
internal class ShellBootstrapView(
    context: Context,
    private val manager: HotPatchManager,
) : FrameLayout(context) {

    private val dark = AppSettings(context).resolveDark(context)
    private val dp = resources.displayMetrics.density
    private val selectedModules = LinkedHashSet<String>().apply {
        add("ui")
        add("hicar")
    }

    private var scope: CoroutineScope? = null
    private var collectJob: Job? = null

    private val bgColor = if (dark) Color.parseColor("#0D1017") else Color.parseColor("#F4F6FA")
    private val cardBg = if (dark) Color.parseColor("#161C27") else Color.parseColor("#FFFFFF")
    private val cardBorder = if (dark) Color.parseColor("#263144") else Color.parseColor("#DCE3EF")
    private val textPrimary = if (dark) Color.parseColor("#F3F6FC") else Color.parseColor("#111827")
    private val textMuted = if (dark) Color.parseColor("#9BA7BC") else Color.parseColor("#5B677A")
    private val accent = if (dark) Color.parseColor("#4B8DFF") else Color.parseColor("#1E6BFF")
    private val positive = if (dark) Color.parseColor("#34D399") else Color.parseColor("#059669")
    private val warnColor = if (dark) Color.parseColor("#FBBF24") else Color.parseColor("#B45309")

    private lateinit var netBadgeView: TextView
    private lateinit var statusLineView: TextView
    private lateinit var watchdogView: TextView
    private lateinit var modulesContainer: LinearLayout
    private lateinit var progressBar: ProgressBar
    private lateinit var progressLabel: TextView
    private lateinit var primaryBtn: Button
    private lateinit var refreshBtn: Button
    private lateinit var resetBtn: Button

    private var lastState: HotPatchUiState = manager.state.value

    init {
        setBackgroundColor(bgColor)
        buildLayout()
        render(lastState, HostNetworkMonitor.state.value)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        val s = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        scope = s
        if (manager.state.value.selfCheck == null) {
            manager.refreshSelfCheck(force = false)
        }
        if (manager.state.value.modules.isEmpty() && !manager.state.value.checking && BuildConfig.INCLUDE_UPDATER) {
            manager.checkForPatches(silent = false)
        }
        collectJob = s.launch {
            launch {
                manager.state.collectLatest { st ->
                    lastState = st
                    render(st, HostNetworkMonitor.state.value)
                }
            }
            launch {
                HostNetworkMonitor.state.collectLatest { net ->
                    render(lastState, net)
                }
            }
        }
    }

    override fun onDetachedFromWindow() {
        collectJob?.cancel()
        scope?.cancel()
        scope = null
        super.onDetachedFromWindow()
    }

    private fun buildLayout() {
        val scroll = ScrollView(context).apply {
            isFillViewport = true
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        }
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(24), dp(28), dp(24), dp(28))
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
        }
        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                minOf(resources.displayMetrics.widthPixels - dp(48), dp(680)),
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }

        // 顶栏：透明符号 Logo + 标题 + 网络胶囊
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(18))
        }
        val logo = ImageView(context).apply {
            setImageResource(if (dark) R.drawable.ic_launcher_symbol_dark else R.drawable.ic_launcher_symbol)
            layoutParams = LinearLayout.LayoutParams(dp(52), dp(52)).apply { marginEnd = dp(14) }
        }
        val titleCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val title = TextView(context).apply {
            text = "CarO 模块化车机壳"
            textSize = 22f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(textPrimary)
        }
        val sub = TextView(context).apply {
            text = "壳版本 v${BuildConfig.VERSION_NAME}（${BuildConfig.VERSION_CODE}）· 全模块按需热更新，后续无需覆盖安装"
            textSize = 13f
            setTextColor(textMuted)
            setPadding(0, dp(3), 0, 0)
        }
        titleCol.addView(title)
        titleCol.addView(sub)

        netBadgeView = TextView(context).apply {
            textSize = 12f
            setTypeface(Typeface.DEFAULT_BOLD)
            setPadding(dp(12), dp(6), dp(12), dp(6))
            background = roundedBg(cardBg, cardBorder, 20)
        }
        header.addView(logo)
        header.addView(titleCol)
        header.addView(netBadgeView)
        content.addView(header)

        // 看门狗告警横幅（默认隐藏）
        watchdogView = TextView(context).apply {
            visibility = View.GONE
            textSize = 13f
            setTextColor(warnColor)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = roundedBg(
                if (dark) Color.parseColor("#2A2112") else Color.parseColor("#FEF3C7"),
                warnColor,
                14,
            )
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(12) }
        }
        content.addView(watchdogView)

        // 主卡片：按需勾选模块 + 状态与进度
        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(18))
            background = roundedBg(cardBg, cardBorder, 18)
        }
        val cardTitle = TextView(context).apply {
            text = "选择要安装的模块（安装后均可独立热更新）"
            textSize = 16f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(textPrimary)
        }
        card.addView(cardTitle)

        statusLineView = TextView(context).apply {
            textSize = 13f
            setTextColor(textMuted)
            setPadding(0, dp(6), 0, dp(12))
        }
        card.addView(statusLineView)

        modulesContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        card.addView(modulesContainer)

        progressBar = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(8),
            ).apply { topMargin = dp(14) }
        }
        card.addView(progressBar)

        progressLabel = TextView(context).apply {
            visibility = View.GONE
            textSize = 12f
            setTextColor(accent)
            setPadding(0, dp(6), 0, 0)
        }
        card.addView(progressLabel)

        val btnRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(18), 0, 0)
        }
        primaryBtn = Button(context).apply {
            isAllCaps = false
            textSize = 14f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(Color.WHITE)
            setPadding(dp(20), dp(10), dp(20), dp(10))
            background = roundedBg(accent, accent, 24)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = dp(10) }
            setOnClickListener { onPrimaryClicked() }
        }
        refreshBtn = Button(context).apply {
            text = "刷新模块清单"
            isAllCaps = false
            textSize = 13f
            setTextColor(textPrimary)
            setPadding(dp(16), dp(10), dp(16), dp(10))
            background = roundedBg(cardBg, cardBorder, 24)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = dp(10) }
            setOnClickListener { manager.checkForPatches(silent = false) }
        }
        resetBtn = Button(context).apply {
            text = "应急重置"
            isAllCaps = false
            textSize = 13f
            setTextColor(textMuted)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = roundedBg(cardBg, cardBorder, 24)
            setOnClickListener { manager.emergencyResetAll() }
        }
        btnRow.addView(primaryBtn)
        btnRow.addView(refreshBtn)
        btnRow.addView(resetBtn)
        card.addView(btnRow)

        content.addView(card)
        root.addView(content)
        scroll.addView(root)
        addView(scroll)
    }

    private fun onPrimaryClicked() {
        val st = lastState
        if (st.pendingColdRestart) {
            manager.restartAppNow(context)
            return
        }
        val availableIds = st.modules.filter { it.canUpdate }.map { it.module }.toSet()
        val chosen = selectedModules.filter { it in availableIds }
        when {
            chosen.isNotEmpty() -> manager.installModules(chosen)
            st.updatableCount > 0 -> manager.installAllUpdatable()
            else -> manager.checkForPatches(silent = false)
        }
    }

    private fun render(st: HotPatchUiState, net: HostNetworkKind) {
        netBadgeView.text = if (net.isConnected) "● 网络在线" else "○ 未联网"
        netBadgeView.setTextColor(if (net.isConnected) positive else warnColor)

        if (!st.watchdogNote.isNullOrBlank()) {
            watchdogView.visibility = View.VISIBLE
            watchdogView.text = "安全看门狗提示：${st.watchdogNote}"
        } else {
            watchdogView.visibility = View.GONE
        }

        val selfInfo = st.selfCheck?.let {
            val mb = it.freeSpaceBytes / (1024 * 1024)
            "环境自检：${if (it.canRunHotPatch) "通过" else "受限"} · 可用 ${mb}MB · 信任公钥 ${it.trustedKeyCount} 把"
        } ?: "正在检查车机存储与验签环境…"
        statusLineView.text = st.notice?.takeIf { it.isNotBlank() }?.let { "$it\n$selfInfo" } ?: selfInfo
        statusLineView.setTextColor(if (st.noticeWarn) warnColor else textMuted)

        rebuildModuleRows(st)

        val downloading = st.downloadingModule != null
        if (downloading) {
            progressBar.visibility = View.VISIBLE
            progressBar.progress = st.downloadPercent
            progressLabel.visibility = View.VISIBLE
            progressLabel.text = "正在下载并校验 ${moduleTitle(st.downloadingModule!!)}：${st.downloadPercent}%"
        } else {
            progressBar.visibility = View.GONE
            progressLabel.visibility = View.GONE
        }

        primaryBtn.isEnabled = !downloading && !st.checking
        refreshBtn.isEnabled = !downloading && !st.checking && BuildConfig.INCLUDE_UPDATER
        resetBtn.isEnabled = !downloading
        primaryBtn.text = when {
            downloading -> "正在下载 ${st.downloadPercent}%…"
            st.pendingColdRestart -> "立即重启进入 CarO"
            st.checking -> "正在拉取清单…"
            st.updatableCount > 0 -> "下载并启用所选模块"
            else -> "检查并拉取在线模块"
        }
        primaryBtn.background = roundedBg(
            if (st.pendingColdRestart) positive else accent,
            if (st.pendingColdRestart) positive else accent,
            24,
        )
    }

    private fun rebuildModuleRows(st: HotPatchUiState) {
        modulesContainer.removeAllViews()
        val items: List<HotPatchModuleUi> = if (st.modules.isNotEmpty()) {
            st.modules
        } else {
            listOf(
                placeholder("ui", "拉取清单后即可下载核心界面包"),
                placeholder("hicar", "拉取清单后可按需下载华为 HiCar 协议"),
                placeholder("carplay", "拉取清单后可按需下载 Apple CarPlay 协议"),
            )
        }
        for (mod in items) {
            val isUi = mod.module.equals("ui", ignoreCase = true)
            if (isUi) selectedModules.add(mod.module)
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), dp(10), dp(12), dp(10))
                background = roundedBg(
                    if (dark) Color.parseColor("#1D2534") else Color.parseColor("#F8FAFD"),
                    cardBorder,
                    12,
                )
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(8) }
            }
            val cb = CheckBox(context).apply {
                isChecked = mod.module in selectedModules || mod.activeVersion > 0 || mod.pendingVersion != null
                isEnabled = !isUi && st.downloadingModule == null
                setOnCheckedChangeListener { _, checked ->
                    if (checked) selectedModules.add(mod.module) else selectedModules.remove(mod.module)
                }
            }
            val textCol = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(8), 0, 0, 0)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val name = TextView(context).apply {
                val verTag = mod.remoteVersion?.let { " · ${formatPatchVersion(it)}" }.orEmpty()
                text = moduleTitle(mod.module) + (if (isUi) "（必选）" else "（按需）") + verTag
                textSize = 14f
                setTypeface(Typeface.DEFAULT_BOLD)
                setTextColor(textPrimary)
            }
            val desc = TextView(context).apply {
                text = mod.statusText
                textSize = 12f
                setTextColor(textMuted)
                setPadding(0, dp(2), 0, 0)
            }
            textCol.addView(name)
            textCol.addView(desc)
            row.addView(cb)
            row.addView(textCol)
            modulesContainer.addView(row)
        }
    }

    private fun placeholder(id: String, status: String) = HotPatchModuleUi(
        module = id,
        activeSlotLabel = "未安装",
        activeVersion = 0,
        backupVersion = null,
        pendingVersion = null,
        remoteVersion = null,
        remoteSummary = "",
        statusText = status,
        canUpdate = false,
        canRollback = false,
        disabledByRemote = false,
        requiresShellUpgrade = false,
        loaded = false,
    )

    private fun moduleTitle(id: String): String = when (id.lowercase()) {
        "ui" -> "CarO 核心界面与交互包"
        "hicar" -> "华为 HiCar 协议模块"
        "carplay" -> "Apple CarPlay 协议模块"
        "carlink" -> "ICCOA CarLink 协议模块"
        else -> "扩展模块（$id）"
    }

    private fun roundedBg(fill: Int, stroke: Int, radiusDp: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(fill)
            setStroke(dp(1).coerceAtLeast(1), stroke)
        }

    private fun dp(value: Int): Int = (value * dp + 0.5f).toInt()
}
