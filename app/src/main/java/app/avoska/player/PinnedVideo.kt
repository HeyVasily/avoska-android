package app.avoska.player

import android.net.Uri
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.FileDataSource
import java.io.Closeable
import java.io.File
import java.io.IOException

/**
 * A video file opened once. Everything that plays is read from this descriptor, so a download that
 * replaces the file at its path changes neither the video nor whose position is saved.
 */
internal class PinnedVideo private constructor(
    private val descriptor: ParcelFileDescriptor,
    val size: Long,
    /**
     * Names this very file: each download publishes a new inode, and a rename keeps it. The time
     * tells it from a later file that gets the inode of a deleted one.
     */
    val key: String,
) : Closeable {
    private var closed = false

    /**
     * The same open file for one reader, which closes it: it can still be reading when this closes.
     * A loader of a replaced video can ask too late, and then fails.
     */
    @Synchronized
    fun reader(): ParcelFileDescriptor = if (closed) throw IOException("The video was closed") else descriptor.dup()

    @Synchronized
    override fun close() {
        closed = true
        descriptor.close()
    }

    companion object {
        /** Null when there is no regular file to read. */
        fun open(file: File): PinnedVideo? {
            val descriptor = try {
                ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            } catch (_: IOException) {
                return null
            }
            val stat = try {
                Os.fstat(descriptor.fileDescriptor).takeIf { OsConstants.S_ISREG(it.st_mode) }
            } catch (_: ErrnoException) {
                null
            }
            if (stat == null) {
                descriptor.close()
                return null
            }
            val time = stat.st_mtim
            return PinnedVideo(descriptor, stat.st_size, "${stat.st_ino}:${stat.st_size}:${time.tv_sec}.${time.tv_nsec}")
        }
    }
}

/** Reads the request that carries the video's key from [video], and its subtitle files from their paths. */
@OptIn(UnstableApi::class)
internal class PinnedDataSource(private val video: PinnedVideo) : BaseDataSource(/* isNetwork = */ false) {
    private var subtitles: FileDataSource? = null
    private var reader: ParcelFileDescriptor? = null
    private var uri: Uri? = null
    private var position = 0L
    /** Can be more than the file has left: the answer to a request with a length is that length. */
    private var remaining = 0L

    override fun open(dataSpec: DataSpec): Long {
        if (dataSpec.key == null) return FileDataSource().also { subtitles = it }.open(dataSpec)
        if (dataSpec.key != video.key) throw IOException("Not the open video")
        uri = dataSpec.uri
        transferInitializing(dataSpec)
        val available = video.size - dataSpec.position
        if (available < 0) throw DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
        reader = video.reader()
        position = dataSpec.position
        remaining = if (dataSpec.length == C.LENGTH_UNSET.toLong()) available else dataSpec.length
        transferStarted(dataSpec)
        return remaining
    }

    /**
     * With pread, which leaves the offset that all readers share alone. Not through a FileChannel: it
     * closes for good when its thread is interrupted, and Media3 interrupts a load on every seek.
     */
    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        subtitles?.let { return it.read(buffer, offset, length) }
        if (length == 0) return 0
        if (remaining == 0L) return C.RESULT_END_OF_INPUT
        val count = try {
            Os.pread(checkNotNull(reader).fileDescriptor, buffer, offset, minOf(length.toLong(), remaining).toInt(), position)
        } catch (e: ErrnoException) {
            throw DataSourceException(e, PlaybackException.ERROR_CODE_IO_UNSPECIFIED)
        }
        if (count == 0) return C.RESULT_END_OF_INPUT
        position += count
        remaining -= count
        bytesTransferred(count)
        return count
    }

    override fun getUri(): Uri? = subtitles?.uri ?: uri

    override fun close() {
        uri = null
        subtitles?.close()
        subtitles = null
        reader?.let {
            reader = null
            it.close()
            transferEnded()
        }
    }

    class Factory(private val video: PinnedVideo) : DataSource.Factory {
        override fun createDataSource(): DataSource = PinnedDataSource(video)
    }
}
