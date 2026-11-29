package com.example.douyintv

import android.util.Log
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.Future

/**
 * 直播分页器（2.44 提速重做）：首页「直播」频道 与 直播播放页 共用同一份翻页状态。
 *
 * <h3>只有两个来源，关注优先</h3>
 * 1. **关注的主播里正在直播的**（[fetchFollowLiveRooms]）：排在最前，卡片标题带「【关注】」。
 *    ★ 关注主播无条件置顶 —— 用户就冲着他们进来，直接排在所有推荐房间之前。
 * 2. **推荐池**（channel_id=0）：热门房间。推荐池拉完即到底，不再有第三个池。
 *
 * <h3>★ 2.44 提速：删除逐房间 HTTP 预检过滤</h3>
 * 旧版每一批都要过 `LiveProbe.probeAll()`：对每间房的每条线路发 HTTP 请求探 FLV 头 /
 * m3u8 首分片（单房间 1.5 秒预算 × 多批串行），首屏常常等 3~6 秒才出卡片 ——
 * 这就是「直播列表加载慢」的主因，也正是用户说的「以前那个过滤功能」。
 * 现在直接删掉：接口下发的线路本身已按「标清优先、FLV/HLS 交替」排好，
 * 播放页有自己的首帧看门狗 + 自动换线兜底，列表阶段无需再逐个探。
 * 删除后，首屏耗时只取决于两个列表接口本身（并发拉取，通常 1 秒内）。
 *
 * <h3>首屏加速</h3>
 * [firstBatch] 把「关注主播」+「推荐池首批」两个接口**并发**拉取，只做一次装配，
 * 不再像旧版那样串行拉完再各探一次。
 *
 * <h3>线程</h3>
 * [next] / [firstBatch] 做网络请求，必须在后台线程调用；调用方 post 回主线程。
 */
object LivePager {

    private const val TAG = "LivePager"
    /** 单次拉几个房间（接口上限就是 6） */
    private const val BATCH = 6
    /** 单个池子的翻页上限（只防死循环，正常早就到底了） */
    private const val MAX_PAGES = 30
    /** 连着几批全是老房间就停 */
    private const val MAX_DUP_RETRY = 3
    /** 推荐池只取前几批：它去重后就 7 个房间，翻也是白翻 */
    private const val POOL0_MAX_PAGES = 2

    /** 直播卡片 id 前缀 */
    const val ID_PREFIX = "live_"
    /** 关注主播的卡片：id 多一段 f_，网格给标题加「【关注】」 */
    private const val FOLLOW_MARK = "f_"

    /** 来源阶段：0 = 关注主播在播，1 = 推荐池（唯一来源），2 = 两个来源都拉完 */
    private var stage = 0
    private var offset = 0
    private var pages = 0
    private var dupBatches = 0

    /** 还有没有下一批；false = 关注 + 推荐两个来源都拉空了 */
    var hasMore = true
        private set

    /** 已出现过的房间 id（跨来源去重；不带前缀） */
    private val seenIds = LinkedHashSet<String>()

    /** 本次加载到的全部房间（按取到顺序；首页从播放页回来时靠它补齐网格） */
    val collected = ArrayList<DouyinApi.VideoItem>()

    /** 确定播不了的房间（播放页判死）：不进列表、不进换台序列。内存级，重启重判 */
    private val badIds = LinkedHashSet<String>()

    /** 首屏并发拉关注 + 推荐两个列表接口（都比旧的逐房间探测快得多） */
    private val fetchExec = Executors.newFixedThreadPool(2) { r ->
        Thread(r, "live-fetch").apply { isDaemon = true }
    }

    @Synchronized
    fun markBad(awemeId: String) {
        val id = roomIdOf(awemeId)
        if (badIds.add(id)) Log.d(TAG, "标记播不了的房间 $id（累计 ${badIds.size}）")
    }

    @Synchronized
    fun isBad(awemeId: String): Boolean = badIds.contains(roomIdOf(awemeId))

    fun isFollow(awemeId: String): Boolean = awemeId.startsWith(ID_PREFIX + FOLLOW_MARK)

    /**
     * 关注主播强制置顶（组内保持接口下发的原始顺序）。
     * ★ 2.44：这里原本调用 `LiveProbe.probeAll()` 做逐房间 HTTP 探测过滤，
     *   它是加载慢的根源。现在只做纯内存的关注置顶，零网络等待。
     */
    private fun arrange(items: List<DouyinApi.VideoItem>): List<DouyinApi.VideoItem> {
        if (items.isEmpty()) return items
        val follow = items.filter { isFollow(it.awemeId) }
        val rest = items.filter { !isFollow(it.awemeId) }
        if (follow.isNotEmpty()) Log.d(TAG, "关注主播在播 ${follow.size} 个 → 置顶")
        return follow + rest
    }

    /** 一批结果：items 为空时看 error / exhausted 区分「出错」还是「到底了」 */
    data class Batch(
        val items: List<DouyinApi.VideoItem> = emptyList(),
        val error: String? = null,
        val exhausted: Boolean = false
    )

    /** 重新从第一批开始（切换频道 / 重新加载直播时调用） */
    fun reset() {
        stage = 0
        offset = 0
        pages = 0
        dupBatches = 0
        hasMore = true
        seenIds.clear()
        collected.clear()
        Log.d(TAG, "直播分页已重置")
    }

    /** 把已经拿到的房间登记进去（避免后面续拉又拉回同一批） */
    fun markSeen(items: List<DouyinApi.VideoItem>) {
        for (it in items) if (it.awemeId.startsWith(ID_PREFIX)) takeSeen(roomIdOf(it.awemeId))
    }

    @Synchronized
    private fun takeSeen(id: String): Boolean = seenIds.add(id)

    private fun roomIdOf(awemeId: String): String {
        var s = awemeId.removePrefix(ID_PREFIX)
        if (s.startsWith(FOLLOW_MARK)) s = s.removePrefix(FOLLOW_MARK)
        return s
    }

    private fun toItem(room: DouyinApi.LiveRoom, follow: Boolean): DouyinApi.VideoItem {
        val title = room.title.ifEmpty { "直播中" }
        return DouyinApi.VideoItem(
            awemeId = ID_PREFIX + (if (follow) FOLLOW_MARK else "") + room.roomId,
            desc = if (follow) "【关注】" + title else title,
            author = room.nickname.ifEmpty { "主播" },
            videoUrl = room.flvUrl,
            coverUrl = room.coverUrl.ifEmpty { room.avatarUrl },
            altUrls = room.altUrls,
            isPortrait = room.isPortrait
        )
    }

    /** 拉关注主播的房间（翻页收敛到 2 页），去重 + 排除已拉黑 */
    private fun fetchFollow(cookie: String): List<DouyinApi.VideoItem> {
        val rooms = try {
            DouyinApi.fetchFollowLiveRooms(cookie, maxPages = 2)
        } catch (e: Exception) {
            Log.e(TAG, "拉关注主播直播异常", e)
            emptyList<DouyinApi.LiveRoom>()
        }
        val out = ArrayList<DouyinApi.VideoItem>()
        for (r in rooms) {
            if (isBad(r.roomId)) continue
            if (!takeSeen(r.roomId)) continue
            out.add(toItem(r, true))
        }
        return out
    }

    /** 拉推荐池的一批原始 item（去重 + 排除拉黑），并推进分页状态 */
    private fun fetchPool(cookie: String, channelId: Int): Triple<List<DouyinApi.VideoItem>, String?, Boolean> {
        val res: DouyinApi.LiveFeedResult? = try {
            DouyinApi.fetchLiveRooms(cookie, offset = offset, count = BATCH, channelId = channelId)
        } catch (e: Exception) {
            Log.e(TAG, "拉直播列表异常", e)
            null
        }
        if (res == null) return Triple(emptyList(), DouyinApi.lastError.ifBlank { "网络请求失败" }, false)
        if (res.rooms.isEmpty()) return Triple(emptyList(), null, true)
        pages++
        offset = res.nextOffset
        hasMore = res.hasMore && pages < MAX_PAGES
        val out = ArrayList<DouyinApi.VideoItem>()
        for (room in res.rooms) {
            if (isBad(room.roomId)) continue
            if (!takeSeen(room.roomId)) continue
            out.add(toItem(room, false))
        }
        return Triple(out, null, false)
    }

    /**
     * ★ 首屏专享：把「关注主播」+「推荐池首批」两个接口**并发**拉取，一次装配。
     * 调用后 [stage] 已推进到推荐池，后续翻页直接用 [next]。
     */
    fun firstBatch(cookie: String): Batch {
        stage = 1
        pages = 0
        offset = 0
        hasMore = true
        dupBatches = 0

        // 两个列表接口并发：旧的「先拉关注、再拉推荐、各自探测」是串行的，慢得多
        val fFollow: Future<List<DouyinApi.VideoItem>> =
            fetchExec.submit(Callable { fetchFollow(cookie) })
        val fPool: Future<Triple<List<DouyinApi.VideoItem>, String?, Boolean>> =
            fetchExec.submit(Callable { fetchPool(cookie, channelId = 0) })

        val follow = try {
            fFollow.get()
        } catch (t: Throwable) {
            Log.e(TAG, "关注直播拉取失败", t)
            emptyList()
        }
        val pool = try {
            fPool.get()
        } catch (t: Throwable) {
            Log.e(TAG, "推荐直播拉取失败", t)
            Triple(emptyList<DouyinApi.VideoItem>(), DouyinApi.lastError.ifBlank { "推荐池拉取失败" }, false)
        }
        val (poolItems, err, exhausted) = pool

        val raw = ArrayList<DouyinApi.VideoItem>(follow.size + poolItems.size)
        raw.addAll(follow)
        raw.addAll(poolItems)
        if (raw.isEmpty()) {
            return Batch(error = err, exhausted = exhausted && follow.isEmpty())
        }
        val arranged = arrange(raw)
        collected.addAll(arranged)
        Log.d(TAG, "首屏并发拉取：关注 ${follow.size} + 推荐 ${poolItems.size} → 置顶后 ${arranged.size} 个")
        return Batch(arranged)
    }

    /** 拉下一批新房间（翻页用）。首屏请用 [firstBatch]。 */
    fun next(cookie: String): Batch {
        var dupAttempt = 0
        while (true) {
            // ---------- 第一站：关注的主播正在直播（仅当还没取过时）----------
            if (stage == 0) {
                stage = 1
                val fresh = fetchFollow(cookie)
                if (fresh.isNotEmpty()) {
                    val arranged = arrange(fresh)
                    collected.addAll(arranged)
                    Log.d(TAG, "关注主播在播 +${arranged.size} 个 → 排在最前")
                    return Batch(arranged)
                }
                Log.d(TAG, "关注的主播当前没有开播 → 直接进推荐池")
                continue
            }

            // ---------- 第二站：推荐池（channel_id=0，唯一池）----------
            if (stage >= 2 || pages >= POOL0_MAX_PAGES) {
                hasMore = false
                Log.d(TAG, "推荐池拉完（$pages 批）→ 关注 + 推荐两个来源到底")
                return Batch(exhausted = true)
            }

            val (fresh, err, exhausted) = fetchPool(cookie, channelId = 0)
            if (err != null) return Batch(error = err)
            if (exhausted || fresh.isEmpty()) {
                hasMore = false
                return Batch(exhausted = true)
            }
            val arranged = arrange(fresh)
            if (arranged.isEmpty()) {
                dupBatches++
                if (hasMore && dupAttempt < MAX_DUP_RETRY) {
                    dupAttempt++
                    Log.d(TAG, "直播第 $pages 批全是老房间 → 换下一批（第 $dupBatches 次）")
                    continue
                }
                hasMore = false
                return Batch(exhausted = true)
            }
            dupBatches = 0
            collected.addAll(arranged)
            Log.d(TAG, "直播 +${arranged.size} 个（推荐池第 $pages 批，累计 ${seenIds.size}）")
            return Batch(arranged)
        }
    }
}
