package id.rovadap.core.dap

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager

/**
 * Safely manages the disabled-by-default HOME activity alias and Lock Task pinning
 * for Dedicated DAP Mode.
 */
object HomeLauncherLockHelper {

    const val HOME_ALIAS_CLASS = "id.rovadap.player.ui.dap.DapHomeAlias"

    fun setHomeAliasEnabled(context: Context, enabled: Boolean) {
        try {
            val pm = context.packageManager
            val component = ComponentName(context.packageName, HOME_ALIAS_CLASS)
            val state = if (enabled) {
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            } else {
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED
            }
            pm.setComponentEnabledSetting(component, state, PackageManager.DONT_KILL_APP)
        } catch (_: Throwable) {
        }
    }

    fun tryStartLockTask(activity: Activity) {
        try {
            activity.startLockTask()
        } catch (_: Throwable) {
        }
    }

    fun tryStopLockTask(activity: Activity) {
        try {
            activity.stopLockTask()
        } catch (_: Throwable) {
        }
    }
}
