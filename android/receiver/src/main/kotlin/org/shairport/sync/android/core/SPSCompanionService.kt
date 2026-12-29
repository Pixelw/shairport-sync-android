// SPDX-License-Identifier: MIT
package org.shairport.sync.android.core

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioManager
import android.os.Binder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import androidx.core.content.edit
import org.json.JSONException
import org.json.JSONObject
import org.shairport.sync.android.R
import org.shairport.sync.android.feature.settings.SettingsV2Activity

/** 常驻桥接服务；生命周期与原生 SPS/NQPTP 完全独立。 */
class SPSCompanionService : Service(), CompanionConnection.Listener {
    internal companion object {
        private const val METADATA_GRACE_MS = 2_000L
        val active = kotlinx.coroutines.flow.MutableStateFlow<SPSCompanionService?>(null)
    }

    private val host get() = application as? ReceiverHost

    /** 播放页订阅的主线程状态观察接口。 */
    internal interface Observer {
        /** 播放状态或超时发生变化。 */
        fun changed()
    }

    /** 仅供同应用页面访问当前服务实例。 */
    internal inner class LocalBinder : Binder() {
        /** 返回承载此 Binder 的前台服务。 */
        fun service(): SPSCompanionService = this@SPSCompanionService
    }

    private val main = Handler(Looper.getMainLooper())
    private val observers = ArrayList<Observer>()
    private val binder = LocalBinder()
    private val lifecycle = SessionLifecycle()
    private lateinit var connection: CompanionConnection
    private lateinit var systemVolume: SystemVolumeEndpoint
    private var prefs: SharedPreferences? = null
    private var state: PlaybackState? = null
    private var artwork: Bitmap? = null
    private var connected = false
    @Volatile private var destroyed = false
    private var requestId = 0L
    private var pendingId = 0L
    private var pendingUntil = 0L
    private var message = ""
    private var savedSnapshot = "{}"
    private var lastSaved = 0L
    private var metadataMissingSince = -1L
    private val ticker = object : Runnable {
        /** 驱动单调时钟超时及界面进度，不持有唤醒锁。 */
        override fun run() {
            val before = lifecycle.deadline
            lifecycle.tick(SystemClock.elapsedRealtime())
            if (before != lifecycle.deadline) save()
            if (pendingId != 0L && SystemClock.elapsedRealtime() >= pendingUntil) {
                pendingId = 0; message = "发送端未确认操作"
            }
            notifyObservers()
        }
    }

    /** 建立通知后恢复会话标记并启动独立 IO 线程。 */
    override fun onCreate() {
        super.onCreate()
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel("companion", "AirPlay 播放状态", NotificationManager.IMPORTANCE_LOW))
        startForeground(1, notification())
        val preferences = getSharedPreferences("companion", MODE_PRIVATE)
        prefs = preferences
        preferences.edit { putBoolean("enabled", true) }
        val boot = Settings.Global.getInt(contentResolver, Settings.Global.BOOT_COUNT, -1)
        if (boot == preferences.getInt("boot", -2)) {
            lifecycle.session = preferences.getString("session", "").orEmpty()
            // 系统重建可恢复播放页；手动关闭标记仍优先抑制弹出。
            lifecycle.opened = ""
            lifecycle.dismissed = preferences.getString("dismissed", "").orEmpty()
            lifecycle.deadline = preferences.getLong("deadline", 0)
            lifecycle.expired = preferences.getBoolean("expired", false)
            savedSnapshot = preferences.getString("snapshot", "{}") ?: "{}"
            try { state = PlaybackState(JSONObject(savedSnapshot), SystemClock.elapsedRealtime()) }
            catch (_: Exception) { }
            lifecycle.disconnect(SystemClock.elapsedRealtime())
        }
        preferences.edit { putInt("boot", boot) }
        lifecycle.tick(SystemClock.elapsedRealtime())
        connection = CompanionConnection(this, this)
        connection.start()
        systemVolume = SystemVolumeEndpoint(this, getSystemService(AudioManager::class.java))
        systemVolume.start()
        active.value = this
        scheduleTick()
    }

    /** 请求系统在资源允许时重建服务；不承诺强行停止后的恢复。 */
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    /** 仅提供给同 App Activity 的本地绑定。 */
    override fun onBind(intent: Intent?): IBinder = binder

    /** 关闭 socket 唤醒 IO，并移除本服务注册的回调。 */
    override fun onDestroy() {
        active.value = null
        systemVolume.close()
        destroyed = true
        save()
        connection.close()
        main.removeCallbacksAndMessages(null)
        observers.clear()
        super.onDestroy()
    }

    private fun standaloneIntent() = checkNotNull(packageManager.getLaunchIntentForPackage(packageName))

    private fun notification(): Notification {
        val open = PendingIntent.getActivity(this, 0,
            host?.playerIntent(false) ?: standaloneIntent().putExtra("automatic", false),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, "companion").setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("Shairport Sync Android").setContentText("正在监听本机 AirPlay 播放状态")
            .setOngoing(true).setContentIntent(open).setShowWhen(false).build()
    }

    private fun save() {
        val preferences = prefs ?: return
        preferences.edit {
            putString("session", lifecycle.session).putString("opened", lifecycle.opened)
                .putString("dismissed", lifecycle.dismissed).putLong("deadline", lifecycle.deadline)
                .putBoolean("expired", lifecycle.expired).putString("snapshot", savedSnapshot)
        }
        lastSaved = SystemClock.elapsedRealtime()
    }

    private fun scheduleTick() {
        main.removeCallbacks(ticker)
        if (destroyed) return
        val now = SystemClock.elapsedRealtime()
        var next = Long.MAX_VALUE
        if (observers.isNotEmpty() && connected && state?.state == "playing") next = now + 250
        if (lifecycle.deadline != 0L) next = minOf(next, lifecycle.deadline)
        if (pendingId != 0L) next = minOf(next, pendingUntil)
        if (next != Long.MAX_VALUE) main.postDelayed(ticker, (next - now).coerceAtLeast(0))
    }

    private fun notifyObservers() {
        host?.playbackChanged(state?.session.orEmpty(), connected && state?.state == "playing", lifecycle.expired)
        if (observers.isNotEmpty()) ArrayList(observers).forEach { it.changed() }
        scheduleTick()
    }

    /** 订阅主线程快照并立即通知一次。 */
    internal fun observe(observer: Observer) { observers.add(observer); observer.changed(); scheduleTick() }
    /** 移除页面快照订阅。 */
    internal fun unobserve(observer: Observer) { observers.remove(observer); scheduleTick() }
    /** 返回当前播放快照，尚未收到数据时为空。 */
    internal fun playback(): PlaybackState? = state
    /** 返回当前已解码封面。 */
    internal fun artwork(): Bitmap? = artwork
    /** 返回桥接是否已收到有效快照。 */
    internal fun connected(): Boolean = connected
    /** 返回当前会话是否已结束并超过退出时限。 */
    internal fun expired(): Boolean = lifecycle.expired
    /** 返回控制请求是否仍在等待确认。 */
    internal fun pending(): Boolean = pendingId != 0L
    /** 返回可供页面显示的操作提示。 */
    internal fun message(): String = message
    /** 记录用户关闭当前会话并保存恢复状态。 */
    internal fun dismiss() { lifecycle.dismiss(); save() }

    /** 验证当前会话后入队控制命令，不提前修改播放状态。 */
    internal fun command(command: String) {
        val current = state ?: return
        if (!connected || pendingId != 0L || lifecycle.deadline != 0L || lifecycle.expired) return
        try {
            val id = ++requestId
            val value = JSONObject().put("id", id).put("session", current.session).put("command", command)
            if (connection.command(value)) {
                pendingId = id; pendingUntil = SystemClock.elapsedRealtime() + 5000
                message = ""
            } else message = "连接不可用"
        } catch (_: Exception) { message = "无法发送操作" }
        notifyObservers()
    }

    private fun stabilizeMetadata(value: JSONObject, now: Long): PlaybackState {
        val next = PlaybackState(value, now)
        val previous = state
        // 切歌时发送端可能先清空文字，再分批发送新曲目信息。
        val missing = previous != null && next.session.isNotEmpty() && previous.session == next.session &&
            next.state != "stopped" && ((previous.title.isNotEmpty() && next.title.isEmpty()) ||
                (previous.artist.isNotEmpty() && next.artist.isEmpty()))
        if (!missing) {
            metadataMissingSince = -1
            return next
        }
        if (metadataMissingSince < 0) metadataMissingSince = now
        if (now - metadataMissingSince >= METADATA_GRACE_MS) return next
        // 短暂保留整组旧文字，避免混搭新歌名和旧艺术家。进度和控制继续使用新快照。
        return try {
            checkNotNull(previous)
            value.put("title", previous.title).put("artist", previous.artist).put("album", previous.album)
            PlaybackState(value, now, originalMetadata = false)
        } catch (_: JSONException) { next }
    }

    /** IO 线程收到快照后，仅在主线程更新会话与界面。 */
    override fun state(state: JSONObject) {
        main.post {
            if (destroyed) return@post
            val next = stabilizeMetadata(state, SystemClock.elapsedRealtime())
            val previous = this.state
            val same = previous != null && previous.session == next.session
            val terminal = next.state == "stopped"
            // 结束后的空快照不覆盖最后歌曲；新会话则清除旧封面。
            if (!same || (!terminal && previous.cover != next.cover)) artwork = null
            val changed = !connected || !same || previous.state != next.state
            if (pendingId != 0L && previous != null &&
                (previous.state != next.state || previous.title != next.title || !same)) {
                pendingId = 0; message = ""
            }
            if (!terminal || !same) {
                this.state = next; savedSnapshot = state.toString()
            } else {
                try {
                    val retained = JSONObject(savedSnapshot)
                    retained.put("state", "stopped").put("controls", 0).put("connection", next.connection)
                    this.state = PlaybackState(retained, SystemClock.elapsedRealtime())
                    savedSnapshot = retained.toString()
                } catch (_: Exception) { this.state = next }
            }
            connected = true
            if (changed && pendingId == 0L) message = ""
            if (!terminal && next.cover == 0L) artwork = null
            val launch = lifecycle.update(next.session, next.state, SystemClock.elapsedRealtime())
            if (changed || launch || SystemClock.elapsedRealtime() - lastSaved >= 5000) save()
            if (launch && host != null) {
                host?.requestPlayer(next.session, SettingsV2Activity.visible)
            } else if (launch && observers.isEmpty() && !SettingsV2Activity.visible) {
                val intent = standaloneIntent().putExtra("automatic", true)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                startActivity(intent)
            }
            notifyObservers()
        }
    }

    /** 在 IO 线程按尺寸采样解码封面，避免主线程解码和超大位图。 */
    override fun cover(generation: Long, bytes: ByteArray) {
        var decoded: Bitmap? = null
        try {
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
            if (options.outWidth <= 0 || options.outHeight <= 0) return
            options.inSampleSize = 1
            while (maxOf(options.outWidth, options.outHeight) / options.inSampleSize > 768) options.inSampleSize *= 2
            options.inJustDecodeBounds = false
            options.inPreferredConfig = Bitmap.Config.RGB_565
            decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        } catch (_: RuntimeException) { }
        catch (_: OutOfMemoryError) { }
        val bitmap = decoded
        main.post {
            if (destroyed) return@post
            val current = state
            if (current != null && current.cover == generation && bitmap != null) {
                artwork = bitmap; notifyObservers()
            }
        }
    }

    /** 通信中断只影响显示与控制，沿用已有退出截止时间。 */
    override fun disconnected() {
        main.post {
            if (destroyed) return@post
            val current = state
            if (connected && current != null) {
                try {
                    val frozen = JSONObject(savedSnapshot)
                    frozen.put("positionMs", current.positionAt(SystemClock.elapsedRealtime(), true))
                    state = PlaybackState(frozen, SystemClock.elapsedRealtime())
                    savedSnapshot = frozen.toString()
                } catch (_: Exception) { }
            }
            connected = false; pendingId = 0
            message = "与 SPS 的连接已中断"
            lifecycle.disconnect(SystemClock.elapsedRealtime())
            save(); notifyObservers()
        }
    }

    /** 请求回执只反映发送过程，播放状态仍等待发送端快照。 */
    override fun result(result: JSONObject) {
        main.post {
            if (destroyed) return@post
            if (result.optLong("id") != pendingId || pendingId == 0L) return@post
            if (result.optString("result") != "dispatched") {
                pendingId = 0; message = "发送端不支持此操作或会话已结束"
            }
            notifyObservers()
        }
    }


}
