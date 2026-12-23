package app.avoska.ui.pairing

import app.avoska.engine.DeviceIds
import com.google.zxing.BinaryBitmap
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import io.nayuki.qrcodegen.QrCode
import java.nio.ByteBuffer

internal fun encodeDeviceQrCode(id: String): QrCode = QrCode.encodeText(id, QrCode.Ecc.MEDIUM)

/** The QR code in the frame, or null without one. Copies the Y plane without row padding. CameraX's YUV format uses one byte per Y pixel. */
internal fun decodeDeviceQrCode(luminance: ByteBuffer, width: Int, height: Int, rowStride: Int): ScannedCode? {
    val pixels = ByteArray(width * height)
    val buffer = luminance.duplicate()
    val start = buffer.position()
    for (row in 0 until height) {
        buffer.position(start + row * rowStride)
        buffer.get(pixels, row * width, width)
    }
    return decodeDeviceQrCode(pixels, width, height)
}

private fun decodeDeviceQrCode(frame: ByteArray, width: Int, height: Int): ScannedCode? {
    val source = PlanarYUVLuminanceSource(frame, width, height, 0, 0, width, height, false)
    return try {
        val text = QRCodeReader().decode(BinaryBitmap(HybridBinarizer(source))).text
        DeviceIds.normalize(text)?.let(ScannedCode::Id) ?: ScannedCode.Other
    } catch (_: ReaderException) {
        null
    }
}
