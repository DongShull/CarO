package io.github.dongshull.caro.platform.usb

import android.hardware.usb.UsbDevice
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class UsbCompatTest {
    @Test
    fun ignoresMalformedDeviceExtra() {
        assertNull(UsbCompat.readBroadcastExtra<UsbDevice> { "伪造的 EXTRA_DEVICE" })
        assertNull(UsbCompat.readBroadcastExtra<UsbDevice> { throw IllegalStateException("无法解包") })
    }

    @Test
    fun legacyPermissionBroadcastWaitsForSystemGrantOrTimeout() {
        for (sdk in listOf(23, 32)) {
            assertEquals(UsbCompat.PermissionResult.WAIT, UsbCompat.permissionResult(sdk, false, false))
            assertEquals(UsbCompat.PermissionResult.WAIT, UsbCompat.permissionResult(sdk, false, true))
            assertEquals(UsbCompat.PermissionResult.GRANTED, UsbCompat.permissionResult(sdk, true, true))
        }
    }

    @Test
    fun protectedPermissionBroadcastKeepsGrantAndDenial() {
        for (sdk in listOf(33, 34)) {
            assertEquals(UsbCompat.PermissionResult.DENIED, UsbCompat.permissionResult(sdk, false, false))
            assertEquals(UsbCompat.PermissionResult.WAIT, UsbCompat.permissionResult(sdk, false, true))
            assertEquals(UsbCompat.PermissionResult.GRANTED, UsbCompat.permissionResult(sdk, true, true))
            assertEquals(UsbCompat.PermissionResult.GRANTED, UsbCompat.permissionResult(sdk, true, false))
        }
    }
}
