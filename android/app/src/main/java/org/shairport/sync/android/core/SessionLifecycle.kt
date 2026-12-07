// SPDX-License-Identifier: MIT
package org.shairport.sync.android.core

/** 与 Android 无关的会话状态机；所有调用限定在 Service 主线程。 */
internal class SessionLifecycle {
    /** 当前会话标记。 */
    var session = ""
    /** 用户主动关闭的会话标记。 */
    var dismissed = ""
    /** 本轮播放已自动打开播放器的会话标记。 */
    var opened = ""
    /** 退出截止时刻，零表示未计时。 */
    var deadline = 0L
    /** 当前会话是否已经超时退出。 */
    var expired = false

    /** 更新会话状态，返回是否应自动打开播放器。 */
    fun update(nextSession: String, state: String, now: Long): Boolean {
        val changedSession = nextSession.isNotEmpty() && nextSession != session
        if (changedSession) {
            session = nextSession
            deadline = 0
            expired = false
        }
        if (state == "playing" || state == "paused" || state == "idle") {
            deadline = 0
            expired = false
        } else if (session.isNotEmpty() && deadline == 0L && !expired) {
            deadline = now + EXIT_DELAY_MS
        }
        val launch = state == "playing" && session != dismissed && session != opened
        if (launch) opened = session
        tick(now)
        return launch
    }

    /** 断线后仅启动一次退出计时，不延长已有截止时间。 */
    fun disconnect(now: Long) {
        if (session.isNotEmpty() && deadline == 0L && !expired) deadline = now + EXIT_DELAY_MS
    }

    /** 完成退出超时，允许同一会话恢复播放后重新打开界面。 */
    fun tick(now: Long) {
        if (deadline != 0L && now >= deadline) {
            deadline = 0
            expired = true
            opened = ""
        }
    }

    /** 记录用户主动关闭，抑制同会话再次自动打开。 */
    fun dismiss() { dismissed = session }

    companion object {
        /** 会话结束后的退出等待时间，单位毫秒。 */
        const val EXIT_DELAY_MS = 20_000L
    }
}
