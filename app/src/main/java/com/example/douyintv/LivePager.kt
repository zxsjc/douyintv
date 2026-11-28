package com.example.douyintv

import android.util.Log

/**
 * 直播分页器：首页「直播」频道 与 直播播放页 共用同一份翻页状态。
 *
 * <h3>三个来源，按顺序拉</h3>
 * 1. **关注的主播里正在直播的**（`fetchFollowLiveRooms`）：网页版推荐池根本不看关注
 *    关系，所以必须单独从「关注列表」接口里筛 `live_status=1` 的人；这批排在最前，
 *    卡片标题带「【关注】」。
 * 2. **推荐池**（`channel_id=0`）：热门房间，池子很小（实测去重后就 7 个），
 *    翻页大量重复 —— 所以一定会走到第 3 步。
 * 3. **第二个房间池**（`channel_id=1`）：本地门店 / 生活类直播，实测能翻出 40+ 个
 *    不同房间，用来把「直播间太少」撑起来。
 *
 * 三个来源共用同一套去重（按房间 id）、连换 3 批、页数上限逻辑，[hasMore] 只在
 * 三个来源都拉空之后才变 false。
 *
 * <h3>线程</h3>
 * [next] 会做网络请求，必须在后台线程调用；返回后由调用方自己 post 回主线程。
 */
object LivePager {

    private const val TAG = "LivePager"
    /** 单次拉几个房间（接口上限就是 6） */
    private const val BATCH = 6
    /** 单个池子的翻页上限（只防死循环，正常早就到底了） */
    private const val MAX_PAGES = 30
    /** 连着几批全是老房间就换池 */
    private const val MAX_DUP_RETRY = 3
    /** 推荐池（channel_id=0）只取前几批：它去重后就 7 个房间，翻也是白翻 */
    private const val POOL0_MAX_PAGES = 2

    /** 直播卡片 id 前缀（首页直播频道与播放页共用） */
    const val ID_PREFIX = "live_"
    /** 关注主播的卡片：id 多一段 f_，网格里给标题加「【关注】」 */
    private const val FOLLOW_MARK = "f_"

    /** 来源阶段：0 = 关注主播在播，1 = 推荐池，2 = 第二个房间池，3 = 全部拉完 */
    private var stage = 0
    private var offset = 0
    private var pages = 0
    private var dupBatches = 0

    /** 还有没有下一批；false = 三个来源都拉空了 */
    var hasMore = true
        private set

    /** 已经出现过的房间 id（跨来源去重，网格与播放页共用；不带前缀） */
    private val seenIds = LinkedHashSet<String>()

    /** 本次加载到的全部房间（按取到顺序）——首页从播放页回来时靠它补齐网格 */
    val collected = ArrayList<DouyinApi.VideoItem>()

    /**
     * 实测播不了的房间（预检失败 / 播放页 3 秒连不上）：不再进列表，也不再进换台序列。
     * 只在内存里记，重启 App 会重新判断 —— 免得一次网络抖动把好房间永久拉黑。
     */
    private val badIds = LinkedHashSet<String>()

    fun markBad(awemeId: String) {
        val id = roomIdOf(awemeId)
        if (badIds.add(id)) Log.d(TAG, "标记播不了的房间 " + id + "（累计 " + badIds.size + "）")
    }

    fun isBad(awemeId: String): Boolean = badIds.contains(roomIdOf(awemeId))

    /**
     * ★ 预检：真去探每条线路能不能播，探不通的房间从本批里剔除并拉黑。
     * 这样网格里不会出现"点进去必黑"的卡片，用户点谁都是能播的。
     */
    private fun verify(items: List<DouyinApi.VideoItem>): List<DouyinApi.VideoItem> {
        if (items.isEmpty()) return items
        val ok = LiveProbe.probeAll(items)
        val okIds = HashSet<String>()
        for (r in ok) okIds.add(r.awemeId)
        for (r in items) if (!okIds.contains(r.awemeId)) markBad(r.awemeId)
        return ok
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
        for (it in items) if (it.awemeId.startsWith(ID_PREFIX)) seenIds.add(roomIdOf(it.awemeId))
    }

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
            // 关注主播的 room_data 里常常没有 cover（只有头像），封面空着就是一块灰底
            coverUrl = room.coverUrl.ifEmpty { room.avatarUrl },
            altUrls = room.altUrls,
            isPortrait = room.isPortrait
        )
    }

    /** 当前池子拉空 → 换到下一个池；已经没有了返回 false */
    private fun switchPool(): Boolean {
        if (stage >= 2) {
            hasMore = false
            Log.d(TAG, "第二个房间池也拉空了 → 判定到底")
            return false
        }
        stage = 2
        offset = 0
        pages = 0
        dupBatches = 0
        hasMore = true
        Log.d(TAG, "推荐池拉空 → 换第二个房间池（channel_id=1）")
        return true
    }

    /**
     * 拉下一批新房间。后台线程调用；返回时 [hasMore] 已经更新。
     * 这一批全是老房间会自己换下一批（最多连换 [MAX_DUP_RETRY] 次），换不出来就换池。
     */
    fun next(cookie: String): Batch {
        var dupAttempt = 0
        while (true) {
            // ---------- 第一站：关注的主播正在直播 ----------
            if (stage == 0) {
                stage = 1
                val rooms = try {
                    DouyinApi.fetchFollowLiveRooms(cookie)
                } catch (e: Exception) {
                    Log.e(TAG, "拉关注主播直播异常", e)
                    emptyList<DouyinApi.LiveRoom>()
                }
                val fresh = ArrayList<DouyinApi.VideoItem>()
                for (r in rooms) if (!isBad(r.roomId) && seenIds.add(r.roomId)) fresh.add(toItem(r, true))
                if (fresh.isNotEmpty()) {
                    val verified = verify(fresh)
                    if (verified.isNotEmpty()) {
                        collected.addAll(verified)
                        Log.d(TAG, "关注主播在播 +${verified.size} 个 → 排在最前")
                        return Batch(verified)
                    }
                }
                Log.d(TAG, "关注的主播当前没有开播 → 直接进推荐池")
                continue
            }

            if (stage > 2) return Batch(exhausted = true)
            // 推荐池翻两批就够了，剩下的全是重复房间 → 直接换大池子
            if (stage == 1 && pages >= POOL0_MAX_PAGES) {
                if (!switchPool()) return Batch(exhausted = true)
                dupAttempt = 0
                continue
            }

            val channelId = if (stage == 1) 0 else 1
            val res: DouyinApi.LiveFeedResult? = try {
                DouyinApi.fetchLiveRooms(cookie, offset = offset, count = BATCH, channelId = channelId)
            } catch (e: Exception) {
                Log.e(TAG, "拉直播列表异常", e)
                null
            }
            if (res == null) {
                return Batch(error = DouyinApi.lastError.ifBlank { "网络请求失败" })
            }
            if (res.rooms.isEmpty()) {
                if (!switchPool()) return Batch(exhausted = true)
                dupAttempt = 0
                continue
            }
            pages++
            offset = res.nextOffset
            hasMore = res.hasMore && pages < MAX_PAGES

            val fresh = ArrayList<DouyinApi.VideoItem>()
            for (room in res.rooms) {
                if (isBad(room.roomId)) continue
                if (!seenIds.add(room.roomId)) continue
                fresh.add(toItem(room, false))
            }
            if (fresh.isEmpty()) {
                dupBatches++
                if (hasMore && dupAttempt < MAX_DUP_RETRY) {
                    dupAttempt++
                    Log.d(TAG, "直播第 $pages 批全是重复房间 → 自动换下一批（第 $dupBatches 次）")
                    continue
                }
                if (!switchPool()) return Batch(exhausted = true)
                dupAttempt = 0
                continue
            }
            // ★ 预检：把"点了也播不了"的房间挡在列表外
            val verified = verify(fresh)
            if (verified.isEmpty()) {
                dupBatches++
                if (hasMore && dupAttempt < MAX_DUP_RETRY) {
                    dupAttempt++
                    Log.d(TAG, "直播第 $pages 批预检后全不可播 → 换下一批")
                    continue
                }
                if (!switchPool()) return Batch(exhausted = true)
                dupAttempt = 0
                continue
            }
            dupBatches = 0
            collected.addAll(verified)
            Log.d(TAG, "直播 +${verified.size} 个（池 $channelId 第 $pages 批，累计 ${seenIds.size}）")
            return Batch(verified)
        }
    }
}
