package com.example.osai

import android.content.Context
import android.os.Process
import android.os.SystemClock
import org.json.JSONObject
import java.util.ArrayDeque
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * 推理核心:线程池 + Semaphore 限流 + 计数器 + 三模型流水线。
 * 既是 :inference 服务的实现,也可以在单进程模式下被 UI 直接调用。
 */
class InferenceCore(context: Context) {

    companion object {
        private const val ACQUIRE_TIMEOUT_MS = 80L
        private const val TASK_TIMEOUT_MS = 5000L
        // 多帧平均后的小样本经验阈值(未做正式 ROC 标定)
        private const val RECOGNITION_THRESHOLD = 0.40f
        private const val RECOGNITION_HYSTERESIS = 0.05f
        private const val REGISTRATION_FRAMES = 8
        private const val QUERY_SMOOTH_FRAMES = 5
        private const val LIVE_REAL_THRESHOLD = 0.60f
        private const val LIVE_FAKE_THRESHOLD = 0.30f
        private const val HISTORY_SIZE = 5
        private const val HISTORY_VOTES = 3
        /** 轨迹漏检后最多保留的帧数:短暂漏检不丢投票/特征历史,避免多人时来回闪。 */
        private const val TRACK_GRACE_FRAMES = 8L
        /** 新姓名需要连续命中多少帧才切换,防止两个已注册的人之间来回跳。 */
        private const val IDENTITY_CONFIRM_VOTES = 2
        /** 框平滑系数(新框权重),抑制检测框逐帧抖动。 */
        private const val BOX_ALPHA = 0.55f
        private const val MATCH_IOU = 0.15f
    }

    val engine = InferenceEngine(context)
    private val store = FaceStore(context)

    @Volatile
    var threadCount: Int = 2
        private set
    private var pool: ExecutorService = newPool(2)
    private val semaphore = Semaphore(2)
    private val threadSeq = AtomicInteger(0)

    private val submitted = AtomicLong(0)
    private val completed = AtomicLong(0)
    private val semTimeouts = AtomicLong(0)
    private val taskTimeouts = AtomicLong(0)

    @Volatile
    var identifyEnabled = true
    @Volatile
    var livenessEnabled = true

    /** 每张被跟踪的人脸各自保存:位置、特征历史、活体投票历史、稳定身份。 */
    private class TrackState {
        var id = 0
        /** 平滑后的框;漏检帧时保留,用于重关联。 */
        var box = FloatArray(4)
        var lastSeenFrame = 0L
        val embedHistory = ArrayDeque<FloatArray>()
        val liveHistory = ArrayDeque<Int>()
        var stableLabel: String? = null
        var candidateLabel: String? = null
        var candidateCount = 0
        var lastLiveState = 0
    }
    private val tracks = ArrayList<TrackState>()
    private var nextTrackId = 1
    private var frameSeq = 0L
    /** 画面中面积最大的那张脸对应的轨迹,注册时用它。 */
    private var primaryTrack: TrackState? = null
    private val latencyWindow = ArrayDeque<Long>()
    // 优化实验用:各阶段耗时、JPEG 编码耗时与大小(滚动窗口)
    private val detectWindow = ArrayDeque<Long>()
    private val embedWindow = ArrayDeque<Long>()
    private val liveWindow = ArrayDeque<Long>()
    private val encodeWindow = ArrayDeque<Long>()
    private val jpegWindow = ArrayDeque<Long>()

    private fun addWindow(w: ArrayDeque<Long>, value: Long) {
        w.addLast(value)
        while (w.size > 120) w.removeFirst()
    }

    private fun avgOf(w: ArrayDeque<Long>): Long {
        val list = synchronized(this) { w.toList() }
        return if (list.isEmpty()) 0 else list.average().toLong()
    }

    /** 模型侧优化:检测输入分辨率(320 基线 / 256 优化)。 */
    fun setDetectorInputSize(size: Int) {
        engine.scrfdInputSize = if (size in 160..640 && size % 32 == 0) size else InferenceEngine.DEFAULT_DET_INPUT
    }

    /** 模型侧优化:检测推理后端(NNAPI 加速 / CPU 基线),返回实际生效的后端。 */
    fun setDetectorBackend(useNnapi: Boolean): String = engine.setDetectorBackend(useNnapi)

    private fun newPool(n: Int): ExecutorService = Executors.newFixedThreadPool(n) { r ->
        Thread(r, "infer-${threadSeq.incrementAndGet()}").apply { isDaemon = true }
    }

    @Synchronized
    fun setThreadCount(n: Int) {
        val count = n.coerceIn(1, 4)
        if (count == threadCount) return
        pool.shutdownNow()
        threadCount = count
        pool = newPool(count)
        // Semaphore 的许可数不可变,直接换一个新的
        semaphoreRef.set(Semaphore(count))
        semaphoreField = semaphoreRef.get()
    }

    // 为了在运行中替换许可数,使用一个可变引用
    private val semaphoreRef = java.util.concurrent.atomic.AtomicReference(Semaphore(2))
    @Volatile
    private var semaphoreField: Semaphore = semaphoreRef.get()

    fun analyze(frame: FaceFrame): FrameResult {
        val begin = SystemClock.elapsedRealtimeNanos()
        submitted.incrementAndGet()
        val sem = semaphoreField
        if (!sem.tryAcquire(ACQUIRE_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
            semTimeouts.incrementAndGet()
            return errorResult(frame, begin, "推理繁忙:等待信号量超时")
        }
        try {
            val future = pool.submit(Callable { process(frame) })
            return try {
                val r = future.get(TASK_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                completed.incrementAndGet()
                r
            } catch (e: Exception) {
                future.cancel(true)
                taskTimeouts.incrementAndGet()
                errorResult(frame, begin, "推理超时或异常:${e.javaClass.simpleName}")
            }
        } finally {
            sem.release()
        }
    }

    private fun process(frame: FaceFrame): FrameResult {
        val begin = SystemClock.elapsedRealtimeNanos()
        val out = engine.process(frame.jpeg, true, livenessEnabled)
        if (out.error != null) return errorResult(frame, begin, out.error, out)

        val facesBoxes = ArrayList<FaceBox>(out.faces.size)
        var primaryLabel: String? = null
        var primarySim = 0f
        var primaryLive = 0
        var primaryLiveReal = 0f

        synchronized(this) {
            frameSeq++
            // 多人场景:每张脸与已有轨迹关联(允许短暂漏检),各自维护活体投票和特征历史
            val nextTracks = ArrayList<TrackState>(out.faces.size)
            val used = BooleanArray(tracks.size)
            for ((idx, fa) in out.faces.withIndex()) {
                val d = fa.detection
                var bestIdx = -1
                var bestScore = 0.05f
                for (i in tracks.indices) {
                    if (used[i]) continue
                    val score = matchScore(d.box, tracks[i].box)
                    if (score > bestScore) {
                        bestScore = score
                        bestIdx = i
                    }
                }
                val track: TrackState
                if (bestIdx >= 0) {
                    track = tracks[bestIdx]
                    used[bestIdx] = true
                    // 框平滑:旧框与新框加权,抑制逐帧抖动
                    for (k in 0..3) track.box[k] = track.box[k] * (1f - BOX_ALPHA) + d.box[k] * BOX_ALPHA
                } else {
                    track = TrackState()
                    track.id = nextTrackId++
                    track.box = d.box.copyOf()
                }
                track.lastSeenFrame = frameSeq
                val sb = track.box

                // 1) 这张脸自己的活体投票(带迟滞:已确认后需 3 张相反票才翻转)
                var liveState = 0
                var liveReal = 0f
                if (livenessEnabled && fa.liveProbs != null) {
                    liveReal = fa.liveProbs[1]
                    val vote = when {
                        liveReal >= LIVE_REAL_THRESHOLD -> 1
                        liveReal <= LIVE_FAKE_THRESHOLD -> 2
                        else -> 0
                    }
                    if (vote != 0) {
                        track.liveHistory.addLast(vote)
                        while (track.liveHistory.size > HISTORY_SIZE) track.liveHistory.removeFirst()
                    }
                    val realVotes = track.liveHistory.count { it == 1 }
                    val fakeVotes = track.liveHistory.count { it == 2 }
                    val prev = track.lastLiveState
                    liveState = when {
                        fakeVotes >= HISTORY_VOTES -> 2
                        realVotes >= HISTORY_VOTES -> 1
                        prev == 1 && fakeVotes < HISTORY_VOTES -> 1
                        prev == 2 && realVotes < HISTORY_VOTES -> 2
                        else -> 0
                    }
                }
                track.lastLiveState = liveState

                // 2) 只有活体确认为真人的这张脸才做身份匹配
                var label: String? = null
                var sim = 0f
                val emb = fa.embedding
                if (liveState == 1 && emb != null) {
                    track.embedHistory.addLast(emb)
                    while (track.embedHistory.size > REGISTRATION_FRAMES) track.embedHistory.removeFirst()
                    val query = meanNormalized(track.embedHistory.toList().takeLast(QUERY_SMOOTH_FRAMES))
                    val best = if (query != null) store.best(query) else null
                    if (best != null) {
                        sim = best.second
                        if (identifyEnabled) {
                            when {
                                best.second >= RECOGNITION_THRESHOLD -> {
                                    if (track.candidateLabel == best.first) {
                                        track.candidateCount++
                                    } else {
                                        track.candidateLabel = best.first
                                        track.candidateCount = 1
                                    }
                                    if (track.candidateCount >= IDENTITY_CONFIRM_VOTES) {
                                        track.stableLabel = best.first
                                    }
                                }
                                best.second < RECOGNITION_THRESHOLD - RECOGNITION_HYSTERESIS -> {
                                    track.stableLabel = null
                                    track.candidateLabel = null
                                    track.candidateCount = 0
                                }
                                else -> {
                                    if (track.stableLabel != null && track.stableLabel != best.first) {
                                        track.stableLabel = null
                                    }
                                    track.candidateLabel = null
                                    track.candidateCount = 0
                                }
                            }
                        }
                        label = track.stableLabel
                    }
                }
                nextTracks.add(track)
                facesBoxes.add(
                    FaceBox(
                        sb[0], sb[1], sb[2], sb[3], d.score, d.kps,
                        label, sim, liveState, liveReal
                    )
                )
                // out.faces 已按面积从大到小排序,第 0 张是画面中最大的脸
                if (idx == 0) {
                    primaryLabel = label
                    primarySim = sim
                    primaryLive = liveState
                    primaryLiveReal = liveReal
                }
            }
            // 漏检的轨迹保留若干帧,避免一帧没检测到就丢掉投票/身份历史
            val kept = ArrayList<TrackState>()
            for (i in tracks.indices) {
                val t = tracks[i]
                if (!used[i] && frameSeq - t.lastSeenFrame <= TRACK_GRACE_FRAMES) kept.add(t)
            }
            tracks.clear()
            tracks.addAll(nextTracks)
            tracks.addAll(kept)
            primaryTrack = nextTracks.firstOrNull()
        }

        val totalMs = (SystemClock.elapsedRealtimeNanos() - begin) / 1_000_000
        synchronized(this) {
            latencyWindow.addLast(totalMs)
            while (latencyWindow.size > 120) latencyWindow.removeFirst()
            addWindow(detectWindow, out.detectMs)
            if (out.embedMs > 0) addWindow(embedWindow, out.embedMs / out.faces.size.coerceAtLeast(1))
            if (out.liveMs > 0) addWindow(liveWindow, out.liveMs / out.faces.size.coerceAtLeast(1))
            if (frame.encodeMs > 0) addWindow(encodeWindow, frame.encodeMs)
            if (frame.jpeg.isNotEmpty()) addWindow(jpegWindow, frame.jpeg.size.toLong())
        }
        return FrameResult(
            requestId = frame.requestId,
            faces = facesBoxes.toTypedArray(),
            imageWidth = out.width,
            imageHeight = out.height,
            detectMs = out.detectMs,
            alignMs = out.alignMs,
            recognizeMs = out.embedMs,
            livenessMs = out.liveMs,
            totalMs = totalMs,
            label = primaryLabel,
            similarity = primarySim,
            liveReal = primaryLiveReal,
            liveFake = if (livenessEnabled) 1f - primaryLiveReal else 0f,
            liveState = primaryLive,
            servicePid = Process.myPid(),
            error = null
        )
    }

    private fun boxIou(a: FloatArray, b: FloatArray): Float {
        val xx1 = maxOf(a[0], b[0])
        val yy1 = maxOf(a[1], b[1])
        val xx2 = minOf(a[2], b[2])
        val yy2 = minOf(a[3], b[3])
        val w = maxOf(0f, xx2 - xx1)
        val h = maxOf(0f, yy2 - yy1)
        val inter = w * h
        val areaA = (a[2] - a[0]) * (a[3] - a[1])
        val areaB = (b[2] - b[0]) * (b[3] - b[1])
        val union = areaA + areaB - inter
        return if (union <= 0f) 0f else inter / union
    }

    /** 轨迹关联分数:IoU 够大直接用 IoU;否则用中心距离兜底,防止头部转动时 IoU 骤降导致断轨。 */
    private fun matchScore(a: FloatArray, b: FloatArray): Float {
        val iou = boxIou(a, b)
        if (iou >= MATCH_IOU) return iou
        val acx = (a[0] + a[2]) / 2f
        val acy = (a[1] + a[3]) / 2f
        val bcx = (b[0] + b[2]) / 2f
        val bcy = (b[1] + b[3]) / 2f
        val size = minOf(a[2] - a[0], a[3] - a[1], b[2] - b[0], b[3] - b[1])
        val dx = acx - bcx
        val dy = acy - bcy
        val dist = kotlin.math.sqrt(dx * dx + dy * dy)
        return if (size > 1f && dist < 0.6f * size) MATCH_IOU else 0f
    }

    private fun errorResult(frame: FaceFrame, begin: Long, msg: String, out: EngineOutput? = null): FrameResult {
        val total = (SystemClock.elapsedRealtimeNanos() - begin) / 1_000_000
        return FrameResult(
            requestId = frame.requestId,
            faces = emptyArray(),
            imageWidth = out?.width ?: 0,
            imageHeight = out?.height ?: 0,
            detectMs = out?.detectMs ?: 0,
            alignMs = 0,
            recognizeMs = 0,
            livenessMs = 0,
            totalMs = total,
            label = null,
            similarity = 0f,
            liveReal = 0f,
            liveFake = 0f,
            liveState = 0,
            servicePid = Process.myPid(),
            error = msg
        )
    }

    @Synchronized
    fun registerCurrent(label: String): Boolean {
        if (label.isBlank()) return false
        val track = primaryTrack ?: return false
        // 活体未确认为真人时不允许注册,防止用照片注册/污染模板
        if (track.lastLiveState != 1) return false
        // 用这张脸最近最多 8 帧的特征平均作为模板,大幅降低单帧姿态/光照抖动
        val template = meanNormalized(track.embedHistory.toList()) ?: return false
        store.save(label.trim(), template)
        track.stableLabel = null
        return true
    }

    /** 对若干单位特征求平均并重新归一化。 */
    private fun meanNormalized(list: List<FloatArray>): FloatArray? {
        if (list.isEmpty()) return null
        val dim = list[0].size
        val sum = FloatArray(dim)
        var n = 0
        for (v in list) {
            if (v.size != dim) continue
            for (i in 0 until dim) sum[i] += v[i]
            n++
        }
        if (n == 0) return null
        var norm = 0f
        for (i in 0 until dim) {
            sum[i] /= n.toFloat()
            norm += sum[i] * sum[i]
        }
        norm = kotlin.math.sqrt(norm)
        if (norm < 1e-6f) return null
        for (i in 0 until dim) sum[i] /= norm
        return sum
    }

    @Synchronized
    fun listFaces(): Array<String> = store.labels()

    @Synchronized
    fun deleteFace(label: String): Boolean = store.delete(label)

    @Synchronized
    fun resetStats() {
        submitted.set(0)
        completed.set(0)
        semTimeouts.set(0)
        taskTimeouts.set(0)
        latencyWindow.clear()
        detectWindow.clear()
        embedWindow.clear()
        liveWindow.clear()
        encodeWindow.clear()
        jpegWindow.clear()
        tracks.clear()
        primaryTrack = null
    }

    fun statusLine(): String {
        val sem = semaphoreField
        return buildString {
            append("pid=").append(Process.myPid())
            append(" threads=").append(threadCount)
            append(" permits=").append(sem.availablePermits())
            append(" submitted=").append(submitted.get())
            append(" completed=").append(completed.get())
            append(" semTimeout=").append(semTimeouts.get())
            if (identifyEnabled) append(" 识别=开")
            if (livenessEnabled) append(" 活体=开")
        }
    }

    fun debugSnapshot(): String {
        val sem = semaphoreField
        val latencies = synchronized(this) { latencyWindow.toList().sorted() }
        fun pct(p: Double): Long =
            if (latencies.isEmpty()) 0 else latencies[((latencies.size - 1) * p).toInt()]
        val obj = JSONObject()
        obj.put("pid", Process.myPid())
        obj.put("threads", threadCount)
        obj.put("permits", sem.availablePermits())
        obj.put("inFlight", threadCount - sem.availablePermits())
        obj.put("submitted", submitted.get())
        obj.put("completed", completed.get())
        obj.put("semTimeout", semTimeouts.get())
        obj.put("taskTimeout", taskTimeouts.get())
        obj.put("identify", identifyEnabled)
        obj.put("liveness", livenessEnabled)
        obj.put("faces", store.size())
        obj.put("p50", pct(0.50))
        obj.put("p95", pct(0.95))
        obj.put("avg", if (latencies.isEmpty()) 0 else latencies.average().toLong())
        obj.put("loadError", engine.loadError ?: "")
        // 优化实验指标
        obj.put("detInput", engine.scrfdInputSize)
        obj.put("detBackend", engine.detectorBackend)
        obj.put("detAvg", avgOf(detectWindow))
        obj.put("embAvg", avgOf(embedWindow))
        obj.put("liveAvg", avgOf(liveWindow))
        obj.put("encodeAvg", avgOf(encodeWindow))
        obj.put("jpegAvg", avgOf(jpegWindow))
        obj.put("threadNames", Thread.getAllStackTraces().keys
            .filter { it.name.startsWith("infer-") }
            .map { it.name }
            .joinToString(","))
        return obj.toString()
    }
}
