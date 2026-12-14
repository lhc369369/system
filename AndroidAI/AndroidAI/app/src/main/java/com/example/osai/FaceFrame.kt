package com.example.osai

import android.os.Parcelable
import kotlinx.parcelize.Parcelize

/** 一帧待分析画面(已按屏幕方向转正的 JPEG)。 */
@Parcelize
class FaceFrame(
    val jpeg: ByteArray,
    val rotationDegrees: Int,
    val timestampNanos: Long,
    val requestId: Long,
    /** 客户端把 Bitmap 压成 JPEG 的耗时(毫秒),用于系统侧传输优化的对照指标。 */
    val encodeMs: Long = 0L
) : Parcelable {
    override fun equals(other: Any?): Boolean = this === other
    override fun hashCode(): Int = requestId.hashCode()
}
