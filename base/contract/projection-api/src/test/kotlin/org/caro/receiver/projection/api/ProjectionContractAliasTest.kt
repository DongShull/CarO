package org.caro.receiver.projection.api

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

/** 协议契约里的车型泄漏改成中性名后，旧名别名必须与新版完全同值，行为不变。 */
@Suppress("DEPRECATION")
class ProjectionContractAliasTest {

    @Test
    fun toggleGroupOldNameIsAliasOfVehicleGroup() {
        assertEquals(ProjectionToggleOption.GROUP_VEHICLE, ProjectionToggleOption.GROUP_BYD)
        // 两个分组互不相同：通用开关与车型联动开关仍能分开渲染。
        assertNotEquals(ProjectionToggleOption.GROUP_GENERAL, ProjectionToggleOption.GROUP_VEHICLE)
        val vehicle = ProjectionToggleOption("t", "标题", "摘要", group = ProjectionToggleOption.GROUP_VEHICLE)
        assertEquals(ProjectionToggleOption.GROUP_VEHICLE, vehicle.group)
    }

    @Test
    fun clusterSongOldNameReadsTheNeutralField() {
        val options = ProjectionSessionOptions(vehicleClusterSong = true)
        assertEquals(true, options.bydClusterSong)
        assertEquals(true, options.vehicleClusterSong)
        assertEquals(false, ProjectionSessionOptions().bydClusterSong)
    }

    @Test
    fun neutralFieldParticipatesInEqualityAndCopy() {
        val off = ProjectionSessionOptions()
        val on = ProjectionSessionOptions(vehicleClusterSong = true)
        assertNotEquals(off, on)
        assertNotEquals(off.hashCode(), on.hashCode())
        assertEquals(on, off.copy(vehicleClusterSong = true))
        assertEquals(off, on.copy(vehicleClusterSong = false))
    }
}
