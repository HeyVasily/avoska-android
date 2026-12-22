package app.avoska.backup

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.avoska.Preferences
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.time.measureTimedValue

/** Android's own implementation of what an encrypted backup file stands on (BackupFileTest). */
@RunWith(AndroidJUnit4::class)
class BackupFileDeviceTest {
    @Test
    fun theKeyDerivationIsTheStandardOneOverUtf8() {
        fun hex(password: String) = BackupFile.deriveKey(password, "salt".toByteArray(), 4096).joinToString("") { "%02x".format(it) }
        assertEquals("c5e478d59288c841aa530db6845c4c8d962893a001ce4e11a4963873aa98134a", hex("password"))
        assertEquals("49d23e1913fba467c16489660f90f4b72878194e1131028ddc078e5f1b0b0d8d", hex("\u043f\u0430\u0440\u043e\u043b\u044c \u00e9t\u00e9"))
    }

    @Test
    fun anEncryptedFileOpensAgain() {
        val file = BackupFile(BackupDocument(BackupSettings.of(Preferences()), emptyList(), emptyList()), BackupSecrets(DeviceIdentity("c", "k")))
        val (bytes, time) = measureTimedValue { checkNotNull(file.encode("correct horse")) }
        Log.i("AvoskaTest", "RESULT backup file encrypted in ${time.inWholeMilliseconds} ms")
        assertEquals(file, (BackupFile.open(bytes, "correct horse") as BackupFile.Opened.Valid).file)
        assertEquals(BackupFile.Opened.Locked, BackupFile.open(bytes, "correct horsf"))
    }
}
