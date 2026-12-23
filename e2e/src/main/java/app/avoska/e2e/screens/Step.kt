package app.avoska.e2e.screens

import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiAutomatorTestScope
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
import androidx.test.uiautomator.textAsString
import java.io.File
import org.junit.rules.TestWatcher
import org.junit.runner.Description

/**
 * One screen step, started by dev/e2e/screen.py. All its waits share the limit in `limitMillis`; the one
 * that runs out names what it waited for, and the screen at that moment is kept in the APK's files.
 */
class Step : TestWatcher() {
    private var deadline = 0L
    private val files = InstrumentationRegistry.getInstrumentation().targetContext.filesDir

    fun argument(name: String): String =
        requireNotNull(InstrumentationRegistry.getArguments().getString(name)) { "no argument $name" }

    private fun left() = (deadline - SystemClock.uptimeMillis()).coerceAtLeast(0)

    /** The element whose text or content description is [text]. */
    fun UiAutomatorTestScope.see(text: String): UiObject2 =
        onElementOrNull(left()) { textAsString() == text || contentDescription?.toString() == text }
            ?: throw AssertionError("no element \"$text\" on screen")

    fun UiAutomatorTestScope.seeGone(text: String) {
        if (!device.wait(Until.gone(By.text(text)), left())) throw AssertionError("\"$text\" is still on screen")
    }

    /**
     * Puts [text] into the only text field. The field gets no focus, so no keyboard opens: a key pressed
     * while the keyboard is still starting is lost.
     */
    fun UiAutomatorTestScope.fill(text: String) {
        fun field(state: String, holds: (UiObject2) -> Boolean): UiObject2 =
            device.wait({ it.findObject(By.clazz("android.widget.EditText"))?.takeIf(holds) }, left())
                ?: throw AssertionError("no text field $state")
        field("on screen") { it.isEnabled }.text = text
        field("showing \"$text\"") { it.text == text }
    }

    override fun starting(description: Description) {
        files.listFiles()?.forEach { it.delete() }
        deadline = SystemClock.uptimeMillis() + argument("limitMillis").toLong()
    }

    override fun failed(e: Throwable, description: Description) {
        val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        device.takeScreenshot(File(files, "failure.png"))
        device.dumpWindowHierarchy(File(files, "failure.xml"))
    }
}
