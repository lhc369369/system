package com.example.osai

import android.os.Parcelable
import kotlinx.parcelize.Parcelize

/** 一张人脸的检测结果,坐标基于转正后的原图;身份/活体按脸单独给出。 */
@Parcelize
class FaceBox(
    val x1: Float,
    val y1: Float,
    val x2: Float,
    val y2: Float,
    val score: Float,
    /** 5 个关键点,x/y 交替,共 10 个值。 */
    val landmarks: FloatArray,
    /** 活体确认为真人且匹配成功时的姓名,否则为 null。 */
    val label: String? = null,
    val similarity: Float = 0f,
    /** 0 判定中,1 真人,2 疑似攻击 */
    val liveState: Int = 0,
    val liveReal: Float = 0f
) : Parcelable {
    val width: Float get() = x2 - x1
    val height: Float get() = y2 - y1
}
