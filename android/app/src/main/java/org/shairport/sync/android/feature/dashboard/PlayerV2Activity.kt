// SPDX-License-Identifier: MIT
package org.shairport.sync.android.feature.dashboard

import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.IBinder
import android.view.View
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.setContent
import org.shairport.sync.android.core.SPSCompanionService
import org.shairport.sync.android.feature.settings.SettingsV2Activity

/** Compose 播放页：显示本机服务快照并转发用户操作，不管理原生播放进程。 */
class PlayerV2Activity : ComponentActivity(), SPSCompanionService.Observer {
    private var service: SPSCompanionService? = null
    private var bound = false
    private var automatic = false
    private var sessionObserved = false
    private val binding = object : ServiceConnection {
        /** 绑定成功后订阅服务主线程快照。 */
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            service = (binder as SPSCompanionService.LocalBinder).service()
            service?.observe(this@PlayerV2Activity)
        }

        /** 绑定丢失时立即禁用控制并保留最后显示信息。 */
        override fun onServiceDisconnected(name: ComponentName) {
            service?.unobserve(this@PlayerV2Activity)
            service = null

        }
    }

    /** 建立沉浸式 Compose 页面，恢复打开来源并启动后台监听。 */
    @Suppress("DEPRECATION")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (getSharedPreferences("companion", 0).getBoolean("inactive", false)) {
            android.widget.Toast.makeText(this, "接收服务由另一应用管理", android.widget.Toast.LENGTH_LONG).show()
            finish()
            return
        }
        automatic = savedInstanceState?.getBoolean("automatic")
            ?: intent.getBooleanExtra("automatic", false)
        sessionObserved = savedInstanceState?.getBoolean("sessionObserved") ?: false
        window.addFlags(
            WindowManager.LayoutParams.FLAG_FULLSCREEN or
                    WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or
                    WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
        )
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_FULLSCREEN or
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            /** 主动关闭时沿用当前会话的再次弹出抑制规则。 */
            override fun handleOnBackPressed() {
                service?.dismiss()
                finishAndRemoveTask()
            }
        })
        setContent {
            PlayerRoute(openSettings = {
                startActivity(Intent(this, SettingsV2Activity::class.java))
            })
        }
        if (!automatic && !getSharedPreferences("manager", 0).getBoolean("seen", false)) {
            startActivity(Intent(this, SettingsV2Activity::class.java))
        }
        startForegroundService(Intent(this, SPSCompanionService::class.java))
    }

    /** 保存打开来源及本页会话标记，使页面重建保持会话结束后的退出规则。 */
    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("automatic", automatic)
        outState.putBoolean("sessionObserved", sessionObserved)
        super.onSaveInstanceState(outState)
    }

    /** 应用图标和通知重用页面时更新为对应的打开来源。 */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        automatic = intent.getBooleanExtra("automatic", false)
        changed()
    }

    /** 页面可见时绑定并订阅后台监听服务。 */
    override fun onStart() {
        super.onStart()
        if (isFinishing) return
        bound =
            bindService(Intent(this, SPSCompanionService::class.java), binding, BIND_AUTO_CREATE)
    }

    /** 页面不可见时解除订阅和绑定，后台播放不受影响。 */
    override fun onStop() {
        service?.unobserve(this)
        if (bound) unbindService(binding)
        bound = false
        service = null
        super.onStop()
    }

    /** 将真实服务状态转换为不可变显示快照，不预测命令执行结果。 */
    override fun changed() {
        val current = service ?: return
        val state = current.playback()
        val expired = current.expired()
        if (expired && (automatic || sessionObserved)) {
            // 立即取消订阅，避免系统尚未回调 onStop 时挡住续播弹窗。
            current.unobserve(this)
            finish()
            return
        }
        // 会话结束前或宽限期内已打开的页面都应退出；结束后新开的等待页不受旧超时影响。
        if (!expired && state != null && state.session.isNotEmpty()) sessionObserved = true
    }
}
