package app.avoska.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceIdsTest {
    // The example ID from the Syncthing documentation.
    private val docsExample = "MFZWI3D-BONSGYC-YLTMRWG-C43ENR5-QXGZDMM-FZWI3DP-BONSGYY-LTMRWAD"

    @Test
    fun acceptsValidIdsInAnyCommonSpelling() {
        assertTrue(DeviceIds.isValid(docsExample))
        assertEquals(docsExample, DeviceIds.normalize(docsExample.lowercase()))
        assertEquals(docsExample, DeviceIds.normalize(" " + docsExample.replace("-", "") + "\n"))
        assertTrue(DeviceIds.isValid(DemoData.THIS_DEVICE_ID))
        assertTrue(DeviceIds.isValid(DemoData.SCANNED_DEVICE_ID))
    }

    @Test
    fun rejectsWrongCheckCharactersLengthAndAlphabet() {
        assertNull(DeviceIds.normalize(docsExample.replaceRange(0, 1, "N")))
        assertFalse(DeviceIds.isValid(docsExample.dropLast(1)))
        assertFalse(DeviceIds.isValid(docsExample.replace('B', '8')))
        assertFalse(DeviceIds.isValid(""))
    }

    @Test
    fun extractsIdsFromSharedText() {
        assertEquals(docsExample, DeviceIds.extract("In Syncthing choose Add Remote Device and paste this ID\n$docsExample"))
        assertEquals(docsExample, DeviceIds.extract("Device ID (${docsExample.replace("-", "").lowercase()})."))
        assertEquals(docsExample, DeviceIds.extract("Device ID:\n${docsExample.replaceRange(31, 32, "\n")}"))
    }

    @Test
    fun skipsInvalidCandidatesAndRequiresTokenBoundaries() {
        val invalid = docsExample.replaceRange(0, 1, "N")
        assertEquals(docsExample, DeviceIds.extract("Old ID: $invalid\nNew ID: $docsExample"))
        assertNull(DeviceIds.extract("ID: $invalid"))
        assertNull(DeviceIds.extract("https://example.test/a$docsExample"))
        assertNull(DeviceIds.extract("ID: $docsExample-AAAAAAA"))
        assertNull(DeviceIds.extract("No device ID here"))
    }
}
