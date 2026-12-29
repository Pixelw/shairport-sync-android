package org.shairport.sync.android.core

import android.content.Intent

/** 嵌入式宿主负责页面导航，独立应用保留原有入口。 */
interface ReceiverHost {
    /** 创建宿主通知入口。 */
    fun playerIntent(automatic: Boolean): Intent
    /** 首次播放时请求展示。 */
    fun requestPlayer(session: String, settingsVisible: Boolean)
    /** 同步会话状态及退出超时。 */
    fun playbackChanged(session: String, playing: Boolean, expired: Boolean)
}
