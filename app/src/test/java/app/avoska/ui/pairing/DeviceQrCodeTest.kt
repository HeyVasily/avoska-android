package app.avoska.ui.pairing

import app.avoska.engine.DemoData
import java.nio.ByteBuffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DeviceQrCodeTest {
    @Test
    fun readsTheQrCodeShownOnMyDeviceId() {
        assertEquals(ScannedCode.Id(DemoData.THIS_DEVICE_ID), roundTrip(DemoData.THIS_DEVICE_ID))
    }

    @Test
    fun tellsAnotherQrCodeFromAFrameWithoutOne() {
        assertEquals(ScannedCode.Other, roundTrip("https://syncthing.net/"))
        assertNull(decodeDeviceQrCode(ByteBuffer.wrap(ByteArray(100 * 100)), 100, 100, 100))
    }

    @Test
    fun readsCameraLuminanceWithPaddedRows() {
        assertEquals(ScannedCode.Id(DemoData.THIS_DEVICE_ID), roundTrip(DemoData.THIS_DEVICE_ID, rowPadding = 7))
    }

    private fun roundTrip(text: String, rowPadding: Int = 0): ScannedCode? {
        val qr = encodeDeviceQrCode(text)
        val quietZone = 4
        val scale = 5
        val side = (qr.size + 2 * quietZone) * scale
        val stride = side + rowPadding
        val frame = ByteArray(stride * side - rowPadding) { index ->
            val x = index % stride / scale - quietZone
            val y = index / stride / scale - quietZone
            if (qr.getModule(x, y)) 0 else 255.toByte()
        }
        return decodeDeviceQrCode(ByteBuffer.wrap(frame), side, side, stride)
    }
}
