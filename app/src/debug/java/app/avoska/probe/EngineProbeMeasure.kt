package app.avoska.probe

import android.os.Debug
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.Choreographer
import androidx.lifecycle.viewModelScope
import app.avoska.engine.Catalogue
import app.avoska.engine.RemoteIndex
import app.avoska.syncthing.bridge.Bridge
import app.avoska.ui.files.FilesViewModel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArrayBuilder
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.io.File
import java.lang.ref.Reference
import kotlin.concurrent.thread

/**
 * Debug-only measurement of large folders for dev/large-folders (docs/ci.md, "Large folders"): folder
 * reads, catalogue writes, heap, stalls of the main thread, and what the app's threads run. It is
 * off, and costs nothing, unless `files/debug-measure` exists when the process starts. Times are
 * milliseconds since the process started. Reads, writes and stalls also go to the log, which
 * outlives a crash.
 */
internal object EngineProbeMeasure {
    private const val TAG = "AvoskaMeasure"
    private const val HEAP_MILLIS = 10L
    private const val STALL_MILLIS = 100L
    private const val STACKS_MILLIS = 250L
    private const val KEPT = 5_000

    private class Read(val start: Long, val heap: Long) {
        var tree = 0L
        var end = 0L
        var entries = 0
        @Volatile var peak = heap
    }

    private class Timed(val at: Long, val millis: Long, val detail: String = "", val count: Long = 0)

    @Volatile var on = false
        private set

    private val lock = Any()
    private val runtime = Runtime.getRuntime()
    @Volatile private var reading: Read? = null
    @Volatile private var heapPeak = 0L
    private val reads = ArrayList<Read>()
    /** Times a folder was brought up to date without reading its list. */
    private val passes = ArrayList<Read>()
    private var published = 0
    private var publishedUnfetched = 0
    private val writes = ArrayList<Timed>()
    private val stalls = ArrayList<Timed>()
    private val lists = ArrayList<Timed>()
    private val busy = HashMap<String, Int>()

    private fun now() = SystemClock.uptimeMillis() - Process.getStartUptimeMillis()
    private fun heap() = runtime.totalMemory() - runtime.freeMemory()

    fun start() {
        on = true
        Log.i(TAG, "process ${Process.myPid()} maxHeap=${runtime.maxMemory()}")
        thread(name = "measure heap", isDaemon = true) {
            while (true) {
                val used = heap()
                if (used > heapPeak) heapPeak = used
                reading?.let { if (used > it.peak) it.peak = used }
                Thread.sleep(HEAP_MILLIS)
            }
        }
        thread(name = "measure main", isDaemon = true) {
            // With a full heap a sampler must not be what ends the app; it starts again.
            while (true) try { watchMain() } catch (_: OutOfMemoryError) { }
        }
        thread(name = "measure stacks", isDaemon = true) { watchStacks() }
    }

    /** Posts to the main thread and times the answer; a late one takes the stack that holds it up. */
    private fun watchMain() {
        val main = Handler(Looper.getMainLooper())
        val answer = Object()
        while (true) {
            var done = false
            val posted = SystemClock.uptimeMillis()
            var stack = ""
            main.post { synchronized(answer) { done = true; answer.notifyAll() } }
            synchronized(answer) {
                while (!done) {
                    answer.wait(STALL_MILLIS)
                    if (!done && (stack.isEmpty() || "app.avoska" !in stack)) stack = where(Looper.getMainLooper().thread.stackTrace)
                }
            }
            val millis = SystemClock.uptimeMillis() - posted
            if (millis >= STALL_MILLIS) {
                val stall = Timed(now(), millis, stack)
                keep(stalls, stall)
                Log.i(TAG, "stall ms=$millis at=${stall.at} in $stack")
            }
            Thread.sleep(20)
        }
    }

    /** The app's code each running thread is in, sampled; shows what the CPU time goes to. */
    private fun watchStacks() {
        while (true) {
            val stacks = try { Thread.getAllStackTraces() } catch (_: OutOfMemoryError) { emptyMap() }
            for ((thread, stack) in stacks) {
                if (thread.state != Thread.State.RUNNABLE || thread.name.startsWith("measure") || thread.name.startsWith("EngineProbe")) continue
                val own = stack.filter { it.className.startsWith("app.avoska.") }
                if (own.isEmpty()) continue
                val place = own.take(3).joinToString(" < ", transform = ::frame)
                synchronized(lock) { busy.merge(place, 1, Int::plus) }
            }
            Thread.sleep(STACKS_MILLIS)
        }
    }

    private fun frame(f: StackTraceElement) = "${f.className.removePrefix("app.avoska.")}.${f.methodName}:${f.lineNumber}"

    private fun where(stack: Array<StackTraceElement>): String =
        (stack.take(1) + stack.filter { it.className.startsWith("app.avoska.") }.take(5)).joinToString(" < ", transform = ::frame)

    private fun <T> keep(list: ArrayList<T>, item: T) = synchronized(lock) { if (list.size < KEPT) list += item }

    fun readStarted() {
        if (on) reading = Read(now(), heap())
    }

    fun treeRead(entries: Int) {
        reading?.let {
            it.tree = now()
            it.entries = entries
        }
    }

    fun readEnded() {
        val read = reading ?: return
        read.end = now()
        reading = null
        if (read.tree == 0L) return keep(passes, read)
        keep(reads, read)
        Log.i(TAG, "read end at=${read.end} ms=${read.end - read.start} entries=${read.entries} peak=${read.peak}")
    }

    /** A file was recorded; [fetched] blocks came from a computer for it. */
    fun published(fetched: Int) = synchronized(lock) {
        published++
        if (fetched == 0) publishedUnfetched++
    }

    fun catalogueWritten(file: File, startNanos: Long) {
        if (!on) return
        val write = Timed(now(), (System.nanoTime() - startNanos) / 1_000_000, count = file.length())
        keep(writes, write)
        Log.i(TAG, "catalogue write at=${write.at} ms=${write.millis} bytes=${write.count}")
    }

    /** Records each change of the number of rows on a Files screen, once its frame is drawn. */
    fun filesOpened(model: FilesViewModel) {
        if (!on) return
        model.viewModelScope.launch {
            model.uiState.map { it.rows?.size ?: -1 }.distinctUntilChanged().collect { rows ->
                Choreographer.getInstance().postFrameCallback { keep(lists, Timed(now(), 0, count = rows.toLong())) }
            }
        }
    }

    fun snapshot(reset: Boolean): JsonObject = synchronized(lock) {
        val answer = buildJsonObject {
            put("on", on)
            put("at", now())
            put("cpu", Process.getElapsedCpuTime())
            putJsonObject("heap") {
                put("max", runtime.maxMemory())
                put("used", heap())
                put("peak", heapPeak)
            }
            putJsonObject("process") {
                for (line in lines("/proc/self/status")) {
                    val (key, value) = line.split(':', limit = 2).takeIf { it.size == 2 } ?: continue
                    if (key in setOf("VmHWM", "VmRSS", "RssAnon")) put(key, value.trim().substringBefore(' ').toLong() * 1024)
                }
                for (line in lines("/proc/self/io")) {
                    val (key, value) = line.split(": ").takeIf { it.size == 2 } ?: continue
                    if (key in setOf("wchar", "write_bytes")) put(key, value.trim().toLong())
                }
            }
            putJsonObject("gc") {
                for (name in listOf("gc-count", "gc-time", "blocking-gc-count", "blocking-gc-time", "bytes-allocated")) {
                    put(name, Debug.getRuntimeStat("art.gc.$name").toLongOrNull())
                }
            }
            put("reading", reading != null)
            put("published", published)
            put("publishedUnfetched", publishedUnfetched)
            for ((name, items) in listOf("reads" to reads, "passes" to passes)) putJsonArray(name) {
                for (r in items) addJsonObject {
                    put("start", r.start)
                    put("tree", r.tree)
                    put("end", r.end)
                    put("entries", r.entries)
                    put("heap", r.heap)
                    put("peak", r.peak)
                }
            }
            putJsonArray("writes") { addTimed(writes, "bytes") }
            putJsonArray("stalls") { addTimed(stalls, null) }
            putJsonArray("lists") { addTimed(lists, "rows") }
            putJsonObject("busy") { busy.entries.sortedByDescending { it.value }.take(40).forEach { (place, n) -> put(place, n) } }
        }
        if (reset) {
            heapPeak = heap()
            listOf(reads, passes, writes, stalls, lists).forEach { it.clear() }
            busy.clear()
        }
        answer
    }

    private fun JsonArrayBuilder.addTimed(items: List<Timed>, count: String?) = items.forEach {
        addJsonObject {
            put("at", it.at)
            if (count != null) put(count, it.count)
            if (count != "rows") put("ms", it.millis)
            if (it.detail.isNotEmpty()) put("in", it.detail)
        }
    }

    private fun lines(path: String): List<String> = runCatching { File(path).readLines() }.getOrDefault(emptyList())

    /**
     * The steps of one folder read, apart from the engine: the time of each, or with [live] the heap
     * that its result keeps after a garbage collection.
     */
    fun readFolder(files: File, folder: String, live: Boolean): JsonObject = buildJsonObject {
        val names = Catalogue(File(files, "debug-no-catalogue"), File(files, "library"))
        fun kept(): Long {
            repeat(2) { runtime.gc(); System.runFinalization() }
            return heap()
        }
        var before = if (live) kept() else 0L
        var from = System.nanoTime()
        fun <T> step(name: String, work: () -> T): T {
            val result = work()
            if (live) {
                val after = kept()
                put(name, after - before)
                before = after
            } else {
                put(name, (System.nanoTime() - from) / 1_000_000)
                from = System.nanoTime()
            }
            return result
        }
        try {
            val list = step("bridge") { Bridge.readIndex(folder, "") }
            val index = step("pages") { RemoteIndex.read(list.revision(), list.count(), list::next) }
            val listed = step("names") { names.libraryNames(folder).let { inLibrary -> index.entries.filter { inLibrary(it.path) } } }
            step("unchanged") { check(Bridge.readIndex(folder, index.revision).unchanged()) }
            put("entries", listed.size)
            // Every result stays reachable until the last one is measured.
            Reference.reachabilityFence(list)
            Reference.reachabilityFence(index)
        } catch (e: Throwable) {
            put("error", e.toString().take(300))
        }
    }
}
