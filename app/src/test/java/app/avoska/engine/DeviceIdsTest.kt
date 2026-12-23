package app.avoska.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceIdsTest {
    // The example ID from the Syncthing documentation.
    private val docsExample = "MFZWI3D-BONSGYC-YLTMRWG-C43ENR5-QXGZDMM-FZWI3DP-BONSGYY-LTMRWAD"

    private fun ids(text: String) = DeviceIds.scan(text).ids.toSet()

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
        assertNull(DeviceIds.normalize(docsExample.replaceFirst("-", "\n")))
    }

    @Test
    fun rejectsMixedRepeatedAndMisplacedSeparators() {
        assertNull(DeviceIds.normalize(docsExample.replaceFirst("-", " ")))
        assertNull(DeviceIds.normalize(docsExample.replaceFirst("-", "--")))
        val spaced = docsExample.replace('-', ' ')
        assertNull(DeviceIds.normalize(spaced.replaceFirst(" ", "  ")))
        assertNull(DeviceIds.normalize(docsExample.replace("-", "").replaceFirst("MFZW", "MFZW-")))
    }

    @Test
    fun extractsIdsFromSharedText() {
        val expected = setOf(docsExample)
        assertEquals(expected, ids("In Syncthing choose Add Remote Device and paste this ID\n$docsExample"))
        assertEquals(expected, ids("Device ID (${docsExample.replace("-", "").lowercase()})."))
        assertTrue(ids("Device ID:\n${docsExample.replaceRange(31, 32, "\n")}").isEmpty())
    }

    @Test
    fun findsTheSpacedIdAfterAHeadingOnAnotherLine() {
        val spaced = docsExample.replace("-", " ")
        assertEquals(setOf(docsExample), ids("Desktop\n$spaced"))
        assertEquals(setOf(docsExample), ids("Windows Backups\n$spaced"))
    }

    @Test
    fun invalidDeviceLineDoesNotBorrowGroupsFromTheNextLine() {
        val invalidPhone = DemoData.THIS_DEVICE_ID.replaceRange(0, 1, "A").replace('-', ' ')
        val spaced = docsExample.replace('-', ' ')
        assertEquals(setOf(docsExample), ids("$invalidPhone\n$spaced"))
    }

    @Test
    fun acceptedPhoneIdDoesNotCombineWithTrailingGroups() {
        val spacedPhone = DemoData.THIS_DEVICE_ID.replace('-', ' ')
        assertEquals(setOf(DemoData.THIS_DEVICE_ID), ids("$spacedPhone\nBONSGYY LTMRWAD"))
    }

    @Test
    fun repeatedSpacedIdsOnConsecutiveLinesCountOnce() {
        val spaced = docsExample.replace('-', ' ')
        assertEquals(setOf(docsExample), ids("$spaced\n$spaced"))
    }

    @Test
    fun extractsOnlyCompleteRunsOfEightGroupsWithinTheirBoundaries() {
        val spaced = docsExample.replace('-', ' ')
        assertEquals(setOf(docsExample), ids("($spaced)"))
        assertTrue(ids("Windows Backups $spaced").isEmpty())
        assertTrue(ids("$spaced BONSGYY LTMRWAD").isEmpty())
    }

    @Test
    fun acceptsSpacedIdsWithLabelsAndMarginWhitespace() {
        val spaced = docsExample.replace('-', ' ')
        assertEquals(setOf(docsExample), ids("$spaced "))
        assertEquals(setOf(docsExample), ids("  New computer: ${spaced.replaceFirst(" ", "\t  ")}  "))
    }

    @Test
    fun rejectsLongSInAnOtherwiseValidId() {
        val lookalike = docsExample.replace('S', '\u017F')
        assertTrue(ids(lookalike).isEmpty())
        assertTrue(ids(lookalike.replace('-', ' ')).isEmpty())
        assertNull(DeviceIds.normalize(lookalike))
    }

    @Test
    fun countsOnlyIdsWithCheckCharacters() {
        val unchecked = docsExample.replace("-", "").chunked(14).joinToString("") { it.dropLast(1) }
        assertTrue(ids(unchecked).isEmpty())
        assertTrue(ids(docsExample.replaceFirst("-", "--")).isEmpty())
    }

    @Test
    fun extractsTwoBoundedIdsSeparately() {
        val phoneId = DemoData.THIS_DEVICE_ID
        assertEquals(setOf(phoneId, docsExample), ids("Phone: $phoneId\nComputer: $docsExample"))
        assertEquals(setOf(phoneId, docsExample), ids("$phoneId, $docsExample"))
    }

    @Test
    fun readsIdsJoinedWithoutASpace() {
        val phoneId = DemoData.THIS_DEVICE_ID
        for (joint in listOf(",", ";", ":", "|", "/", "=", "\u2014", "\",\"", "),(")) {
            assertEquals("joined by $joint", listOf(phoneId, docsExample), DeviceIds.scan("NAS:$phoneId$joint$docsExample").ids)
            val spaced = "${phoneId.replace('-', ' ')}$joint${docsExample.replace('-', ' ')}"
            assertEquals("spaced IDs joined by $joint", listOf(phoneId, docsExample), DeviceIds.scan(spaced).ids)
        }
        assertTrue("groups are not joined by commas", ids(docsExample.replace('-', ',')).isEmpty())
        assertTrue(ids("$phoneId-$docsExample").isEmpty())
    }

    @Test
    fun treatsUnicodeLineSeparatorsAsLineBoundaries() {
        val phoneId = DemoData.THIS_DEVICE_ID
        val spaced = docsExample.replace('-', ' ')
        assertEquals(setOf(phoneId, docsExample), ids("Phone: $phoneId\u2028Computer: $spaced"))
        assertTrue(ids(spaced.replaceFirst(" ", "\u2029")).isEmpty())
    }

    @Test
    fun skipsInvalidCandidatesAndRequiresTokenBoundaries() {
        val invalid = docsExample.replaceRange(0, 1, "N")
        assertEquals(setOf(docsExample), ids("Old ID: $invalid\nNew ID: $docsExample"))
        assertTrue(ids("ID: $invalid").isEmpty())
        assertTrue(ids("https://example.test/a$docsExample").isEmpty())
        assertTrue(ids("ID: $docsExample-AAAAAAA").isEmpty())
        assertTrue(ids("No device ID here").isEmpty())
    }

    @Test
    fun aScanKeepsTheOrderAndTheRepeatsAndNamesTypos() {
        val phone = DemoData.THIS_DEVICE_ID
        val typo = docsExample.replaceRange(0, 1, "N")
        val text = "Home: $phone; NAS: ${docsExample.lowercase()}\n${phone.replace("-", "")} $typo\n${typo.replace('-', ' ')}"
        assertEquals(DeviceIds.Scan(listOf(phone, docsExample, phone), listOf("NFZWI3D", "NFZWI3D")), DeviceIds.scan(text))
        // 0, 1, 8 and 9 are not in an ID: a retyped one with dashes is a typo, a compact one may be a hash.
        val mistyped = docsExample.replace('B', '8').lowercase()
        assertEquals(DeviceIds.Scan(emptyList(), listOf("MFZWI3D")), DeviceIds.scan(mistyped))
        assertEquals(DeviceIds.Scan(emptyList(), emptyList()), DeviceIds.scan(mistyped.replace("-", "")))
        assertEquals(DeviceIds.Scan(emptyList(), emptyList()), DeviceIds.scan(docsExample.dropLast(8) + " Windows Backups"))
    }

    @Test(timeout = 10_000)
    fun aScanReadsTheFirst65536Characters() {
        assertEquals(setOf(docsExample), ids(" ".repeat(65_536 - docsExample.length) + docsExample))
        assertEquals(emptySet<String>(), ids(" ".repeat(65_537 - docsExample.length) + docsExample))
        // Long runs of punctuation take no time.
        assertEquals(emptySet<String>(), ids("a" + "-".repeat(1_000_000) + "a"))
    }

    @Test
    fun aCertificateHasTheIdSyncthingGivesIt() {
        val pem = checkNotNull(javaClass.getResource("/backup/certificate.txt")).readText()
        val id = "RGQ5EWL-HQUESEI-3X5I7MW-4SAFQSZ-XD2UNGT-RJLECAK-DMO4UUH-FGQDGA2"
        assertEquals(id, DeviceIds.ofCertificate(pem))
        assertEquals(id, DeviceIds.normalize(id))
        for (bad in listOf("", "not a certificate", pem.substringBefore("-----END"))) assertEquals(null, DeviceIds.ofCertificate(bad))
    }
}
