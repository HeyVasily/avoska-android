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
            rules = mapOf("old" to true),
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
        assertEquals(listOf("old"), plan.pending.map { it.path })
    }

    @Test
    fun pathsOfUnfinishedChangesFromThePhoneAreLeftToTheirChange() {
        // The phone renamed old/a to new/a; the computers already have it, so the index shows the rename.
        val held = mapOf("old/a" to identity("old/a"))
        val tree = listOf(entry("new/a"), entry("new/b"))
        val indexed = mapOf("old/a" to IndexedFile("old/a", IndexState.DELETED)) +
            tree.map { indexed(identity(it.path)) }.associateBy { it.name }
        val plan = Reconciler.plan(
            tree, held, indexed, rules = mapOf("old" to true, "new" to true), guarded = setOf("old/a", "new/a"),
        )

        assertEquals(emptyList<String>(), plan.tombstones.toList())
        assertEquals(emptyList<Any>(), plan.moves)
        assertEquals(listOf("new/b"), plan.pending.map { it.path })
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
            rules = mapOf("old" to true, "new" to true), active = setOf("new/a"),
        )

        assertEquals(listOf("new/z", "new/a", "new/b"), candidates)
        assertEquals(
            listOf("old/a" to "new/b", "old/z" to "new/z"),
            plan.moves.map { it.from to it.to.name },
        )
        assertEquals(listOf("new/a", "new/changed", "new/large"), plan.pending.map { it.path })
    }

    @Test
    fun renameFollowsASelectedFileOutsideItsOriginalRoot() {
        val after = identity("outside/movie")
        val plan = Reconciler.plan(
            tree = listOf(entry(after.name)),
            held = mapOf("picked/movie" to identity("picked/movie")),
            indexed = mapOf("picked/movie" to IndexedFile("picked/movie", IndexState.DELETED), after.name to indexed(after)),
            rules = mapOf("picked" to true),
        )

        assertEquals(listOf(LocalMove("picked/movie", after, carry = true)), plan.moves)
        assertTrue(plan.pending.isEmpty())
    }

    @Test
    fun plansEverySelectedFileAndNeverAnUnkeptCopy() {
        val plan = Reconciler.plan(
            tree = listOf(entry("picked/new"), entry("synced/new"), entry("unkept"), entry("picked/excluded"), entry("synced/old")),
            held = mapOf("unkept" to identity("unkept"), "synced/old" to identity("synced/old")),
            indexed = mapOf(
                "unkept" to indexed(identity("unkept", hash = "changed")),
                "synced/old" to indexed(identity("synced/old", hash = "changed")),
            ),
            rules = mapOf("picked" to true, "picked/excluded" to false, "synced" to true),
        )

        assertEquals(listOf("picked/new", "synced/new", "synced/old"), plan.pending.map { it.path })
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
