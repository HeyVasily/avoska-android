package app.avoska.backup

import app.avoska.Preferences
import app.avoska.engine.DemoData
import app.avoska.engine.NetworkLevel
import app.avoska.engine.NetworkMode
import app.avoska.engine.NetworkServers
import app.avoska.engine.SyncLevels
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

class BackupFileTest {
    private val laptop = DemoData.LAPTOP_ID
    private val nas = DemoData.NAS_ID
    private val document = BackupDocument(
        BackupSettings.of(Preferences()),
        listOf(BackupComputer(laptop, "Laptop"), BackupComputer(nas, "NAS")),
        listOf(BackupFolder("movies", "Movies", listOf(laptop), mapOf("Trips" to true))),
    )
    private val books = PasswordFolder("books", "Books", mapOf("Novels" to true), listOf(PasswordShare(nas, "folder password")))
    private val secrets = BackupSecrets(DeviceIdentity("test certificate", "test key"), listOf(books))
    private val password = "correct horse"

    private fun resource(name: String): ByteArray = checkNotNull(javaClass.getResourceAsStream("/backup/$name")).use { it.readBytes() }

    private fun opened(bytes: ByteArray, password: String? = null) = (BackupFile.open(bytes, password) as BackupFile.Opened.Valid).file

    @Test
    fun aPlainFileIsTheDocumentAloneAndAnEncryptedOneHidesEverything() {
        val plain = checkNotNull(BackupFile(document).encode(""))
        assertArrayEquals(document.encode(), plain)
        assertEquals(BackupFile(document), opened(plain))
        assertEquals("a password is not asked for", BackupFile(document), opened(plain, "unused"))

        val encrypted = checkNotNull(BackupFile(document, secrets).encode(password))
        assertEquals(BackupFile.Opened.NeedsPassword, BackupFile.open(encrypted, null))
        assertEquals(BackupFile(document, secrets), opened(encrypted, password))
        val text = encrypted.toString(Charsets.ISO_8859_1)
        for (hidden in listOf(laptop, "movies", "test key", "folder password")) assertFalse(text.contains(hidden))
        assertFalse("every file has its own salt and nonce", encrypted.contentEquals(BackupFile(document, secrets).encode(password)))
    }

    @Test
    fun aPlainFileLeavesOutTheSecretsOfDiscoveryAndRelayServersAndAnEncryptedOneKeepsThem() {
        val servers = NetworkServers(
            NetworkMode.CUSTOM,
            discovery = listOf("https://user:hidden@discovery.example.org:8443/v2/?id=ABC&token=hidden&noannounce", "https://plain.example.org/@v2/"),
            relays = listOf(
                "relay://relay.example.org:22067/?id=DEF&token=hidden", "relay://relay.example.org:22067/?id=DEF&token=hidden-too",
                "relay://relay.example.org:22067?%74oken=hidden#hidden", "dynamic+https://hidden@pool.example.org/endpoint?token=hidden;x",
            ),
            stun = listOf("stun.example.org:3478"),
        )
        val file = BackupFile(document.copy(settings = document.settings.copy(networkServers = servers)))
        val plain = checkNotNull(file.encode(""))
        assertFalse(plain.toString(Charsets.UTF_8).contains("hidden"))
        assertEquals(
            servers.copy(
                discovery = listOf("https://discovery.example.org:8443/v2/?id=ABC&noannounce", "https://plain.example.org/@v2/"),
                relays = listOf("relay://relay.example.org:22067/?id=DEF", "relay://relay.example.org:22067", "dynamic+https://pool.example.org/endpoint"),
            ),
            opened(plain).document.settings.networkServers,
        )
        assertEquals(file, opened(checkNotNull(file.encode("1")), "1"))
    }

    @Test
    fun secretsNeedALongPasswordAndSettingsAloneAnyOne() {
        assertThrows(IllegalArgumentException::class.java) { BackupFile(document, secrets).encode("") }
        assertThrows(IllegalArgumentException::class.java) { BackupFile(document, secrets).encode("1234567") }
        assertEquals(BackupFile(document), opened(checkNotNull(BackupFile(document).encode("1")), "1"))
    }

    @Test
    fun aWrongPasswordAndDamageAnywhereAreRefused() {
        val good = checkNotNull(BackupFile(document, secrets).encode(password))
        assertEquals(BackupFile.Opened.Locked, BackupFile.open(good, "correct horsf"))
        fun damaged(at: Int) = good.copyOf().also { it[at] = (it[at].toInt() xor 1).toByte() }
        // The magic, the version and the key derivation: not a file this version reads, before any key is derived.
        for (at in listOf(0, 7, 8, 9)) assertEquals("byte $at", BackupFile.Opened.NotABackup, BackupFile.open(damaged(at), password))
        // An iteration count still in range, the salt, the nonce, the text and the tag.
        for (at in listOf(13, 14, 29, 30, 41, 42, good.size - 17, good.size - 16, good.size - 1)) {
            assertEquals("byte $at", BackupFile.Opened.Locked, BackupFile.open(damaged(at), password))
        }
        assertEquals(BackupFile.Opened.Locked, BackupFile.open(good.copyOf(good.size - 1), password))
        for (size in listOf(0, 5, 8, 20, 57)) assertEquals("$size bytes", BackupFile.Opened.NotABackup, BackupFile.open(good.copyOf(size), password))
    }

    @Test
    fun aHostileHeaderIsRefusedBeforeTheKeyIsDerived() {
        val good = resource("encrypted-v1.avoska")
        for (iterations in listOf(0, 1, 599_999, 2_400_001, Int.MAX_VALUE, -1)) {
            val file = good.copyOf().also { ByteBuffer.wrap(it).putInt(10, iterations) }
            assertEquals("$iterations iterations", BackupFile.Opened.NotABackup, BackupFile.open(file, null))
            assertEquals("$iterations iterations", BackupFile.Opened.NotABackup, BackupFile.open(file, password))
        }
        assertEquals(BackupFile.Opened.NotABackup, BackupFile.open(good + ByteArray(BackupFile.MAX_BYTES), password))
    }

    @Test
    fun aPlainFileCannotCarrySecrets() {
        val text = document.encode().toString(Charsets.UTF_8)
        val withIdentity = text.dropLast(1) + ",\"identity\":{\"cert\":\"c\",\"key\":\"k\"}}"
        assertNull(opened(withIdentity.toByteArray()).secrets)
        val payload = "{\"document\":$text,\"identity\":{\"cert\":\"c\",\"key\":\"k\"}}"
        assertEquals(BackupFile.Opened.NotABackup, BackupFile.open(payload.toByteArray(), null))
    }

    @Test
    fun filesOfEarlierVersionsAndOfAnotherImplementationOpen() {
        val v2 = opened(resource("export-v2.json"))
        assertArrayEquals("today's plain file is the same bytes", resource("export-v2.json"), v2.encode(""))
        assertEquals(SyncLevels(NetworkLevel.EVERYWHERE, NetworkLevel.WIFI, 20_000_000), v2.document.settings.levels)
        val v1 = opened(resource("export-v1.json"))
        assertEquals(v2.document.folders, v1.document.folders)
        assertEquals(v2.document.computers, v1.document.computers)
        // Written by Node.js from the format's description, with a non-ASCII password.
        val encrypted = resource("encrypted-v1.avoska")
        assertEquals(BackupFile(v2.document, secrets), opened(encrypted, "correct horse \u00e9t\u00e9"))
        assertEquals("composed characters", BackupFile(v2.document, secrets), opened(encrypted, "correct horse e\u0301te\u0301"))
    }

    @Test
    fun secretsThatDoNotFitTheDocumentAreNotWritten() {
        val bad = listOf(
            // A computer the document does not have, one that shares the folder openly, one twice.
            books.copy(shares = listOf(PasswordShare(DemoData.HOME_PC_ID, "x"))),
            books.copy(id = "movies", shares = listOf(PasswordShare(laptop, "x"))),
            books.copy(shares = listOf(PasswordShare(nas, "x"), PasswordShare(nas, "y"))),
            books.copy(shares = emptyList()),
            books.copy(shares = listOf(PasswordShare(nas, ""))),
            books.copy(shares = listOf(PasswordShare(nas, "x".repeat(4097)))),
            books.copy(id = ""),
            books.copy(keep = mapOf("/etc" to true)),
        )
        for (folder in bad) assertNull(BackupFile(document, BackupSecrets(null, listOf(folder))).encode(password))
        assertNull(BackupFile(document, BackupSecrets(null, listOf(books, books))).encode(password))
        assertNull(BackupFile(document, BackupSecrets(DeviceIdentity("c", "k".repeat(8193)))).encode(password))
    }

    @Test
    fun theKeyDerivationIsTheStandardOneOverUtf8() {
        fun hex(password: String) = BackupFile.deriveKey(password, "salt".toByteArray(), 4096).joinToString("") { "%02x".format(it) }
        assertEquals("c5e478d59288c841aa530db6845c4c8d962893a001ce4e11a4963873aa98134a", hex("password"))
        assertEquals("49d23e1913fba467c16489660f90f4b72878194e1131028ddc078e5f1b0b0d8d", hex("\u043f\u0430\u0440\u043e\u043b\u044c \u00e9t\u00e9"))
    }

    @Test
    fun secretsNeverPrintThemselves() {
        val text = BackupFile(document, secrets).toString() + secrets.identity + books
        for (hidden in listOf("test certificate", "test key", "folder password")) assertFalse(text.contains(hidden))
        assertTrue(text.contains("hidden"))
    }
}
