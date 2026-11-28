package com.example.douyintv

import android.util.Log
import okhttp3.Request
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 直播预检：把房间的几条线路先探一遍，挑出真能播的那一条，探不通的房间直接从列表里剔掉。
 *
 * <h3>为什么要在列表阶段就探</h3>
 * 直播间"连不上"的根因是编码和清晰度：池子里大部分直播是 HEVC（FLV 里
 * videocodecid = 12），而 ExoPlayer 的 FLV 解析只认 H.264；1080p 又常常解不动。
 * 以前是逐个试错（FLV 失败 → HLS → 换清晰度），一失败就黑屏干等。
 * 现在改成**先探后用**：
 * · FLV：Range 取头部 4KB，看 FLV 魔数 + videocodecid。是 H.264(7) 就优先用它
 *   （起播最快，实测 500ms 级）；是 HEVC(12) 就判死，转去试同档 HLS；
 * · HLS：拉 m3u8 看 HTTP 200 且含 #EXTM3U；
 * · 全部探不通 → 这个房间直接不进列表（用户看到的列表里没有"点了必黑"的房间）。
 *
 * 并发探（6 线程），单个房间最多 6 条线路、每条 2 秒超时，一批 6 个房间通常
 * 0.3~0.8 秒探完，不会拖慢首屏。
 */
object LiveProbe {

    private const val TAG = "LiveProbe"
    private const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/122.0.0.0 Safari/537.36"
    /** 单次探测最长等多久（实测个别 m3u8 首字节要 2.4~2.6 秒，别把这个当"播不了"） */
    private const val CALL_TIMEOUT_MS = 3200L
    /** 一个房间最多探几条线路（再多也是同源的） */
    private const val MAX_CANDIDATES = 6
    /**
     * ★ 一个房间的总探测预算：超过就当"没探清"，直接保留这个房间。
     * 不能让它一条一条地等 —— 6 条线路 × 3 秒能把首屏拖到 20 秒以上（真机上实测过）。
     */
    private const val ROOM_BUDGET_MS = 1300L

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

    /** 逐条探测，只返回"至少有一条线路能播"的房间（能播的那条已提到最前） */
    fun probeAll(items: List<DouyinApi.VideoItem>): List<DouyinApi.VideoItem> {
        if (items.isEmpty()) return items
        val futures = items.map { item -> pool.submit(Callable { probeOne(item) }) }
        val out = ArrayList<DouyinApi.VideoItem>(items.size)
        for (i in items.indices) {
            val r = try {
                futures[i].get(ROOM_BUDGET_MS + 900L, TimeUnit.MILLISECONDS)
            } catch (t: Throwable) {
                // 没探完 → 保留原样（宁可留着让播放页去试，也不误杀）
                Log.d(TAG, "? 探测没跑完：" + items[i].author + "，保留")
                items[i]
            }
            if (r != null) out.add(r)
        }
        if (out.size != items.size) {
            Log.d(TAG, "预检：" + items.size + " 个房间里剔掉 " + (items.size - out.size) + " 个播不了的")
        }
        return out
    }

    /** 一条线路的探测结论 */
    private class Verdict(val ok: Boolean, val soft: Boolean, val why: String)

    /**
     * 探一个房间：返回重排过线路的 item；**确定**一条都播不了才返回 null。
     *
     * ★ 区分"确定播不了"和"没探清"：
     * · HTTP 错误 / 不是 FLV / 不是 m3u8 / FLV 里是 HEVC 而 HLS 也没有 → 确定播不了，剔出列表；
     * · 超时、连接被重置这类 → 只是没探清，房间照样留着（线路顺序不动，留给播放页去试，
     *   真有 3 秒连接预算兜着）。宁可多留一个，也不要因为网络抖动把能播的房间误杀。
     */
    fun probeOne(item: DouyinApi.VideoItem): DouyinApi.VideoItem? {
        val cands = (listOf(item.videoUrl) + item.altUrls)
            .filter { it.isNotBlank() }
            .distinct()
            .take(MAX_CANDIDATES)
        val softUrls = ArrayList<String>()
        val deadline = android.os.SystemClock.uptimeMillis() + ROOM_BUDGET_MS
        for (u in cands) {
            val left = deadline - android.os.SystemClock.uptimeMillis()
            if (left < 150L) {
                // 预算用完：剩下的当没探清（房间保留，交给播放页的 3 秒预算去试）
                softUrls.add(u)
                Log.d(TAG, "  " + item.author + " 探测预算用完，剩余线路留给播放页")
                break
            }
            val v = check(u, left)
            if (v.ok) {
                val rest = cands.filter { it != u }
                Log.d(TAG, "✓ " + item.author + " → " + proto(u) + urlTail(u))
                return item.copy(videoUrl = u, altUrls = rest)
            }
            if (v.soft && softUrls.size < 2) softUrls.add(u)
            Log.d(TAG, "  " + item.author + " " + proto(u) + " " + (if (v.soft) "没探清：" else "不可播：") + v.why)
        }
        if (softUrls.isNotEmpty()) {
            // 有没探清的线路 → 留在列表里，把它排到最前面去试
            val first = softUrls.first()
            Log.d(TAG, "? " + item.author + " 没探清，保留并优先试 " + proto(first))
            return item.copy(videoUrl = first, altUrls = cands.filter { it != first })
        }
        Log.d(TAG, "✗ " + item.author + " 全部线路确定播不了 → 不进列表")
        return null
    }

    /** 探一条线路；[budgetMs] 是这次最多能等多久（房间预算的余量） */
    private fun check(url: String, budgetMs: Long = CALL_TIMEOUT_MS): Verdict {
        val isHls = url.contains(".m3u8", true)
        return try {
            val b = Request.Builder()
                .url(url)
                .header("User-Agent", UA)
                .header("Referer", "https://live.douyin.com/")
                .apply { if (!isHls) header("Range", "bytes=0-4095") }
                .build()
            val call = client.newCall(b)
            try {
                call.timeout().timeout(minOf(budgetMs, CALL_TIMEOUT_MS), TimeUnit.MILLISECONDS)
            } catch (_: Throwable) {
            }
            call.execute().use { resp ->
                if (!resp.isSuccessful) return Verdict(false, resp.code() >= 500, "HTTP " + resp.code())
                val limit = if (isHls) 2048 else 4096
                val buf = ByteArray(limit)
                var len = 0
                val ins = resp.body()!!.byteStream()
                val tmp = ByteArray(1024)
                while (len < limit) {
                    val n = ins.read(tmp, 0, minOf(tmp.size, limit - len))
                    if (n <= 0) break
                    System.arraycopy(tmp, 0, buf, len, n)
                    len += n
                    if (isHls && len >= 64 && String(buf, 0, len, Charsets.UTF_8).contains("#EXTM3U")) break
                }
                if (len == 0) return Verdict(false, true, "空响应")
                if (isHls) {
                    val head = String(buf, 0, len, Charsets.UTF_8)
                    return Verdict(head.contains("#EXTM3U"), false, "不是 m3u8")
                }
                if (len < 13 || buf[0] != 'F'.code.toByte() || buf[1] != 'L'.code.toByte() ||
                    buf[2] != 'V'.code.toByte()
                ) return Verdict(false, false, "不是 FLV")
                val codec = videoCodecId(buf, len)
                if (codec == 12.0) return Verdict(false, false, "HEVC（FLV 解不了）")
                if (codec > 0 && codec != 7.0) return Verdict(false, false, "编码不认识（" + codec + "）")
                return Verdict(true, false, "")
            }
        } catch (t: Throwable) {
            // 超时 / 连接被重置 → 没探清，不算"播不了"
            Verdict(false, true, t.javaClass.simpleName + (t.message?.let { ":" + it.take(24) } ?: ""))
        }
    }

    /** 从 FLV 的 onMetaData 里读 videocodecid（0x00 后跟 8 字节大端 double） */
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
        return 0.0
    }

    private fun proto(u: String) = if (u.contains(".m3u8", true)) "HLS" else "FLV"

    private fun urlTail(u: String): String {
        val q = u.indexOf('?')
        val base = if (q > 0) u.substring(0, q) else u
        return " …" + base.takeLast(28)
    }
}
