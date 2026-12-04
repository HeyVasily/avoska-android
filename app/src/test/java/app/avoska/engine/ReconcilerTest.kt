package app.avoska.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ReconcilerTest {
    @Test
    fun onlyExplicitTombstonesHideHeldCopies() {
        val held = listOf("current", "old", "gone", "unsent", "directory", "unknown").associateWith { identity(it) }
        val updated = identity("current", version = "new", modTime = "2026-01-02T00:00:00Z")
        val indexed = listOf(
            indexed(updated),
            indexed(identity("old", hash = "different")),
            IndexedFile("gone", IndexState.DELETED),
            IndexedFile("unsent", IndexState.ABSENT),
            IndexedFile("directory", IndexState.OTHER),
        ).associateBy { it.name }
        val plan = Reconciler.plan(
            listOf(entry("current"), entry("old")), held, indexed,
            rules = mapOf("old" to true), manualRoots = emptySet(),
        )

        assertEquals(
            mapOf(
                "current" to LocalCopy.CURRENT,
                "old" to LocalCopy.OUTDATED,
                "unsent" to LocalCopy.CURRENT,
                "directory" to LocalCopy.CURRENT,
                "unknown" to LocalCopy.CURRENT,
            ),
            plan.local,
        )
        assertEquals(setOf("gone"), plan.tombstones)
        assertEquals(listOf(updated), plan.metadata)
        assertEquals(listOf("old"), plan.auto.map { it.path })
    }

    @Test
    fun moveMatchesSameHashAndSizeOnceInNameOrder() {
        val held = listOf("old/z", "old/a").associateWith { identity(it) }
        val tree = listOf(entry("new/z"), entry("new/a"), entry("new/b"), entry("new/changed"), entry("new/large", 20))
        val indexed = held.keys.associateWith { IndexedFile(it, IndexState.DELETED) }
        val candidates = Reconciler.matchCandidates(tree, held, indexed, active = setOf("new/changed"))
        val available = tree.map { indexed(identity(it.path, size = it.sizeBytes, hash = if (it.path == "new/changed") "changed" else "same")) }
            .associateBy { it.name }
        val plan = Reconciler.plan(
            tree, held, indexed + available,
            rules = mapOf("old" to true, "new" to true), manualRoots = emptySet(), active = setOf("new/a"),
        )

        assertEquals(listOf("new/z", "new/a", "new/b"), candidates)
        assertEquals(
            listOf("old/a" to "new/b", "old/z" to "new/z"),
            plan.moves.map { it.from to it.to.name },
        )
        assertEquals(listOf("new/a", "new/changed", "new/large"), plan.auto.map { it.path })
    }

    @Test
    fun renameFollowsASelectedFileOutsideItsOriginalRoot() {
        val after = identity("outside/movie")
        val plan = Reconciler.plan(
            tree = listOf(entry(after.name)),
            held = mapOf("picked/movie" to identity("picked/movie")),
            indexed = mapOf("picked/movie" to IndexedFile("picked/movie", IndexState.DELETED), after.name to indexed(after)),
            rules = mapOf("picked" to true),
            manualRoots = emptySet(),
        )

        assertEquals(listOf(LocalMove("picked/movie", after)), plan.moves)
        assertTrue(plan.auto.isEmpty())
    }

    @Test
    fun neverDownloadsAnUnkeptCopyAndDistinguishesManualFromAutomaticWork() {
        val plan = Reconciler.plan(
            tree = listOf(entry("manual/new"), entry("synced/new"), entry("unkept"), entry("manual/excluded")),
            held = mapOf("unkept" to identity("unkept")),
            indexed = mapOf("unkept" to indexed(identity("unkept", hash = "changed"))),
            rules = mapOf("manual" to true, "manual/excluded" to false, "synced" to true),
            manualRoots = setOf("manual"),
        )

        assertEquals(listOf("manual/new"), plan.manual.map { it.path })
        assertEquals(listOf("synced/new"), plan.auto.map { it.path })
        assertEquals(LocalCopy.OUTDATED, plan.local["unkept"])
    }

    private fun entry(path: String, size: Long = 10) = RemoteEntry(path, false, size, 0)
    private fun indexed(identity: FileIdentity) = IndexedFile(identity.name, IndexState.FILE, identity)
    private fun identity(
        name: String,
        size: Long = 10,
        hash: String = "same",
        version: String = "v1",
        modTime: String = "2026-01-01T00:00:00Z",
    ) = FileIdentity(name, size, modTime, version, hash)
}
