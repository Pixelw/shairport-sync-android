// SPDX-License-Identifier: MIT
package org.shairport.sync.android.feature.dashboard

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.database.ContentObserver
import android.graphics.Bitmap
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.text.format.DateFormat
import android.view.View
import android.view.WindowManager
import androidx.annotation.DrawableRes
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.setContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.ui.BiasAlignment
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.lerp
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.key
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Constraints
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.changedToDownIgnoreConsumed
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.graphics.scale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.shairport.sync.android.R
import org.shairport.sync.android.core.SPSCompanionService
import org.shairport.sync.android.feature.settings.SettingsV2Activity
import androidx.compose.foundation.combinedClickable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.channels.awaitClose
import java.util.Date
import java.util.Locale
import kotlin.math.exp
import kotlin.math.roundToInt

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

private data class PlayerSnapshot(val display: DisplaySnapshot = DisplaySnapshot(), val controls: ControlsSnapshot = ControlsSnapshot())

/** 播放数据仓库，仅在有可见播放器时订阅进度。 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
private class PlayerRepository {
    val snapshots = SPSCompanionService.active.flatMapLatest { current ->
        if (current == null) flowOf(PlayerSnapshot()) else callbackFlow {
            val observer = object : SPSCompanionService.Observer {
                /** 将服务变化转换为界面快照。 */
                override fun changed() { trySend(snapshot(current)) }
            }
            current.observe(observer)
            awaitClose { current.unobserve(observer) }
        }.conflate()
    }

    fun command(value: String) { SPSCompanionService.active.value?.command(value) }

    suspend fun lyrics(track: LyricsTrack?) = track?.loadLyrics().orEmpty()

    private fun snapshot(current: SPSCompanionService): PlayerSnapshot {
        val state = current.playback()
        val expired = current.expired()
        val waiting = state == null || expired || state.session.isEmpty()
        val online = current.connected()
        val stopped = waiting || !online || state?.state == "stopped"
        val playing = !waiting && state?.state == "playing"
        val mask = if (waiting) 0 else state?.controls ?: 0
        val usable = !stopped && !current.pending()
        val device = state?.device.orEmpty()
        val senderDisconnected = !waiting &&
            (state.connection == 0 || (state.connection < 0 && state.state == "stopped"))
        val display = DisplaySnapshot(
            title = if (waiting) "等待 AirPlay" else state!!.title.ifEmpty { "未知歌曲" },
            artist = if (waiting) "Shairport Sync Android" else state!!.artist.takeUnless { it.isBlank() },
            artwork = if (waiting) null else current.artwork(),
            track = state?.takeIf {
                !stopped && it.originalMetadata && it.title.isNotBlank() &&
                    it.artist.isNotBlank() && it.duration > 0
            }?.let { LyricsTrack(it.title.trim(), it.artist.trim(), it.duration) }
        )
        val controls = ControlsSnapshot(
            position = if (waiting) 0 else state!!.positionAt(
                SystemClock.elapsedRealtime(),
                online
            ),
            duration = if (waiting) 0 else state!!.duration,
            positionValid = !waiting && state!!.positionValid,
            playing = playing,
            previous = usable && mask and 32 != 0,
            transport = usable && mask and (if (playing) 2 else 1) != 0,
            next = usable && mask and 16 != 0,
            message = when {
                senderDisconnected -> "${device.ifBlank { "未知投放" }}设备已断开"
                !online -> "正在连接本机 SPS…"
                current.message().isNotEmpty() -> current.message()
                waiting -> "准备就绪"
                else -> device.ifBlank { "未知投放设备" }
            }
        )
        return PlayerSnapshot(display, controls)
    }
}

/** 共享播放器状态，切歌自动取消旧歌词请求。 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
private class PlayerViewModel(private val repository: PlayerRepository) : ViewModel() {
    val state = repository.snapshots.stateIn(viewModelScope, SharingStarted.WhileSubscribed(), PlayerSnapshot())
    val lyrics = state.map { it.display.track }.distinctUntilChanged().mapLatest { track ->
        track to repository.lyrics(track)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(), null to emptyList<Lyric>())
    fun command(value: String) = repository.command(value)
}

/** 宿主提供设置入口与长按行为，后台服务的生命周期独立于播放器。 */
@Composable
fun PlayerRoute(openSettings: () -> Unit, onLongPress: (() -> Unit)? = null) {
    val model = viewModel<PlayerViewModel> { PlayerViewModel(PlayerRepository()) }
    val state by model.state.collectAsStateWithLifecycle()
    val lyrics by model.lyrics.collectAsStateWithLifecycle()
    val controls = androidx.compose.runtime.rememberUpdatedState(state.controls)
    PlayerScreen(state.display, controls, openSettings, onLongPress,
        if (lyrics.first == state.display.track) lyrics.second else emptyList(), model::command)
}

private data class DisplaySnapshot(
    val title: String = "等待 AirPlay",
    val artist: String? = "Shairport Sync Android",
    val artwork: Bitmap? = null,
    val track: LyricsTrack? = null
)

private data class ControlsSnapshot(
    val position: Long = 0,
    val duration: Long = 0,
    val positionValid: Boolean = false,
    val playing: Boolean = false,
    val previous: Boolean = false,
    val transport: Boolean = false,
    val next: Boolean = false,
    val message: String = "正在连接本机 SPS…"
)

@Composable
private fun PlayerScreen(
    state: DisplaySnapshot,
    controlsState: State<ControlsSnapshot>,
    openSettings: () -> Unit,
    onLongPress: (() -> Unit)?,
    lyrics: List<Lyric>,
    command: (String) -> Unit
) {
    var controls by rememberSaveable { mutableStateOf(false) }
    var lastTouch by rememberSaveable { mutableLongStateOf(0L) }
    val blurred by produceState<Bitmap?>(null, state.artwork) {
        value =
            state.artwork?.let { art -> withContext(Dispatchers.Default) { gaussianBackdrop(art) } }
    }
    LaunchedEffect(controls, lastTouch) {
        if (controls) {
            delay((20_000 - (SystemClock.elapsedRealtime() - lastTouch)).coerceIn(0, 20_000))
            controls = false
        }
    }
    val clock = currentTimeText()
    val interaction = { lastTouch = SystemClock.elapsedRealtime() }
    val toggleControls = {
        controls = !controls
        interaction()
    }
    Box(
        Modifier
            .fillMaxSize()
            .background(Color(0xFF263945))
            .pointerInput(controls) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        if (controls && event.changes.any { it.changedToDownIgnoreConsumed() || it.changedToUpIgnoreConsumed() }) interaction()
                    }
                }
            }
            .combinedClickable(
                onLongClick = onLongPress,
                interactionSource = remember { MutableInteractionSource() }, indication = null,
                onClickLabel = if (controls) "隐藏播放控件" else "显示播放控件",
                onClick = toggleControls
            )
    ) {
        blurred?.let {
            Image(
                it.asImageBitmap(),
                null,
                Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop
            )
        }
        Box(Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = .18f)))
        // 子按钮会消费点击（禁用时也消费），背景只处理非按钮区域的显隐切换。
        // 切换曲目时同时丢弃旧状态与请求，控制界面切换不影响查询。
        PlayerLayout(state, controlsState, controls, clock, lyrics) {
            interaction()
            command(it)
        }
        if (controls) {
            Box(
                Modifier
                    .align(Alignment.TopEnd)
                    .padding(16.dp)
                    .size(50.dp)
                    .clip(CircleShape)
                    .background(Color.Black.copy(alpha = .5f))
                    .clickable(role = Role.Button, onClick = openSettings),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    painterResource(R.drawable.rounded_settings_24),
                    contentDescription = "设置",
                    modifier = Modifier.size(26.dp),
                    tint = Color.White
                )
            }
        }
        // 展示态的透明触摸层吞掉首次唤出手势，避免点到尚未显示的播放按钮。
        if (!controls) Box(
            Modifier
                .fillMaxSize()
                .combinedClickable(
                    onLongClick = onLongPress,
                    interactionSource = remember { MutableInteractionSource() }, indication = null,
                    onClickLabel = "显示播放控件", role = Role.Button, onClick = toggleControls
                )
                .semantics {
                    val artistSuffix = state.artist?.let { " · $it" }.orEmpty()
                    contentDescription = "$clock，${state.title}$artistSuffix，显示播放控件"
                })
    }
}

@Composable
private fun currentTimeText(): String {
    val context = androidx.compose.ui.platform.LocalContext.current
    val configuration = androidx.compose.ui.platform.LocalConfiguration.current
    fun formatTime() = DateFormat.getTimeFormat(context).format(Date())
    var text by remember(context, configuration) { mutableStateOf(formatTime()) }
    DisposableEffect(context, configuration) {
        val receiver = object : BroadcastReceiver() {
            /** 在系统分钟、时间或时区变化后更新显示。 */
            override fun onReceive(context: Context?, intent: Intent?) {
                text = formatTime()
            }
        }
        val formatObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
            /** 系统切换 12／24 小时制时更新显示。 */
            override fun onChange(selfChange: Boolean) {
                text = formatTime()
            }
        }
        context.registerReceiver(receiver, IntentFilter().apply {
            addAction(Intent.ACTION_TIME_TICK)
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
        })
        context.contentResolver.registerContentObserver(
            Settings.System.getUriFor(Settings.System.TIME_12_24), false, formatObserver
        )
        text = formatTime()
        onDispose {
            context.unregisterReceiver(receiver)
            context.contentResolver.unregisterContentObserver(formatObserver)
        }
    }
    return text
}

private const val CLOCK_AND_LYRICS_SP = 26

@Composable
private fun PlayerLayout(
    state: DisplaySnapshot,
    controlsState: State<ControlsSnapshot>,
    controls: Boolean,
    clock: String,
    lyrics: List<Lyric> = emptyList(),
    command: (String) -> Unit
) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val split = !controls && lyrics.isNotEmpty()
        val slide = remember { Animatable(0f) }
        val opacity = remember { Animatable(0f) }
        LaunchedEffect(split, state.track) {
            // 切歌或打开控件会取消当前过渡，避免旧歌词延迟出现。
            opacity.snapTo(0f)
            if (split) {
                slide.animateTo(1f, tween(350))
                opacity.animateTo(1f, tween(250))
            } else {
                slide.animateTo(0f, tween(250))
            }
        }
        val progress = slide.value
        val availableCoverHeight by animateDpAsState(
            (maxHeight - 48.dp - if (controls) 24.dp else 80.dp).coerceAtLeast(48.dp),
            tween(250), label = "availableCoverHeight"
        )
        val artworkRatio = state.artwork?.let { it.width.toFloat() / it.height } ?: 1f
        val fullWidth = minOf(availableCoverHeight * artworkRatio, (maxWidth - 48.dp).coerceAtLeast(1.dp))
        val columnWidth = minOf(fullWidth, maxWidth * .4f)
        val coverWidth = lerp(fullWidth, columnWidth, progress)
        val textWidth = lerp(maxWidth, columnWidth, progress)
        // 三个元素共用水平对齐进度，结束时左边缘距屏幕 24dp。
        val inset = 24.dp * progress
        if (split && progress == 1f) {
            key(lyrics) {
                LyricsPanel(lyrics, controlsState, Modifier
                    .fillMaxSize()
                    .padding(start = columnWidth + 48.dp, end = 20.dp)
                    .graphicsLayer { alpha = opacity.value })
            }
        }
        Artwork(state.artwork, Modifier
            .align(BiasAlignment(-progress, 0f))
            .padding(start = inset)
            .size(width = coverWidth, height = coverWidth / artworkRatio))
        AnimatedVisibility(
            !controls,
            Modifier
                .align(BiasAlignment(-progress, -1f))
                .padding(top = 24.dp, start = inset)
                .widthIn(max = textWidth),
            fadeIn(tween(250)),
            fadeOut(tween(250))
        ) {
            Label(clock, CLOCK_AND_LYRICS_SP, weight = FontWeight.Bold)
        }
        AnimatedVisibility(
            !controls,
            Modifier
                .align(BiasAlignment(-progress, 1f))
                .padding(start = inset)
                .widthIn(max = textWidth)
                .padding(vertical = 24.dp),
            fadeIn(tween(250)),
            fadeOut(tween(250))
        ) {
            val line = remember(state.title, state.artist) {
                buildAnnotatedString {
                    withStyle(SpanStyle(color = Color.White)) { append(systemHanText(state.title)) }
                    state.artist?.let { artist ->
                        withStyle(SpanStyle(color = Color.White.copy(alpha = .6f))) {
                            append(" · ")
                            append(systemHanText(artist))
                        }
                    }
                }
            }
            BasicText(
                line,
                Modifier
                    .clipToBounds()
                    .basicMarquee(iterations = Int.MAX_VALUE, velocity = 60.dp, repeatDelayMillis = 5500)
                    // 分栏后跑马灯的裁剪宽度与封面一致。
                    .padding(horizontal = 24.dp - inset),
                style = TextStyle(
                    fontSize = (22f - 4f * progress).sp,
                    fontFamily = Inter,
                    fontWeight = FontWeight.Bold
                ),
                maxLines = 1
            )
        }
        AnimatedVisibility(
            controls,
            Modifier.fillMaxSize(),
            fadeIn(tween(250)),
            fadeOut(tween(250))
        ) {
            // 仅在控件子树存在时订阅进度，隐藏过渡结束后展示态不读取该状态。
            val playback = controlsState.value
            Box(Modifier.fillMaxSize()) {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .fillMaxHeight(.74f)
                        .align(Alignment.BottomCenter)
                        .background(
                            Brush.verticalGradient(
                                listOf(
                                    Color.Transparent,
                                    Color.Black.copy(alpha = .70f)
                                )
                            )
                        )
                )
                Column(
                    Modifier
                        .align(Alignment.BottomCenter)
                        .padding(start = 24.dp, top = 24.dp, end = 24.dp)
                        .widthIn(max = 680.dp)
                        .fillMaxWidth()
                ) {
                    Label(
                        state.title,
                        28,
                        Modifier
                            .fillMaxWidth()
                            .clipToBounds()
                            .basicMarquee(iterations = Int.MAX_VALUE, velocity = 80.dp, repeatDelayMillis = 5500),
                        FontWeight.Bold
                    )
                    state.artist?.let { artist ->
                        Label(
                            artist,
                            19,
                            Modifier
                                .padding(top = 2.dp)
                                .fillMaxWidth()
                                .clipToBounds()
                                .basicMarquee(iterations = Int.MAX_VALUE, repeatDelayMillis = 5500),
                            color = Color.White.copy(alpha = .6f)
                        )
                    }
                    Spacer(Modifier.height(18.dp))
                    val fraction = if (playback.positionValid && playback.duration > 0)
                        (playback.position.toFloat() / playback.duration).coerceIn(0f, 1f) else 0f
                    Canvas(Modifier
                        .fillMaxWidth()
                        .height(5.dp)
                        .semantics {
                            contentDescription = "播放进度，只读"
                            progressBarRangeInfo = if (playback.positionValid && playback.duration > 0)
                                ProgressBarRangeInfo(
                                    fraction,
                                    0f..1f
                                ) else ProgressBarRangeInfo.Indeterminate
                        }) {
                        drawRoundRect(
                            Color.White.copy(alpha = .28f),
                            cornerRadius = CornerRadius(size.height)
                        )
                        if (fraction > 0) drawRoundRect(
                            Color.White,
                            size = Size(size.width * fraction, size.height),
                            cornerRadius = CornerRadius(size.height)
                        )
                    }
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(top = 6.dp),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Label(
                            if (playback.positionValid) formatTime(playback.position) else "—:—",
                            13,
                            color = Color.White.copy(alpha = .6f)
                        )
                        Label(
                            if (playback.positionValid && playback.duration > 0) "−${
                                formatTime(
                                    (playback.duration - playback.position).coerceAtLeast(
                                        0
                                    )
                                )
                            }" else "—:—", 13, color = Color.White.copy(alpha = .6f)
                        )
                    }
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(top = 4.dp),
                        horizontalArrangement = Arrangement.SpaceEvenly,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        TransportButton("上一首", R.drawable.round_fast_rewind_24, 52.dp, playback.previous) {
                            command("previous")
                        }
                        TransportButton(
                            if (playback.playing) "暂停" else "播放",
                            if (playback.playing) R.drawable.round_pause_24 else R.drawable.round_play_arrow_24,
                            56.dp,
                            playback.transport
                        ) {
                            command(if (playback.playing) "pause" else "play")
                        }
                        TransportButton("下一首", R.drawable.round_fast_forward_24, 52.dp, playback.next) {
                            command("next")
                        }
                    }
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .height(18.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Label(playback.message, 11, color = Color.White.copy(alpha = .7f))
                    }
                }
            }
        }
    }
}

@Composable
private fun Artwork(bitmap: Bitmap?, modifier: Modifier) {
    Box(
        modifier
            .shadow(18.dp, RoundedCornerShape(20.dp))
            .clip(RoundedCornerShape(20.dp))
            .background(Color(0xFF78909C)), contentAlignment = Alignment.Center
    ) {
        if (bitmap != null) Image(
            bitmap.asImageBitmap(),
            "专辑封面",
            Modifier.fillMaxSize(),
            contentScale = ContentScale.Fit
        )
        else Icon(
            painterResource(R.drawable.rounded_music_note_24),
            contentDescription = "暂无专辑封面",
            modifier = Modifier.fillMaxSize(.48f),
            tint = Color.White.copy(alpha = .65f)
        )
    }
}

private val Inter = FontFamily(
    Font(R.font.inter_regular, FontWeight.Normal),
    Font(R.font.inter_bold, FontWeight.Bold),
)

private fun systemHanText(text: String) = buildAnnotatedString {
    append(text)
    val han = PlayerFonts.HAN.matcher(text)
    while (han.find()) {
        addStyle(SpanStyle(fontFamily = FontFamily.SansSerif), han.start(), han.end())
    }
}

@Composable
private fun Label(
    text: String,
    size: Int,
    modifier: Modifier = Modifier,
    weight: FontWeight = FontWeight.Normal,
    color: Color = Color.White
) {
    val styledText = remember(text) { systemHanText(text) }
    BasicText(
        styledText, modifier, style = TextStyle(
            color = color, fontSize = size.sp, fontFamily = Inter, fontWeight = weight,
            fontFeatureSettings = "tnum"
        ), maxLines = 1
    )
}

@Composable
private fun TransportButton(
    description: String,
    @DrawableRes icon: Int,
    iconSize: Dp,
    enabled: Boolean,
    action: () -> Unit
) {
    Box(
        Modifier
            .size(width = 88.dp, height = 64.dp)
            .clip(RoundedCornerShape(16.dp))
            .clickable(enabled = enabled, role = Role.Button, onClick = action)
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center
    ) {
        Icon(
            painterResource(icon),
            contentDescription = null,
            modifier = Modifier.size(iconSize),
            tint = Color.White.copy(alpha = if (enabled) 1f else .3f)
        )
    }
}

private fun formatTime(milliseconds: Long): String {
    val seconds = milliseconds.coerceAtLeast(0) / 1_000
    return if (seconds >= 3_600) String.format(
        Locale.ROOT,
        "%d:%02d:%02d",
        seconds / 3_600,
        seconds / 60 % 60,
        seconds % 60
    )
    else String.format(Locale.ROOT, "%d:%02d", seconds / 60, seconds % 60)
}

// 在低分辨率封面上执行可分离高斯卷积，后台计算一次，不使用 API31 RenderEffect。
private fun gaussianBackdrop(art: Bitmap): Bitmap {
    val scale = 96f / maxOf(art.width, art.height)
    val width = (art.width * scale).roundToInt().coerceAtLeast(1)
    val height = (art.height * scale).roundToInt().coerceAtLeast(1)
    val small = art.scale(width, height, true)
    val source = IntArray(width * height)
    small.getPixels(source, 0, width, 0, 0, width, height)
    if (small !== art) small.recycle()
    val radius = 12
    val kernel = FloatArray(radius * 2 + 1) { i -> exp(-((i - radius) * (i - radius)) / 72f) }
    val sum = kernel.sum()
    for (i in kernel.indices) kernel[i] /= sum
    fun pass(input: IntArray, horizontal: Boolean): IntArray {
        return IntArray(input.size) { index ->
            val x = index % width
            val y = index / width
            var r = 0f;
            var g = 0f;
            var b = 0f
            for (k in -radius..radius) {
                val sx = if (horizontal) (x + k).coerceIn(0, width - 1) else x
                val sy = if (horizontal) y else (y + k).coerceIn(0, height - 1)
                val pixel = input[sy * width + sx]
                val weight = kernel[k + radius]
                r += (pixel shr 16 and 255) * weight
                g += (pixel shr 8 and 255) * weight
                b += (pixel and 255) * weight
            }
            android.graphics.Color.rgb(
                r.roundToInt().coerceIn(0, 255),
                g.roundToInt().coerceIn(0, 255),
                b.roundToInt().coerceIn(0, 255)
            )
        }
    }
    return Bitmap.createBitmap(
        pass(pass(source, true), false),
        width,
        height,
        Bitmap.Config.ARGB_8888
    )
}

@Preview(
    name = "展示态 · 800×480",
    widthDp = 800,
    heightDp = 480,
    showBackground = true,
    backgroundColor = 0xFF526C79
)
@Composable
private fun DisplayPreview() {
    PlayerLayout(
        DisplaySnapshot(title = "雨天", artist = "孙燕姿"),
        remember { mutableStateOf(ControlsSnapshot()) }, false, "9:03"
    ) {}
}

@Preview(
    name = "控制态 · 800×480",
    widthDp = 800,
    heightDp = 480,
    showBackground = true,
    backgroundColor = 0xFF526C79
)
@Composable
private fun ControlsPreview() {
    PlayerLayout(
        DisplaySnapshot(title = "FEVER DREAM", artist = "Alex Warren"),
        remember {
            mutableStateOf(
                ControlsSnapshot(
                    playing = true, position = 96_000, duration = 153_000, positionValid = true,
                    previous = true, transport = true, next = true, message = "iPhone"
                )
            )
        }, true, "9:03"
    ) {}
}

@Composable
private fun LyricsPanel(lines: List<Lyric>, playback: State<ControlsSnapshot>, modifier: Modifier) {
    val current by remember(lines, playback) {
        derivedStateOf {
            val snapshot = playback.value
            if (snapshot.positionValid) lines.activeLine(snapshot.position) else -1
        }
    }
    val measurer = rememberTextMeasurer()
    val normal = TextStyle(
        color = Color.White.copy(alpha = .56f),
        fontSize = CLOCK_AND_LYRICS_SP.sp, lineHeight = 33.sp, fontFamily = Inter,
        fontWeight = FontWeight.Normal
    )
    val highlighted = normal.copy(color = Color.White, fontWeight = FontWeight.Bold)
    BoxWithConstraints(modifier) {
        val minHeight = 80.dp
        val gap = 6.dp
        val maxLines = 3
        val target = current.coerceAtLeast(0)
        // 每句按实际换行数增高，用目标句的一半高度抵消列表顶部的半屏留白。
        val measured = measurer.measure(
            systemHanText(lines[target].text),
            style = if (current < 0) normal else highlighted,
            maxLines = maxLines, overflow = TextOverflow.Ellipsis,
            constraints = Constraints(maxWidth = constraints.maxWidth)
        )
        val offset = with(LocalDensity.current) {
            maxOf(minHeight.roundToPx(), measured.size.height + 2 * gap.roundToPx()) / 2
        }
        val list = rememberLazyListState(target, offset)
        LaunchedEffect(target, offset) {
            if (target == list.firstVisibleItemIndex + 1) list.animateScrollToItem(target, offset)
            else list.scrollToItem(target, offset)
        }
        LazyColumn(
            state = list,
            userScrollEnabled = false,
            contentPadding = PaddingValues(vertical = maxHeight / 2),
            modifier = Modifier.fillMaxSize()
        ) {
            items(lines.size) { index ->
                Box(
                    Modifier.fillMaxWidth().heightIn(min = minHeight).padding(vertical = gap),
                    contentAlignment = Alignment.CenterStart
                ) {
                    BasicText(
                        remember(lines, index) { systemHanText(lines[index].text) },
                        style = if (current == index) highlighted else normal,
                        maxLines = maxLines, overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}
