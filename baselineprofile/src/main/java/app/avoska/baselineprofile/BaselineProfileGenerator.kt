package app.avoska.baselineprofile

import android.content.Intent
import androidx.benchmark.macro.junit4.BaselineProfileRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The journey the Baseline Profile covers: start on the folder list of the demo scene, open a
 * folder and a folder inside it, come back, and switch the Files tabs.
 * Run with `./gradlew :app:generateBaselineProfile` (docs/ci.md#baseline-profile).
 */
@RunWith(AndroidJUnit4::class)
class BaselineProfileGenerator {
    @get:Rule
    val rule = BaselineProfileRule()

    @Test
    fun foldersAndFiles() = rule.collect(packageName = PACKAGE) {
        // A scene runs only in a fresh process.
        killProcess()
        startActivityAndWait(
            Intent(Intent.ACTION_MAIN)
                .setClassName(PACKAGE, "$PACKAGE.MainActivity")
                .putExtra("scene", "folders"),
        )
        device.open(By.text("Movies"), until = By.text("Series"))
        device.open(By.text("Series"), until = By.text("Episode 01.mkv"))
        device.pressBack()
        device.waitFor(By.text("Courses"))
        device.open(By.textStartsWith("On device"), until = By.text("Altai trip 2024.mp4"))
        device.open(By.text("All files"), until = By.text("Courses"))
        device.pressBack()
        device.waitFor(By.text("Books"))
    }

    private fun UiDevice.open(target: BySelector, until: BySelector) {
        waitFor(target)
        findObject(target).click()
        waitFor(until)
        waitForIdle()
    }

    private fun UiDevice.waitFor(selector: BySelector) {
        check(wait(Until.hasObject(selector), TIMEOUT_MILLIS)) { "not shown: $selector" }
    }

    private companion object {
        const val PACKAGE = "app.avoska"
        const val TIMEOUT_MILLIS = 10_000L
    }
}
