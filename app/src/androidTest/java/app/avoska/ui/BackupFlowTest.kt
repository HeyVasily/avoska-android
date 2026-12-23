package app.avoska.ui

import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.core.app.ActivityOptionsCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.avoska.AppSettings
import app.avoska.R
import app.avoska.backup.IdentityStore
import app.avoska.backup.PendingRestore
import app.avoska.backup.SettingsBackup
import app.avoska.engine.DemoData
import app.avoska.engine.DemoSyncEngine
import app.avoska.engine.SelectionStore
import app.avoska.ui.settings.BackupFlow
import app.avoska.ui.settings.BackupFlowViewModel
import app.avoska.ui.theme.AvoskaTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** Save backup… and Restore from backup… on the screen, with a real file and Android's own encryption. */
@RunWith(AndroidJUnit4::class)
class BackupFlowTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val dir by lazy { File(compose.activity.cacheDir, "backup-flow-test") }
    private val file by lazy { File(dir, "picked") }
    private val pending by lazy { PendingRestore(File(dir, "restore.json")) }
    private val launched = mutableListOf<Any?>()

    @Before
    fun prepare() {
        dir.deleteRecursively()
        File(dir, "syncthing").mkdirs()
        File(dir, "syncthing/cert.pem").writeText("own")
        File(dir, "syncthing/key.pem").writeText("key")
    }

    @After
    fun clean() {
        scope.cancel()
        dir.deleteRecursively()
    }

    private fun text(id: Int, vararg args: Any) = compose.activity.getString(id, *args)

    private fun await(id: Int) = compose.waitUntil(30_000) { compose.onAllNodesWithText(text(id)).fetchSemanticsNodes().isNotEmpty() }

    /** The text the password field shows, not the one it holds. */
    private fun shownPassword() =
        compose.onNode(hasSetTextAction()).fetchSemanticsNode().config[SemanticsProperties.EditableText].text

    /** [ids]: the device ID of each certificate, by its text. */
    private fun show(firstRun: Boolean, ids: () -> Map<String, String>) {
        val model = BackupFlowViewModel(SettingsBackup(
            AppSettings(File(dir, "settings.properties")), DemoSyncEngine(scope, autoAdvance = false), SelectionStore(File(dir, "selection.json")), pending,
            identity = IdentityStore(File(dir, "syncthing"), pending), identityId = { ids()[it.cert] },
        ))
        // The file picker answers with [file].
        val registry = object : ActivityResultRegistry(), ActivityResultRegistryOwner {
            override val activityResultRegistry get() = this
            override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?) {
                launched += (input as? Array<*>)?.toList() ?: input
                dispatchResult(requestCode, Uri.fromFile(file))
            }
        }
        compose.setContent {
            KeyboardClosed { AvoskaTheme {
                CompositionLocalProvider(LocalActivityResultRegistryOwner provides registry) {
                    BackupFlow(model, firstRun)
                    Column {
                        TextButton(onClick = model::startSave) { Text("start save") }
                        TextButton(onClick = model::startRestore) { Text("start restore") }
                    }
                }
            } }
        }
    }

    @Test
    fun aBackupWithTheIdIsSavedAndRestoredWithTheChosenId() {
        val ids = mutableMapOf("own" to DemoData.THIS_DEVICE_ID)
        show(firstRun = true) { ids }
        compose.onNodeWithText("start save").performClick()
        compose.onNodeWithText(text(R.string.save)).assertIsEnabled()
        compose.onNodeWithText(text(R.string.save_backup_secrets)).performClick()
        compose.onNodeWithText(text(R.string.save)).assertIsNotEnabled()
        compose.onNodeWithText(text(R.string.backup_password_required_hint, 8)).assertIsDisplayed()
        compose.onNode(hasSetTextAction()).performTextInput("correct horse")
        assertFalse("the password shows", shownPassword().contains("horse"))
        compose.onNodeWithText(text(R.string.password_show)).performClick()
        assertEquals("correct horse", shownPassword())
        compose.onNodeWithText(text(R.string.save)).performClick()
        compose.waitUntil(30_000) { file.length() > 0 }
        assertEquals(listOf<Any?>("avoska-backup.avoska"), launched)
        assertFalse(file.readBytes().toString(Charsets.ISO_8859_1).contains("own"))

        // The same file on another phone: its ID is not the phone's.
        ids["own"] = DemoData.SCANNED_DEVICE_ID
        compose.onNodeWithText("start restore").performClick()
        await(R.string.restore_password_title)
        assertEquals(listOf("*/*"), launched.last())
        compose.onNode(hasSetTextAction()).performTextInput("wrong horse")
        compose.onNodeWithText(text(R.string.restore_password_action)).performClick()
        await(R.string.restore_password_wrong)
        assertFalse(pending.exists())
        compose.onNode(hasSetTextAction()).performTextReplacement("correct horse")
        compose.onNodeWithText(text(R.string.restore_password_action)).performClick()
        await(R.string.restore_title)
        compose.onNodeWithText(text(R.string.restore_action)).assertIsNotEnabled()
        compose.onNodeWithText(text(R.string.restore_keep_id_replaces_hint)).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.restore_new_id)).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.restore_keep_id)).performClick()
        compose.onNodeWithText(text(R.string.restore_action)).performClick()
        compose.waitUntil(30_000) { pending.read()?.localApplied == true }
        assertEquals("own", pending.read()?.secrets?.identity?.cert)
    }

    @Test
    fun aPlainBackupRestoresWithoutAQuestion() {
        show(firstRun = false) { mapOf("own" to DemoData.THIS_DEVICE_ID) }
        compose.onNodeWithText("start save").performClick()
        compose.onNodeWithText(text(R.string.save)).performClick()
        compose.waitUntil(30_000) { file.length() > 0 }
        assertEquals(listOf<Any?>("avoska-backup.json"), launched)
        compose.onNodeWithText("start restore").performClick()
        await(R.string.restore_title)
        compose.onNodeWithText(text(R.string.restore_keep_id)).assertDoesNotExist()
        compose.onNodeWithText(text(R.string.restore_action)).performClick()
        compose.waitUntil(30_000) { pending.read()?.localApplied == true }
    }
}
