package app.avoska.backup

import app.avoska.engine.DeviceIds
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.text.Normalizer
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/** The phone's device ID as Syncthing keeps it: the certificate and its private key, both PEM. */
data class DeviceIdentity(val cert: String, val key: String) {
    override fun toString() = "DeviceIdentity(hidden)"

    fun toJson(): JsonObject = buildJsonObject { put("cert", cert); put("key", key) }

    companion object {
        const val MAX_PEM = 8 * 1024

        /** Throws on anything but two texts of a size a key pair can have. */
        fun parse(json: JsonElement): DeviceIdentity = (json as JsonObject)
            .let { DeviceIdentity(it.text("cert"), it.text("key")) }
            .also { require(it.cert.length in 1..MAX_PEM && it.key.length in 1..MAX_PEM) }
    }
}

/** A computer that shares a folder under [password]. */
data class PasswordShare(val computer: String, val password: String) {
    override fun toString() = "PasswordShare(hidden)"
}

/** The shares of a folder that need a folder password, with what [BackupFolder] says of a folder. */
data class PasswordFolder(val id: String, val label: String, val keep: Map<String, Boolean>, val shares: List<PasswordShare>)

/** What only an encrypted file holds. Its text form never shows it. */
data class BackupSecrets(val identity: DeviceIdentity?, val passwordFolders: List<PasswordFolder> = emptyList()) {
    override fun toString() = "BackupSecrets(hidden)"

    fun toJson(): JsonObject = buildJsonObject {
        identity?.let { put("identity", it.toJson()) }
        put("passwordFolders", JsonArray(passwordFolders.map { f ->
            buildJsonObject {
                put("id", f.id)
                put("label", f.label)
                put("keep", keepJson(f.keep))
                put("shares", JsonArray(f.shares.map { buildJsonObject { put("computer", it.computer); put("password", it.password) } }))
            }
        }))
    }

    companion object {
        private const val MAX_PASSWORD = 4096

        /** The secrets in [root] beside [document]; null when it has none. Throws when one is not valid. */
        fun parse(root: JsonObject, document: BackupDocument): BackupSecrets? {
            val identity = root["identity"]?.let(DeviceIdentity::parse)
            val computers = document.computers.map { it.id }.toSet()
            val open = document.folders.associate { it.id to it.computers }
            val folders = (root["passwordFolders"] ?: JsonArray(emptyList())).let { it as JsonArray }.map { item ->
                val o = item as JsonObject
                val id = o.folderId()
                val shares = (o["shares"] as JsonArray).map { share ->
                    val s = share as JsonObject
                    PasswordShare(requireNotNull(DeviceIds.normalize(s.text("computer"))), s.text("password"))
                }
                // A computer shares a folder once: with a password here or without one in the document.
                require(shares.isNotEmpty() && shares.map { it.computer }.toSet().size == shares.size)
                require(shares.all { it.computer in computers && it.computer !in open[id].orEmpty() })
                require(shares.all { it.password.length in 1..MAX_PASSWORD })
                PasswordFolder(id, o.text("label").also { require(it.length <= MAX_TEXT) }, o.keep(), shares)
            }
            require(folders.map { it.id }.toSet().size == folders.size)
            return if (identity == null && folders.isEmpty()) null else BackupSecrets(identity, folders)
        }
    }
}

/**
 * A backup file. Without a password it is the plain [document], as earlier versions exported it, and
 * holds no secrets, also not the token of a relay or discovery server. With one it is encrypted:
 *
 * | Bytes | Field |
 * | --- | --- |
 * | 8 | "AVOSKABK" |
 * | 1 | format version, 1 |
 * | 1 | key derivation, 1: PBKDF2-HMAC-SHA256 |
 * | 4 | iterations, big-endian |
 * | 16 | salt |
 * | 12 | nonce |
 * | the rest | AES-256-GCM of the JSON payload, with everything above authenticated |
 */
data class BackupFile(val document: BackupDocument, val secrets: BackupSecrets? = null) {
    /**
     * The bytes to save; null when this app could not read them back. Secrets need a password of at
     * least [MIN_SECRET_PASSWORD] characters. Deriving the key takes a moment: call it off the main thread.
     */
    fun encode(password: String): ByteArray? {
        if (password.isEmpty()) {
            require(secrets == null) { "a plain file holds no secrets" }
            return document.withoutServerSecrets().encode().takeIf { BackupDocument.decode(it) != null }
        }
        require(secrets == null || password.length >= MIN_SECRET_PASSWORD) { "the password is too short" }
        val payload = JsonObject(mapOf("document" to document.toJson()) + secrets?.toJson().orEmpty()).toString().toByteArray(Charsets.UTF_8)
        if (parsePayload(payload) == null) return null
        val random = ByteArray(SALT_BYTES + NONCE_BYTES).also(SecureRandom()::nextBytes)
        val header = ByteBuffer.allocate(HEADER_BYTES).put(MAGIC).put(VERSION).put(PBKDF2_SHA256).putInt(ITERATIONS).put(random).array()
        return header + cipher(Cipher.ENCRYPT_MODE, header, password).doFinal(payload)
    }

    sealed interface Opened {
        class Valid(val file: BackupFile) : Opened
        data object NeedsPassword : Opened

        /** The password is wrong or the file is damaged: the cipher cannot tell which. */
        data object Locked : Opened
        data object NotABackup : Opened
    }

    companion object {
        const val MIN_SECRET_PASSWORD = 8
        private const val MAX_PAYLOAD = BackupDocument.MAX_BYTES + 64 * 1024
        private val MAGIC = "AVOSKABK".toByteArray(Charsets.US_ASCII)
        private const val VERSION: Byte = 1
        private const val PBKDF2_SHA256: Byte = 1
        private const val ITERATIONS = 600_000

        /** Fewer were never written; more would keep the phone busy for as long as a file asks. */
        private val ACCEPTED_ITERATIONS = ITERATIONS..4 * ITERATIONS
        private const val SALT_BYTES = 16
        private const val NONCE_BYTES = 12
        private const val HEADER_BYTES = 42
        private const val TAG_BYTES = 16
        const val MAX_BYTES = HEADER_BYTES + MAX_PAYLOAD + TAG_BYTES

        /**
         * Reads [bytes], checked whole. [password] counts only for an encrypted file; without one
         * the answer is that it needs one. Takes a moment with a password: call it off the main thread.
         */
        fun open(bytes: ByteArray, password: String?): Opened {
            if (bytes.size < MAGIC.size || !bytes.copyOf(MAGIC.size).contentEquals(MAGIC)) {
                return BackupDocument.decode(bytes)?.let { Opened.Valid(BackupFile(it)) } ?: Opened.NotABackup
            }
            if (bytes.size !in HEADER_BYTES + TAG_BYTES..MAX_BYTES) return Opened.NotABackup
            val header = bytes.copyOf(HEADER_BYTES)
            val fields = ByteBuffer.wrap(header, MAGIC.size, HEADER_BYTES - MAGIC.size)
            if (fields.get() != VERSION || fields.get() != PBKDF2_SHA256 || fields.getInt() !in ACCEPTED_ITERATIONS) return Opened.NotABackup
            if (password.isNullOrEmpty()) return Opened.NeedsPassword
            val payload = runCatching {
                cipher(Cipher.DECRYPT_MODE, header, password).doFinal(bytes, HEADER_BYTES, bytes.size - HEADER_BYTES)
            }.getOrNull() ?: return Opened.Locked
            return parsePayload(payload)?.let(Opened::Valid) ?: Opened.NotABackup
        }

        private fun parsePayload(payload: ByteArray): BackupFile? = runCatching {
            require(payload.size <= MAX_PAYLOAD)
            val root = Json.parseToJsonElement(payload.toString(Charsets.UTF_8)) as JsonObject
            val document = requireNotNull(BackupDocument.parse(root.getValue("document")))
            BackupFile(document, BackupSecrets.parse(root, document))
        }.getOrNull()

        private fun cipher(mode: Int, header: ByteArray, password: String): Cipher {
            val fields = ByteBuffer.wrap(header, MAGIC.size + 2, HEADER_BYTES - MAGIC.size - 2)
            val iterations = fields.getInt()
            val salt = ByteArray(SALT_BYTES).also { fields.get(it) }
            val nonce = ByteArray(NONCE_BYTES).also { fields.get(it) }
            val key = deriveKey(password, salt, iterations)
            try {
                return Cipher.getInstance("AES/GCM/NoPadding").apply {
                    init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(8 * TAG_BYTES, nonce))
                    updateAAD(header)
                }
            } finally {
                key.fill(0)
            }
        }

        /** The same text gives the same key however the keyboard composed its characters. */
        internal fun deriveKey(password: String, salt: ByteArray, iterations: Int): ByteArray {
            val spec = PBEKeySpec(Normalizer.normalize(password, Normalizer.Form.NFC).toCharArray(), salt, iterations, 256)
            try {
                return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
            } finally {
                spec.clearPassword()
            }
        }
    }
}
