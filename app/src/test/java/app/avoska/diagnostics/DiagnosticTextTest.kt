package app.avoska.diagnostics

import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagnosticTextTest {
    private val redact = DiagnosticRedactor.generic::label
    private val deviceId = "MFZWI3D-BONSGYC-YLTMRWG-C43ENR5-QXGZDMM-FZWI3DP-BONSGYY-LTMRWAD"
    private val password = "Rain on the Weser / 57!"
    private val jsonLabel = """{"user":"a@example.test","password": "fixture-value"}"""
    private val apiKey = "f1b3d5f7c9a1e3c5" + "b7d9f1a3e5b7d9f1"
    private val filename = "course/Private holiday video 2026.mov"
    private val cutoff = Instant.ofEpochSecond(1_800_000_000)

    @Test
    fun onlyAppDiagnosticEventsKeepShortIdsAndFileMetadata() {
        val events = listOf(
            "expired navigation event",
            "computer [$deviceId] connected",
            "Download started: ${DiagnosticText.file(filename, 482_019_274)}",
            """PUT /rest/config/devices: {"encryptionPassword": "$password"}""",
            "X-API-Key: $apiKey",
            "compact ID: ${deviceId.replace("-", "")}",
            "offer of Archive (${deviceId.replace('-', ' ')}) from https://discovery.example.test/",
            "offer from intranet cluster",
            "offer of $jsonLabel",
        ).mapIndexed { index, message -> DiagnosticEvent(cutoff.toEpochMilli() - 1 + index, DiagnosticLog.TAG, message) }
        val redactor = DiagnosticRedactor(serverValues = listOf("intranet cluster"))
        val exported = DiagnosticText.logs(events, cutoff, redactor = redactor)

        listOf(deviceId, deviceId.replace("-", ""), filename, password, apiKey, "expired").forEach {
            assertFalse(exported.contains(it))
        }
        assertTrue(exported.contains("computer [MFZWI3D…] connected"))
        assertTrue(exported.contains("Download started: video, 482019274 bytes"))
        assertTrue(exported.contains("compact ID: MFZWI3D…"))
        assertTrue(exported.contains("offer of Archive (MFZWI3D…) from [endpoint omitted]"))
        assertTrue(exported.contains("offer from [endpoint omitted]"))
        assertFalse(exported.contains("discovery.example.test"))
        assertFalse(exported.contains("fixture-value"))
        assertEquals(5, exported.trimEnd().lines().size)
    }

    @Test
    fun retainsFolderLabelsAndRedactsSensitiveLabelText() {
        assertEquals("Family videos", redact("Family videos"))
        assertEquals("Laptop: MFZWI3D…", redact("Laptop: $deviceId"))
        assertEquals("LaptopM…", redact("Laptop${deviceId}backup"))
        val compactId = deviceId.replace("-", "")
        assertEquals("FolderM…", redact("Folder${compactId}backup"))
        val spacedId = deviceId.replace('-', ' ')
        assertEquals("Laptop: MFZWI3D…", redact("Laptop: ${spacedId.replaceFirst(" ", "\n\u00a0\t")}"))
        val legacy = compactId.chunked(14).joinToString("") { it.take(13) }
        assertEquals("Legacy: MFZWI3D…", redact("Legacy: $legacy"))
        val invalidId = deviceId.replaceRange(0, 1, "N")
        val longWord = "z".repeat(60)
        assertEquals("zzzzzzz… / NFZWI3D…", redact("$longWord / $invalidId"))
        assertEquals(
            "Archive [endpoint omitted] [endpoint omitted] [endpoint omitted] [endpoint omitted] backup",
            redact(
                "Archive (https://o'neil@discovery.example.test/?region=sample), intranet:3478 [::1]:3478 contact@internal backup",
            ),
        )

        val known = DiagnosticRedactor(
            deviceIds = listOf("known-peer01"),
            serverValues = listOf("peer01 gateway", "hidden discovery"),
        )
        for (spelling in listOf("KNOWN-PEER01", "known peer01", "knownpeer01")) {
            assertEquals("Before: knownpe… / after", known.label("Before: ${spelling.lowercase()} / after"))
        }
        assertEquals("Before: [endpoint omitted] / after", known.label("Before: known-peer01 gateway / after"))
        assertEquals("Before [endpoint omitted] after", known.label("Before hidden\tdiscovery after"))
        val short = DiagnosticRedactor(deviceIds = listOf("STALE"))
        assertEquals("[device ID omitted]", short.label("STALE-${"A".repeat(50)}"))
        assertEquals("[redacted]", redact("folder password: $password"))
        assertEquals("[redacted]", redact(jsonLabel))
        assertEquals("[redacted]", redact("Archive https://discovery.example.test/?token=sample"))
        assertEquals("[redacted]", redact("-----BEGIN EC PRIVATE KEY-----\nMHcCAQEEIOpW"))
        assertEquals("Family videos", redact("  Family\u200B\n\u00a0\u202f\t videos  "))
        val unicodeLabel = "0".repeat(255) + "📁"
        assertEquals(unicodeLabel, redact(unicodeLabel + "suffix"))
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
        val events = (1..100).map { DiagnosticEvent(1_800_000_001_140, "AvoskaUi", "Öffer $it") }
        val text = DiagnosticText.logs(events, cutoff, limit = 105)
        assertTrue(text.startsWith("$TRUNCATED\n"))
        assertFalse(text.contains("Öffer 98"))
        assertTrue(text.contains("Öffer 99"))
        assertTrue(text.endsWith("Öffer 100\n"))
        assertTrue(text.removePrefix("$TRUNCATED\n").toByteArray().size <= 105)
        assertEquals("folder\n$TRUNCATED\n", DiagnosticText.bounded(sequenceOf("folder", "Ü".repeat(12)), 26))
    }
}
