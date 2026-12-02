/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.motorola.simswitch

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.SystemProperties
import android.util.Log

class BootCompletedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val hasEsim = SystemProperties.getBoolean(PROP_HW_ESIM, false)
        val isDualSim = SystemProperties.getBoolean(PROP_HW_DUALSIM, true)
        val enabled = hasEsim && !isDualSim

        runCatching {
                context.packageManager.setComponentEnabledSetting(
                    ComponentName(context, SimSwitchActivity::class.java),
                    if (enabled) {
                        PackageManager.COMPONENT_ENABLED_STATE_ENABLED
                    } else {
                        PackageManager.COMPONENT_ENABLED_STATE_DISABLED
                    },
                    PackageManager.DONT_KILL_APP,
                )
                Log.d(
                    TAG,
                    "SimSwitchActivity enabled=$enabled (esim=$hasEsim, dualsim=$isDualSim)",
                )
            }
            .onFailure { Log.e(TAG, "Failed to set SimSwitchActivity state", it) }
    }

    companion object {
        private const val TAG = "MotoSimSwitch"
        private const val PROP_HW_ESIM = "ro.vendor.hw.esim"
        private const val PROP_HW_DUALSIM = "ro.vendor.hw.dualsim"
    }
}
