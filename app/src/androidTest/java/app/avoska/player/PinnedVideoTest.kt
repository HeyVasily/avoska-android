package app.avoska.player

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.DataSpec
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import java.io.IOException

@RunWith(AndroidJUnit4::class)
class PinnedVideoTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test
    fun aRequestPastTheEndReadsWhatIsLeftAlsoAfterTheVideoClosesAndALaterOneFails() {
        val file = tmp.newFile().apply { writeBytes(ByteArray(30) { it.toByte() }) }
        val video = PinnedVideo.open(file)!!
        val request = DataSpec.Builder().setUri(Uri.fromFile(file)).setKey(video.key).setPosition(20).setLength(32).build()
        val source = PinnedDataSource(video)
        assertEquals(32, source.open(request))
        video.close()

        val buffer = ByteArray(32)
        assertEquals(10, source.read(buffer, 0, buffer.size))
        assertArrayEquals(ByteArray(10) { (20 + it).toByte() }, buffer.copyOf(10))
        assertEquals(C.RESULT_END_OF_INPUT, source.read(buffer, 0, buffer.size))
        source.close()
        assertThrows(IOException::class.java) { PinnedDataSource(video).open(request) }
    }
}
