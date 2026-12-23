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
        assertEquals(expected, DeviceIds.extract("In Syncthing choose Add Remote Device and paste this ID\n$docsExample"))
        assertEquals(expected, DeviceIds.extract("Device ID (${docsExample.replace("-", "").lowercase()})."))
        assertTrue(DeviceIds.extract("Device ID:\n${docsExample.replaceRange(31, 32, "\n")}").isEmpty())
    }

    @Test
    fun findsTheSpacedIdAfterAHeadingOnAnotherLine() {
        val spaced = docsExample.replace("-", " ")
        assertEquals(setOf(docsExample), DeviceIds.extract("Desktop\n$spaced"))
        assertEquals(setOf(docsExample), DeviceIds.extract("Windows Backups\n$spaced"))
    }

    @Test
    fun invalidDeviceLineDoesNotBorrowGroupsFromTheNextLine() {
        val invalidPhone = DemoData.THIS_DEVICE_ID.replaceRange(0, 1, "A").replace('-', ' ')
        val spaced = docsExample.replace('-', ' ')
        assertEquals(setOf(docsExample), DeviceIds.extract("$invalidPhone\n$spaced"))
    }

    @Test
    fun acceptedPhoneIdDoesNotCombineWithTrailingGroups() {
        val spacedPhone = DemoData.THIS_DEVICE_ID.replace('-', ' ')
        assertEquals(setOf(DemoData.THIS_DEVICE_ID), DeviceIds.extract("$spacedPhone\nBONSGYY LTMRWAD"))
    }

    @Test
    fun repeatedSpacedIdsOnConsecutiveLinesCountOnce() {
        val spaced = docsExample.replace('-', ' ')
        assertEquals(setOf(docsExample), DeviceIds.extract("$spaced\n$spaced"))
    }

    @Test
    fun extractsOnlyCompleteRunsOfEightGroupsWithinTheirBoundaries() {
        val spaced = docsExample.replace('-', ' ')
        assertEquals(setOf(docsExample), DeviceIds.extract("($spaced)"))
        assertTrue(DeviceIds.extract("Windows Backups $spaced").isEmpty())
        assertTrue(DeviceIds.extract("$spaced BONSGYY LTMRWAD").isEmpty())
    }

    @Test
    fun acceptsSpacedIdsWithLabelsAndMarginWhitespace() {
        val spaced = docsExample.replace('-', ' ')
        assertEquals(setOf(docsExample), DeviceIds.extract("$spaced "))
        assertEquals(setOf(docsExample), DeviceIds.extract("  New computer: ${spaced.replaceFirst(" ", "\t  ")}  "))
    }

    @Test
    fun rejectsLongSInAnOtherwiseValidId() {
        val lookalike = docsExample.replace('S', '\u017F')
        assertTrue(DeviceIds.extract(lookalike).isEmpty())
        assertTrue(DeviceIds.extract(lookalike.replace('-', ' ')).isEmpty())
        assertNull(DeviceIds.normalize(lookalike))
    }

    @Test
    fun countsOnlyIdsWithCheckCharacters() {
        val unchecked = docsExample.replace("-", "").chunked(14).joinToString("") { it.dropLast(1) }
        assertTrue(DeviceIds.extract(unchecked).isEmpty())
        assertTrue(DeviceIds.extract(docsExample.replaceFirst("-", "--")).isEmpty())
    }

    @Test
    fun extractsTwoBoundedIdsSeparately() {
        val phoneId = DemoData.THIS_DEVICE_ID
        assertEquals(setOf(phoneId, docsExample), DeviceIds.extract("Phone: $phoneId\nComputer: $docsExample"))
        assertEquals(setOf(phoneId, docsExample), DeviceIds.extract("$phoneId, $docsExample"))
    }

    @Test
    fun treatsUnicodeLineSeparatorsAsLineBoundaries() {
        val phoneId = DemoData.THIS_DEVICE_ID
        val spaced = docsExample.replace('-', ' ')
        assertEquals(setOf(phoneId, docsExample), DeviceIds.extract("Phone: $phoneId\u2028Computer: $spaced"))
        assertTrue(DeviceIds.extract(spaced.replaceFirst(" ", "\u2029")).isEmpty())
    }

    @Test
    fun skipsInvalidCandidatesAndRequiresTokenBoundaries() {
        val invalid = docsExample.replaceRange(0, 1, "N")
        assertEquals(setOf(docsExample), DeviceIds.extract("Old ID: $invalid\nNew ID: $docsExample"))
        assertTrue(DeviceIds.extract("ID: $invalid").isEmpty())
        assertTrue(DeviceIds.extract("https://example.test/a$docsExample").isEmpty())
        assertTrue(DeviceIds.extract("ID: $docsExample-AAAAAAA").isEmpty())
        assertTrue(DeviceIds.extract("No device ID here").isEmpty())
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
