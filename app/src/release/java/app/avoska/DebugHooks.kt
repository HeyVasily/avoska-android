package app.avoska

import android.content.Context
import android.content.Intent
import app.avoska.engine.EngineTrace
import app.avoska.ui.Screen
import app.avoska.ui.files.FilesViewModel
import app.avoska.ui.pairing.SEARCH_MILLIS
import app.avoska.ui.pairing.SetupViewModel
import app.avoska.ui.settings.BackupFlowViewModel
import app.avoska.ui.settings.NetworkServersViewModel
import app.avoska.ui.settings.ResetViewModel
import app.avoska.ui.settings.SettingsViewModel
import app.avoska.ui.share.ShareViewModel

/** Release builds have no debug scenes. The debug source set has the real implementation. */
object DebugHooks {
    internal val engineTrace: EngineTrace = EngineTrace.NONE

    /** Only real encryption counts for a backup. */
    internal const val fakeBackupEncryption = false

    internal const val searchMillis = SEARCH_MILLIS

    @Suppress("UNUSED_PARAMETER")
    fun containerCreated(context: Context) = Unit

    @Suppress("UNUSED_PARAMETER")
    fun wantsDemo(intent: Intent): Boolean = false

    @Suppress("UNUSED_PARAMETER")
    fun startStack(container: AppContainer, intent: Intent): List<Screen>? = null

    @Suppress("UNUSED_PARAMETER")
    fun decorateOpen(context: Context, intent: Intent) = Unit

    @Suppress("UNUSED_PARAMETER")
    fun onNetworkServersViewModel(viewModel: NetworkServersViewModel) = Unit

    @Suppress("UNUSED_PARAMETER")
    fun onSettingsViewModel(viewModel: SettingsViewModel) = Unit

    @Suppress("UNUSED_PARAMETER")
    internal fun onSetupViewModel(viewModel: SetupViewModel) = Unit
    fun onBackupFlowViewModel(viewModel: BackupFlowViewModel) = Unit

    @Suppress("UNUSED_PARAMETER")
    fun onResetViewModel(viewModel: ResetViewModel) = Unit

    @Suppress("UNUSED_PARAMETER")
    fun onFilesViewModel(viewModel: FilesViewModel) = Unit

    @Suppress("UNUSED_PARAMETER")
    fun onShareViewModel(viewModel: ShareViewModel) = Unit
}
