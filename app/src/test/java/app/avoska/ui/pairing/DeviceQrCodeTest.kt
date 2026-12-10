package app.avoska.ui.pairing

import app.avoska.engine.DemoData
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DeviceQrCodeTest {
    @Test
    fun readsTheQrCodeShownOnMyDeviceId() {
        assertEquals(DemoData.THIS_DEVICE_ID, roundTrip(DemoData.THIS_DEVICE_ID))
    }

    @Test
    fun skipsQrCodesWithoutADeviceId() {
        assertNull(roundTrip("https://syncthing.net/"))
    }

    private fun roundTrip(text: String): String? {
        val qr = encodeDeviceQrCode(text)
        val quietZone = 4
        val scale = 5
        val side = (qr.size + 2 * quietZone) * scale
        val frame = ByteArray(side * side) { index ->
            val x = index % side / scale - quietZone
            val y = index / side / scale - quietZone
            if (qr.getModule(x, y)) 0 else 255.toByte()
        }
        return decodeDeviceQrCode(frame, side, side)
    }
}
