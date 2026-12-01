package com.example.douyintv

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import java.util.concurrent.TimeUnit

/**
 * 直播播放页（直播频道点卡片进来）。
 *
 * <h3>职责</h3>
 * 起播（Flv / Hls 直播流）、断了自动恢复、**↑↓ 切换直播间**、按返回退出。
 * 整页房间通过 [FeedBus] 带进来，按 `live_` 前缀过滤，记住进入时的下标。
 *
 * <h3>2.42 第二轮重做：为什么以前"连不上 + 连上后反复黑屏提示中断"</h3>
 * 上一版有两个自己造的坑，真机日志抓得很清楚（`直播首帧 513ms` 之后每隔 22 秒
 * 准时出现 `直播画面停住 8000ms，重连`）：
 * 1. **停滞检测用 `currentPosition` 是错的**。直播 HLS 的窗口会往前滑，ExoPlayer
 *    会把播放位置按新窗口重新映射，`currentPosition` 会**变小**。用它判断"位置不前进"
 *    必然每滑一次窗口就误判一次，于是 8 秒后必然"停住 → 重连"，连上 8 秒又停住，
 *    死循环。这一版把"位置是否前进"整个删掉，改成只看**播放器状态**：
 *    连续处于 `STATE_BUFFERING` 超过 [REBUFFER_TIMEOUT] 才算真卡。
 * 2. **重连时无条件盖黑罩**。以前每次重连都 `showCover()`，于是每次重连都黑屏一次；
 *    现在黑罩只在"这个房间还没出过第一帧"时用，出过画面之后的重连一律保留最后一帧
 *    （旧画面不动，只在中间挂一行「重新缓冲…」），不再闪黑。
 *
 * <h3>起播速度</h3>
 * · 线路顺序：同一清晰度 **FLV → HLS**（FLV 没有 playlist 轮询，实测 500~600ms 起播；
 *   HEVC 的 FLV 会在 150ms 内报不支持，立刻掉到 HLS，总耗时也就多 0.2 秒）；
 * · 首帧看门狗按线路类型分开：FLV 2.5 秒、HLS 5 秒，超时立刻换下一条，不傻等；
 * · 缓冲区按直播重设（起播只要 800ms 缓冲），实测首帧普遍 0.5~1.5 秒，最慢也在 5 秒内；
 * · 专用 OkHttp 客户端：连接超时 4 秒（默认 8 秒会让死链拖很久）、读超时 8 秒。
 */
class LivePlayActivity : Activity() {

    companion object {
        private const val TAG = "Live"
        private const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/122.0.0.0 Safari/537.36"
        /** 最多留几条线路（FLV/HLS × 几档清晰度） */
        private const val MAX_URLS = 6
        /** 换台后这段时间内的播放器报错忽略（旧源停掉时会补发错误） */
        private const val SWITCH_QUIET_MS = 600L
        /** 直播卡片 id 前缀（与首页直播频道的卡片 id 规则一致，统一取 LivePager） */
        private const val LIVE_ID_PREFIX = LivePager.ID_PREFIX
        /**
         * ★ 一个直播间的连接总预算（从"开始连这个房间"算起）：
         * 5 秒还没出第一帧就一律放弃、自动跳下一个。
         * 依据实测：能播的房间首帧 500~2500ms；超过 5 秒还黑着的，基本是坏房间或
         * 编码解不动，再等只会让用户盯着黑屏。
         */
        /** ★ 首帧预算：5 秒内没真正出画面 → 自动跳下一个直播间（不回写列表） */
        private const val CONNECT_BUDGET_MS = 5000L
        /** 预算检查间隔（200ms，最多超 0.2 秒，肉眼无感） */
        private const val CONNECT_TICK_MS = 200L
        /** 起播后数据头已到、只差渲染时的额外宽限 */
        private const val COVER_GRACE_MS = 800L
        /** 换下一条线路的等待（比原来的 2 秒短，用户是在等画面） */
        private const val NEXT_URL_DELAY = 300L
        /** ★ 真卡判定：连续处于 BUFFERING 超过这个时间才认为断流（不看播放位置！） */
        private const val REBUFFER_TIMEOUT = 6000L
        /** 缓冲状态轮询间隔 */
        private const val TICK_MS = 1000L
        /** 同一房间同一线路允许"重新缓冲"几次（prepare 重来，不换线路） */
        private const val MAX_SOFT_RECOVER = 2
        /** 一个房间所有线路都挂了 → 自动跳下一个直播间的等待 */
        private const val AUTO_SKIP_DELAY = 800L
        /**
         * ★ 出过画面之后最多容忍几次断流：超过就判定这条源不稳，
         * 直接跳下一个，别让用户看着"正在重连…"一闪一闪没完。
         */
        private const val MAX_FRAME_FAILS = 3
        /** 连续自动跳过多少个就停手（避免整页都播不了时疯狂往下跳） */
        private const val MAX_AUTO_SKIP = 3
        /** 黑罩硬上限（每次起线路都会续期），任何情况下不黑超过这么久 */
        private const val COVER_MAX_MS = 6000L
        /** 直播缓冲：起播只要 800ms，别学点播那样攒 2.5 秒 */
        private const val BUF_MIN_MS = 8000
        private const val BUF_MAX_MS = 30000
        private const val BUF_FOR_PLAYBACK_MS = 800
        private const val BUF_AFTER_REBUFFER_MS = 1500
        /** 直播专用网络超时（死链别拖 8 秒） */
        private const val CONNECT_TIMEOUT_S = 4L
        private const val READ_TIMEOUT_S = 8L
    }

    private lateinit var aspectFrame: AspectFrame
    private lateinit var surfaceView: SurfaceView
    private lateinit var tvTitle: TextView
    private lateinit var tvMeta: TextView
    private lateinit var tvStatus: TextView
    private lateinit var switchCover: View
    /** ★ 2.45.1 顶部信息栏（标题+直播中）与底部按键提示：显示 2 秒后自动隐藏 */
    private lateinit var liveTopBar: View
    private lateinit var liveHint: View

    private val handler = Handler(Looper.getMainLooper())

    /** 直播引擎（固定默认 Exo 硬解，线路已做 HLS 优先）。看门狗全部面向此接口 */
    private var engine: LiveEngine? = null
    /** 引擎回调：把引擎事件桥接到本页原有的状态机（首帧/缓冲/尺寸/错误） */
    private val engineListener = object : LiveEngine.Listener {
        override fun onFirstFrame() {
            if (finished) return
            firstFrame = true
            softRecover = 0
            autoSkips = 0
            hardFails = 0
            frameFails = 0
            handler.removeCallbacks(connectWatch)
            handler.postDelayed({ if (!finished) hideCover() }, 80L)
            tvStatus.visibility = View.GONE
            Log.d(TAG, "直播首帧 ${SystemClock.uptimeMillis() - urlStartedAt}ms [${engine?.name}]")
        }

        override fun onReady() {
            if (finished) return
            Log.d(TAG, "直播 READY（首帧=$firstFrame）[${engine?.name}]")
            if (!firstFrame) {
                // READY 后延迟确认：语音房无视频轨，等 1 秒再判，避免误杀慢首帧
                val gen = roomGen
                handler.postDelayed({
                    if (finished || firstFrame || roomDead || gen != roomGen) return@postDelayed
                    val e = engine ?: return@postDelayed
                    if (!e.isPlaying()) return@postDelayed
                    if (!e.hasVideoTrack()) {
                        audioOnly = true
                        handler.removeCallbacks(connectWatch)
                        setStatus("这个直播间只有声音，没有画面　按 ↑↓ 换下一个")
                        hideCover()
                        Log.d(TAG, "语音房：无视频轨，取消首帧看门狗")
                    } else {
                        hideCover()
                        tvStatus.visibility = View.GONE
                    }
                }, 1000L)
            }
        }

        override fun onBuffering(on: Boolean) {
            if (finished) return
            bufferingSince = if (on) {
                if (bufferingSince == 0L) SystemClock.uptimeMillis() else bufferingSince
            } else 0L
        }

        override fun onVideoSize(w: Int, h: Int) {
            if (finished || w <= 0 || h <= 0) return
            aspectFrame.aspectRatio = w.toFloat() / h.toFloat()
            Log.d(TAG, "直播画面尺寸 ${w}x$h")
        }

        override fun onError(msg: String, behindLiveWindow: Boolean) {
            if (finished) return
            // 换台瞬间旧源停掉会补报一次错误，别当断流
            if (SystemClock.uptimeMillis() < ignoreErrorsUntil) {
                Log.d(TAG, "换台静默期内的错误已忽略")
                return
            }
            // 落后直播窗口：原地重定位（仅 Exo），别换线路
            if (behindLiveWindow && engine?.seekToLiveEdge() == true) {
                Log.w(TAG, "落后于直播窗口，原地重定位")
                return
            }
            onFail(msg)
        }
    }

    /** 可切换的直播间列表（空 = 单条模式，不能切换） */
    private var rooms: List<DouyinApi.VideoItem> = emptyList()
    private var index = 0
    /** 正在后台补拉下一批直播间（防止连按 ↓ 触发多次请求） */
    private var loadingMore = false

    private val urls = ArrayList<String>()
    private var urlIndex = 0
    private var finished = false
    private var ignoreErrorsUntil = 0L

    /** 当前房间是否已经出过第一帧（决定要不要盖黑罩 / 要不要保留旧画面） */
    private var firstFrame = false
    /** 当前这条线路的起播时刻（算首帧耗时） */
    private var urlStartedAt = 0L
    /** 当前线路"重新缓冲"次数 */
    private var softRecover = 0
    /** 连续自动跳过了几个（成功播出首帧就清零） */
    private var autoSkips = 0
    /** 进入 BUFFERING 的时刻（0 = 当前不在缓冲） */
    private var bufferingSince = 0L
    /** 当前房间开始连接的时刻（房间级预算的起点，换线不重置） */
    private var connectStartedAt = 0L
    /** ★ 语音房（只有音轨、无视频轨）：已确认在播，首帧看门狗不该把它当超时跳过 */
    private var audioOnly = false
    /** 连续多少个直播间连不上（出过画面就清零）：连着两个 → 重建播放器 */
    private var hardFails = 0
    /** 已经出过画面之后又断了几次：断够 [MAX_FRAME_FAILS] 次说明这条源不稳，换房间 */
    private var frameFails = 0
    /**
     * ★ 当前房间已经判死（5 秒预算用完 / 出画后断太多次）。
     * 置上之后所有还在排队的重连、换线回调一律作废 —— 不然「跳过」之后
     * 上一次 onFail 排的那一发 startPlay 还会把死房间重新拉起来，越跳越乱。
     */
    private var roomDead = false

    /**
     * ★ 房间代际：每次真正切房 / 重播（[playRoom]）就 +1。
     * 网络回调、延时提示这类异步任务在发起时记下当时的代际，执行时若发现已变，
     * 说明用户已经切到别的房间（或当前房间已判死），结果必须丢弃 ——
     * 否则就会出现「旧回调把新房间的 index 改回去」「旧提示盖掉新房间的连接中」。
     */
    private var roomGen = 0

    /**
     * ★ 换线路回调具名化：onFail 里原本是匿名 postDelayed，判死时只能用
     * removeCallbacksAndMessages(null) 这颗「核弹」一并清掉，结果把在途的
     * 「加载更多」回调也杀掉，导致 loadingMore 永久卡在 true。
     * 具名后判死只需精确移除这一个，其它在途任务不受影响。
     */
    private var pendingNextUrl = false
    private val urlSwitchRunnable = Runnable {
        if (finished || roomDead) return@Runnable
        softRecover = 0
        if (pendingNextUrl && urlIndex > 0) Log.d(TAG, "跳过本线路剩余重试")
        urlIndex++
        if (urlIndex >= urls.size) {
            giveUpCurrent()
            return@Runnable
        }
        startPlay()
    }

    /** 直播专用客户端：死链 4 秒就断，免得用户在别的线路干等 8 秒 */
    private val liveHttp by lazy {
        DouyinApi.httpClient().newBuilder()
            .connectTimeout(CONNECT_TIMEOUT_S, TimeUnit.SECONDS)
            .readTimeout(READ_TIMEOUT_S, TimeUnit.SECONDS)
            .build()
    }

    /**
     * ★ 统一首帧看门狗：起播后 [CONNECT_BUDGET_MS]（5 秒）内没真正出画面
     *   → 自动跳到下一个直播间（不回写列表、不在多条线路间耗尽等待）。
     *   计时起点是本房间起播时刻 [connectStartedAt]，换台会重置。
     *   语音房（只有音轨）已确认在播，不该被当超时跳过 —— 交给用户按 ↑↓ 换台。
     */
    private val connectWatch = object : Runnable {
        override fun run() {
            if (finished || firstFrame || roomDead || audioOnly) return
            val used = SystemClock.uptimeMillis() - connectStartedAt
            if (used >= CONNECT_BUDGET_MS) {
                Log.w(
                    TAG,
                    "直播 5 秒未出画面（房间${index + 1}/${rooms.size}）→ 跳下一个"
                )
                giveUpCurrent()
                return
            }
            handler.postDelayed(this, CONNECT_TICK_MS)
        }
    }

    /** 黑罩硬上限：任何情况下不能一直黑着 */
    private val coverTimeout = Runnable { hideCover() }

    /**
     * 缓冲轮询：**只看播放器状态**，不看播放位置。
     *
     * 上一版用 `currentPosition` 判"停住"，而直播窗口一滑动位置就会被重映射变小，
     * 于是每 8 秒必然误判一次 → 连上就重连的循环。这里改成：只有连续 BUFFERING
     * 超过 [REBUFFER_TIMEOUT] 才动作，先原地 prepare（不换线路、不盖黑罩），
     * 还不行才换下一条。
     */
    private val bufferWatch = object : Runnable {
        override fun run() {
            if (finished) return
            handler.postDelayed(this, TICK_MS)
            val e = engine ?: return
            if (!e.isBuffering()) {
                bufferingSince = 0L
                return
            }
            if (bufferingSince == 0L) {
                bufferingSince = SystemClock.uptimeMillis()
                return
            }
            val stuckMs = SystemClock.uptimeMillis() - bufferingSince
            if (stuckMs < REBUFFER_TIMEOUT) return
            bufferingSince = 0L
            if (!firstFrame) {
                // 还没出过画面：交给首帧看门狗（它按线路类型算超时），这里不动
                return
            }
            Log.w(TAG, "直播缓冲超过 ${stuckMs}ms（线路${urlIndex + 1}/${urls.size}）")
            if (softRecover < MAX_SOFT_RECOVER) {
                softRecover++
                softRecoverNow()
            } else {
                Log.w(TAG, "直播软恢复无效，换下一条线路")
                onFail("缓冲不恢复", nextUrl = true)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_live)

        // ★ 2.45 锁屏后台播放：拉起前台服务（保进程）+ PartialWakeLock（保 CPU），
        //   锁屏后直播间声音继续；退出直播页时在 onDestroy 里 stopService。
        try {
            val si = Intent(this, PlayService::class.java)
            if (android.os.Build.VERSION.SDK_INT >= 26) startForegroundService(si) else startService(si)
        } catch (_: Throwable) {}

        aspectFrame = findViewById(R.id.liveAspectFrame) as AspectFrame
        surfaceView = findViewById(R.id.liveSurface) as SurfaceView
        tvTitle = findViewById(R.id.liveTitle) as TextView
        tvMeta = findViewById(R.id.liveMeta) as TextView
        tvStatus = findViewById(R.id.liveStatus) as TextView
        switchCover = findViewById(R.id.liveCover)
        liveTopBar = findViewById(R.id.liveTopBar)
        liveHint = findViewById(R.id.liveHint)

        val id = intent.getStringExtra("id") ?: ""
        val bus = try { FeedBus.peek() } catch (_: Throwable) { null }
        if (bus != null) {
            rooms = bus.filter { it.awemeId.startsWith(LIVE_ID_PREFIX) }
        }
        if (rooms.isNotEmpty()) {
            val found = rooms.indexOfFirst { it.awemeId == id }
            index = if (found >= 0) found else 0
            playRoom()
        } else {
            // 没有列表（理论上不会发生，留兜底）：照 Intent 里的单条起播
            index = 0
            val title = intent.getStringExtra("title") ?: "直播"
            val author = intent.getStringExtra("author") ?: ""
            tvTitle.text = TextCompat.forTv(title)
            tvMeta.text = if (author.isBlank()) "直播中" else TextCompat.forTv("直播中 · $author")
            showOverlaysThenHide()   // ★ 提示信息 2 秒后自动隐藏
            val portrait = intent.getBooleanExtra("portrait", false)
            aspectFrame.aspectRatio = if (portrait) 9f / 16f else 16f / 9f
            urls.clear()
            intent.getStringExtra("url")?.let { if (it.isNotBlank()) urls.add(it) }
            (intent.getStringExtra("alts") ?: "").split("\n").forEach {
                if (it.isNotBlank() && it != urls.firstOrNull() && urls.size < MAX_URLS) urls.add(it)
            }
            if (urls.isEmpty()) {
                tvStatus.text = "这个直播间没有可用地址"
                return
            }
            showCover()
            startPlay()
        }
        handler.postDelayed(bufferWatch, TICK_MS)
    }

    /**
     * ★ 2.45.1 顶部信息（标题 / 直播中角标）与底部按键提示：进直播间 / 换台时显示，
     * 2 秒后自动隐藏，不再长期遮挡画面。再次换台会重新显示并重置计时。
     */
    private val hideLiveOverlays = Runnable {
        liveTopBar.visibility = View.GONE
        liveHint.visibility = View.GONE
    }

    private fun showOverlaysThenHide() {
        liveTopBar.visibility = View.VISIBLE
        liveHint.visibility = View.VISIBLE
        handler.removeCallbacks(hideLiveOverlays)
        handler.postDelayed(hideLiveOverlays, 2000L)
    }

    /** 立即隐藏两处提示（并撤销挂起的定时隐藏） */
    private fun hideOverlaysNow() {
        handler.removeCallbacks(hideLiveOverlays)
        liveTopBar.visibility = View.GONE
        liveHint.visibility = View.GONE
    }

    /** 切到 [rooms] 里当前 index 的那个房间：标题/比例/地址全套重来 */
    private fun playRoom() {
        val room = rooms.getOrNull(index) ?: return
        // 新的一代房间：所有在途的异步回调（换线 / 加载更多 / 旧提示）携带的旧代际就此作废
        roomGen++
        // ★ 探测结论随房间带过来：videoUrl 已是探测选出的最佳线路（H.264 FLV / 可用 HLS），
        //   所以 urls[0] 直连即可，不必再按原始清晰度顺序逐条试错。
        if (room.liveCodec.isNotEmpty() || room.liveGrade >= 0) {
            Log.d(TAG, "探测结论： codec=${room.liveCodec} grade=${room.liveGrade} " +
                    "首线=" + if (room.videoUrl.contains(".m3u8", true)) "HLS" else "FLV")
        }
        tvTitle.text = TextCompat.forTv(room.desc.ifEmpty { "直播" })
        tvMeta.text = TextCompat.forTv("直播中 · " + room.author.ifEmpty { "主播" })
        showOverlaysThenHide()   // ★ 提示信息 2 秒后自动隐藏，不遮挡画面
        // 先按已知朝向摆好比例，避免「先铺满再缩回」；真实尺寸到了会再校正
        aspectFrame.aspectRatio = if (room.isPortrait) 9f / 16f else 16f / 9f
        tvStatus.text = ""
        firstFrame = false
        roomDead = false
        audioOnly = false
        frameFails = 0
        softRecover = 0
        bufferingSince = 0L
        urls.clear()
        if (room.videoUrl.isNotBlank()) urls.add(room.videoUrl)
        for (u in room.altUrls) if (u != room.videoUrl && urls.size < MAX_URLS) urls.add(u)
        urlIndex = 0
        if (urls.isEmpty()) {
            tvStatus.text = "这个直播间没有可用地址"
            return
        }
        showCover()
        // ★ 连续两个房间都连不上：把播放器整个重建一次。
        // 1GB 盒子上 MediaCodec 连续 stop/start 会卡死（不报错也不出帧），
        // 只有 release 掉才能重新分配解码器。
        if (hardFails >= 2) {
            Log.w(TAG, "连续 $hardFails 个直播间没连上 → 重建播放器")
            releasePlayer()
            hardFails = 0
        }
        connectStartedAt = SystemClock.uptimeMillis()
        handler.removeCallbacks(connectWatch)
        handler.postDelayed(connectWatch, CONNECT_TICK_MS)
        startPlay()
        Log.d(TAG, "直播换台 ${index + 1}/${rooms.size} ${room.author}（线路 ${urls.size} 条）")
    }

    /** 创建默认直播引擎：Exo 硬解（HLS 线路优先） */
    private fun createEngine(): LiveEngine = ExoLiveEngine(
        this, liveHttp,
        BUF_MIN_MS, BUF_MAX_MS, BUF_FOR_PLAYBACK_MS, BUF_AFTER_REBUFFER_MS
    )

    /** 取当前引擎（没有就建一个） */
    private fun ensurePlayer(): LiveEngine {
        engine?.let { return it }
        val e = createEngine()
        e.listener = engineListener
        e.bindSurface(surfaceView)
        engine = e
        Log.d(TAG, "直播引擎：${e.name}")
        return e
    }

    /** 起播/换线：只换数据源，不销毁播放器（SurfaceView 保留最后一帧，不出黑） */
    private fun startPlay() {
        if (finished || roomDead) return
        // 兜底：单条模式（没走 playRoom）也要有预算起点，否则会被当成"早就超时"立刻跳过
        if (connectStartedAt == 0L) connectStartedAt = SystemClock.uptimeMillis()
        val url = urls.getOrNull(urlIndex)
        if (url.isNullOrBlank()) {
            giveUpCurrent()
            return
        }
        val isHls = url.contains(".m3u8", true)
        if (!firstFrame) {
            // 黑罩不会超过 5 秒预算 + 一点宽限
            showCover(CONNECT_BUDGET_MS + COVER_GRACE_MS)
            setStatus("正在连接直播…")
        } else {
            // 已经出过画面：不盖黑罩，旧画面继续挂着，只提示一行
            setStatus("正在重连…")
        }
        try {
            val e = ensurePlayer()
            e.prepare(url, isHls)
            bufferingSince = 0L
            urlStartedAt = SystemClock.uptimeMillis()
            // 首帧看门狗计时起点是本房间起播时刻 connectStartedAt（换台会重置）
            if (!firstFrame) {
                handler.removeCallbacks(connectWatch)
                handler.postDelayed(connectWatch, CONNECT_TICK_MS)
            }
            Log.d(TAG, "直播起播 线路${urlIndex + 1}/${urls.size} 预算${CONNECT_BUDGET_MS}ms ${urlShort()}")
        } catch (t: Throwable) {
            onFail(t.message ?: t.javaClass.simpleName)
        }
    }

    /** 原地重新 prepare（不换线路、不盖黑罩），用于"连着但一直缓冲不出来" */
    private fun softRecoverNow() {
        setStatus("重新缓冲…")
        try {
            val e = engine ?: return
            val url = urls.getOrNull(urlIndex) ?: return
            val isHls = url.contains(".m3u8", true)
            e.prepare(url, isHls)
            urlStartedAt = SystemClock.uptimeMillis()
            Log.d(TAG, "直播软恢复 ${softRecover}/$MAX_SOFT_RECOVER 线路${urlIndex + 1}/${urls.size}")
        } catch (t: Throwable) {
            Log.w(TAG, "直播软恢复失败 ${t.message}")
        }
    }

    /**
     * 断线/假死处理。
     *
     * @param nextUrl true = 这条线路不等重试，直接换下一条
     */
    private fun onFail(msg: String, nextUrl: Boolean = false) {
        if (finished || roomDead) return
        Log.w(TAG, "直播失败(${urlIndex + 1}/${urls.size}) $msg ${urlShort()}")
        softRecover = 0
        if (!firstFrame) {
            showCover()
            setStatus("连接中断，正在重连…")
        } else {
            // 有画面就不黑屏，只挂一行提示；下面的 startPlay 会保留最后一帧
            setStatus("正在重连…")
            frameFails++
            if (frameFails >= MAX_FRAME_FAILS) {
                Log.w(TAG, "这个直播间出过画面后又断了 $frameFails 次 → 判定源不稳，换下一个")
                giveUpCurrent()
                return
            }
        }
        // ★ 具名回调：判死时可精确移除，不必用 removeCallbacksAndMessages(null)
        //   去误伤「加载更多」等在途任务。重复 onFail 也只保留最新一发。
        pendingNextUrl = nextUrl
        handler.removeCallbacks(urlSwitchRunnable)
        handler.postDelayed(urlSwitchRunnable, NEXT_URL_DELAY)
    }

    /** 5 秒还没出画面：这个房间判死，跳下一个 */
    private fun onConnectTimeout() {
        if (finished) return
        handler.removeCallbacks(connectWatch)
        giveUpCurrent()
    }

    /** 这个直播间所有线路都播不了：能跳下一个就跳，跳不动就如实说 */
    private fun giveUpCurrent() {
        if (finished) return
        roomDead = true
        handler.removeCallbacks(connectWatch)
        // ★ 只精确作废「换线」回调（它会无条件 startPlay，把死房间又拉起来）。
        //   不能用 removeCallbacksAndMessages(null)：那会连在途的 loadMoreRooms 回调
        //   一起清掉，导致 loadingMore 永久卡在 true，之后再也无法续拉直播间。
        handler.removeCallbacks(urlSwitchRunnable)
        handler.postDelayed(bufferWatch, TICK_MS)
        // ★ 把死源停掉：它常常 5 秒后才憋出第一帧，届时就变成"已经跳过的房间突然出画面"
        try {
            engine?.stop()
        } catch (_: Throwable) {
        }
        // ★ 2.51 不回写列表：连接失败的房间不拉黑、不从换台序列里剔除
        hardFails++
        Log.w(TAG, "直播放弃 ${index + 1}/${rooms.size}（连续自动跳过 $autoSkips，连续失败 $hardFails）")
        if (rooms.size > 1 && autoSkips < MAX_AUTO_SKIP) {
            autoSkips++
            if (index < rooms.size - 1) {
                CustomToast.show(this, "这个直播间暂时播不了，已换下一个")
                index++
                tvStatus.visibility = View.GONE
                playRoom()
                return
            }
            if (LivePager.hasMore) {
                loadMoreRooms()
                return
            }
        }
        autoSkips = 0
        setStatus("直播加载失败，按「返回」退出")
        hideCover()
    }

    /** ★ 2.42：↑↓ 切换直播间；↓ 到最后一个时自动补拉下一批（与网格里完全一致） */
    private fun switchRoom(step: Int) {
        if (finished) return
        if (step < 0) {
            if (index <= 0) {
                CustomToast.show(this, "已经是第一个直播间")
                return
            }
            index--
            jumpToCurrent()
            return
        }
        if (index + 1 <= rooms.size - 1) {
            index++
            jumpToCurrent()
            return
        }
        loadMoreRooms()
    }

    private fun jumpToCurrent() {
        bufferingSince = 0L
        handler.removeCallbacks(connectWatch)
        ignoreErrorsUntil = SystemClock.uptimeMillis() + SWITCH_QUIET_MS
        playRoom()
    }

    /**
     * 补拉一批直播间接在后面，成功后自动切到这批的第一个。
     * 翻页状态与网格共用 [LivePager]，行为一致；拉不到就如实提示。
     */
    private fun loadMoreRooms() {
        if (loadingMore) return
        if (!LivePager.hasMore) {
            CustomToast.show(this, if (rooms.size <= 1) "只有一个直播间" else "没有更多直播了")
            return
        }
        loadingMore = true
        // 记下发起时的房间代际：若期间用户按 ↑↓ 手动切房 / 当前房间被判死，
        // 本批结果就过期了，不能再把 index 改回「新批次第一个」覆盖用户操作。
        val gen = roomGen
        CustomToast.show(this, "正在加载更多直播间…")
        Thread {
            val batch = try {
                LivePager.next(Prefs.getCookie(this))
            } catch (t: Throwable) {
                LivePager.Batch(error = t.message ?: t.javaClass.simpleName)
            }
            handler.post {
                // 无论本批是否过期，锁都必须先释放，否则一次判死就可能让 loadingMore 永久为 true
                loadingMore = false
                if (finished || gen != roomGen) {
                    Log.d(TAG, "直播续拉结果已过期（代际 $gen→$roomGen），丢弃")
                    return@post
                }
                if (batch.items.isEmpty()) {
                    setStatus(if (batch.error != null) "直播加载失败，按「返回」退出" else "没有更多直播了")
                    CustomToast.show(this, if (batch.error != null) "加载失败，稍后再试" else "没有更多直播了")
                    return@post
                }
                val from = rooms.size
                rooms = rooms + batch.items
                index = from
                Log.d(TAG, "直播续拉 +${batch.items.size} 个，累计 ${rooms.size}")
                jumpToCurrent()
            }
        }.start()
    }

    private fun setStatus(text: String) {
        tvStatus.visibility = View.VISIBLE
        tvStatus.text = text
    }

    private fun urlShort(): String = (urls.getOrNull(urlIndex) ?: "").let {
        if (it.length <= 70) it else it.substring(0, 70)
    }


    /** 黑罩只在"这个房间还没出过画面"时用，且每次起线路都续期 */
    private fun showCover(limitMs: Long = COVER_MAX_MS) {
        if (!::switchCover.isInitialized) return
        switchCover.visibility = View.VISIBLE
        handler.removeCallbacks(coverTimeout)
        handler.postDelayed(coverTimeout, limitMs)
    }

    private fun hideCover() {
        if (!::switchCover.isInitialized) return
        handler.removeCallbacks(coverTimeout)
        if (switchCover.visibility != View.GONE) switchCover.visibility = View.GONE
    }

    private fun releasePlayer() {
        val e = engine ?: return
        engine = null
        try { e.release() } catch (_: Throwable) {}
    }

    private fun togglePause() {
        val e = engine ?: return
        try {
            if (e.isPlaying()) {
                e.pause()
                setStatus("已暂停　按 OK 继续")
                // ★ 2.45.1 暂停时重新显示顶部信息与底部提示，常驻到恢复播放
                if (::liveTopBar.isInitialized && ::liveHint.isInitialized) {
                    liveTopBar.visibility = View.VISIBLE
                    liveHint.visibility = View.VISIBLE
                    handler.removeCallbacks(hideLiveOverlays)   // 暂停期间不自动隐藏
                }
            } else {
                tvStatus.visibility = View.GONE
                e.play()
                // ★ 恢复播放立即隐藏提示
                if (::liveTopBar.isInitialized && ::liveHint.isInitialized) hideOverlaysNow()
            }
        } catch (_: Throwable) {
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_BACK -> {
                    finish()
                    return true
                }
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                    togglePause()
                    return true
                }
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_CHANNEL_UP -> {
                    switchRoom(-1)
                    return true
                }
                KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_CHANNEL_DOWN -> {
                    switchRoom(1)
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onPause() {
        super.onPause()
        // ★ 2.45 锁屏后台播放：开关打开且非退出时不暂停（Exo 自管 Surface，
        //   锁屏后画面停、声音照常；进程优先级由前台 PlayService 保住）
        if (Prefs.getBgPlay(this) && !isFinishing) return
        // 锁屏后台播放关闭时：暂停播放
        try { engine?.pause() } catch (_: Throwable) {}
    }

    override fun onResume() {
        super.onResume()
        try { engine?.play() } catch (_: Throwable) {}
    }

    override fun onDestroy() {
        finished = true
        handler.removeCallbacksAndMessages(null)
        releasePlayer()
        try { stopService(Intent(this, PlayService::class.java)) } catch (_: Throwable) {}
        try { FeedBus.clear() } catch (_: Throwable) {}
        super.onDestroy()
    }
}
