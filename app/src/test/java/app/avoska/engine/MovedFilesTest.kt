package app.avoska.engine

import java.io.File
import java.io.IOException
import java.lang.reflect.Proxy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MovedFilesTest {
    @get:Rule val tmp = TemporaryFolder()
    private val home get() = File(tmp.root, "syncthing")
    private val dir = folderDirName("movies")
    private val calls = mutableListOf<String>()

    /** A stopped bridge whose [restoreMoved][SyncthingProcess.restoreMoved] does [restore]. */
    private fun process(restore: () -> Unit) = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SyncthingProcess::class.java)) { _, method, args ->
        check(method.name == "restoreMoved") { method.name }
        calls += args[1] as String
        restore()
    } as SyncthingProcess

    private val rows get() = File(tmp.root, "catalogue.json")
    private fun catalogue() = Catalogue(rows, File(tmp.root, LIBRARY_DIR))

    private fun file(root: String, path: String) = File(tmp.root, "$root/$dir/$path").apply { parentFile!!.mkdirs() }

    /** The app was killed while the file of a deletion was in Syncthing's folder. */
    private fun killedInADeletion() {
        file(LIBRARY_DIR, "Films/a.mkv").writeText("film")
        catalogue().run {
            put("movies", FileIdentity("Films/a.mkv", 4, "2026-12-01T00:00:00.123456789Z", "1", "hash"))
            flush()
        }
        assertTrue(file(LIBRARY_DIR, "Films/a.mkv").renameTo(file(FOLDERS_DIR, "Films/a.mkv")))
        home.mkdirs()
        File(home, "phone-change.json").writeText("{}")
    }

    @Test
    fun theFileOfADeletionCutShortIsListedAgainAfterTheStart() {
        killedInADeletion()
        bringMovedFilesBack(process { file(FOLDERS_DIR, "Films/a.mkv").renameTo(file(LIBRARY_DIR, "Films/a.mkv")) }, home, emptyList(), rows)
        assertEquals(setOf("Films/a.mkv"), catalogue().entries("movies").keys)
    }

    @Test
    fun theBridgeLearnsTheMovesOfTheQueueAndItsFailureDoesNotStopTheApp() {
        killedInADeletion()
        val delete = PhoneChange("1", "movies", PhoneChange.Kind.DELETE, from = "Films/a.mkv", attempted = true)
        val queue = listOf(
            delete, delete.copy(id = "2", from = "Films/b.mkv", attempted = false),
            delete.copy(id = "4", from = "Films/unknown.mkv"),
            delete.copy(id = "3", kind = PhoneChange.Kind.RENAME, from = "c.mkv", to = "d.mkv"),
        )
        bringMovedFilesBack(process { throw IOException("rename folders/$dir/Films/a.mkv") }, home, queue, rows)
        assertEquals(
            listOf(
                """[{"dir":"folders/$dir","moved":[{"path":"Films/a.mkv","source":"library/$dir/Films/a.mkv",""" +
                    """"size":4,"time":1796083200123456789,"blocksHash":"hash"}]},""" +
                    """{"dir":"folders/$dir","moved":[{"path":"Films/unknown.mkv","source":"library/$dir/Films/unknown.mkv"}]}]""",
            ),
            calls,
        )
    }

    @Test
    fun withoutAJournalTheBridgeIsNotAsked() {
        home.mkdirs()
        bringMovedFilesBack(process { error("asked") }, home, emptyList(), rows)
        assertEquals(emptyList<String>(), calls)
    }
}
