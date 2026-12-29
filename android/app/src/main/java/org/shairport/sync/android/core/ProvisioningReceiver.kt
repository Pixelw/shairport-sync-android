// SPDX-License-Identifier: MIT
package org.shairport.sync.android.core

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.AtomicFile
import android.util.Log
import androidx.core.content.edit
import java.io.File
import java.security.SecureRandom

/** 非导出的 ADB 首配入口；普通外部应用不能调用，不执行 root 操作。 */
class ProvisioningReceiver : BroadcastReceiver() {
    /** 在应用自己的 UID 下初始化材料，设备端 root 安装程序随后在设备内复制。 */
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == "org.shairport.sync.android.DISABLE_COMPANION") {
            context.getSharedPreferences("companion", 0).edit { putBoolean("enabled", false); putBoolean("inactive", true) }
            context.stopService(Intent(context, SPSCompanionService::class.java))
            return
        }
        val initialize = intent.action == "org.shairport.sync.android.INITIALIZE_PLAN_B"
        val enable = intent.action == "org.shairport.sync.android.ENABLE_PLAN_B"
        if (!initialize && !enable) return
        val pending = goAsync()
        Thread({
            synchronized(provisionLock) {
                try {
                    for (name in listOf("bridge.key", "manager.key")) {
                        val file = File(context.filesDir, name)
                        if (!file.isFile || file.length() != 32L) {
                            val key = ByteArray(32).also { SecureRandom().nextBytes(it) }
                            val atomic = AtomicFile(file)
                            val stream = atomic.startWrite()
                            try { stream.write(key); atomic.finishWrite(stream) }
                            catch (error: Exception) { atomic.failWrite(stream); throw error }
                            finally { key.fill(0) }
                        }
                    }
                    if (!enable) return@synchronized
                    val marker = AtomicFile(File(context.filesDir, "plan-b"))
                    val output = marker.startWrite()
                    try { output.write("1\n".toByteArray()); marker.finishWrite(output) }
                    catch (error: Exception) { marker.failWrite(output); throw error }
                    context.getSharedPreferences("manager", 0).edit { putBoolean("authorized", true) }
                    context.getSharedPreferences("companion", 0).edit { remove("inactive") }
                    context.startForegroundService(Intent(context, SPSCompanionService::class.java))
                } catch (_: Exception) {
                    Log.e("SPS-provision", "Plan B 初始化失败；请重新执行电脑修复脚本")
                } finally { pending.finish() }
            }
        }, "SPS-provision").start()
    }

    private companion object {
        val provisionLock = Any()
    }
}
