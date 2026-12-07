// SPDX-License-Identifier: MIT
package org.shairport.sync.android.feature.dashboard

import java.util.regex.Pattern

/** 供播放器按汉字范围选择系统字体的共享规则。 */
internal object PlayerFonts {
    /** 显式把汉字交给系统无衬线字体，避免按语言回退时选到其他字体。 */
    val HAN: Pattern = Pattern.compile("\\p{sc=Han}+")
}
