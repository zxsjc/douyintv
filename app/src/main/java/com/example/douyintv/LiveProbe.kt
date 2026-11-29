package com.example.douyintv

import android.util.Log
import okhttp3.Request
import java.net.URL
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 直播预检（2.43 重做）：在列表阶段就把每条线路「探清楚」，只让真能播的房间进列表，
 * 并把**最佳线路 + 编码结论**写回 item，播放页据此直连，不再从头逐条试错。
 *
 * <h3>为什么要重做</h3>
 * 旧版有一个致命漏洞：FLV 头部读不到 videocodecid 时 [videoCodecId] 返回 0.0，
 * 而判断是 `codec > 0 && codec != 7.0` 才判死 —— 于是 **codec=0（没探到编码，
 * 多数是 HEVC / 音频房 / 异常流）被当成「可播」放进列表**，用户点进去必然连不上。
 * 这就是「列表里大量房间点不开」的根源。
 *
 * <h3>分级评估（GRADE_*）</h3>
 * · [GRADE_H264_FLV] H.264 的 FLV：ExoPlayer 直接吃，**秒播**，最优；
 * · [GRADE_HLS]       HLS(.ts)：能带 HEVC，盒子有硬解，1~2 秒起播，可靠；
 * · [GRADE_FLV_UNKNOWN] FLV 头部正常但读不到 videocodecid：可能是纯音频房 / 元数据
 *   不给编码，**保留但排后面**（有声音、画面待定），不当「确定可播」误推给用户；
 * · [GRADE_SOFT]      超时 / 连接重置：只是没探清，留作最后兜底；
 * · [GRADE_DEAD]      确定播不了：HTTP 4xx / 不是 FLV / 不是 m3u8 / HEVC 的 FLV /
 *   m3u8 首个分片 404 —— 直接剔除，拉黑。
 *
 * 探测结论写回 [DouyinApi.VideoItem.liveCodec] / [liveGrade]，播放页读它决定
 * 首帧预算（FLV 短、HLS 长）与是否跳过试错。
 *
 * <h3>线程与预算</h3>
 * 一批房间并发探（6 线程），单房间总预算 [ROOM_BUDGET_MS]，HLS 分片校验另给短超时。
 */
object LiveProbe {

    private const val TAG = "LiveProbe"
    private const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/122.0.0.0 Safari/537.36"

    /** 可播质量分级：数字越大越可靠，播放页与排序共用 */
    const val GRADE_H264_FLV = 3
    const val GRADE_HLS = 2
    const val GRADE_FLV_UNKNOWN = 1
    const val GRADE_SOFT = 0
    const val GRADE_DEAD = -1

    /** 写回 item 的编码结论（播放页据此选首帧预算） */
    const val CODEC_H264 = "h264"
    const val CODEC_HLS = "hls"

    /** 单次探测最长等多久（个别 m3u8 首字节要 2.4~2.6 秒，别误判成播不了） */
    private const val CALL_TIMEOUT_MS = 3200L
    /** 一个房间最多探几条线路 */
    private const val MAX_CANDIDATES = 6
    /** 单个房间总探测预算：不能一条一条死等，否则首屏被拖到 20 秒以上 */
    private const val ROOM_BUDGET_MS = 1500L
    /** HLS 首个分片校验的短超时（只确认分片在，不下载整片） */
    private const val SEGMENT_TIMEOUT_MS = 900L

    private val pool: ExecutorService = Executors.newFixedThreadPool(6) { r ->
        Thread(r, "live-probe").apply { isDaemon = true }
    }

    private val client by lazy {
        DouyinApi.httpClient().newBuilder()
            .connectTimeout(1500, TimeUnit.MILLISECONDS)
            .readTimeout(2600, TimeUnit.MILLISECONDS)
            .callTimeout(CALL_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .build()
    }

    /**
     * 探测一批房间：只返回有救的（确定全死的剔除），最佳线路排首位、编码分级写回 item，
     * 并按质量分级从高到低排序 —— 这样网格前面永远是「点了就能秒播」的房间。
     */
    fun probeAll(items: List<DouyinApi.VideoItem>): List<DouyinApi.VideoItem> {
        if (items.isEmpty()) return items
        val futures = items.map { item -> pool.submit(Callable { probeOne(item) }) }
        val out = ArrayList<DouyinApi.VideoItem>(items.size)
        for (i in items.indices) {
            val r = try {
                // 留一点余量给房间预算内的最后一条线路收尾
                futures[i].get(ROOM_BUDGET_MS + 1200L, TimeUnit.MILLISECONDS)
            } catch (t: Throwable) {
                // 整个任务没跑完 → 当「没探清」保留，交给播放页 3 秒预算兜底
                Log.d(TAG, "? 探测没跑完：" + items[i].author + "，保留兜底")
                items[i].copy(liveGrade = GRADE_SOFT)
            }
            if (r != null) out.add(r)
        }
        // 质量分级高的排前面；同级保持原顺序（稳定排序）
        val sorted = out.sortedByDescending { it.liveGrade }
        val dead = items.size - out.size
        if (dead > 0) Log.d(TAG, "预检：剔掉 $dead 个确定播不了的房间")
        Log.d(TAG, "预检分级：" + sorted.groupingBy { it.liveGrade }.eachCount()
            .toSortedMap(compareByDescending { it }))
        return sorted
    }

    /** 一条线路的探测结论 */
    private class Verdict(val grade: Int, val codec: String, val why: String) {
        val playable: Boolean get() = grade >= GRADE_FLV_UNKNOWN
    }

    /**
     * 探一个房间：返回重排过线路、带编码分级的 item；**确定**一条都播不了才返回 null。
     */
    fun probeOne(item: DouyinApi.VideoItem): DouyinApi.VideoItem? {
        val cands = (listOf(item.videoUrl) + item.altUrls)
            .filter { it.isNotBlank() }
            .distinct()
            .take(MAX_CANDIDATES)
        if (cands.isEmpty()) return null

        var bestUrl = ""
        var bestCodec = ""
        var bestGrade = GRADE_DEAD
        var softUrl = ""
        val deadline = android.os.SystemClock.uptimeMillis() + ROOM_BUDGET_MS

        for (u in cands) {
            val left = deadline - android.os.SystemClock.uptimeMillis()
            if (left < 150L) {
                if (softUrl.isEmpty()) softUrl = u   // 预算用完，剩下的留作兜底
                break
            }
            val v = check(u, left)
            Log.d(TAG, "  " + item.author + " " + proto(u) + " grade=" + v.grade +
                    " codec=" + v.codec + " " + v.why + urlTail(u))
            when {
                v.grade == GRADE_H264_FLV -> {
                    // 找到秒播线路，立刻定案（H.264 FLV 是最优，不用再往下探）
                    val rest = cands.filter { it != u }
                    Log.d(TAG, "✓ " + item.author + " → 秒播 FLV/H.264")
                    return item.copy(
                        videoUrl = u, altUrls = rest,
                        liveCodec = CODEC_H264, liveGrade = GRADE_H264_FLV
                    )
                }
                v.playable && v.grade > bestGrade -> {
                    bestGrade = v.grade; bestUrl = u; bestCodec = v.codec
                }
                v.grade == GRADE_SOFT && softUrl.isEmpty() -> softUrl = u
            }
        }

        val chosen: String
        val grade: Int
        val codec: String
        when {
            bestGrade >= GRADE_FLV_UNKNOWN -> {
                chosen = bestUrl; grade = bestGrade; codec = bestCodec
            }
            softUrl.isNotEmpty() -> {
                chosen = softUrl; grade = GRADE_SOFT; codec = ""
            }
            else -> {
                Log.d(TAG, "✗ " + item.author + " 全部线路确定播不了 → 不进列表")
                return null
            }
        }
        val rest = cands.filter { it != chosen }
        val tag = when (grade) {
            GRADE_HLS -> "HLS(可播)"
            GRADE_FLV_UNKNOWN -> "FLV(编码未明，兜底)"
            else -> "没探清(兜底)"
        }
        Log.d(TAG, "✓ " + item.author + " → $tag " + proto(chosen))
        return item.copy(videoUrl = chosen, altUrls = rest, liveCodec = codec, liveGrade = grade)
    }

    /** 探一条线路；[budgetMs] 是这次最多能等多久 */
    private fun check(url: String, budgetMs: Long = CALL_TIMEOUT_MS): Verdict {
        val isHls = url.contains(".m3u8", true)
        return try {
            val b = Request.Builder()
                .url(url)
                .header("User-Agent", UA)
                .header("Referer", "https://live.douyin.com/")
                .apply { if (!isHls) header("Range", "bytes=0-8191") }
                .build()
            val call = client.newCall(b)
            try {
                call.timeout().timeout(minOf(budgetMs, CALL_TIMEOUT_MS), TimeUnit.MILLISECONDS)
            } catch (_: Throwable) {
            }
            call.execute().use { resp ->
                if (!resp.isSuccessful) {
                    // 5xx 可能是临时故障 → 没探清；4xx 是确定死链
                    return Verdict(
                        if (resp.code() >= 500) GRADE_SOFT else GRADE_DEAD,
                        "", "HTTP " + resp.code()
                    )
                }
                val limit = if (isHls) 4096 else 8192
                val buf = ByteArray(limit)
                var len = 0
                val ins = resp.body()!!.byteStream()
                val tmp = ByteArray(1024)
                while (len < limit) {
                    val n = ins.read(tmp, 0, minOf(tmp.size, limit - len))
                    if (n <= 0) break
                    System.arraycopy(tmp, 0, buf, len, n)
                    len += n
                    if (isHls && len >= 64 &&
                        String(buf, 0, len, Charsets.UTF_8).contains("#EXTM3U")
                    ) break
                }
                if (len == 0) return Verdict(GRADE_SOFT, "", "空响应")

                if (isHls) {
                    val head = String(buf, 0, len, Charsets.UTF_8)
                    if (!head.contains("#EXTM3U")) {
                        return Verdict(GRADE_DEAD, "", "不是 m3u8")
                    }
                    // ★ 校验首个分片：只验 #EXTM3U 时坏 m3u8 也会进列表 → 点进去卡死。
                    //   媒体清单能定位第一个 .ts；主清单(#EXT-X-STREAM-INF)交给 ExoPlayer。
                    if (!head.contains("#EXT-X-STREAM-INF")) {
                        val seg = firstSegment(head, url) ?: return Verdict(
                            GRADE_DEAD, "", "m3u8 无分片"
                        )
                        val segOk = checkSegment(seg, budgetMs)
                        if (!segOk) return Verdict(GRADE_DEAD, "", "m3u8 首分片不可用")
                    }
                    return Verdict(GRADE_HLS, CODEC_HLS, "HLS 可用")
                }

                // ---------- FLV ----------
                if (len < 13 || buf[0] != 'F'.code.toByte() || buf[1] != 'L'.code.toByte() ||
                    buf[2] != 'V'.code.toByte()
                ) return Verdict(GRADE_DEAD, "", "不是 FLV")
                val codec = videoCodecId(buf, len)
                return when {
                    codec == 12.0 -> Verdict(GRADE_DEAD, "", "HEVC(FLV 解不了)")
                    codec == 7.0 -> Verdict(GRADE_H264_FLV, CODEC_H264, "H.264")
                    codec > 0.0 -> Verdict(GRADE_DEAD, "", "未知编码($codec)")
                    else -> Verdict(
                        GRADE_FLV_UNKNOWN, "", "FLV 无 videocodecid(可能纯音频)"
                    )
                }
            }
        } catch (t: Throwable) {
            // 超时 / 连接重置 → 没探清，不算「播不了」
            Verdict(
                GRADE_SOFT, "",
                t.javaClass.simpleName + (t.message?.let { ":" + it.take(24) } ?: "")
            )
        }
    }

    /** 拉第一个 .ts 分片的前 2KB，确认它真的能下（避开「m3u8 在但分片 404」） */
    private fun checkSegment(segUrl: String, budgetMs: Long): Boolean {
        return try {
            val req = Request.Builder()
                .url(segUrl)
                .header("User-Agent", UA)
                .header("Referer", "https://live.douyin.com/")
                .header("Range", "bytes=0-2047")
                .build()
            val call = client.newCall(req)
            try {
                call.timeout().timeout(minOf(SEGMENT_TIMEOUT_MS, budgetMs), TimeUnit.MILLISECONDS)
            } catch (_: Throwable) {
            }
            call.execute().use { resp ->
                if (!resp.isSuccessful) return false
                val bytes = resp.body()?.byteStream()?.read(ByteArray(16)) ?: 0
                bytes > 0
            }
        } catch (t: Throwable) {
            // 分片校验网络抖动 → 不当「确定死」，放行（交给播放页继续）
            Log.d(TAG, "  分片校验没探清：" + t.javaClass.simpleName)
            true
        }
    }

    /** 从媒体清单里取第一条分片地址，处理相对路径 */
    private fun firstSegment(m3u8: String, baseUrl: String): String? {
        val line = m3u8.lineSequence()
            .map { it.trim() }
            .firstOrNull { it.isNotEmpty() && !it.startsWith("#") }
            ?: return null
        return try {
            if (line.startsWith("http://") || line.startsWith("https://")) line
            else URL(URL(baseUrl), line).toString()
        } catch (t: Throwable) {
            null
        }
    }

    /** 从 FLV 头部的 onMetaData 里读 videocodecid（0x00 后跟 8 字节大端 double） */
    private fun videoCodecId(buf: ByteArray, len: Int): Double {
        val key = "videocodecid".toByteArray(Charsets.US_ASCII)
        var i = 0
        while (i + key.size + 9 <= len) {
            var same = true
            for (k in key.indices) if (buf[i + k] != key[k]) { same = false; break }
            if (same) {
                var j = i + key.size
                while (j < len && buf[j] == 0.toByte()) j++
                if (j + 8 <= len) {
                    var bits = 0L
                    for (k in 0 until 8) bits = (bits shl 8) or (buf[j + k].toLong() and 0xFF)
                    return java.lang.Double.longBitsToDouble(bits)
                }
                return 0.0
            }
            i++
        }
        // 兼容字符串形式："videocodecid" 后跟 2 字节长度 + "avc1"/"hvc1"
        val s = String(buf, 0, len, Charsets.ISO_8859_1)
        if (s.contains("avc1") || s.contains("avcC")) return 7.0
        if (s.contains("hvc1") || s.contains("hev1") || s.contains("hvcC")) return 12.0
        return 0.0
    }

    private fun proto(u: String) = if (u.contains(".m3u8", true)) "HLS" else "FLV"

    private fun urlTail(u: String): String {
        val q = u.indexOf('?')
        val base = if (q > 0) u.substring(0, q) else u
        return " …" + base.takeLast(28)
    }
}
