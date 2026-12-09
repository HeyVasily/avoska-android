package app.avoska.engine

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.io.IOException

sealed interface AddDeviceResult {
    data object Added : AddDeviceResult
    data object OwnId : AddDeviceResult
    data class TrustConflict(val existingUntrusted: Boolean) : AddDeviceResult
    data object Offline : AddDeviceResult
    data object EngineUnavailable : AddDeviceResult
    data object Failed : AddDeviceResult
}

internal fun checkNewDevice(id: String, untrusted: Boolean, ownId: String, existingUntrusted: Boolean?): AddDeviceResult? = when {
    id == ownId -> AddDeviceResult.OwnId
    existingUntrusted != null && existingUntrusted != untrusted -> AddDeviceResult.TrustConflict(existingUntrusted)
    else -> null
}

internal interface DeviceConfig {
    fun read(): ConfigSnapshot
    fun add(id: String, untrusted: Boolean)
    fun persist(id: String)
}

internal class DeviceAddRejected(message: String) : IOException(message)

internal data class Awaited(val deviceId: String, val addUntrusted: Boolean?) {
    fun peerId(ownId: String): String? = deviceId.takeUnless { it == ownId }
}

internal enum class AwaitedStep { KEEP, CLEAR, CONFIRM, ADD }

internal fun awaitedStep(record: Awaited?, ownId: String, config: ConfigSnapshot): AwaitedStep {
    if (record == null) return AwaitedStep.KEEP
    if (record.deviceId == ownId) return AwaitedStep.CLEAR
    val present = config.devices.any { it.id == record.deviceId }
    return when {
        record.addUntrusted != null && present -> AwaitedStep.CONFIRM
        record.addUntrusted != null -> AwaitedStep.ADD
        !present -> AwaitedStep.CLEAR
        else -> AwaitedStep.KEEP
    }
}

/** With the engine's config lock held, the file always changes before the in-memory record. */
internal class Pairing(
    private val file: File,
    private val onConfirmed: (String) -> Unit = {},
) {
    var record: Awaited? = runCatching {
        if (!file.exists()) return@runCatching null
        val fields = Json.parseToJsonElement(file.readText()).jsonObject
        Awaited(
            (fields.getValue("deviceId") as JsonPrimitive).content,
            (fields["addUntrusted"] as? JsonPrimitive)?.booleanOrNull,
        )
    }.getOrNull()
        private set

    var recoveredTrustConflict: AddDeviceResult.TrustConflict? = null
        private set

    fun settle(ownId: String, devices: DeviceConfig): ConfigSnapshot {
        val config = devices.read()
        return when (awaitedStep(record, ownId, config)) {
            AwaitedStep.KEEP -> config
            AwaitedStep.CLEAR -> config.also { save(null) }
            AwaitedStep.CONFIRM -> verifyRecovered(config, devices)
            AwaitedStep.ADD -> {
                val pending = checkNotNull(record)
                try {
                    devices.add(pending.deviceId, checkNotNull(pending.addUntrusted))
                } catch (_: DeviceAddRejected) {
                    save(null)
                    return config
                } catch (_: IOException) {
                    return verifyRecovered(devices.read(), devices)
                }
                confirm(pending.deviceId)
                devices.read()
            }
        }
    }

    fun add(id: String, untrusted: Boolean, ownId: String, devices: DeviceConfig): AddDeviceResult {
        recoveredTrustConflict = null
        val config = try {
            settle(ownId, devices)
        } catch (_: IOException) {
            return AddDeviceResult.Failed
        }
        if (record?.addUntrusted != null) return AddDeviceResult.Failed
        val existing = config.devices.firstOrNull { it.id == id }
        checkNewDevice(id, untrusted, ownId, existing?.untrusted)?.let { return it }

        val previous = record
        try {
            save(Awaited(id, untrusted))
        } catch (_: IOException) {
            return AddDeviceResult.Failed
        }
        fun verifyAdd(config: ConfigSnapshot): AddDeviceResult =
            verifyPending(config, devices).conflict?.also { save(previous) } ?: AddDeviceResult.Added

        return try {
            if (existing == null) {
                devices.add(id, untrusted)
                confirm(id)
                AddDeviceResult.Added
            } else {
                verifyAdd(config)
            }
        } catch (_: DeviceAddRejected) {
            save(previous)
            AddDeviceResult.Failed
        } catch (_: IOException) {
            // The server can apply a write in memory before failing to save it.
            if (existing == null) {
                try { verifyAdd(devices.read()) } catch (_: IOException) { AddDeviceResult.Added }
            } else AddDeviceResult.Added
        }
    }

    private fun verifyRecovered(config: ConfigSnapshot, devices: DeviceConfig): ConfigSnapshot {
        val verified = verifyPending(config, devices)
        verified.conflict?.let {
            save(null)
            recoveredTrustConflict = it
        }
        return verified.config
    }

    private data class Verification(
        val config: ConfigSnapshot,
        val conflict: AddDeviceResult.TrustConflict? = null,
    )

    /** Only a matching row may be saved or confirm the pending request. */
    private fun verifyPending(config: ConfigSnapshot, devices: DeviceConfig): Verification {
        val pending = checkNotNull(record)
        val id = pending.deviceId
        val untrusted = checkNotNull(pending.addUntrusted)
        val observed = config.devices.firstOrNull { it.id == id } ?: return Verification(config)
        if (observed.untrusted != untrusted) return Verification(config, AddDeviceResult.TrustConflict(observed.untrusted))

        devices.persist(id)
        val saved = devices.read()
        val row = saved.devices.firstOrNull { it.id == id } ?: return Verification(saved)
        if (row.untrusted != untrusted) return Verification(saved, AddDeviceResult.TrustConflict(row.untrusted))

        confirm(id)
        return Verification(saved)
    }

    private fun confirm(id: String) {
        save(Awaited(id, null))
        onConfirmed(id)
    }

    internal fun save(next: Awaited?) {
        if (next == null) {
            if (!file.delete() && file.exists()) throw IOException("Could not clear the awaited device")
        } else {
            file.parentFile?.mkdirs()
            val tmp = File(file.path + ".tmp")
            tmp.writeText(buildJsonObject {
                put("deviceId", next.deviceId)
                put("addUntrusted", next.addUntrusted)
            }.toString())
            if (!tmp.renameTo(file)) throw IOException("Could not save the awaited device")
        }
        record = next
    }
}
