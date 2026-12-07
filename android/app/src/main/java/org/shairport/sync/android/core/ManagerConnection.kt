// SPDX-License-Identifier: MIT
package org.shairport.sync.android.core

import android.content.Context
import org.json.JSONObject
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicLong

/** Plan B 管理连接；只调用固定操作，不向服务端传递路径或 shell。 */
internal class ManagerConnection(context: Context) {
    private val auth = BridgeAuth(context, "manager.key")

    /** 完成双向认证并执行一个有界请求，不跨连接重放请求。 */
    fun request(operation: String, data: String? = null, expected: String? = null,
                apply: String? = null, component: String? = null): String {
        val id = ids.incrementAndGet()
        val value = JSONObject().put("id", id).put("operation", operation)
        data?.let { value.put("data", it) }
        expected?.let { value.put("expected", it) }
        apply?.let { value.put("apply", it) }
        component?.let { value.put("component", it) }
        val bytes = value.toString().toByteArray(Charsets.UTF_8)
        check(bytes.size <= LIMIT) { "管理请求过大" }
        try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress("127.0.0.1", 19722), 1500)
                auth.authenticate(socket, false, "MS")
                socket.soTimeout = 100_000
                val input = DataInputStream(socket.getInputStream())
                val output = DataOutputStream(socket.getOutputStream())
                output.writeInt(MAGIC); output.writeInt(bytes.size); output.write(bytes); output.flush()
                if (input.readInt() != MAGIC) throw IOException("管理协议版本不匹配")
                val length = input.readInt()
                if (length !in 1..LIMIT) throw IOException("管理响应长度无效")
                val response = ByteArray(length)
                input.readFully(response)
                val result = JSONObject(String(response, Charsets.UTF_8))
                if (result.getLong("id") != id) throw IOException("管理响应编号不匹配")
                if (!result.getBoolean("ok")) throw IOException(result.optString("error", "管理操作失败"))
                return result.getString("output")
            }
        } catch (error: IOException) {
            throw IOException("Plan B 管理连接失败（不会回退 su）：${error.message}", error)
        }
    }

    private companion object {
        const val MAGIC = 0x53504d31
        const val LIMIT = 512 * 1024
        val ids = AtomicLong()
    }
}
