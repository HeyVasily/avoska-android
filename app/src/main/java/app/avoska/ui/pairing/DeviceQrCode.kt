package app.avoska.ui.pairing

import app.avoska.engine.DeviceIds
import com.google.zxing.BinaryBitmap
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import io.nayuki.qrcodegen.QrCode

internal fun encodeDeviceQrCode(id: String): QrCode = QrCode.encodeText(id, QrCode.Ecc.MEDIUM)

/** Reads the luminance plane at the start of an NV21 camera frame. */
internal fun decodeDeviceQrCode(frame: ByteArray, width: Int, height: Int): String? {
    val source = PlanarYUVLuminanceSource(frame, width, height, 0, 0, width, height, false)
    return try {
        DeviceIds.normalize(QRCodeReader().decode(BinaryBitmap(HybridBinarizer(source))).text)
    } catch (_: ReaderException) {
        null
    }
}
