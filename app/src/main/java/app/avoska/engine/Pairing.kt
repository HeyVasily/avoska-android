package app.avoska.engine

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

internal fun addDevice(devices: DeviceConfig, id: String, untrusted: Boolean, ownId: String): AddDeviceResult {
    return try {
        val existing = devices.read().devices.firstOrNull { it.id == id }
        checkNewDevice(id, untrusted, ownId, existing?.untrusted)?.let { return it }
        if (existing == null) devices.add(id, untrusted) else devices.persist(id)
        AddDeviceResult.Added
    } catch (_: IOException) {
        AddDeviceResult.Failed
    }
}
