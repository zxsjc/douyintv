package com.example.douyintv

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView

/**
 * 搜索页（三段式：键盘 / 联想 / 结果）
 * ====================================
 *  ① 左栏：输入框（+ 清空 / 退格）+ 6 列字母数字键盘
 *  ② 中栏：猜你想搜（实时联想，点一下直接搜）
 *  ③ 右栏：结果列表，顶部可切换「综合 / 作者」两种口径
 *
 * ★ 两种搜索口径（2.44）★★
 *   · **综合**：走 general/search/single（不签名、带登录 Cookie），返回视频作品，
 *     横向结果卡（封面/标题/作者），点进去直接播，下滑可翻页。这是抖音网页搜索的主口径。
 *   · **作者**：走 discover/search（搜人接口），列出作者，OK 进作者页看 TA 的全部作品。
 *   默认「综合」；点顶部「综合/作者」按钮切换，切换后若已有关键词立即按新口径重搜。
 *   之所以保留作者口径：discover/search 是这台设备/IP 上最稳的接口，综合搜索偶发触发
 *   verify_check 风控时，作者口径仍可用作兜底。
 *
 * ★ 键盘只要字母数字 ★
 *   实测抖音搜索接口认拼音（打 meishi 自己纠错成美食），联想接口还会直接返回
 *   中文候选（meishi → 美食教程 / 美食测评），所以不需要内置拼音词库。
 *   老电视盒子基本没有输入法，键盘是自绘的，遥控器上下左右 + OK 就能打字。
 */
class SearchActivity : Activity() {

    private companion object {
        const val TAG = "Search"
        const val SUG_DELAY = 320L          // 联想防抖：老设备别每敲一下就发请求
        const val SPAN_AUTHOR = 1           // 作者结果：一列一张（昵称动辄七八个字，两列会被截断）
        const val SPAN_VIDEO = 1            // 综合结果：横向卡片，一列一张

        /** 搜索口径 */
        const val SCOPE_ALL = "all"         // 综合（视频作品）
        const val SCOPE_AUTHOR = "author"   // 作者（人名）

        /** 6 列键盘：照参考图，字母 5 行 + 数字 1 行 */
        val KEY_ROWS = listOf("ABCDEF", "GHIJKL", "MNOPQR", "STUVWX", "YZ1234", "567890")
    }

    // 左栏
    private lateinit var etKeyword: EditText
    private lateinit var btnClear: TextView
    private lateinit var btnBack: TextView
    private lateinit var keyboardBox: LinearLayout

    // 中栏
    private lateinit var sugRecycler: RecyclerView
    private lateinit var sugBox: View
    private lateinit var tvSugTitle: TextView
    private lateinit var tvCandTitle: TextView
    private lateinit var candScroll: HorizontalScrollView
    private lateinit var candRow: LinearLayout

    // 右栏
    private lateinit var tvTitle: TextView
    private lateinit var tvCount: TextView
    private lateinit var tvScope: TextView
    private lateinit var resultRecycler: RecyclerView
    private lateinit var placeholder: View
    private lateinit var pbLoading: ProgressBar
    private lateinit var tvPlaceholder: TextView
    private lateinit var btnRetry: TextView

    /** 已上屏文本（选字后的中文 / 直接敲的数字等） */
    private val committed = StringBuilder()
    /** 当前正在输入的拼音缓冲（纯字母，用于本地候选） */
    private val typed = StringBuilder()
    /** 搜索框显示 & 实际搜索用的完整文本 */
    private fun inputText(): String = committed.toString() + typed.toString()
    private val sugWords = ArrayList<String>()
    private val authors = ArrayList<DouyinApi.AuthorHit>()
    private val videos = ArrayList<DouyinApi.VideoItem>()

    private lateinit var sugAdapter: SugAdapter
    private lateinit var authorAdapter: AuthorResultAdapter
    private lateinit var videoAdapter: SearchResultAdapter

    private val handler = Handler(Looper.getMainLooper())
    private var sugTask: Runnable? = null

    private var keyword = ""
    private var loading = false
    private var loadGen = 0
    /** 当前口径，默认人名（综合视频搜索被 verify_check 拦死，作者口径稳定可用） */
    private var scope = SCOPE_AUTHOR
    /** 综合搜索翻页偏移（本页取了多少，下次就往后挪多少） */
    private var videoOffset = 0
    private var videoHasMore = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            setContentView(R.layout.activity_search)

            etKeyword = findViewById(R.id.etKeyword) as EditText
            btnClear = findViewById(R.id.btnClear) as TextView
            btnBack = findViewById(R.id.btnBack) as TextView
            keyboardBox = findViewById(R.id.keyboardBox) as LinearLayout
            sugRecycler = findViewById(R.id.sugRecycler) as RecyclerView
            sugBox = findViewById(R.id.sugBox)
            tvSugTitle = findViewById(R.id.tvSugTitle) as TextView
            tvCandTitle = findViewById(R.id.tvCandTitle) as TextView
            candScroll = findViewById(R.id.candScroll) as HorizontalScrollView
            candRow = findViewById(R.id.candRow) as LinearLayout
            tvTitle = findViewById(R.id.tvTitle) as TextView
            tvCount = findViewById(R.id.tvCount) as TextView
            tvScope = findViewById(R.id.tvScope) as TextView
            resultRecycler = findViewById(R.id.resultRecycler) as RecyclerView
            placeholder = findViewById(R.id.placeholder)
            pbLoading = findViewById(R.id.pbLoading) as ProgressBar
            tvPlaceholder = findViewById(R.id.tvPlaceholder) as TextView
            btnRetry = findViewById(R.id.btnRetry) as TextView

            sugAdapter = SugAdapter(sugWords) { w -> doSearch(w) }
            sugRecycler.layoutManager = LinearLayoutManager(this)
            sugRecycler.adapter = sugAdapter
            sugRecycler.isFocusable = true
            sugRecycler.isFocusableInTouchMode = true

            authorAdapter = AuthorResultAdapter(authors) { pos -> openAuthor(pos) }
            videoAdapter = SearchResultAdapter(videos) { pos -> openVideo(pos) }
            resultRecycler.layoutManager = GridLayoutManager(this, SPAN_VIDEO)
            resultRecycler.adapter = videoAdapter   // 默认综合口径
            resultRecycler.isFocusable = true
            resultRecycler.isFocusableInTouchMode = true
            // 综合结果下滑翻页
            resultRecycler.addOnScrollListener(object : RecyclerView.OnScrollListener() {
                override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                    if (scope != SCOPE_ALL || loading || !videoHasMore || dy <= 0) return
                    val lm = rv.layoutManager as? LinearLayoutManager ?: return
                    if (lm.findLastVisibleItemPosition() >= videoAdapter.itemCount - 3) {
                        loadMoreVideos()
                    }
                }
            })

            buildKeyboard()
            btnClear.setOnClickListener { clearInput() }
            btnBack.setOnClickListener { backspace() }
            btnRetry.setOnClickListener { if (keyword.isEmpty()) resetAll() else doSearch(keyword) }
            tvScope.setOnClickListener { toggleScope() }

            applyScopeUi()
            val kw0 = intent?.getStringExtra("kw")
            if (!kw0.isNullOrBlank()) {
                committed.setLength(0); committed.append(kw0)
                typed.setLength(0); syncInput(); doSearch(kw0)
            } else {
                resetAll()
            }
        } catch (t: Throwable) {
            Log.e(TAG, "onCreate 失败", t)
            try { tvPlaceholder.text = "搜索页异常: " + t.javaClass.simpleName } catch (_: Throwable) {}
        }
    }

    // ================================================================
    // 搜索口径切换
    // ================================================================
    private fun toggleScope() {
        scope = if (scope == SCOPE_ALL) SCOPE_AUTHOR else SCOPE_ALL
        applyScopeUi()
        // 已有关键词 → 立即按新口径重搜；否则只更新占位提示
        if (keyword.isNotBlank()) doSearch(keyword) else resetAll()
    }

    private fun applyScopeUi() {
        tvScope.text = if (scope == SCOPE_ALL) "综合" else "作者"
        resultRecycler.adapter = if (scope == SCOPE_ALL) videoAdapter else authorAdapter
        tvTitle.text = if (scope == SCOPE_ALL) "综合搜索" else "搜索作者"
    }

    // ================================================================
    // 键盘（6 列）
    // ================================================================
    private fun buildKeyboard() {
        val dp = resources.displayMetrics.density
        val kh = (46 * dp).toInt()
        val kw = (52 * dp).toInt()
        val gap = (5 * dp).toInt()

        for (r in KEY_ROWS) {
            val row = LinearLayout(this)
            row.orientation = LinearLayout.HORIZONTAL
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            lp.bottomMargin = gap
            row.layoutParams = lp
            for (ch in r) {
                val key = makeKey(ch.toString(), kh, kw, gap) { typeChar(ch.toString()) }
                // ★ 每行最后一个键：→ 键把焦点送进中栏（热搜 / 历史 / 联想）
                if (ch == r.last()) hookRightToSug(key)
                row.addView(key)
            }
            keyboardBox.addView(row)
        }

        // 功能行：空格 / 搜索
        val fn = LinearLayout(this)
        fn.orientation = LinearLayout.HORIZONTAL
        fn.addView(makeKey("空格", kh, (52 * dp).toInt() + 5 + 52 * 2 + 10, gap) { typeChar(" ") })
        val go = makeKey("搜索", kh, kw, gap) { submitTyped() }
        hookRightToSug(go)
        fn.addView(go)
        keyboardBox.addView(fn)
    }

    /** 给键盘上的键挂一个「→ 进中栏」：有热搜/联想时把焦点交给第一条 */
    private fun hookRightToSug(key: TextView) {
        key.setOnKeyListener { _, code, ev ->
            if (ev.action == KeyEvent.ACTION_DOWN && code == KeyEvent.KEYCODE_DPAD_RIGHT) {
                focusSug(); true
            } else false
        }
    }

    /** 焦点进中栏：本地拼音候选优先，其次热搜/历史/联想；中栏空则原地不动 */
    private fun focusSug() {
        if (::sugBox.isInitialized && sugBox.visibility != View.VISIBLE) return
        // 有本地拼音候选 → 交给候选条第一个
        if (::candScroll.isInitialized && candScroll.visibility == View.VISIBLE && candRow.childCount > 0) {
            candRow.post { candRow.getChildAt(0).requestFocus() }
            return
        }
        if (sugWords.isEmpty()) return
        sugRecycler.post {
            val vh = sugRecycler.findViewHolderForAdapterPosition(0)
            if (vh != null) vh.itemView.requestFocus()
            else sugRecycler.requestFocus()
        }
    }

    private fun makeKey(label: String, h: Int, w: Int, gap: Int, onClick: () -> Unit): TextView {
        val tv = TextView(this)
        tv.text = label
        tv.gravity = Gravity.CENTER
        tv.isFocusable = true
        tv.isFocusableInTouchMode = true
        tv.background = resources.getDrawable(R.drawable.focus_chip)
        tv.setTextColor(resources.getColorStateList(R.color.btn_text))
        tv.textSize = 16f
        val lp = LinearLayout.LayoutParams(w, h)
        lp.rightMargin = gap
        tv.layoutParams = lp
        tv.setOnClickListener { onClick() }
        return tv
    }

    private fun typeChar(s: String) {
        if (inputText().length >= 24) return
        typed.append(s); syncInput(); scheduleSuggest()
    }

    private fun backspace() {
        // 先退拼音缓冲；缓冲空了再退已上屏的中文
        when {
            typed.isNotEmpty() -> typed.deleteCharAt(typed.length - 1)
            committed.isNotEmpty() -> committed.deleteCharAt(committed.length - 1)
            else -> return
        }
        syncInput(); scheduleSuggest()
    }

    private fun clearInput() {
        committed.setLength(0); typed.setLength(0); syncInput(); scheduleSuggest()
    }

    private fun submitTyped() {
        val q = inputText().trim()
        if (q.isEmpty()) return
        doSearch(q)
    }

    /**
     * 选字上屏：候选中文进入 committed，清空拼音缓冲，搜索框显示中文。
     * 与远端联想词「点一下直接搜」保持一致 —— 上屏后立刻按该中文搜索，
     * 这样「yuhuan → 玉环」既能在搜索框出现汉字，右边作者/综合结果也随之出来。
     */
    private fun commitCandidate(word: String) {
        if (word.isEmpty()) return
        committed.append(word)
        typed.setLength(0)
        syncInput()
        // 单字上屏：不立即搜索，让用户能继续选字拼成完整词。
        // 例如打 su 选「苏」后可再打 su 选「苏」，拼成「苏苏」再点「搜索」；
        // 抖音作者搜索对单字通常返回空，必须凑成完整昵称才有结果。
        // 多字词（如 yuhuan→玉环）本就是完整词，保持「一选即搜」。
        if (word.length == 1) {
            scheduleSuggest()
            return
        }
        val q = inputText().trim()
        if (q.isNotEmpty()) doSearch(q)
    }

    /** 输入框只做展示（老盒子没输入法，聚焦它也没用），所以不抢焦点 */
    private fun syncInput() {
        try { etKeyword.setText(inputText()) } catch (_: Exception) {}
    }

    /** 渲染本地拼音候选条：typed 是纯拼音时给出中文选字，点一下即上屏 */
    private fun renderCandidates() {
        if (!::candRow.isInitialized) return
        candRow.removeAllViews()
        // 键盘打出来的是大写字母，必须先转小写再过滤，否则全被过滤成空串
        val py = typed.toString().lowercase().filter { it in 'a'..'z' }
        val words = if (py.length >= 1) PinyinCandidates.candidates(this, py) else emptyList()
        if (words.isEmpty()) {
            tvCandTitle.visibility = View.GONE
            candScroll.visibility = View.GONE
            return
        }
        val dp = resources.displayMetrics.density
        val h = (40 * dp).toInt()
        for (w in words) {
            val tv = TextView(this)
            tv.text = w
            tv.isFocusable = true
            tv.isFocusableInTouchMode = true
            tv.background = resources.getDrawable(R.drawable.focus_chip)
            tv.setTextColor(resources.getColorStateList(R.color.btn_text))
            tv.textSize = 17f
            tv.gravity = Gravity.CENTER
            val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, h)
            lp.rightMargin = (6 * dp).toInt()
            lp.leftMargin = (2 * dp).toInt()
            tv.layoutParams = lp
            tv.setOnClickListener { commitCandidate(w) }
            candRow.addView(tv)
        }
        tvCandTitle.visibility = View.VISIBLE
        candScroll.visibility = View.VISIBLE
    }

    // ================================================================
    // 联想
    // ================================================================
    private fun scheduleSuggest() {
        sugTask?.let { handler.removeCallbacks(it) }
        // 本地拼音候选：即时渲染，不依赖网络
        renderCandidates()
        val q = inputText().trim()
        if (q.isEmpty()) {
            if (::tvCandTitle.isInitialized) tvCandTitle.visibility = View.GONE
            if (::candScroll.isInitialized) candScroll.visibility = View.GONE
            showSearchHistory()
            return
        }
        val task = Runnable {
            Thread {
                val list = try { DouyinApi.fetchSuggest(q) } catch (e: Exception) { null }
                handler.post {
                    if (isFinishing) return@post
                    if (inputText().trim() != q) return@post   // 输入已变，丢弃乱序结果
                    sugWords.clear()
                    if (list != null) sugWords.addAll(list)
                    sugAdapter.notifyDataSetChanged()
                    if (::tvSugTitle.isInitialized) tvSugTitle.text = "猜你想搜"
                    val hasLocal = ::candScroll.isInitialized && candScroll.visibility == View.VISIBLE
                    sugBox.visibility = if (sugWords.isEmpty() && !hasLocal) View.GONE else View.VISIBLE
                }
            }.start()
        }
        sugTask = task
        handler.postDelayed(task, SUG_DELAY)
    }

    /** 输入为空：热搜榜（匿名接口）+ 搜索历史 合并展示（点词即搜） */
    private fun showSearchHistory() {
        val hist = try { Prefs.getSearchHistory(this) } catch (e: Exception) { emptyList() }
        if (::sugAdapter.isInitialized) {
            sugWords.clear()
            sugWords.addAll(hist)
            sugAdapter.notifyDataSetChanged()
        }
        if (::tvSugTitle.isInitialized) tvSugTitle.text = if (hist.isEmpty()) "热搜榜" else "热搜 · 历史"
        if (::sugBox.isInitialized) sugBox.visibility = View.VISIBLE

        Thread {
            val hot = try {
                DouyinApi.fetchHotSearch()?.map { it.word } ?: emptyList()
            } catch (e: Exception) { emptyList() }
            handler.post {
                if (isFinishing) return@post
                if (inputText().trim().isNotEmpty()) return@post
                val merged = (hot + hist).distinct()
                if (merged.isEmpty()) {
                    if (::sugBox.isInitialized) sugBox.visibility = View.GONE
                    return@post
                }
                sugWords.clear()
                sugWords.addAll(merged)
                sugAdapter.notifyDataSetChanged()
                if (::tvSugTitle.isInitialized) tvSugTitle.text = "热搜 · 历史"
                if (::sugBox.isInitialized) sugBox.visibility = View.VISIBLE
            }
        }.start()
    }

    // ================================================================
    // 搜索（带代际保护：迟到的响应不覆盖新搜索）
    // ================================================================
    private fun doSearch(kw: String) {
        if (kw.isBlank()) return
        if (keyword == kw && loading) return
        keyword = kw
        try { Prefs.addSearchHistory(this, kw) } catch (_: Throwable) {}
        if (::sugBox.isInitialized) sugBox.visibility = View.GONE
        if (::tvCandTitle.isInitialized) tvCandTitle.visibility = View.GONE
        if (::candScroll.isInitialized) candScroll.visibility = View.GONE
        videoOffset = 0
        videoHasMore = false
        if (scope == SCOPE_ALL) doSearchVideos(kw) else doSearchAuthors(kw)
    }

    /** 综合搜索：视频作品（可翻页） */
    private fun doSearchVideos(kw: String, append: Boolean = false) {
        val gen = ++loadGen
        loading = true
        if (!append) {
            videos.clear()
            videoAdapter.notifyDataSetChanged()
        }
        tvTitle.text = "综合 · " + kw
        tvCount.text = ""
        if (!append) showPlaceholder("正在搜索「" + kw + "」…", true, false)
        val offsetNow = videoOffset

        val cookie = Prefs.getCookie(this)
        Thread {
            val r = try { DouyinApi.searchVideos(cookie, kw, offset = offsetNow) }
            catch (e: Exception) { Log.e(TAG, "综合搜索失败", e); null }
            handler.post {
                if (gen != loadGen) return@post
                if (isFinishing) return@post
                loading = false
                if (r == null) {
                    if (!append) {
                        showPlaceholder(
                            "综合搜索失败\n\n" + DouyinApi.lastError +
                                "\n\n可到「登录」页重新推送 Cookie，或切到「作者」口径再试。",
                            false, true
                        )
                    } else {
                        tvCount.text = "共 " + videos.size + " 条"
                    }
                    return@post
                }
                if (r.videos.isEmpty()) {
                    if (!append) {
                        showPlaceholder(
                            "「" + kw + "」没有找到视频\n\n" +
                                "可切到「作者」口径搜人名，或换个关键词。",
                            false, false
                        )
                        keyboardBox.post {
                            (keyboardBox.getChildAt(0) as? LinearLayout)?.getChildAt(0)?.requestFocus()
                        }
                    }
                    return@post
                }
                videos.addAll(r.videos)
                videoAdapter.notifyDataSetChanged()
                videoOffset += r.videos.size
                videoHasMore = r.hasMore
                hidePlaceholder()
                tvCount.text = "共 " + videos.size + " 条"
                if (!append) resultRecycler.post { resultRecycler.requestFocus() }
            }
        }.start()
    }

    /** 综合结果翻页（沿用当前关键词与递增 offset） */
    private fun loadMoreVideos() {
        if (keyword.isBlank()) return
        doSearchVideos(keyword, append = true)
    }

    /** 作者搜索：人名（保留 2.40 的稳定口径） */
    private fun doSearchAuthors(kw: String) {
        val gen = ++loadGen
        loading = true
        authors.clear()
        authorAdapter.notifyDataSetChanged()
        tvTitle.text = "作者 · " + kw
        tvCount.text = ""
        showPlaceholder("正在找作者「" + kw + "」…", true, false)

        val cookie = Prefs.getCookie(this)
        Thread {
            val r = try { DouyinApi.searchAuthors(cookie, kw) } catch (e: Exception) { null }
            handler.post {
                if (gen != loadGen) return@post
                if (isFinishing) return@post
                loading = false
                if (r == null) {
                    showPlaceholder(
                        "搜作者失败\n\n" + DouyinApi.lastError +
                            "\n\n可到「登录」页重新推送 Cookie，或点「重试」。",
                        false, true
                    )
                    return@post
                }
                if (r.isEmpty()) {
                    val diag = DouyinApi.lastError
                    showPlaceholder(
                        "「" + kw + "」没找到作者\n\n" +
                            (if (diag.isNotBlank()) "诊断：" + diag + "\n\n" else "") +
                            "本口径按「作者」检索：请输入作者昵称（也可先打拼音，让联想词给出中文名）。\n" +
                            "找到人后点进去看 TA 的全部作品。",
                        false, false
                    )
                    keyboardBox.post {
                        (keyboardBox.getChildAt(0) as? LinearLayout)?.getChildAt(0)?.requestFocus()
                    }
                    return@post
                }
                authors.clear(); authors.addAll(r)
                authorAdapter.notifyDataSetChanged()
                hidePlaceholder()
                tvCount.text = "共 " + authors.size + " 位作者"
                resultRecycler.post { resultRecycler.requestFocus() }
            }
        }.start()
    }

    // ================================================================
    // 结果导航 / 复位
    // ================================================================
    /** 综合结果：OK 进播放器（FeedBus 传列表，SOURCE_SEARCH 不再翻页） */
    private fun openVideo(pos: Int) {
        if (pos < 0 || pos >= videos.size) return
        try {
            FeedBus.put(videos, pos, FeedBus.SOURCE_SEARCH, 0L)
            startActivity(Intent(this, PlayerActivity::class.java))
        } catch (e: Exception) {
            Log.e(TAG, "打开视频失败", e)
            tvCount.text = "打开失败：" + e.message
        }
    }

    /** 作者结果：OK 进作者主页看 TA 的全部作品 */
    private fun openAuthor(pos: Int) {
        if (pos < 0 || pos >= authors.size) return
        val a = authors[pos]
        try {
            val i = Intent(this, AuthorActivity::class.java)
            i.putExtra("sec_uid", a.secUid)
            i.putExtra("author", a.nickname)
            startActivity(i)
        } catch (e: Exception) {
            Log.e(TAG, "打开作者页失败", e)
            tvCount.text = "打开失败：" + e.message
        }
    }

    /** v 是否在 parent 的子树里（焦点来源判断用） */
    private fun isUnder(v: View, parent: View): Boolean {
        var p = v.parent
        while (p is View) {
            if (p === parent) return true
            p = p.parent
        }
        return false
    }

    private fun resetAll() {
        keyword = ""
        loadGen++
        authors.clear(); videos.clear()
        authorAdapter.notifyDataSetChanged(); videoAdapter.notifyDataSetChanged()
        videoOffset = 0; videoHasMore = false
        hidePlaceholder()
        applyScopeUi()
        tvCount.text = ""
        committed.setLength(0); typed.setLength(0)
        if (::tvCandTitle.isInitialized) tvCandTitle.visibility = View.GONE
        if (::candScroll.isInitialized) candScroll.visibility = View.GONE
        syncInput()
        showSearchHistory()
        keyboardBox.post {
            (keyboardBox.getChildAt(0) as? LinearLayout)?.getChildAt(0)?.requestFocus()
        }
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        intent?.getStringExtra("kw")?.takeIf { it.isNotBlank() }?.let { kw ->
            committed.setLength(0); committed.append(kw); typed.setLength(0); syncInput(); doSearch(kw)
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT) {
            val f = currentFocus
            // ★ 拼音候选条：只有焦点在「第一个」候选字上按 ← 才回键盘；
            //   否则不拦截，交给 HorizontalScrollView 让焦点在候选字之间左右移动，
            //   否则候选再多也翻不动（旧版在这里无条件跳键盘，导致候选无法左右翻看）。
            if (::candRow.isInitialized && f != null && isUnder(f, candRow)) {
                val firstCand = candRow.getChildAt(0)
                if (f !== firstCand && f !== candScroll) {
                    return super.dispatchKeyEvent(event)   // 候选条内部左移
                }
                val first = (keyboardBox.getChildAt(0) as? LinearLayout)?.getChildAt(0)
                if (first != null && first.requestFocus()) return true
                return super.dispatchKeyEvent(event)
            }
            // 热搜 / 历史 / 联想列表上按 ← 回键盘
            if (f != null && isUnder(f, sugRecycler)) {
                val first = (keyboardBox.getChildAt(0) as? LinearLayout)?.getChildAt(0)
                if (first != null && first.requestFocus()) return true
            }
        }
        if (event.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_BACK) {
            // 有结果 → 先清掉回到输入态；已经是输入态 → 退出
            if (authors.isNotEmpty() || videos.isNotEmpty()) { resetAll(); return true }
            finish(); return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onDestroy() {
        sugTask?.let { handler.removeCallbacks(it) }
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    // ================================================================
    private fun showPlaceholder(text: String, loading: Boolean, showRetry: Boolean) {
        placeholder.visibility = View.VISIBLE
        pbLoading.visibility = if (loading) View.VISIBLE else View.GONE
        tvPlaceholder.text = text
        btnRetry.visibility = if (showRetry) View.VISIBLE else View.GONE
        if (showRetry) btnRetry.post { btnRetry.requestFocus() }
    }

    private fun hidePlaceholder() {
        placeholder.visibility = View.GONE
    }

    /** 作者结果卡：头像 / 昵称 / 粉丝数·认证 / 简介（OK 进作者作品页） */
    private class AuthorResultAdapter(
        private val data: List<DouyinApi.AuthorHit>,
        private val onClick: (Int) -> Unit
    ) : RecyclerView.Adapter<AuthorResultAdapter.VH>() {

        class VH(v: View) : RecyclerView.ViewHolder(v) {
            val avatar: ImageView = v.findViewById(R.id.ivAvatar)
            val name: TextView = v.findViewById(R.id.tvName)
            val meta: TextView = v.findViewById(R.id.tvMeta)
            val sig: TextView = v.findViewById(R.id.tvSig)
        }

        override fun getItemCount() = data.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val v = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_search_author, parent, false)
            return VH(v)
        }

        override fun onBindViewHolder(h: VH, pos: Int) {
            if (pos < 0 || pos >= data.size) return
            val a = data[pos]
            h.name.text = TextCompat.forTv(a.nickname)
            val fans = when {
                a.followerCount >= 100000000L -> "%.1f亿".format(a.followerCount / 100000000.0)
                a.followerCount >= 10000L -> "%.1f万".format(a.followerCount / 10000.0)
                a.followerCount > 0L -> a.followerCount.toString()
                else -> ""
            }
            val parts = ArrayList<String>()
            if (fans.isNotEmpty()) parts.add("粉丝 " + fans)
            if (a.verify.isNotEmpty()) parts.add(a.verify)
            h.meta.text = parts.joinToString(" · ")
            h.sig.text = TextCompat.forTv(a.signature)
            h.sig.visibility = if (a.signature.isBlank()) View.GONE else View.VISIBLE
            ImageLoader.load(a.avatarUrl, h.avatar, a.secUid)
            h.itemView.setOnClickListener { onClick(pos) }
        }
    }

    /** 联想词适配器（复用热搜条目布局） */
    private class SugAdapter(
        private val data: List<String>,
        private val onClick: (String) -> Unit
    ) : RecyclerView.Adapter<SugAdapter.VH>() {

        class VH(v: View) : RecyclerView.ViewHolder(v) {
            val tv: TextView = v.findViewById(R.id.tvWord)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val v = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_hot_word, parent, false)
            (v.findViewById(R.id.tvRank) as? TextView)?.visibility = View.GONE
            (v.findViewById(R.id.tvHot) as? TextView)?.visibility = View.GONE
            return VH(v)
        }

        override fun getItemCount(): Int = data.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            if (position < 0 || position >= data.size) return
            val w = data[position]
            holder.tv.text = TextCompat.forTv(w)
            holder.itemView.setOnClickListener { onClick(w) }
        }
    }
}
