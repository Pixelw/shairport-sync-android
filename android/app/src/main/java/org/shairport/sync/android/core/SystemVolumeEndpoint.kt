// SPDX-License-Identifier: MIT
package org.shairport.sync.android.core

import android.content.Context
import android.media.AudioManager
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.os.SystemClock
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket

/** 使用独立线程提供旧 Unix 与受认证回环 TCP 系统音量接口。 */
internal class SystemVolumeEndpoint(context: Context, private val audio: AudioManager?) : AutoCloseable {
    private val worker = Thread(this::serve, "SPS-system-volume")
    @Volatile private var closed = false
    private val auth = BridgeAuth(context)
    private var tcpListener: ServerSocket? = null
    private var tcpClient: Socket? = null
    private var listener: LocalServerSocket? = null
    private var client: LocalSocket? = null

    /** 启动两个传输端点，旧部署继续受 UID 信任边界保护。 */
    fun start() {
        worker.start()
        Thread(this::serveTcp, "SPS-volume-tcp").start()
    }

    /** 关闭监听和当前连接，唤醒音量线程。 */
    @Synchronized
    override fun close() {
        closed = true
        try { tcpClient?.close() } catch (_: IOException) { }
        try { tcpListener?.close() } catch (_: IOException) { }
        try { client?.close() } catch (_: IOException) { }
        listener?.let { current ->
            try {
                // LocalServerSocket.close() 单独调用时可能无法唤醒阻塞的 accept。
                Os.shutdown(current.fileDescriptor, OsConstants.SHUT_RDWR)
            } catch (_: ErrnoException) { }
            try { current.close() } catch (_: IOException) { }
        }
    }

    // API27 上不将 LocalServerSocket 转型为 Closeable；显式关闭并保留异常抑制语义。
    private inline fun withLocalServer(block: (LocalServerSocket) -> Unit) {
        val server = LocalServerSocket(NAME)
        var failure: Throwable? = null
        try { block(server) }
        catch (error: Throwable) { failure = error; throw error }
        finally {
            val original = failure
            if (original == null) server.close()
            else try { server.close() } catch (closing: Throwable) { original.addSuppressed(closing) }
        }
    }

    private fun serve() {
        try {
            withLocalServer { server ->
                synchronized(this) {
                    if (closed) return
                    listener = server
                }
                while (true) {
                    server.accept().use { socket ->
                        synchronized(this) {
                            if (closed) return
                            client = socket
                        }
                        try {
                            handle(socket)
                        } catch (_: IOException) {
                            // 客户端可能已达到截止时间。
                        } finally {
                            synchronized(this) { client = null }
                        }
                    }
                }
            }
        } catch (error: IOException) {
            synchronized(this) {
                if (!closed) Log.w("SPS-system-volume", "本机音量端点不可用", error)
            }
        } finally {
            synchronized(this) { listener = null }
        }
    }

    private fun handle(socket: LocalSocket) {
        if (socket.peerCredentials.uid != 0) return
        socket.soTimeout = 200
        handle(DataInputStream(socket.inputStream), DataOutputStream(socket.outputStream))
    }

    private fun serveTcp() {
        try {
            ServerSocket().use { server ->
                server.reuseAddress = true
                server.bind(InetSocketAddress("127.0.0.1", 19721), 2)
                synchronized(this) {
                    if (closed) return
                    tcpListener = server
                }
                while (!closed) {
                    try {
                        server.accept().use { socket ->
                            synchronized(this) {
                                if (closed) return
                                tcpClient = socket
                            }
                            if (auth.managed()) {
                                auth.authenticate(socket, true, "VS")
                                socket.soTimeout = 200
                                handle(DataInputStream(socket.getInputStream()), DataOutputStream(socket.getOutputStream()))
                            }
                        }
                    } catch (_: Exception) {
                        // 未认证、超时和断线均不执行调音，也不输出认证材料。
                    } finally {
                        synchronized(this) { tcpClient = null }
                    }
                }
            }
        } catch (_: IOException) {
            if (!closed) Log.w("SPS-system-volume", "TCP volume endpoint unavailable")
        }
    }

    private fun handle(input: DataInputStream, output: DataOutputStream) {
        if (input.readInt() != MAGIC) return
        val request = input.readInt()
        if (request < -1 || request > SCALE) return
        var result = -1
        try {
            if (audio != null && !audio.isVolumeFixed) {
                val max = audio.getStreamMaxVolume(STREAM)
                if (max > 0) {
                    val target = if (request > 0) maxOf(1, Math.round(request.toFloat() * max / SCALE)) else 0
                    val deadline = SystemClock.uptimeMillis() + 120
                    if (request == 0 && !audio.isStreamMute(STREAM)) {
                        // 某些设备的最小可听档位大于零，单独使用媒体流静音。
                        audio.adjustStreamVolume(STREAM, AudioManager.ADJUST_MUTE, 0)
                    } else if (request > 0) {
                        if (target != audio.getStreamVolume(STREAM)) audio.setStreamVolume(STREAM, target, 0)
                        if (audio.isStreamMute(STREAM)) audio.adjustStreamVolume(STREAM, AudioManager.ADJUST_UNMUTE, 0)
                    }
                    // adjustStreamVolume 可能异步生效，只在短时限内等待实际状态。
                    do {
                        val current = audio.getStreamVolume(STREAM)
                        val muted = audio.isStreamMute(STREAM)
                        result = if (current in 0..max &&
                            (request < 0 || (request == 0 && (muted || current == 0)) ||
                                (request > 0 && !muted && current > 0))) {
                            if (muted) 0 else Math.round(current.toFloat() * SCALE / max)
                        } else -1
                        if (request < 0 || (request == 0 && result == 0) ||
                            (request > 0 && !muted && current == target)) break
                        if (SystemClock.uptimeMillis() >= deadline) break
                        SystemClock.sleep(5)
                    } while (true)
                }
            }
        } catch (error: RuntimeException) {
            Log.d("SPS-system-volume", "系统媒体音量不可用", error)
        }
        output.writeInt(MAGIC)
        output.writeInt(result)
    }

    private companion object {
        const val NAME = "org.shairport.sync.android.volume.v1"
        const val MAGIC = 0x53505631
        const val SCALE = 1_000_000
        const val STREAM = AudioManager.STREAM_MUSIC
    }
}
