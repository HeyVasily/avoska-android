package app.avoska.e2e.screens

import android.app.Instrumentation
import android.graphics.Point
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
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
 * `uiautomator dump`, for dev/e2e/screen.py. It holds one UiAutomation connection for the whole run.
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

    private class ChildNotRead : Exception()

    private fun read(): String {
        val deadline = SystemClock.uptimeMillis() + LIMIT_MILLIS
        while (true) {
            try {
                return readOnce(deadline)
            } catch (_: ChildNotRead) {
                Log.i("ScreenReader", "incomplete: an element could not be read")
                if (SystemClock.uptimeMillis() + QUIET_MILLIS >= deadline) return "incomplete"
            }
        }
    }

    private fun readOnce(deadline: Long): String {
        // Quiet since the request too: a change on its way after a tap has not been announced yet.
        SystemClock.sleep(QUIET_MILLIS)
        try {
            uiAutomation.waitForIdle(QUIET_MILLIS, deadline - SystemClock.uptimeMillis())
        } catch (_: TimeoutException) {
            return "busy"
        }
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
        put("bounds", node.boundsOn(display).run { "[$left,$top][$right,$bottom]" })
        for (index in 0 until node.childCount) {
            // Without this child the answer would claim that its elements are not on the screen.
            val child = node.getChild(index) ?: throw ChildNotRead()
            if (child.isVisibleToUser) write(child, display)
        }
        endTag(null, "node")
    }

    private fun AccessibilityNodeInfo.boundsOn(display: Rect) = Rect().also {
        getBoundsInScreen(it)
        if (!it.intersect(display)) it.setEmpty()
    }

    private companion object {
        val NOT_XML = Regex("[^\\t\\n\\r -\\uD7FF\\uE000-\\uFFFD]")
    }
}
