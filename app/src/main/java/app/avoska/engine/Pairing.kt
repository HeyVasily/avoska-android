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
}

internal class RestRefused(message: String) : IOException(message)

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
internal class Pairing(private val file: File) {
    var record: Awaited? = runCatching {
        if (!file.exists()) return@runCatching null
        val fields = Json.parseToJsonElement(file.readText()).jsonObject
        Awaited(
            (fields.getValue("deviceId") as JsonPrimitive).content,
            (fields["addUntrusted"] as? JsonPrimitive)?.booleanOrNull,
        )
    }.getOrNull()
        private set

    fun settle(ownId: String, devices: DeviceConfig): ConfigSnapshot {
        val config = devices.read()
        return when (awaitedStep(record, ownId, config)) {
            AwaitedStep.KEEP -> config
            AwaitedStep.CLEAR -> config.also { save(null) }
            AwaitedStep.CONFIRM -> config.also { save(Awaited(checkNotNull(record).deviceId, null)) }
            AwaitedStep.ADD -> {
                val pending = checkNotNull(record)
                try {
                    devices.add(pending.deviceId, checkNotNull(pending.addUntrusted))
                } catch (_: RestRefused) {
                    save(null)
                    return config
                }
                save(Awaited(pending.deviceId, null))
                devices.read()
            }
        }
    }

    fun add(id: String, untrusted: Boolean, ownId: String, devices: DeviceConfig): AddDeviceResult {
        val config = try {
            settle(ownId, devices)
        } catch (_: IOException) {
            return AddDeviceResult.Failed
        }
        val existing = config.devices.firstOrNull { it.id == id }
        checkNewDevice(id, untrusted, ownId, existing?.untrusted)?.let { return it }

        val previous = record
        try {
            save(Awaited(id, if (existing == null) untrusted else null))
        } catch (_: IOException) {
            return AddDeviceResult.Failed
        }
        if (existing == null) {
            try {
                devices.add(id, untrusted)
                save(Awaited(id, null))
            } catch (_: RestRefused) {
                save(previous)
                return AddDeviceResult.Failed
            } catch (_: IOException) {
                // The durably saved intent still owns this add when the server's reply is lost.
            }
        }
        return AddDeviceResult.Added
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
