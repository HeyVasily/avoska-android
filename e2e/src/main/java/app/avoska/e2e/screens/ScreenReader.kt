package app.avoska.e2e.screens

import android.app.Instrumentation
import android.graphics.Point
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.os.Bundle
import android.util.Xml
import android.view.accessibility.AccessibilityNodeInfo
import java.io.IOException
import java.io.StringWriter
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.TimeoutException
import org.xmlpull.v1.XmlSerializer

private const val PORT = 21099
private const val QUIET_MILLIS = 500L
private const val LIMIT_MILLIS = 10_000L

/**
 * Answers every connection on the device's loopback with the active window's elements, in the format of
 * `uiautomator dump`, for dev/e2e/screen.py. It holds one UiAutomation connection for the whole run, so
 * it knows when the screen last changed and waits only for what is left of the quiet time.
 */
@Suppress("DEPRECATION") // isChecked and getRealSize: the replacements need API 36 or a window.
class ScreenReader : Instrumentation() {
    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        start()
    }

    override fun onStart() {
        uiAutomation
        ServerSocket(PORT, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            while (true) {
                server.accept().use { client ->
                    val answer = read()
                    try {
                        client.getOutputStream().write(answer.toByteArray())
                    } catch (_: IOException) {
                        // The runner's wait ran out.
                    }
                }
            }
        }
    }

    // Temporary probe: the tree at once and after 200, 500 and 1000 ms without a change.
    private fun read(): String {
        val start = android.os.SystemClock.uptimeMillis()
        var last = ""
        val report = StringBuilder()
        var first: Map<String, String>? = null
        for (quiet in listOf(0L, 200L, 500L, 1000L)) {
            try {
                if (quiet > 0) uiAutomation.waitForIdle(quiet, LIMIT_MILLIS)
            } catch (_: TimeoutException) {
                android.util.Log.i("ScreenProbe", "$report busy at $quiet")
                return "busy"
            }
            val waited = android.os.SystemClock.uptimeMillis() - start
            val tree = tree()
            val took = android.os.SystemClock.uptimeMillis() - start - waited
            val places = Regex("text=\"([^\"]+)\".*?bounds=\"([^\"]+)\"").findAll(tree).associate { it.groupValues[1] to it.groupValues[2] }
            val before = first
            if (before != null) {
                val moved = places.filter { (k, v) -> k in before && before[k] != v }.keys
                report.append(" | $quiet: same=${tree == last} moved=${moved.size} new=${(places.keys - before.keys).size} gone=${(before.keys - places.keys).size}")
            } else {
                report.append("0: nodes=${tree.split("<node").size - 1}")
            }
            report.append(" at=$waited took=$took")
            first = places
            last = tree
        }
        android.util.Log.i("ScreenProbe", report.toString())
        return last
    }

    private fun tree(): String {
        // The nodes come from the app, not from what earlier reads kept.
        uiAutomation.clearCache()
        val root = uiAutomation.rootInActiveWindow ?: return "no active window"
        val size = Point()
        targetContext.getSystemService(DisplayManager::class.java).getDisplay(0).getRealSize(size)
        val out = StringWriter()
        Xml.newSerializer().apply {
            setOutput(out)
            startTag(null, "hierarchy")
            write(root, Rect(0, 0, size.x, size.y))
            endTag(null, "hierarchy")
            endDocument()
        }
        return out.toString()
    }

    private fun XmlSerializer.write(node: AccessibilityNodeInfo, display: Rect) {
        fun put(name: String, value: Any?) {
            attribute(null, name, value?.toString().orEmpty().replace(NOT_XML, "."))
        }
        startTag(null, "node")
        put("text", node.text)
        put("resource-id", node.viewIdResourceName)
        put("class", node.className)
        put("package", node.packageName)
        put("content-desc", node.contentDescription)
        put("checkable", node.isCheckable)
        put("checked", node.isChecked)
        put("clickable", node.isClickable)
        put("enabled", node.isEnabled)
        put("focused", node.isFocused)
        put("bounds", Rect().also { node.getBoundsInScreen(it); it.intersect(display) }.run { "[$left,$top][$right,$bottom]" })
        for (index in 0 until node.childCount) {
            node.getChild(index)?.takeIf { it.isVisibleToUser }?.let { write(it, display) }
        }
        endTag(null, "node")
    }

    private companion object {
        val NOT_XML = Regex("[^\\t\\n\\r -\\uD7FF\\uE000-\\uFFFD]")
    }
}
