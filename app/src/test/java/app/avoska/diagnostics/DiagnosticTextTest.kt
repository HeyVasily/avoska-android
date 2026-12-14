package app.avoska.diagnostics

import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagnosticTextTest {
    private val deviceId = "MFZWI3D-BONSGYC-YLTMRWG-C43ENR5-QXGZDMM-FZWI3DP-BONSGYY-LTMRWAD"
    private val password = "Rain on the Weser / 57!"
    private val apiKey = "f1b3d5f7c9a1e3c5" + "b7d9f1a3e5b7d9f1"
    private val filename = "course/Private holiday video 2026.mov"
    private val cutoff = Instant.ofEpochSecond(1_800_000_000)

    @Test
    fun onlyAppDiagnosticEventsKeepShortIdsAndFileMetadata() {
        val raw = """
            1799999999.431 1045 1050 I AvoskaUi: expired navigation event
            1800000001.140 1045 1050 I AvoskaUi: computer $deviceId connected
            1800000002.140 1045 1050 I AvoskaDiag: Download started: ${DiagnosticText.file(filename, 482_019_274)}
            1800000003.140 1045 1050 W GoLog: filename="$filename" api_key="$apiKey"
            1800000004.140 1045 1050 I AvoskaDiag: PUT /rest/config/devices: {"encryptionPassword": "$password"}
            1800000005.140 1045 1050 I AvoskaDiag: X-API-Key: $apiKey
            1800000006.140 1045 1050 I AvoskaDiag: compact ID ${deviceId.replace("-", "")}
            1800000007.140 1045 1050 W AvoskaEngine: POST returned password $password
            1800000008.140 1045 1050 I AvoskaUi: offer of Archive${deviceId.replace('-', ' ')} from https://discovery.example.test/
            continuation from a previous log entry $password
        """.trimIndent()
        val exported = DiagnosticText.logs(raw.reader().buffered(), cutoff)

        listOf(deviceId, deviceId.replace("-", ""), filename, password, apiKey, "expired", "continuation").forEach {
            assertFalse(exported.contains(it))
        }
        assertTrue(exported.contains("computer MFZWI3D connected"))
        assertTrue(exported.contains("Download started: video, 482019274 bytes"))
        assertTrue(exported.contains("compact ID MFZWI3D"))
        assertTrue(exported.contains("offer of ArchiveMFZWI3D from [endpoint omitted]"))
        assertFalse(exported.contains("discovery.example.test"))
        assertEquals(4, exported.trimEnd().lines().size)
    }

    @Test
    fun retainsFolderLabelsAndRedactsSensitiveLabelText() {
        assertEquals("Family videos", DiagnosticText.field("Family videos"))
        assertEquals("Laptop MFZWI3D", DiagnosticText.field("Laptop $deviceId"))
        assertEquals("LaptopMFZWI3Dbackup", DiagnosticText.field("Laptop${deviceId}backup"))
        assertEquals("FolderMFZWI3Dbackup", DiagnosticText.field("Folder${deviceId.replace("-", "")}backup"))
        assertEquals("LaptopMFZWI3D backup", DiagnosticText.field("Laptop${deviceId.replace('-', ' ')} backup"))
        val spacedId = deviceId.replace('-', ' ')
        assertEquals("Laptop MFZWI3D", DiagnosticText.field("Laptop ${spacedId.replaceFirst(" ", "\u00a0\t")}"))
        val invalidId = deviceId.replaceRange(0, 1, "N")
        val longWord = "z".repeat(60)
        assertEquals("$longWord $invalidId", DiagnosticText.field("$longWord $invalidId"))
        assertEquals(
            "Archive ([endpoint omitted]), [endpoint omitted] ([endpoint omitted]) backup",
            DiagnosticText.field(
                "Archive (https://discovery.example.test/?token=sample), relay.example.test:22067 ([::1]:3478) backup",
            ),
        )
        assertEquals("[redacted]", DiagnosticText.field("folder password: $password"))
        assertEquals("[redacted]", DiagnosticText.field("-----BEGIN EC PRIVATE KEY-----\nMHcCAQEEIOpW"))
        assertEquals("Family videos", DiagnosticText.field("Family\nvideos"))
        val unicodeLabel = "0".repeat(255) + "📁"
        assertEquals(unicodeLabel, DiagnosticText.field(unicodeLabel + "suffix"))
        assertEquals("document, 48 bytes", DiagnosticText.file("work/private.txt", 48))
    }

    @Test
    fun retainsGoFramesWithoutPanicTextArgumentsOrPaths() {
        val trace = """
            panic: download $filename failed: password=$password

            runtime stack:
            runtime.throw({0x689241?, 0x54f9?})
                /private/build/go/src/runtime/panic.go:1094 +0x48 fp=0xc000043db0 sp=0xc000043d80 pc=0x4775c8

            goroutine 37 gp=0xc00040ba40 m=6 mp=0xc000480008 [running]:
            github.com/syncthing/syncthing/lib/model.(*model).Request(0x38000, {$apiKey})
                /private/build/github.com/syncthing/syncthing/lib/model/model.go:1574 +0xe0
            app.avoska/syncthing/bridge.PanicForTest.func1()
                /private/build/engine/bridge/diagnostics.go:39 +0x30
            created by app.avoska/syncthing/bridge.PanicForTest in goroutine 1
                /private/build/engine/bridge/diagnostics.go:39 +0x50
        """.trimIndent()
        assertEquals(
            """
            panic: [message omitted]
            runtime stack:
            runtime.throw
              panic.go:1094
            goroutine 37 [running]:
            github.com/syncthing/syncthing/lib/model.(*model).Request
              model.go:1574
            app.avoska/syncthing/bridge.PanicForTest.func1
              diagnostics.go:39
            created by app.avoska/syncthing/bridge.PanicForTest
              diagnostics.go:39
            """.trimIndent() + "\n",
            DiagnosticText.crash(trace),
        )
    }

    @Test
    fun largeLogsKeepNewestCompleteUtf8Lines() {
        val raw = (1..100).joinToString("\n") { "1800000001.140 1045 1050 I AvoskaUi: Öffer $it" }
        val text = DiagnosticText.logs(raw.reader().buffered(), cutoff, limit = 105)
        assertTrue(text.startsWith("$TRUNCATED\n"))
        assertFalse(text.contains("Öffer 98"))
        assertTrue(text.contains("Öffer 99"))
        assertTrue(text.endsWith("Öffer 100\n"))
        assertTrue(text.removePrefix("$TRUNCATED\n").toByteArray().size <= 105)
        assertEquals("folder\n$TRUNCATED\n", DiagnosticText.bounded(sequenceOf("folder", "Ü".repeat(12)), 26))
    }
}
