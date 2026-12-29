// SPDX-License-Identifier: MIT
package org.shairport.sync.android.core

import org.json.JSONObject

/** 当前快照的只读值，不包含任何发送端配对材料。 */
internal class PlaybackState(value: JSONObject, now: Long,
    /** 文字是否来自本次快照，防止用旧标题查询新曲目。 */
    val originalMetadata: Boolean = true
) {
    /** 接收端会话标记。 */
    val session: String = value.optString("session")
    /** 当前播放状态，缺省为停止。 */
    val state: String = value.optString("state", "stopped")
    /** 当前歌曲名称。 */
    val title: String = value.optString("title")
    /** 当前艺术家名称。 */
    val artist: String = value.optString("artist")
    /** 当前专辑名称。 */
    val album: String = value.optString("album")
    /** 发送端设备名称。 */
    val device: String = value.optString("device")
    /** 非负播放位置，单位毫秒。 */
    val position: Long = maxOf(0, value.optLong("positionMs"))
    /** 非负曲目时长，单位毫秒。 */
    val duration: Long = maxOf(0, value.optLong("durationMs"))
    /** 封面代次，零表示没有封面。 */
    val cover: Long = value.optLong("cover")
    /** 零表示投放断开，负一表示旧快照未提供连接号。 */
    val connection: Int = value.optInt("connection", -1)
    /** 发送端支持的控制操作位掩码。 */
    val controls: Int = value.optInt("controls")
    /** 位置是否可用于推算进度。 */
    val positionValid: Boolean = value.optInt("positionValid") != 0
    /** 接收快照时的单调时钟，单位毫秒。 */
    val receivedAt: Long = now

    /** 仅在连接且播放中推进进度，推算最多补偿一千五百毫秒。 */
    fun positionAt(now: Long, connected: Boolean): Long {
        var result = position
        if (connected && positionValid && state == "playing") {
            result += (now - receivedAt).coerceIn(0, 1500)
        }
        return if (duration > 0) minOf(result, duration) else result
    }
}
