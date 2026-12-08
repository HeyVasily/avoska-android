package app.avoska

import org.junit.Assert.assertEquals
import org.junit.Test

class DeviceNameTest {
    @Test
    fun usesTheAndroidNameOrFallsBackToTheModel() {
        assertEquals("Travel phone", preferredDeviceName("Travel phone", "Pixel 8"))
        assertEquals("Pixel 8", preferredDeviceName(null, "Pixel 8"))
        assertEquals("Pixel 8", preferredDeviceName("  ", "Pixel 8"))
    }
}
