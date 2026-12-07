// SPDX-License-Identifier: MIT
package org.shairport.sync.android.core

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.TimeUnit

/** 用标准管道收集 su 输出，避免不同 Android 运行时的文件重定向差异。 */
internal object RootProcess {
    /** 分离业务输出、诊断信息和执行结果。 */
    class Result(
        /** 标准输出的完整有界内容。 */
        val stdout: String,
        /** 标准错误的有界诊断内容。 */
        val stderr: String,
        /** 子进程退出码，超时为负一。 */
        val exitCode: Int,
        /** 等待子进程是否达到超时。 */
        val timedOut: Boolean
    )

    private class Capture(private val input: InputStream, private val limit: Int) : Runnable {
        private val bytes = ByteArrayOutputStream()
        var failure: IOException? = null
            private set
        var overflow = false
            private set

        /** 持续排空管道并限制内存，避免 stderr 阻塞子进程。 */
        override fun run() {
            val buffer = ByteArray(4096)
            try {
                while (true) {
                    val count = input.read(buffer)
                    if (count == -1) break
                    val keep = minOf(count, limit - bytes.size())
                    if (keep > 0) bytes.write(buffer, 0, keep)
                    if (keep < count) overflow = true
                }
            } catch (error: IOException) { failure = error }
        }

        fun text(): String = String(bytes.toByteArray(), Charsets.UTF_8)
    }

    /** 并行排空两个输出管道，以超时结束等待并收回读取线程。 */
    fun run(command: List<String>, seconds: Long): Result {
        val process = try { ProcessBuilder(command).start() }
        catch (error: IOException) { throw IOException("无法启动 su：${error.message}", error) }
        val output = Capture(process.inputStream, 1024 * 1024)
        val errors = Capture(process.errorStream, 16384)
        val stdout = Thread(output, "SPS-root-stdout").apply { isDaemon = true }
        val stderr = Thread(errors, "SPS-root-stderr").apply { isDaemon = true }
        stdout.start()
        stderr.start()
        try {
            process.outputStream.close()
            val finished = process.waitFor(seconds, TimeUnit.SECONDS)
            if (!finished) {
                process.destroy()
                if (!process.waitFor(1, TimeUnit.SECONDS)) process.destroyForcibly()
            }
            stdout.join(1500)
            stderr.join(1500)
            if (!finished) return Result("", "", -1, true)
            if (stdout.isAlive || stderr.isAlive) throw IOException("root 命令已退出，但输出管道尚未关闭；请刷新实际状态")
            output.failure?.let { throw it }
            errors.failure?.let { throw it }
            if (output.overflow) throw IOException("root 命令输出超出上限，请缩小读取范围")
            return Result(output.text(), errors.text(), process.exitValue(), false)
        } finally {
            process.inputStream.close()
            process.errorStream.close()
            process.destroy()
        }
    }
}
