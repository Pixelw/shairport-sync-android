// SPDX-License-Identifier: MIT
package org.shairport.sync.android.feature.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.os.Bundle
import android.view.Window
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import kotlinx.coroutines.delay
import org.shairport.sync.android.R
import org.shairport.sync.android.core.NativeManager
import java.util.Locale
import kotlin.math.roundToInt

private const val MIN_OFFSET_MS = -200
private const val MAX_OFFSET_MS = 200

/** 显示接收端设置，并通过原生管理接口执行操作。 */
class SettingsV2Activity : ComponentActivity() {
    private lateinit var manager: NativeManager
    private var status by mutableStateOf<Map<String, String>>(emptyMap())
    private var busy by mutableStateOf(false)
    private var message by mutableStateOf("")
    private var prompt by mutableStateOf<Prompt?>(null)

    /** 启用沉浸式全屏并初始化管理接口和设置主题。 */
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (getSharedPreferences("companion", 0).getBoolean("inactive", false)) {
            android.widget.Toast.makeText(this, "接收服务由另一应用管理", android.widget.Toast.LENGTH_LONG).show()
            finish()
            return
        }
        window.enterImmersiveMode()
        manager = NativeManager(applicationContext)
        getSharedPreferences("manager", 0).edit().putBoolean("seen", true).apply()
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(
                primary = Color(0xffb9e6d1), onPrimary = Color(0xff13372a),
                background = Color(0xff131b21), surface = Color(0xff202d35)
            )) { Settings() }
        }
    }

    /** 弹窗关闭后，窗口重新获得焦点时恢复沉浸式全屏。 */
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) window.enterImmersiveMode()
    }

    /** 设置可见期间阻止播放器自动覆盖正在编辑的页面。 */
    override fun onStart() {
        super.onStart()
        visibleCount++
        if (!busy) refresh()
    }

    /** 离开设置后恢复播放器的自动显示行为。 */
    override fun onStop() {
        visibleCount--
        super.onStop()
    }

    private fun work(label: String? = null, job: () -> String, done: (String) -> Unit = {}) {
        if (busy) return
        busy = true
        message = label?.let { "$it…" }.orEmpty()
        NativeManager.executor.execute {
            val result = runCatching(job)
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                busy = false
                message = result.exceptionOrNull()?.message ?: ""
                result.onSuccess(done)
            }
        }
    }

    private fun refresh() = work(job = {
        try {
            manager.operation("status")
        } catch (failure: Exception) {
            runOnUiThread { status = emptyMap() }
            throw failure
        }
    }) { text ->
        status = text.lineSequence().filter { '=' in it }
            .associate { it.substringBefore('=') to it.substringAfter('=') }
    }

    private fun operate(label: String, vararg args: String) {
        work(label, { manager.operation(*args) }) { refresh() }
    }

    private fun saveConfig(config: String, revision: String, done: () -> Unit) {
        work("校验并保存配置", {
            manager.operation("save-config", manager.writeData("config-candidate", config), revision, "no")
        }) {
            done()
            refresh()
        }
    }

    @Composable
    private fun Settings() {
        var page by rememberSaveable { mutableStateOf("home") }
        var draft by rememberSaveable { mutableStateOf("") }
        var saved by rememberSaveable { mutableStateOf("") }
        var revision by rememberSaveable { mutableStateOf("") }
        var nameEditor by rememberSaveable { mutableStateOf(false) }
        var name by rememberSaveable { mutableStateOf("") }
        var nameError by rememberSaveable { mutableStateOf<String?>(null) }
        var offset by rememberSaveable { mutableIntStateOf(0) }
        var initialOffset by rememberSaveable { mutableIntStateOf(0) }
        var latencyText by rememberSaveable { mutableStateOf("") }
        var latencyRevision by rememberSaveable { mutableStateOf("") }
        var displayedOffset by remember(status["config"]) { mutableStateOf<Int?>(null) }

        LaunchedEffect(status["config"], page, busy) {
            if (page == "home" && !busy && displayedOffset == null && status["config"].orEmpty().isNotEmpty()) {
                // 只读请求通过同一队列，避免与配置写入交错。
                val expected = status["config"]
                NativeManager.executor.execute {
                    val value = runCatching { manager.operation("read-config") }.getOrNull()
                    runOnUiThread {
                        if (!isDestroyed && value != null && status["config"] == expected &&
                            value.substringBefore('\n') == expected) {
                            displayedOffset = ConfigOffset(value.substringAfter('\n')).milliseconds
                        }
                    }
                }
            }
        }

        fun loadConfig() = work("加载配置", { manager.operation("read-config") }) {
            revision = it.substringBefore('\n')
            saved = it.substringAfter('\n')
            draft = saved
            page = "config"
        }

        fun back() {
            if (busy) return
            when {
                page == "home" -> finish()
                page == "config" && draft != saved -> confirm("放弃未保存的修改？", "返回后会丢弃本次编辑。", "放弃修改") {
                    page = "home"
                    refresh()
                }
                else -> {
                    page = "home"
                    refresh()
                }
            }
        }

        BackHandler { back() }
        Surface(color = MaterialTheme.colorScheme.background) {
            Column(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
                Row(Modifier.fillMaxWidth().height(54.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(
                        onClick = { back() },
                        enabled = !busy,
                        colors = IconButtonDefaults.iconButtonColors(contentColor = MaterialTheme.colorScheme.primary)
                    ) {
                        Icon(painterResource(R.drawable.rounded_arrow_back_24), contentDescription = "返回")
                    }
                    Text(when (page) {
                        "config" -> "完整配置"
                        "latency" -> "延迟校正"
                        "logs" -> "服务日志"
                        else -> "设置"
                    }, style = MaterialTheme.typography.titleLarge)
                    if (page == "latency") {
                        Spacer(Modifier.weight(1f))
                        TextButton(enabled = !busy && offset != initialOffset, onClick = {
                            runCatching { ConfigOffset(latencyText).update(offset) }
                                .onSuccess { config -> saveConfig(config, latencyRevision) { page = "home" } }
                                .onFailure { message = it.message.orEmpty() }
                        }) { Text("保存") }
                    }
                }
                if (busy && message.isNotEmpty()) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (message.isNotEmpty()) Text(message, Modifier.padding(vertical = 6.dp))
                when (page) {
                    "config" -> Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(draft, { draft = it }, Modifier.fillMaxWidth(),
                            enabled = !busy, minLines = 8, label = { Text("shairport-sync.conf") },
                            textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace))
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(enabled = !busy && draft != saved, onClick = {
                                saveConfig(draft, revision) { saved = draft; page = "home" }
                            }) { Text("保存") }
                            TextButton(enabled = !busy, onClick = {
                                if (draft != saved) confirm("重新加载", "放弃未保存的修改？", "重新加载") { loadConfig() }
                                else loadConfig()
                            }) { Text("重新加载") }
                            TextButton(enabled = !busy, onClick = {
                                confirm("恢复默认文本", "保存后才会写入配置。", "恢复默认文本") {
                                    work("读取默认配置", { assets.open("installer/default.conf").bufferedReader().use { it.readText() } }) { draft = it }
                                }
                            }) { Text("恢复默认文本") }
                        }
                    }
                    "latency" -> LatencyControls(offset, !busy) { offset = it }
                    "logs" -> Logs()
                    else -> Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        ServiceCard()
                        val installed = !status["version"].isNullOrEmpty() && status["version"] != "none"
                        BoxWithConstraints {
                            val wide = maxWidth >= 560.dp
                            val item = if (wide) Modifier.width((maxWidth - 10.dp) / 2) else Modifier.fillMaxWidth()
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                Card(item) {
                                    Setting("开机自动启动", null, installed) {
                                        Switch(status["boot"] == "on", { operate("保存开机启动设置", "boot", if (it) "yes" else "no") },
                                            enabled = installed && !busy && status["boot"] in setOf("on", "off"))
                                    }
                                    HorizontalDivider()
                                    Setting("AirPlay 名称", status["effective"], installed, {
                                        name = status["name"].orEmpty()
                                        nameError = null
                                        nameEditor = true
                                    })
                                    HorizontalDivider()
                                    Setting("延迟校正", displayedOffset?.let(::signed), installed, {
                                        work("读取延迟校正", { manager.operation("read-config") }) {
                                            latencyRevision = it.substringBefore('\n')
                                            latencyText = it.substringAfter('\n')
                                            initialOffset = ConfigOffset(latencyText).milliseconds
                                                .coerceIn(MIN_OFFSET_MS, MAX_OFFSET_MS)
                                            offset = initialOffset
                                            page = "latency"
                                        }
                                    })
                                }
                                Card(item) {
                                    Setting("完整配置", null, installed, { loadConfig() })
                                    HorizontalDivider()
                                    Setting("查看日志", null, true, { page = "logs" })
                                    HorizontalDivider()
                                    Setting("卸载服务", null, installed || manager.planB(), { uninstall() }, destructive = true)
                                }
                            }
                        }
                        TextButton(enabled = !busy, onClick = {
                            if (manager.planB()) refresh() else work(job = { manager.rootStatus() }) { refresh() }
                        }) { Text(if (manager.planB()) "刷新状态" else "检测 root / 刷新状态") }
                    }
                }
            }
        }

        if (nameEditor) ImmersiveAlertDialog(
            onDismissRequest = { nameEditor = false }, title = "修改 AirPlay 名称",
            text = {
                OutlinedTextField(name, { name = it; nameError = null },
                    label = { Text("留空使用配置中的名称") }, singleLine = true,
                    isError = nameError != null, supportingText = { nameError?.let { Text(it) } })
            },
            dismissButton = { TextButton(onClick = { nameEditor = false }) { Text("取消") } },
            confirmButton = { TextButton(onClick = {
                val value = name
                val validation = runCatching { manager.validateName(value) }
                if (validation.isFailure) {
                    nameError = validation.exceptionOrNull()?.message ?: "名称格式无效"
                } else {
                    nameEditor = false
                    work("保存名称", {
                        manager.operation("name", manager.writeData("name-candidate", value))
                    }) { refresh() }
                }
            }) { Text("保存") } }
        )
        prompt?.let { current ->
            ImmersiveAlertDialog(onDismissRequest = { prompt = null }, title = current.title,
                text = { Text(current.body) },
                dismissButton = current.action?.let { { TextButton(onClick = { prompt = null }) { Text("取消") } } },
                confirmButton = {
                    TextButton(onClick = { prompt = null; current.action?.invoke() }) { Text(current.label) }
                })
        }
    }

    @Composable
    private fun LatencyControls(offset: Int, enabled: Boolean, onOffsetChange: (Int) -> Unit) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(vertical = 32.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                Modifier.widthIn(max = 560.dp).fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                FilledTonalIconButton(
                    onClick = { onOffsetChange(offset - 1) },
                    enabled = enabled && offset > MIN_OFFSET_MS
                ) {
                    Icon(painterResource(R.drawable.rounded_remove_24), contentDescription = "减少 1 毫秒")
                }
                Slider(
                    value = offset.toFloat(),
                    onValueChange = { onOffsetChange(it.roundToInt()) },
                    modifier = Modifier.weight(1f),
                    enabled = enabled,
                    valueRange = MIN_OFFSET_MS.toFloat()..MAX_OFFSET_MS.toFloat()
                )
                FilledTonalIconButton(
                    onClick = { onOffsetChange(offset + 1) },
                    enabled = enabled && offset < MAX_OFFSET_MS
                ) {
                    Icon(painterResource(R.drawable.rounded_add_24), contentDescription = "增加 1 毫秒")
                }
            }
            Text(signed(offset), style = MaterialTheme.typography.headlineMedium)
        }
    }

    @Composable
    private fun ServiceCard() {
        val version = status["version"]
        val absent = version == "none"
        val outdated = !version.isNullOrEmpty() && !absent &&
            (version != manager.bundledVersion() || status["integrity"] == "damaged")
        val running = status["sps"] == "running" && status["nqptp"] == "running"
        val active = status["sps"] == "running" || status["nqptp"] == "running"
        val pending = status["config"] != status["applied"] || status["name"].orEmpty() != status["appliedName"].orEmpty()
        val state = when {
            version.isNullOrEmpty() -> "状态未知"
            absent -> "未安装"
            outdated -> "需要更新"
            running -> "运行中"
            active -> "部分运行"
            else -> "已停止"
        }
        Card(Modifier.fillMaxWidth()) {
            Row(
                Modifier.fillMaxWidth().padding(12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                FilledTonalIconButton(onClick = { refresh() }, enabled = !busy) {
                    Icon(
                        painterResource(R.drawable.rounded_settings_24),
                        contentDescription = "刷新服务状态",
                        modifier = Modifier.size(22.dp)
                    )
                }
                Column(Modifier.weight(1f)) {
                    Text("后台服务", style = MaterialTheme.typography.titleMedium)
                    Text(
                        if (version.isNullOrEmpty() || absent) state else "$state · $version",
                        modifier = Modifier.clipToBounds().basicMarquee(iterations = Int.MAX_VALUE),
                        maxLines = 1,
                        softWrap = false
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (absent || outdated) {
                        val label = if (absent) "安装" else "更新"
                        Button(enabled = !busy, onClick = {
                            if (manager.planB()) confirm("电脑$label", "连接设备后，在电脑运行 Plan B 安装包中的 install.sh 或 install.bat。", "知道了")
                            else work(label, { manager.install() }) { refresh() }
                        }) { Text(label) }
                    } else if (!version.isNullOrEmpty()) {
                        FilledTonalIconButton(enabled = !busy, onClick = {
                            if (active) operate("停止服务", "stop") else operate("启动服务", "start")
                        }) {
                            Icon(
                                painterResource(if (active) R.drawable.rounded_stop_24 else R.drawable.round_play_arrow_24),
                                contentDescription = if (active) "停止服务" else "启动服务",
                                modifier = Modifier.size(24.dp)
                            )
                        }
                        Button(enabled = !busy, colors = if (pending) ButtonDefaults.buttonColors(
                            containerColor = Color(0xffa9383d), contentColor = Color.White
                        ) else ButtonDefaults.filledTonalButtonColors(), onClick = {
                            val label = if (pending) "应用配置" else "重启服务"
                            operate(label, "restart")
                        }) {
                            Icon(
                                painterResource(R.drawable.rounded_replay_24),
                                contentDescription = if (pending) null else "重启服务",
                                modifier = Modifier.size(20.dp)
                            )
                            if (pending) {
                                Spacer(Modifier.width(6.dp))
                                Text("应用配置")
                            }
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun Setting(title: String, value: String?, enabled: Boolean, action: (() -> Unit)? = null,
                        destructive: Boolean = false, trailing: @Composable (() -> Unit)? = null) {
        val content: @Composable () -> Unit = {
            ListItem(headlineContent = {
                Text(title, color = if (destructive && enabled && !busy) MaterialTheme.colorScheme.error
                    else MaterialTheme.colorScheme.onSurface.copy(alpha = if (enabled && !busy) 1f else .45f))
            }, supportingContent = value?.takeIf { it.isNotEmpty() }?.let { { Text(it) } },
                trailingContent = trailing ?: {
                    Icon(
                        painterResource(R.drawable.rounded_chevron_right_24),
                        contentDescription = null,
                        modifier = Modifier.size(22.dp)
                    )
                })
        }
        if (action == null) content() else Surface(onClick = action, enabled = enabled && !busy, content = content)
    }

    @Composable
    private fun Logs() {
        var component by rememberSaveable { mutableStateOf("sps") }
        var automatic by rememberSaveable { mutableStateOf(false) }
        var warnings by rememberSaveable { mutableStateOf(false) }
        var logs by remember { mutableStateOf("") }
        fun load() = work(job = { manager.operation("logs", component) }) { value ->
            logs = value.lineSequence().filterNot {
                Regex("(?i)auth|pair|token|password|secret|key|title|artist|album|metadata|device.*name|sender").containsMatchIn(it)
            }.joinToString("\n")
        }
        LaunchedEffect(component) { logs = ""; load() }
        LaunchedEffect(automatic, component) {
            while (automatic) {
                delay(2000)
                if (!busy && lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) load()
            }
        }
        val shown = if (!warnings) logs else logs.lineSequence()
            .filter { Regex("(?i)error|warn|fail|exit").containsMatchIn(it) }.joinToString("\n")
        Column {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for (item in listOf("install", "supervisor", "sps", "nqptp")) {
                    FilterChip(component == item, { component = item }, { Text(item) }, enabled = !busy)
                }
            }
            FlowRow {
                TextButton(onClick = { load() }, enabled = !busy) { Text("刷新") }
                TextButton(onClick = { automatic = !automatic }) { Text(if (automatic) "暂停刷新" else "自动刷新") }
                TextButton(onClick = { warnings = !warnings }) { Text(if (warnings) "警告和错误" else "全部级别") }
                TextButton(enabled = shown.isNotEmpty(), onClick = {
                    getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Shairport logs", shown))
                }) { Text("复制") }
                TextButton(enabled = shown.isNotEmpty(), onClick = {
                    startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain")
                        .putExtra(Intent.EXTRA_TEXT, shown), "分享脱敏日志"))
                }) { Text("分享") }
            }
            Column(Modifier.verticalScroll(rememberScrollState())) {
                SelectionContainer { Text(shown.ifEmpty { "暂无匹配日志" }, fontFamily = FontFamily.Monospace) }
            }
        }
    }

    private fun uninstall() {
        if (manager.planB()) {
            confirm("卸载服务", "在电脑执行 install.sh uninstall 或 install.bat uninstall，清除 init 启动入口后再卸载 APK。", "知道了")
        } else {
            confirm("卸载服务", "停止并卸载原生服务，保留配置、日志及配对资料。", "卸载") {
                operate("卸载服务", "uninstall", "no", "no", "no")
            }
        }
    }

    private fun confirm(title: String, body: String, label: String, action: (() -> Unit)? = null) {
        prompt = Prompt(title, body, label, action)
    }

    private data class Prompt(val title: String, val body: String, val label: String, val action: (() -> Unit)?)

    companion object {
        private var visibleCount = 0

        /** 设置界面是否可见，由主线程读取。 */
        internal val visible get() = visibleCount > 0
    }
}

private fun signed(value: Int) = when {
    value > 0 -> "+$value ms"
    value < 0 -> "−${-value.toLong()} ms"
    else -> "0 ms"
}

private fun Window.enterImmersiveMode() {
    WindowCompat.getInsetsController(this, decorView).apply {
        systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        hide(WindowInsetsCompat.Type.systemBars())
    }
}

@Composable
private fun ImmersiveAlertDialog(
    onDismissRequest: () -> Unit,
    title: String,
    text: @Composable () -> Unit,
    dismissButton: (@Composable () -> Unit)?,
    confirmButton: @Composable () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismissRequest,
        title = {
            // Compose 弹窗有独立窗口，需要分别隐藏系统栏。
            val dialogWindow = (LocalView.current.parent as? DialogWindowProvider)?.window
            LaunchedEffect(dialogWindow) { dialogWindow?.enterImmersiveMode() }
            Text(title)
        },
        text = text,
        dismissButton = dismissButton,
        confirmButton = confirmButton
    )
}

/** 在配置中定位 general 下的延迟项，保留其它文本与注释。 */
private class ConfigOffset(private val source: String) {
    private val tokens = Regex("""(?s)/\*.*?\*/|//[^\r\n]*|#[^\r\n]*|"(?:\\.|[^"\\])*"|'(?:\\.|[^'\\])*'|[A-Za-z_][\w*-]*|[+-]?(?:\d+(?:\.\d*)?|\.\d+)(?:[eE][+-]?\d+)?|\S""")
        .findAll(source).filterNot { it.value.startsWith("#") || it.value.startsWith("//") || it.value.startsWith("/*") }.toList()
    private val depths = IntArray(tokens.size + 1).apply {
        tokens.forEachIndexed { index, token ->
            this[index + 1] = this[index] + when (token.value) {
                "{", "(", "[" -> 1
                "}", ")", "]" -> -1
                else -> 0
            }
        }
    }
    private val general = tokens.indices.firstOrNull {
        tokens[it].value == "general" && tokens.getOrNull(it + 1)?.value in setOf(":", "=") &&
            tokens.getOrNull(it + 2)?.value == "{" && depths[it] == 0
    }?.plus(2)
    private val setting = general?.let { start ->
        ((start + 1) until tokens.size).takeWhile { (depths[it] - depths[start]) > 0 }.firstOrNull {
            tokens[it].value == KEY && (depths[it] - depths[start]) == 1 && tokens.getOrNull(it + 1)?.value in setOf(":", "=")
        }?.plus(2)?.let(tokens::getOrNull)
    }

    /** 读取浮点秒值并四舍五入到毫秒。 */
    val milliseconds: Int
        get() = ((setting?.value?.toDoubleOrNull() ?: 0.0) * 1000.0).roundToInt()

    /** 修改延迟项，或在缺少该项时插入配置。 */
    fun update(value: Int): String {
        if (value == milliseconds) return source
        val number = String.format(Locale.ROOT, "%.3f", value / 1000.0)
        if (setting != null) {
            require(setting.value.toDoubleOrNull() != null) { "延迟配置格式不受支持，请在完整配置中修改。" }
            return source.replaceRange(setting.range, number)
        }
        val line = "  $KEY = $number;"
        val position = general?.let { tokens[it].range.last + 1 }
        return if (position == null) "$source\ngeneral = {\n$line\n};\n"
        else source.replaceRange(position, position, "\n$line\n")
    }

    private companion object {
        const val KEY = "audio_backend_latency_offset_in_seconds"
    }
}
