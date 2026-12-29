// SPDX-License-Identifier: MIT
package org.shairport.sync.android.core

import android.content.Context
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.net.Socket
import java.nio.file.Files
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** 回环协议 v2 的双向随机挑战；密钥仅来自应用私有目录。 */
internal class BridgeAuth(context: Context, keyName: String = "bridge.key") {
    private val keyFile = File(context.filesDir, keyName)

    /** 是否存在受管理安装的私有认证材料。 */
    fun managed(): Boolean = keyFile.isFile

    /** 按端点与角色分离的挑战响应验证连接，失败时不进入业务协议。 */
    fun authenticate(socket: Socket, server: Boolean, purpose: String) {
        val key = Files.readAllBytes(keyFile.toPath())
        if (key.size != 32) throw IOException("Invalid authentication material")
        socket.tcpNoDelay = true
        socket.soTimeout = 1000
        val input = DataInputStream(socket.getInputStream())
        val output = DataOutputStream(socket.getOutputStream())
        val own = ByteArray(32)
        val peer = ByteArray(32)
        val transcript = ByteArray(65)
        SecureRandom().nextBytes(own)
        if (server) { output.write(own); output.flush(); input.readFully(peer) }
        else { input.readFully(peer); output.write(own); output.flush() }
        (if (server) own else peer).copyInto(transcript, 0)
        (if (server) peer else own).copyInto(transcript, 32)
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        transcript[64] = purpose[0].code.toByte()
        var expected = mac.doFinal(transcript)
        val proof = ByteArray(32)
        if (server) {
            input.readFully(proof)
            if (!MessageDigest.isEqual(expected, proof)) throw IOException("Authentication failed")
            transcript[64] = purpose[1].code.toByte()
            output.write(mac.doFinal(transcript)); output.flush()
        } else {
            output.write(expected); output.flush()
            transcript[64] = purpose[1].code.toByte()
            expected = mac.doFinal(transcript)
            input.readFully(proof)
            if (!MessageDigest.isEqual(expected, proof)) throw IOException("Authentication failed")
        }
        key.fill(0)
    }
}
