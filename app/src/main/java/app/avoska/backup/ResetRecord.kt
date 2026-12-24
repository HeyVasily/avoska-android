package app.avoska.backup

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager

/**
 * Whether Reset Avoska cleared this installation's data and no new identity went to the backup since.
 * Without its data the app cannot tell a reset from a reinstall whose restore failed, and only after a
 * reset may the backup lose the old identity. The state of this component holds the answer: Android
 * keeps it when the app's data is cleared and drops it when the app is removed. Nothing is ever sent
 * to the receiver.
 */
class ResetRecord : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = Unit

    companion object {
        fun isSet(context: Context): Boolean =
            context.packageManager.getComponentEnabledSetting(component(context)) == PackageManager.COMPONENT_ENABLED_STATE_ENABLED

        fun set(context: Context, reset: Boolean) = context.packageManager.setComponentEnabledSetting(
            component(context),
            if (reset) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DEFAULT,
            PackageManager.DONT_KILL_APP or PackageManager.SYNCHRONOUS,
        )

        private fun component(context: Context) = ComponentName(context.packageName, ResetRecord::class.java.name)
    }
}
