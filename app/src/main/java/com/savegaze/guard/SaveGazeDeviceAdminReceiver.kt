package com.savegaze.guard

import android.app.admin.DeviceAdminReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import com.savegaze.data.PreferencesManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Device Administrator receiver used to prevent casual uninstallation of SaveGaze
 * until the user passes the Master Password + 40-second Commitment Challenge.
 * When provisioned as Device Owner, also enforces OS-level uninstall block,
 * Safe Mode boot lock, and optional USB debugging (ADB) lock.
 */
class SaveGazeDeviceAdminReceiver : DeviceAdminReceiver() {
    override fun onEnabled(context: Context, intent: Intent) {
        val appCtx = context.applicationContext
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val prefs = PreferencesManager(appCtx)
                DeviceAdminHelper.syncDeviceOwnerPolicies(
                    appCtx,
                    tamperEnabled = prefs.getTamperGuardEnabled(),
                    blockAdbDebugging = prefs.getBlockAdbWhenProtected()
                )
            } finally {
                pending.finish()
            }
        }
    }

    override fun onDisableRequested(context: Context, intent: Intent): CharSequence {
        return "SaveGaze protection is active. Deactivating Device Admin will allow uninstalling content protection."
    }

    companion object {
        fun componentName(context: Context): ComponentName =
            ComponentName(context, SaveGazeDeviceAdminReceiver::class.java)
    }
}
