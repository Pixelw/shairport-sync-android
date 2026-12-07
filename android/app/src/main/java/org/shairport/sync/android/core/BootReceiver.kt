// SPDX-License-Identifier: MIT
package org.shairport.sync.android.core

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** 使用系统开机及升级广播恢复已启用的常驻监听。 */
class BootReceiver : BroadcastReceiver() {
    /** 收到系统启动事件后及时启动前台服务。 */
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        if ((action == Intent.ACTION_BOOT_COMPLETED || action == Intent.ACTION_MY_PACKAGE_REPLACED) &&
            context.getSharedPreferences("companion", 0).getBoolean("enabled", false)) {
            context.startForegroundService(Intent(context, SPSCompanionService::class.java))
        }
    }
}
