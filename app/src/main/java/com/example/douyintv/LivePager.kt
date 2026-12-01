package com.example.douyintv

import android.util.Log

/**
 * 直播分页器：首页「直播」频道 与 直播播放页 共用同一份翻页状态。
 *
 * <h3>★ 唯一来源：关注的主播里正在直播的</h3>
 * 用户要求：直播列表只显示关注的作者的直播间，推荐池整条链路删除。
 * 卡片标题带「【关注】」，一次拉全（内部最多翻 [MAX_PAGES] 页），
 * 拉完即 [hasMore] = false —— 没有第二个池子。
 *
 * <h3>线程</h3>
 * [next] / [firstBatch] 做网络请求，必须在后台线程调用；调用方 post 回主线程。
 */
object LivePager {

    private const val TAG = "LivePager"
    /** 关注列表内部翻页上限（只防死循环，正常一次就拉全） */
    private const val MAX_PAGES = 3

    /** 直播卡片 id 前缀 */
    const val ID_PREFIX = "live_"
    /** 关注主播的卡片：id 多一段 f_，网格给标题加「【关注】」 */
    private const val FOLLOW_MARK = "f_"

    /** 本轮是否已经拉过关注列表（拉过之后 next 直接到底） */
    private var fetchedFollow = false

    /** 还有没有下一批；false = 关注列表已拉完 */
    var hasMore = true
        private set

    /** 已出现过的房间 id（去重；不带前缀） */
    private val seenIds = LinkedHashSet<String>()

    /** 本次加载到的全部房间（按取到顺序；首页从播放页回来时靠它补齐网格） */
    val collected = ArrayList<DouyinApi.VideoItem>()

    /** 重新从第一批开始（切换频道 / 重新加载直播时调用） */
    fun reset() {
        fetchedFollow = false
        hasMore = true
        seenIds.clear()
        collected.clear()
        Log.d(TAG, "直播分页已重置（仅关注来源）")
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

    private fun toItem(room: DouyinApi.LiveRoom): DouyinApi.VideoItem {
        val title = room.title.ifEmpty { "直播中" }
        return DouyinApi.VideoItem(
            awemeId = ID_PREFIX + FOLLOW_MARK + room.roomId,
            desc = "【关注】" + title,
            author = room.nickname.ifEmpty { "主播" },
            videoUrl = room.flvUrl,
            coverUrl = room.coverUrl.ifEmpty { room.avatarUrl },
            altUrls = room.altUrls,
            isPortrait = room.isPortrait
        )
    }

    /** 拉关注主播里正在直播的房间，去重 */
    private fun fetchFollow(cookie: String): List<DouyinApi.VideoItem> {
        val rooms = try {
            DouyinApi.fetchFollowLiveRooms(cookie, maxPages = MAX_PAGES)
        } catch (e: Exception) {
            Log.e(TAG, "拉关注主播直播异常", e)
            emptyList<DouyinApi.LiveRoom>()
        }
        val out = ArrayList<DouyinApi.VideoItem>()
        for (r in rooms) {
            if (!takeSeen(r.roomId)) continue
            out.add(toItem(r))
        }
        return out
    }

    /**
     * 首屏：拉关注主播里正在直播的房间，一次拉全。
     * 没有关注的主播在播 → 返回 exhausted，由调用方显示占位提示。
     */
    fun firstBatch(cookie: String): Batch {
        fetchedFollow = true
        hasMore = false
        val fresh = fetchFollow(cookie)
        if (fresh.isEmpty()) {
            Log.d(TAG, "关注的主播当前没有在播 → 直播列表为空")
            return Batch(exhausted = true)
        }
        collected.addAll(fresh)
        Log.d(TAG, "首屏：关注主播在播 ${fresh.size} 个")
        return Batch(fresh)
    }

    /** 拉下一批（翻页用）。首屏请用 [firstBatch]。关注列表一次拉全，之后直接到底。 */
    fun next(cookie: String): Batch {
        if (fetchedFollow) {
            hasMore = false
            return Batch(exhausted = true)
        }
        // 首屏没走 [firstBatch]（如播放页直接续拉）的兜底路径
        fetchedFollow = true
        hasMore = false
        val fresh = fetchFollow(cookie)
        if (fresh.isEmpty()) return Batch(exhausted = true)
        collected.addAll(fresh)
        Log.d(TAG, "关注主播在播 +${fresh.size} 个")
        return Batch(fresh)
    }

    /** 一批结果：items 为空时看 error / exhausted 区分「出错」还是「到底了」 */
    data class Batch(
        val items: List<DouyinApi.VideoItem> = emptyList(),
        val error: String? = null,
        val exhausted: Boolean = false
    )
}
