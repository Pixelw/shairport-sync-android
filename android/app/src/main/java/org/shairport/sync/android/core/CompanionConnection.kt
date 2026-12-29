// SPDX-License-Identifier: MIT
package org.shairport.sync.android.core

import android.content.Context
import android.net.LocalSocket
import android.net.LocalSocketAddress
import org.json.JSONObject
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ArrayBlockingQueue

/** 独立 IO 线程：只连接本机 root SPS，队列有界且从不阻塞界面。 */
internal class CompanionConnection(context: Context, private val listener: Listener) : Runnable {
    /** 向服务传递桥接事件，业务状态由服务主线程维护。 */
    interface Listener {
        /** 接收完整播放快照。 */
        fun state(state: JSONObject)
        /** 接收有界封面数据。 */
        fun cover(generation: Long, bytes: ByteArray)
        /** 通知本机连接中断。 */
        fun disconnected()
        /** 接收控制请求回执。 */
        fun result(result: JSONObject)
    }

    private val commands = ArrayBlockingQueue<ByteArray>(8)
    private val thread = Thread(this, "SPS-companion-io")
    @Volatile private var stopped = false
    @Volatile private var socket: Closeable? = null
    private val auth = BridgeAuth(context)

    /** 启动唯一的后台桥接线程。 */
    fun start() { thread.start() }

    /** 将操作加入有界队列，不阻塞调用方。 */
    fun command(value: JSONObject): Boolean =
        socket != null && commands.offer(value.toString().toByteArray(Charsets.UTF_8))

    /** 关闭当前连接并中断退避等待，协作结束后台线程。 */
    fun close() {
        stopped = true
        val current = socket
        try { current?.close() } catch (_: IOException) { }
        thread.interrupt()
    }

    /** 使用超时读取、连接关闭和退避等待实现可协作退出。 */
    override fun run() {
        var delay = 1000
        while (!stopped) {
            var local: Closeable? = null
            try {
                val input: DataInputStream
                val output: DataOutputStream
                if (auth.managed()) {
                    val tcp = Socket()
                    local = tcp; socket = tcp
                    tcp.connect(InetSocketAddress("127.0.0.1", 19720), 1000)
                    auth.authenticate(tcp, false, "CS")
                    input = DataInputStream(tcp.getInputStream())
                    output = DataOutputStream(tcp.getOutputStream())
                } else {
                    val unix = LocalSocket()
                    local = unix; socket = unix
                    unix.connect(LocalSocketAddress("org.shairport.sync.android.companion.v1", LocalSocketAddress.Namespace.ABSTRACT))
                    if (unix.peerCredentials.uid != 0) throw IOException("SPS UID must be root")
                    unix.soTimeout = 1000
                    input = DataInputStream(unix.inputStream)
                    output = DataOutputStream(unix.outputStream)
                }
                // 先收到有效快照后再接受控制，重连不重放旧命令。
                var ready = false
                while (!stopped) {
                    if (ready) {
                        while (true) {
                            val command = commands.poll() ?: break
                            output.writeInt(MAGIC); output.writeInt(3); output.writeInt(command.size)
                            output.write(command); output.flush()
                        }
                    }
                    // 原生端每 500ms 发送快照，超时或半包均断开重连，避免协议失步。
                    if (input.readInt() != MAGIC) throw IOException("Protocol version mismatch")
                    val type = input.readInt()
                    val length = input.readInt()
                    if (length < 0 || length > 4 * 1024 * 1024 + 8 ||
                        ((type == 1 || type == 4) && length > 65536)) throw IOException("Invalid frame length")
                    if (type == 2 && length >= 8) {
                        // 代次单独读取，避免复制整张封面。
                        val generation = input.readLong()
                        val art = ByteArray(length - 8)
                        input.readFully(art)
                        listener.cover(generation, art)
                        continue
                    }
                    val bytes = ByteArray(length)
                    input.readFully(bytes)
                    if (type == 1) {
                        listener.state(JSONObject(String(bytes, Charsets.UTF_8)))
                        ready = true; delay = 1000
                    } else if (type == 4) {
                        listener.result(JSONObject(String(bytes, Charsets.UTF_8)))
                    } else throw IOException("Unknown frame type")
                }
            } catch (_: Exception) {
                if (!stopped) listener.disconnected()
            } finally {
                try { local?.close() } catch (_: IOException) { }
                socket = null; commands.clear()
            }
            if (!stopped) try { Thread.sleep(delay.toLong()) } catch (_: InterruptedException) { }
            delay = minOf(30000, delay * 2)
        }
    }

    private companion object {
        const val MAGIC = 0x53505331
    }
}
