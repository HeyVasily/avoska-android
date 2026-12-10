package app.avoska.transfer

import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.avoska.AvoskaApp
import app.avoska.MainActivity
import app.avoska.engine.FileRef
import app.avoska.engine.addLocalIndexFolder
import app.avoska.engine.parseConnectedDevices
import app.avoska.engine.waitUntil
import app.avoska.syncthing.bridge.Bridge
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** Seeds pending work for the UIDT lifecycle tests run by dev/instrumented-tests.sh. */
@RunWith(AndroidJUnit4::class)
class UidtIndexFixture {
    @Test
    fun selectAnIndexedFileWithNoConnectedPeer() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as AvoskaApp
        val engine = app.container().engine
        val directory = File(app.filesDir, "uidt-index-fixture")
        check(directory.isDirectory || directory.mkdirs())
        val file = File(directory, "file.txt").apply {
            if (!exists()) writeText("Pending UIDT fixture")
        }
        val ref = FileRef("uidt-handoff", file.name)

        ActivityScenario.launch(MainActivity::class.java).use {
            val api = addLocalIndexFolder(engine, ref.folderId, directory)
            waitUntil("Syncthing indexes the fixture file", 30_000) {
                runCatching {
                    val status = api.get("rest", "db", "status", query = mapOf("folder" to ref.folderId)).jsonObject
                    status["globalFiles"]?.jsonPrimitive?.int == 1
                }.getOrDefault(false)
            }
            check(engine.setKeep(ref, true))
            waitUntil("a selected file is missing from the app library", 30_000) {
                engine.status.value.pendingBytes == file.length()
            }
            check(parseConnectedDevices(api.get("rest", "system", "connections")).isEmpty())
        }
        waitUntil("Syncthing closes the seeded index", 60_000) { !Bridge.running() }
    }
}
