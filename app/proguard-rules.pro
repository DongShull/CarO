# =============================================================================
# CarO 超轻主壳 R8 裁剪与热更契约保护规则
#
# 目标：
# 1. 主壳 APK 保持极小体积：彻底剔除 Compose UI 字节码、HiCar 协议引擎、CarPlay 引擎、jmdns 与 ZXing；
# 2. 保护全部「主壳 → 热更补丁（ui / hicar / carplay / 未来 carlink）」跨 ClassLoader 契约与资源 ID，
#    并配合 CI 的 verify_patch_dex_compat.py 对主壳 classes.dex 做零缺失类/方法/字段数学级校验。
# =============================================================================
-dontobfuscate
-keepattributes SourceFile,LineNumberTable,*Annotation*,Signature,InnerClasses,EnclosingMethod

# 经车机本机网络 ADB（app_process）从命令行按类名反射启动的两个入口类。
-keep class io.github.gcbond.openhc.wifi.HotspotSwitchMain {
    public static void main(java.lang.String[]);
}
-keep class io.github.gcbond.openhc.wifi.ScanSwitchMain {
    public static void main(java.lang.String[]);
}

# BouncyCastle 仅用到轻量级 RFC7748/RFC8032/ChaCha20/HKDF/ASN1，忽略其可选 JCA/LDAP/OSGi 引用告警。
-dontwarn org.bouncycastle.**
-dontwarn androidx.compose.**

# 保留热更入口契约与 ServiceLoader 扩展接口。
-keep class * implements io.github.gcbond.openhc.projection.api.ProjectionExtensionProvider {
    public <init>();
}
-keep class * implements io.github.gcbond.openhc.host.HiCarRuntimeProvider {
    public <init>();
}
-keep class * implements io.github.gcbond.openhc.host.CarOUiProvider {
    public <init>();
}

# 1) 保留宿主共享契约、平台硬件适配层、设置、诊断、热更内核与公共资源 ID（供 ui / hicar / carplay / carlink 补丁调用）。
-keep class io.github.gcbond.openhc.host.** { *; }
-keep class io.github.gcbond.openhc.projection.api.** { *; }
-keep class io.github.gcbond.openhc.platform.** { *; }
-keep class io.github.gcbond.openhc.core.common.** { *; }
-keep class io.github.gcbond.openhc.core.hotpatch.** { *; }
-keep class io.github.gcbond.openhc.settings.** { *; }
-keep class io.github.gcbond.openhc.diagnostics.** { *; }
-keep class io.github.gcbond.openhc.net.** { *; }
-keep class io.github.gcbond.openhc.identity.** { *; }
-keep class io.github.gcbond.openhc.wifi.** { *; }
-keep class io.github.gcbond.openhc.startup.** { *; }
-keep class io.github.gcbond.openhc.connection.** { *; }
-keep class io.github.gcbond.openhc.wireless.** { *; }
-keep class io.github.gcbond.openhc.audio.** { *; }
-keep class io.github.gcbond.openhc.projection.** { *; }
-keep class io.github.gcbond.openhc.ui.LauncherIconController { *; }
-keep class io.github.gcbond.openhc.AppIntents { *; }
-keep class io.github.gcbond.openhc.IdentityLoader { *; }
-keep class io.github.gcbond.openhc.IdentityLoader$** { *; }
-keep class io.github.gcbond.openhc.SystemIntents { *; }
-keep class io.github.gcbond.openhc.UiVisibility { *; }
-keep class io.github.gcbond.openhc.UiVisibility$** { *; }

# 2) 仅为 ui.hcp（内置裁剪后 Compose 运行时）保留主壳 resources.arsc 对应的 R$id / R$string 常量表及 JNI 路径原生桥。
#    注意：绝不保留 androidx.compose.* 的任何业务/绘制/Material3 字节码！
-keep class androidx.compose.**.R { *; }
-keep class androidx.compose.**.R$* { *; }
-keep class androidx.customview.poolingcontainer.R { *; }
-keep class androidx.customview.poolingcontainer.R$* { *; }
-keep class androidx.graphics.path.** { *; }

# 3) 保留与 MainActivity / ComposeView 共享对象身份的 AndroidX 基础生命周期与视图桥接层（排除车机无用子包）。
-keep class !androidx.activity.compose.**, androidx.activity.** { *; }
-keep class androidx.lifecycle.** { *; }
-keep class androidx.savedstate.** { *; }
-keep class androidx.collection.** { *; }
-keep class !androidx.core.location.**, !androidx.core.telephony.**, !androidx.core.database.**, !androidx.core.print.**, !androidx.core.hardware.fingerprint.**, !androidx.core.app.NotificationCompat$CarExtender**, !androidx.core.app.NotificationCompat$WearableExtender**, !androidx.core.app.ShareCompat**, androidx.core.** { *; }
-keep class androidx.emoji2.text.EmojiCompat { *; }
-keep class androidx.emoji2.text.EmojiCompat$* { *; }
-keep class androidx.arch.core.** { *; }

# 4) 保留跨壳与三套补丁共享的 Kotlin 标准库与协程/JSON 运行时（排除调试/NIO 等无用子包）。
-keep class !kotlin.io.path.**, !kotlin.streams.**, !kotlin.uuid.**, kotlin.** { *; }
-keep class !kotlinx.coroutines.debug.**, !kotlinx.coroutines.selects.**, kotlinx.coroutines.** { *; }
-keep class kotlinx.serialization.json.** { *; }

# 5) 保留 CarPlay / HiCar / Ed25519 热更验签共同复用的轻量级 BouncyCastle 密码学类及其完整父类/接口继承链。
-keep class org.bouncycastle.asn1.ASN1Encodable { *; }
-keep class org.bouncycastle.asn1.ASN1Object { *; }
-keep class org.bouncycastle.asn1.ASN1Primitive { *; }
-keep class org.bouncycastle.asn1.ASN1Integer { *; }
-keep class org.bouncycastle.asn1.ASN1Sequence { *; }
-keep class org.bouncycastle.asn1.DERSequence { *; }
-keep class org.bouncycastle.asn1.ASN1EncodableVector { *; }
-keep class org.bouncycastle.asn1.ASN1OctetString { *; }
-keep class org.bouncycastle.asn1.DEROctetString { *; }
-keep class org.bouncycastle.asn1.ASN1BitString { *; }
-keep class org.bouncycastle.asn1.DERBitString { *; }
-keep class org.bouncycastle.asn1.ASN1ObjectIdentifier { *; }
-keep class org.bouncycastle.asn1.ASN1TaggedObject { *; }
-keep class org.bouncycastle.asn1.ASN1Set { *; }
-keep class org.bouncycastle.crypto.CipherParameters { *; }
-keep class org.bouncycastle.crypto.Digest { *; }
-keep class org.bouncycastle.crypto.ExtendedDigest { *; }
-keep class org.bouncycastle.crypto.Signer { *; }
-keep class org.bouncycastle.crypto.DerivationFunction { *; }
-keep class org.bouncycastle.crypto.DerivationParameters { *; }
-keep class org.bouncycastle.crypto.StreamCipher { *; }
-keep class org.bouncycastle.crypto.modes.AEADCipher { *; }
-keep class org.bouncycastle.crypto.modes.AEADBlockCipher { *; }
-keep class org.bouncycastle.crypto.modes.ChaCha20Poly1305 { *; }
-keep class org.bouncycastle.crypto.digests.GeneralDigest { *; }
-keep class org.bouncycastle.crypto.digests.LongDigest { *; }
-keep class org.bouncycastle.crypto.digests.SHA256Digest { *; }
-keep class org.bouncycastle.crypto.digests.SHA512Digest { *; }
-keep class org.bouncycastle.crypto.generators.HKDFBytesGenerator { *; }
-keep class org.bouncycastle.crypto.params.AsymmetricKeyParameter { *; }
-keep class org.bouncycastle.crypto.params.AEADParameters { *; }
-keep class org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters { *; }
-keep class org.bouncycastle.crypto.params.Ed25519PublicKeyParameters { *; }
-keep class org.bouncycastle.crypto.params.HKDFParameters { *; }
-keep class org.bouncycastle.crypto.params.KeyParameter { *; }
-keep class org.bouncycastle.crypto.params.ParametersWithIV { *; }
-keep class org.bouncycastle.crypto.params.ParametersWithRandom { *; }
-keep class org.bouncycastle.crypto.params.X25519PrivateKeyParameters { *; }
-keep class org.bouncycastle.crypto.params.X25519PublicKeyParameters { *; }
-keep class org.bouncycastle.crypto.signers.Ed25519Signer { *; }
-keep class org.bouncycastle.util.Memoable { *; }
-keep class org.bouncycastle.util.Encodable { *; }
-keep class org.bouncycastle.math.ec.rfc7748.** { *; }
-keep class org.bouncycastle.math.ec.rfc8032.** { *; }
