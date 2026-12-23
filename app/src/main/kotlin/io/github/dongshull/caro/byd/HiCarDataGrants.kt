package io.github.dongshull.caro.byd

import android.content.Context
import io.github.dongshull.caro.core.auth.TrustedPeer
import java.security.MessageDigest

/** 仅记忆实车确认过的 531 数据范围。文案、按钮顺序或范围变化均重新询问。 */
internal val FusionMessageItem.isPhoneDataRequest: Boolean
    get() = id == 1000 && type == 2 && status == 0 &&
        (rawKeys.isEmpty() || "Id" in rawKeys || "id" in rawKeys) &&
        appPackage == "com.huawei.hmos.hicar" && appName == "HUAWEI HiCar" &&
        title.isNullOrBlank() && optText.isNullOrBlank() &&
        mainText == "是否允许访问手机数据？" &&
        subText == "允许后，HUAWEI HiCar连接中的设备 (如仪表/中控屏) 可访问手机通话、位置信息、日程日历数据。" &&
        button1 == "允许" && button2 == "暂不" && button3 == "不再提醒"

internal class HiCarDataGrants(context: Context) {
    private val prefs = context.getSharedPreferences("hicar_phone_data_v1", Context.MODE_PRIVATE)

    fun has(peer: TrustedPeer?): Boolean = peer != null && prefs.getBoolean(peer.dataGrantKey(), false)

    fun rememberChoice(peer: TrustedPeer?, item: FusionMessageItem, index: Int, label: String): Boolean {
        if (peer == null || !item.isPhoneDataRequest || index != 1 || label != item.button1) return false
        if (!HiCarCapabilityRegistry.isPlugged(531)) return false
        prefs.edit().putBoolean(peer.dataGrantKey(), true).apply()
        return true
    }

    fun revoke(peer: TrustedPeer?) {
        val edit = prefs.edit()
        if (peer == null) edit.clear() else edit.remove(peer.dataGrantKey())
        edit.apply()
    }
}

// 不把手机地址、名称或认证标识明文写入设置或日志。
internal fun TrustedPeer.dataGrantKey(): String = MessageDigest.getInstance("SHA-256")
    .digest(serviceId.toByteArray() + publicKey + authId)
    .joinToString("") { "%02x".format(it) }
