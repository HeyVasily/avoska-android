package app.avoska.engine

import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class FolderRemovalTest {
    @get:Rule val tmp = TemporaryFolder()

    private val id = "media"
    private val parts = mutableListOf<StagedFile>()
    private val events = mutableListOf<String>()
    private var configured = true
    private var responseCode = 200

    private val staging = object : Staging {
        override fun stagedFiles(target: File): List<StagedFile> = parts.toList()

        override fun discardStaged(target: File, folderId: String, names: List<String>, orphans: Boolean): List<String> {
            assertTrue(orphans)
            assertFalse(File(target, "video.mkv").exists())
            events += "staged"
            parts.removeAll { it.name in names && !it.busy }
            return parts.filter { it.busy }.map { it.name }
        }
    }

    private fun api(onDelete: () -> Unit = {}): RestApi {
        val client = OkHttpClient.Builder().addInterceptor { call ->
            val request = call.request()
            assertEquals("DELETE", request.method)
            assertEquals("/rest/config/folders/$id", request.url.encodedPath)
            events += "config"
            configured = false
            onDelete()
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(responseCode).message("fixture").body("".toResponseBody()).build()
        }.build()
        return RestApi(SyncthingSession("127.0.0.1:1", "fixture", "fixture"), client)
    }

    private inner class Fixture {
        val selection = SelectionStore(File(tmp.root, "selection.json"))
        val catalogue = Catalogue(File(tmp.root, "catalogue.json"), File(tmp.root, "library"))
        val local = Removals(selection, catalogue, staging)
        val library = catalogue.targetDirectory(id)
        val folder = File(tmp.root, folderDirName(id))
        val copy = File(library, "video.mkv")
        val marker = File(folder, ".stfolder/avoska-pending-accept")

        fun prepare() {
            marker.parentFile!!.mkdirs()
            savePendingFolderAccept(folder, "peer")
            library.mkdirs()
            copy.writeText("copy")
            catalogue.put(id, FileIdentity(copy.name, 4, "2026-01-01T00:00:00Z", "v1", "hash"))
            catalogue.flush()
            parts += StagedFile(id, copy.name, 3, busy = false)
            selection.set(id, "", true)
            assertTrue(selection.beginFolderRemoval(id))
        }

        fun finish(rest: RestApi = api(), save: () -> Boolean = { true }) {
            finishFolderRemoval(rest, folder, selection, id) {
                assertFalse(library.exists())
                assertFalse(folder.exists())
                assertFalse(configured)
                assertEquals(setOf(id), selection.folderRemovals())
                events += "cache"
                save()
            }
        }

        fun assertRemoved() {
            assertFalse(folder.exists())
            assertFalse(library.exists())
            assertTrue(catalogue.entries(id).isEmpty())
            assertTrue(parts.isEmpty())
            assertTrue(selection.snapshot(id).rules.isEmpty())
            assertTrue(selection.folderRemovals().isEmpty())
            assertFalse(configured)
        }
    }

    @Test
    fun localRemovalFinishesOfflineAndHttp500KeepsJournalAndMarkerForRetry() {
        val before = Fixture()
        before.prepare()
        assertTrue(Fixture().local.removeFolderData(id))
        assertTrue(before.marker.isFile)
        assertEquals(setOf(id), Fixture().selection.folderRemovals())
        responseCode = 500
        assertThrows(RestHttpError::class.java) { Fixture().finish() }
        assertTrue(before.marker.isFile)
        assertEquals(listOf("staged", "config"), events)
        responseCode = 200
        val after = Fixture()
        assertTrue(after.local.removeFolderData(id))
        after.finish()
        assertEquals(listOf("staged", "config", "staged", "config", "cache"), events)
        Fixture().assertRemoved()
    }

    @Test
    fun repeatsAfterEveryInterruptedStep() {
        val before = Fixture()
        before.prepare()
        assertTrue(before.copy.delete())
        val afterUnlink = Fixture()
        assertTrue(afterUnlink.catalogue.entries(id).isEmpty())
        parts.clear()
        // The process died after discarding the parts and before deleting the library directory.
        assertTrue(afterUnlink.local.removeFolderData(id))
        assertThrows(ProcessDeath::class.java) { afterUnlink.finish(api { throw ProcessDeath() }) }
        assertTrue(before.marker.exists())
        assertThrows(ProcessDeath::class.java) {
            Fixture().finish { throw ProcessDeath() }
        }
        assertFalse(before.folder.exists())
        assertThrows(IllegalStateException::class.java) { Fixture().finish { false } }
        assertEquals(setOf(id), Fixture().selection.folderRemovals())
        Fixture().finish()
        Fixture().assertRemoved()
    }

    @Test
    fun deathAfterTheCacheWasSavedStillReplaysTheDelete() {
        val before = Fixture()
        before.prepare()
        val cache = StatusCache(File(tmp.root, "status.json"))
        cache.save(CachedStatus("phone", emptyList(), listOf(SharedFolder(id, "Media", 0)), indexedFolders = setOf(id)))
        assertTrue(before.local.removeFolderData(id))
        val cleared = CachedStatus("phone", emptyList(), emptyList())

        assertThrows(ProcessDeath::class.java) {
            before.finish {
                cache.save(cleared)
                throw ProcessDeath()
            }
        }
        assertEquals(cleared, StatusCache(File(tmp.root, "status.json")).load())
        assertEquals(setOf(id), Fixture().selection.folderRemovals())

        val restarted = Fixture()
        assertTrue(restarted.local.removeFolderData(id))
        restarted.finish { true }
        assertEquals(2, events.count { it == "config" })
        Fixture().assertRemoved()
    }

    @Test
    fun removalDiscardsTheProductionAcceptMarkerRenamedBySyncthing() {
        val before = Fixture()
        before.prepare()
        val configuredFolder = ConfigFolder(id, "Media", before.folder.path, listOf("peer"), paused = true)
        assertTrue(hasPendingFolderAccept(configuredFolder))
        assertTrue(before.local.removeFolderData(id))
        val renamed = File(before.folder, ".stfolder.removed-test/avoska-pending-accept")
        assertThrows(ProcessDeath::class.java) {
            before.finish(api {
                assertTrue(before.marker.parentFile!!.renameTo(requireNotNull(renamed.parentFile)))
                throw ProcessDeath()
            })
        }
        assertEquals("peer", renamed.readText())

        Fixture().finish()
        assertFalse(renamed.exists())
        Fixture().assertRemoved()
    }

    @Test
    fun busyPartKeepsJournalAndUnlinksOrphanSymlinkWithoutFollowingIt() {
        val f = Fixture()
        f.prepare()
        val outside = File(tmp.root, "outside").apply { writeText("keep") }
        val link = File(f.library, "link")
        Files.createSymbolicLink(link.toPath(), outside.toPath())
        parts[0] = parts[0].copy(busy = true)
        assertFalse(f.local.removeFolderData(id))
        assertTrue(link.exists())
        assertTrue(configured)
        assertEquals(setOf(id), f.selection.folderRemovals())
        parts[0] = parts[0].copy(busy = false)
        assertTrue(Fixture().local.removeFolderData(id))
        assertFalse(link.exists())
        assertEquals("keep", outside.readText())
        Fixture().finish()
        Fixture().assertRemoved()
    }

    @Test
    fun failedUnlinkLeavesJournalUntilRetry() {
        val f = Fixture()
        f.prepare()
        assertTrue(f.copy.delete())
        assertTrue(f.copy.mkdir())
        File(f.copy, "unexpected").writeText("blocks unlink of the recorded path")

        assertFalse(f.local.removeFolderData(id))
        assertEquals(setOf(id), Fixture().selection.folderRemovals())
        assertTrue(configured)
        assertTrue(Fixture().local.removeFolderData(id))
        Fixture().finish()
        Fixture().assertRemoved()
    }

    private class ProcessDeath : Error()
}
