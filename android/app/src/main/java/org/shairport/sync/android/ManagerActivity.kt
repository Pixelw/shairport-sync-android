// SPDX-License-Identifier: MIT
package org.shairport.sync.android

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.View
import android.widget.*
import java.util.concurrent.atomic.AtomicBoolean

/** 原生服务设置、配置编辑和日志页面；耗时工作由独立串行队列执行。 */
class ManagerActivity : Activity() {
    private lateinit var manager: NativeManager
    private lateinit var body: LinearLayout
    private lateinit var status: TextView
    private lateinit var result: TextView
    private val actions = mutableListOf<View>()
    private val main = Handler(Looper.getMainLooper())
    private var page = "home"
    private var configVersion = ""
    private var saved = ""
    private var editor: EditText? = null
    private var logComponent = "install"
    private var paused = true
    private var logLevel = "全部"
    private var snapshot = emptyMap<String, String>()
    private val poll = object : Runnable {
        /** 日志按需刷新，暂停后保留当前可复制内容。 */
        override fun run() { actions.forEach { it.isEnabled = !busy.get() }; if (!paused && page == "logs" && !busy.get()) loadLogs(); main.postDelayed(this, 2000) }
    }

    /** 恢复页面并展示 root 授权和安装状态。 */
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        manager = NativeManager(this)
        getSharedPreferences("manager", 0).edit().putBoolean("seen", true).apply()
        if (state?.getString("page") == "config") {
            configVersion = state.getString("revision").orEmpty()
            saved = state.getString("saved").orEmpty()
            config(false)
            editor?.setText(state.getString("draft").orEmpty())
        } else home()
        main.post(poll)
        if (page == "home" && getSharedPreferences("manager", 0).getBoolean("authorized", false)) refresh()
    }

    /** 页面重建时保留未保存配置及其冲突检测版本。 */
    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("page", page)
        outState.putString("revision", configVersion)
        outState.putString("saved", saved)
        outState.putString("draft", editor?.text?.toString())
        super.onSaveInstanceState(outState)
    }

    /** 移除界面刷新，原生服务继续独立运行。 */
    override fun onDestroy() { main.removeCallbacksAndMessages(null); super.onDestroy() }

    private fun base(title: String) {
        actions.clear(); editor = null
        body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(28, 20, 28, 28); setBackgroundColor(Color.rgb(22, 32, 40)) }
        setContentView(ScrollView(this).apply { addView(body) })
        text(title, 25f)
        result = text(if (busy.get()) "后台操作进行中，请稍候…" else "", 15f)
    }
    private fun text(value: String, size: Float = 17f): TextView = TextView(this).apply {
        text = value; textSize = size; setTextColor(Color.WHITE); setPadding(0, 9, 0, 9); body.addView(this)
    }
    private fun button(label: String, action: () -> Unit) = Button(this).apply {
        text = label; isEnabled = !busy.get(); body.addView(this); actions.add(this); setOnClickListener { action() }
    }
    private fun edit(value: String, multiline: Boolean = false): EditText = EditText(this).apply {
        setText(value); setTextColor(Color.WHITE); setHintTextColor(Color.LTGRAY)
        inputType = InputType.TYPE_CLASS_TEXT or if (multiline) InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS else 0
        if (multiline) { minLines = 10; gravity = android.view.Gravity.TOP; typeface = android.graphics.Typeface.MONOSPACE }
        body.addView(this)
    }
    private fun work(label: String, job: () -> String, done: (String) -> Unit = {}) {
        if (!busy.compareAndSet(false, true)) { result.text = "另一项操作正在进行，请完成后刷新"; return }
        actions.forEach { it.isEnabled = false }; result.text = "$label…"
        NativeManager.executor.execute {
            val outcome = runCatching(job)
            main.post {
                busy.set(false)
                if (!isDestroyed) {
                    actions.forEach { it.isEnabled = true }
                    result.text = outcome.fold({ "$label 完成\n$it" }, { it.message ?: "操作失败" })
                    outcome.onSuccess(done)
                }
            }
        }
    }
    private fun home() {
        page = "home"; paused = true; base("Shairport Sync 设置")
        button("返回播放器") { finish() }
        status = text("root 尚未检测\n内置版本：${manager.bundledVersion()}\n原生安装状态待刷新")
        button(if (manager.planB()) "检测 Plan B 管理连接" else "获取 root 权限 / 重新检测") { work("检测 root", { manager.rootStatus() }) { refresh() } }
        button("刷新状态") { refresh() }
        button(if (manager.planB()) "电脑安装 / 更新说明" else "安装 / 更新内置服务") { work("校验并安装原生组件", { manager.install() }) { refresh() } }
        button("启动接收端") { operation("start") }
        button("停止接收端") { operation("stop") }
        button("重启接收端 / 应用已保存设置") { confirm("重启接收端", "会中断当前投放。继续应用已保存配置和名称？") { operation("restart") } }
        text("AirPlay 名称覆盖（留空使用 conf）")
        val name = edit(snapshot["name"].orEmpty())
        button("保存名称") {
            val value = name.text.toString()
            work("保存名称", { manager.validateName(value); manager.operation("name", manager.writeData("name-candidate", value)) }) { refresh() }
        }
        button("编辑 shairport-sync.conf") { config() }
        button("查看日志") { logs() }
        button("开机启动设置") {
            AlertDialog.Builder(this).setTitle(if (manager.planB()) "Plan B 接收端开机启动" else "Magisk 开机启动")
                .setMessage(if (manager.planB()) "管理进程始终随系统启动；本开关只控制接收端。主动停止后重启也保持停止。"
                    else "启用后在系统启动约 25 秒后恢复期望运行状态。主动停止后，重启设备也保持停止。")
                .setPositiveButton("启用") { _, _ -> operation("boot", "yes") }
                .setNeutralButton("关闭") { _, _ -> operation("boot", "no") }.setNegativeButton("取消", null).show()
        }
        button(if (manager.planB()) "电脑卸载说明" else "卸载原生服务") {
            if (manager.planB()) AlertDialog.Builder(this).setTitle("Plan B 卸载")
                .setMessage("请在电脑执行 install.sh uninstall 或 install.bat uninstall，清除 init 启动入口后再卸载 APK。")
                .setPositiveButton("确定", null).show()
            else uninstall()
        }
        text(if (manager.planB()) "Plan B：安装、更新、修复和完整卸载使用电脑脚本。管理进程断开时不会申请 su。"
            else "卸载 APK 前请先卸载原生服务。APK 被系统删除后，可用 root 执行：\n/system/bin/sh /data/adb/shairport-sync-android/current/manager.sh uninstall no no no", 13f)
    }
    private fun refresh() {
        work("读取实际状态", { manager.operation("status") }) { output ->
            snapshot = output.lines().filter { it.contains('=') }.associate { it.substringBefore('=') to it.substringAfter('=') }
            if (page == "home") renderStatus()
        }
    }
    private fun renderStatus() {
        val installed = snapshot["version"] ?: "none"
        val pending = snapshot["config"] != snapshot["applied"] || snapshot["name"].orEmpty() != snapshot["appliedName"].orEmpty()
        val connected = getSharedPreferences("manager", 0).getLong("bridgeAt", 0)
        val bridge = if (android.os.SystemClock.elapsedRealtime() - connected in 0..3000 && connected > 0) "已认证连接" else "未连接"
        status.text = "管理：${if (manager.planB()) "Plan B 已认证 · root 委托" else "Magisk root 已授权"} · 检测时间 ${java.text.DateFormat.getTimeInstance().format(java.util.Date())}\n" +
            "安装：${if (installed == "none") "未安装" else installed} · ARMv7/API27+\n" +
            "内置：${manager.bundledVersion()}${if (installed != "none" && installed != manager.bundledVersion()) "（可更新）" else ""}\n" +
            "文件：${snapshot["integrity"].orEmpty()}\nSPS：${snapshot["sps"]} · NQPTP：${snapshot["nqptp"]} · UI 桥接：$bridge\n" +
            "期望状态：${snapshot["desired"]} · 开机启动：${snapshot["boot"]}\n" +
            (snapshot["error"].orEmpty().takeIf { it.isNotEmpty() }?.let { "服务错误：$it\n" } ?: "") +
            "名称覆盖：${snapshot["name"].orEmpty().ifEmpty { "未设置" }}\n有效名称：${snapshot["name"].orEmpty().ifEmpty { snapshot["effective"].orEmpty() }}\n" +
            if (pending && installed != "none") "已保存设置待下次启动 / 重启应用" else "设置已应用或未安装"
    }
    private fun operation(vararg args: String) {
        work("服务操作 ${args.first()}", { manager.operation(*args) }) { refresh() }
    }
    private fun confirm(title: String, message: String, action: () -> Unit) {
        AlertDialog.Builder(this).setTitle(title).setMessage(message).setPositiveButton("继续") { _, _ -> action() }.setNegativeButton("取消", null).show()
    }
    private fun config(load: Boolean = true) {
        page = "config"; base("配置编辑")
        button("返回设置") { leaveEditor() }
        text("/data/adb/shairport-sync-android/config/shairport-sync.conf\n支持单文件配置；外部 include 和环境变量会被明确拒绝。", 13f)
        val version = text("未加载", 13f)
        val field = edit("", true); editor = field
        field.addTextChangedListener(object : android.text.TextWatcher {
            /** 编辑时标记尚未保存的文本。 */
            override fun afterTextChanged(value: android.text.Editable?) { version.text = "版本 $configVersion${if (field.text.toString() != saved) " · 未保存" else " · 已保存"}" }
            /** 不在文本替换前修改内容。 */
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            /** 文本完成后统一更新状态。 */
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
        })
        button("保存") { saveConfig(false) }
        button("保存并应用") { confirm("应用配置", "若接收端正在运行，将重启并中断投放。失败时恢复上一份配置。") { saveConfig(true) } }
        button("重新加载") { confirm("重新加载", "放弃未保存的修改？") { loadConfig(field) } }
        button("恢复默认文本") { confirm("恢复默认", "仅替换编辑框；保存后才写入配置。") { field.setText(assets.open("installer/default.conf").bufferedReader().use { it.readText() }) } }
        if (load) loadConfig(field)
    }
    private fun loadConfig(field: EditText) {
        work("加载配置", { manager.operation("read-config") }) { value ->
            configVersion = value.substringBefore('\n'); saved = value.substringAfter('\n'); field.setText(saved)
        }
    }
    private fun saveConfig(apply: Boolean) {
        val value = editor?.text.toString()
        work("校验并保存配置", { manager.operation("save-config", manager.writeData("config-candidate", value), configVersion, if (apply) "yes" else "no") }) {
            editor?.let { loadConfig(it) }
        }
    }
    private fun leaveEditor() {
        if (editor?.text.toString() != saved) {
            AlertDialog.Builder(this).setTitle("配置尚未保存").setMessage("保存后留在编辑页，或放弃修改返回设置。")
                .setPositiveButton("保存") { _, _ -> saveConfig(false) }.setNeutralButton("放弃") { _, _ -> home(); refresh() }.setNegativeButton("取消", null).show()
        } else { home(); refresh() }
    }
    private fun logs() {
        page = "logs"; base("运行日志")
        button("返回设置") { home(); refresh() }
        val components = arrayOf("install", "supervisor", "sps", "nqptp")
        val chooser = Spinner(this).apply { adapter = ArrayAdapter(this@ManagerActivity, android.R.layout.simple_spinner_dropdown_item, components) }
        body.addView(chooser)
        chooser.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            /** 只读取明确选择的组件日志。 */
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) { logComponent = components[position]; if (!busy.get()) loadLogs() }
            /** 无选项时保持当前组件。 */
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
        button("刷新") { loadLogs() }
        button("自动刷新 / 暂停滚动") { paused = !paused; result.text = if (paused) "已暂停" else "自动刷新中" }
        button("级别筛选：全部 / 警告错误") { logLevel = if (logLevel == "全部") "警告错误" else "全部"; loadLogs() }
        button("复制脱敏日志") { getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Shairport logs", status.text)) }
        button("系统分享脱敏日志") { startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, status.text.toString()), "导出日志")) }
        status = text("加载日志…", 13f); status.typeface = android.graphics.Typeface.MONOSPACE; status.setTextIsSelectable(true)
    }
    private fun loadLogs() {
        work("读取日志", { manager.operation("logs", logComponent) }) { value ->
            if (page == "logs") status.text = value.lines().filter { line ->
                !Regex("(?i)auth|pair|token|password|secret|key|title|artist|album|metadata|device.*name|sender").containsMatchIn(line)
            }.filter { logLevel == "全部" || Regex("(?i)error|warn|fail|exit").containsMatchIn(it) }.joinToString("\n").ifEmpty { "暂无匹配日志" }
        }
    }
    private fun uninstall() {
        val labels = arrayOf("删除配置及名称", "删除日志", "删除配对及认证材料")
        val selected = booleanArrayOf(false, false, false)
        AlertDialog.Builder(this).setTitle("卸载原生服务（保留 APK）")
            .setMultiChoiceItems(labels, selected) { _, index, checked -> selected[index] = checked }
            .setPositiveButton("卸载") { _, _ ->
                work("停止并卸载", { manager.operation("uninstall", *selected.map { if (it) "yes" else "no" }.toTypedArray()) }) { refresh() }
            }.setNegativeButton("取消", null).show()
    }
    /** 返回时保护未保存配置，其余页面返回设置首页。 */
    @Deprecated("Compatibility with API27 Activity")
    override fun onBackPressed() { if (page == "config") leaveEditor() else if (page != "home") { home(); refresh() } else super.onBackPressed() }

    companion object {
        private val busy = AtomicBoolean(false)
    }
}
