// SPDX-License-Identifier: MIT
package org.shairport.sync.android.core

import android.content.Context
import android.os.Build
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** 安装器的串行后台入口；所有用户内容只作为文件或独立参数传入。 */
internal class NativeManager(context: Context) {
    private val app = context.applicationContext
    private val files = app.filesDir
    private val script = File(files, "manager.sh")
    private val stage = File(files, "installer-stage")
    private fun quote(value: String) = "'" + value.replace("'", "'\\''") + "'"

    /** 首配标记存在时固定选择 Plan B，不因连接失败降级到 su。 */
    fun planB(): Boolean = File(files, "plan-b").isFile

    /** 请求授权并验证实际 UID 0。 */
    fun rootStatus(): String {
        if (planB()) return ManagerConnection(app).request("status")
        val prefs = app.getSharedPreferences("manager", 0)
        prefs.edit().putBoolean("authorized", false).apply()
        // 仅解析固定标记，允许 root 管理器在其他行输出提示信息。
        val result = su("""uid=$(/system/bin/id -u) || exit 1; printf '__SPS_ROOT_UID__=%s\n' "${'$'}uid" """.trim(), 30)
        val uid = result.lineSequence().map { it.trim() }
            .firstOrNull { it.startsWith("__SPS_ROOT_UID__=") }?.substringAfter('=')
        check(uid == "0") {
            if (uid != null) "root 检测返回 UID $uid，尚未获得 root 身份"
            else "root 检测未取得 UID 标记。命令输出：${result.take(512).ifBlank { "（空）" }}"
        }
        prefs.edit().putBoolean("authorized", true).apply()
        return "root 已授权"
    }

    /** 通过固定管理脚本执行独立参数操作。 */
    fun operation(vararg args: String): String {
        if (planB()) {
            val remote = ManagerConnection(app)
            return when (args.firstOrNull()) {
                "status", "start", "stop", "restart", "read-config" -> remote.request(args[0])
                "logs" -> remote.request("logs", component = args.getOrNull(1))
                "boot" -> remote.request("boot", data = args.getOrNull(1))
                "name" -> {
                    val name = File(args[1]).readText(Charsets.UTF_8)
                    validateName(name)
                    remote.request("name", data = name)
                }
                "save-config" -> remote.request("save-config", data = File(args[1]).readText(Charsets.UTF_8),
                    expected = args[2], apply = args[3])
                else -> error("Plan B 的安装、更新和卸载请在电脑执行 install.sh / install.bat")
            }
        }
        script.writeBytes(app.assets.open("installer/manager.sh").use { it.readBytes() })
        // 首次安装前也需要原生锁守护器；与脚本一同更新到私有目录。
        val helper = File(files, "config-check")
        helper.writeBytes(app.assets.open("installer/config-check").use { it.readBytes() })
        check(helper.setExecutable(true, true)) { "无法设置原生管理辅助程序的执行权限" }
        return su((listOf("/system/bin/sh", script.absolutePath) + args).joinToString(" ") { quote(it) }, 100)
    }

    private fun suExecutable(): String {
        // PATH 中不可访问的目录可能让 execvp 最终返回 EACCES，不能据此认定存在 su。
        val paths = listOf("/system/bin/su", "/system/xbin/su", "/sbin/su", "/su/bin/su", "/debug_ramdisk/su") +
            System.getenv("PATH").orEmpty().split(File.pathSeparatorChar)
                .filter { it.isNotEmpty() }.map { File(it, "su").absolutePath }
        return paths.distinct().firstOrNull { File(it).isFile && File(it).canExecute() }
            ?: error("未找到 App 可访问并执行的 su。ADB root 不等于 App root；当前原生服务管理需要 Magisk 等提供的 su 授权，普通播放桥接可继续使用。")
    }

    private fun su(command: String, seconds: Long): String {
        val executable = suExecutable()
        val result = try { RootProcess.run(listOf(executable, "-c", command), seconds) }
        catch (error: java.io.IOException) {
            throw java.io.IOException("无法执行 root 管理器 $executable；请检查其 App 授权和 SELinux 限制。${error.message}", error)
        }
        check(!result.timedOut) { "root 操作超时；请检查授权窗口，刷新状态后重试" }
        check(result.exitCode == 0) {
            val details = (result.stderr + "\n" + result.stdout).trim().take(4096)
            if (details.contains("denied", true)) "root 被拒绝或 SELinux 阻止操作：$details"
            else "操作失败（退出码 ${result.exitCode}）：$details"
        }
        // 状态、配置与日志只消费 stdout，su 的 stderr 提示不混入业务内容。
        return result.stdout.trimEnd()
    }

    /** 读取内置原生包版本。 */
    fun bundledVersion(): String = JSONObject(app.assets.open("installer/manifest.json").bufferedReader().use { it.readText() }).getString("version")

    /** 验证 ABI、协议和哈希后安装内置组件。 */
    fun install(): String {
        check(!planB()) { "Plan B 请在电脑运行 install.sh / install.bat 更新原生组件" }
        check(Build.VERSION.SDK_INT >= 27 && Build.SUPPORTED_ABIS.contains("armeabi-v7a")) { "内置包仅支持 ARMv7 / API27+，此设备尚不支持" }
        stage.deleteRecursively(); stage.mkdirs()
        val names = app.assets.list("installer")!!.filter { it != "config-check.c" }
        for (name in names) {
            File(stage, name).writeBytes(app.assets.open("installer/$name").use { it.readBytes() })
        }
        val manifest = JSONObject(File(stage, "manifest.json").readText())
        check(manifest.getInt("protocol") == 2) { "桥接协议不兼容" }
        val hashes = manifest.getJSONObject("sha256")
        hashes.keys().forEach { name ->
            val actual = MessageDigest.getInstance("SHA-256").digest(File(stage, name).readBytes()).joinToString("") { "%02x".format(it) }
            check(actual == hashes.getString(name)) { "内置产物校验失败：$name" }
        }
        val key = File(files, "bridge.key")
        if (!key.exists()) { val bytes = ByteArray(32); SecureRandom().nextBytes(bytes); key.writeBytes(bytes) }
        File(stage, "bridge.key").writeBytes(key.readBytes())
        File(stage, "config-check").setExecutable(true, true)
        return try { operation("install", stage.absolutePath, manifest.getString("version")).also {
            app.startForegroundService(android.content.Intent(app, SPSCompanionService::class.java))
        } }
        finally { stage.deleteRecursively() }
    }

    /** 将用户输入保存在应用私有候选文件。 */
    fun writeData(name: String, value: String): String {
        val file = File(files, name)
        file.writeText(value, Charsets.UTF_8)
        return file.absolutePath
    }

    /** 校验字面名称的控制字符、UTF-8 与 DNS-SD 长度。 */
    fun validateName(value: String) {
        check(value.none { it.isISOControl() }) { "名称不能包含控制字符" }
        check(value.toByteArray(Charsets.UTF_8).size <= 63) { "AirPlay 名称的 UTF-8 长度不能超过 63 字节" }
        val encoder = Charsets.UTF_8.newEncoder()
        check(encoder.canEncode(value)) { "名称包含无效 UTF-8 字符" }
    }

    companion object {
        /** 全应用共用串行队列，页面重建不会并发安装或启停。 */
        val executor = Executors.newSingleThreadExecutor()
    }
}
