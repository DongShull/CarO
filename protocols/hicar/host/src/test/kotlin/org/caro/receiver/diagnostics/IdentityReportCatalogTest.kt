package org.caro.receiver.diagnostics

import org.caro.receiver.platform.identity.CaroIdentityCode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class IdentityReportCatalogTest {
    private val shortId = "K7QX-3M9P"

    @Test
    fun footerIdentityLabelIsBrandSeparatorShortIdOnly() {
        val label = org.caro.receiver.identity.identityFooterLabel(shortId)
        assertEquals("CarO · $shortId", label)
        assertFalse(label.contains("设备编号"))
        assertFalse(label.contains("长 ID"))
        assertFalse(label.contains("0123456789abcdef0123456789abcdef"))
    }

    @Test
    fun reportDirectoryIsVehicleIdThenShortIdThenMonth() {
        assertEquals(
            "logs/vendor-dilink3/K7QX-3M9P/2026-12",
            IdentityReportCatalog.directoryPath("vendor-dilink3", shortId, "2026-12"),
        )
        assertEquals(
            "logs/vendor-dilink3/K7QX-3M9P/2026-12",
            IdentityReportCatalog.directoryPath("VENDOR DiLink3///", shortId, "2026-12"),
        )
        assertEquals(
            "logs/generic/K7QX-3M9P/2026-12",
            IdentityReportCatalog.directoryPath("///", shortId, "2026-12"),
        )
    }

    @Test
    fun reportFileNameFollowsVersionProtocolShortIdPattern() {
        val millis = 1_797_620_640_000L // 2026-12-25 05:04:00 UTC 附近，仅验证格式与字段
        val name = IdentityReportCatalog.fileName(millis, "0.3.106", "HiCar", shortId)
        assertTrue(
            Regex("^\\d{8}-\\d{6}_0\\.3\\.106_HiCar_K7QX-3M9P\\.log$").matches(name),
            name,
        )
        val withSuffix = IdentityReportCatalog.fileName(millis, "0.3.106", "HiCar", shortId, suffix = "auto_log_1")
        assertTrue(withSuffix.endsWith("_K7QX-3M9P_auto_log_1.log"), withSuffix)
    }

    @Test
    fun reportHeaderContainsAllRequiredFieldsAndNeverRawIds() {
        // 层级摘要直接取算法输出：层级择一后只有一层，不再是 v1 的「AndroidID+Widevine+主板/硬件/型号」。
        val layers = CaroIdentityCode.compute(
            CaroIdentityCode.Materials(androidId = "5f3e9a7c1b2d4e60", widevineId = "widevine-device-id"),
        ).layersSummary
        assertEquals("Widevine", layers)
        val header = IdentityReportCatalog.header(
            vehicleId = "vendor-dilink3",
            vehicleClass = "dilink/vendor/dilink4",
            shortId = shortId,
            longId = "0123456789abcdef0123456789abcdef",
            androidRelease = "13",
            sdkInt = 33,
            resolution = "1920x1080",
            appVersion = "0.3.106（3106，release）",
            protocol = "HiCar",
            reportedAt = "2026-12-25 05:44:00",
            layers = layers,
            degraded = false,
        )
        for (field in listOf(
            "短ID=$shortId",
            "长ID=0123456789abcdef0123456789abcdef",
            "车型标识：vendor-dilink3",
            "车型分类：dilink/vendor/dilink4",
            "身份原料层级：Widevine",
            "身份降级：否",
            "安卓版本：Android 13（API 33）",
            "分辨率：1920x1080",
            "CarO版本：0.3.106（3106，release）",
            "协议：HiCar",
            "上报时间：2026-12-25 05:44:00",
        )) {
            assertTrue(header.contains(field), "日志头缺少字段：$field\n$header")
        }
        assertFalse(header.contains("0123456789ABCDEF")) // 长 ID 为小写十六进制
        assertFalse(header.contains("主板/硬件/型号")) // Build 字段不再参与身份码，日志头里不该再出现这一层
        for (raw in listOf("5f3e9a7c1b2d4e60", "widevine-device-id")) {
            assertFalse(header.contains(raw), "日志头只带层级名，不该出现原料值")
        }
    }

    @Test
    fun degradedHeaderMarksDowngradeAndExtraSourceLines() {
        val header = IdentityReportCatalog.header(
            vehicleId = "generic",
            vehicleClass = "unknown/unknown/unknown",
            shortId = shortId,
            longId = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
            androidRelease = "10",
            sdkInt = 29,
            resolution = "1280x720",
            appVersion = "0.3.106",
            protocol = "unknown",
            reportedAt = "2026-12-25 05:44:00",
            layers = "随机降级",
            degraded = true,
            extraLines = listOf("上报来源：自动全量（文件=log.txt 偏移=0～10）"),
        )
        assertTrue(header.contains("身份降级：是（主标识原料全缺，使用随机降级 ID）"))
        assertTrue(header.contains("身份原料层级：随机降级"))
        assertTrue(header.contains("上报来源：自动全量"))
    }
}
