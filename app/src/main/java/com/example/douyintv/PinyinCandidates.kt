package com.example.douyintv

import android.content.Context
import android.util.Log
import java.io.BufferedReader
import java.io.InputStreamReader

/**
 * 本地拼音候选词库
 * =================
 * 背景：TV 盒子没有系统输入法，搜索页的键盘是自绘的字母键盘。原设计完全依赖
 * 抖音「搜索联想」接口拿中文候选 —— 但联想返回的是**抖音热搜长词**（打 yuhuan
 * 只回「玉环湿地公园智选假日酒店」这类词），既不会把「玉环」上屏到搜索框，
 * 候选里也常常没有用户真正想打的那个词（见用户反馈）。
 *
 * 这里补一层**本地拼音→中文候选**：
 *   · 词库（assets/pinyin_dict.txt）由常用汉字 + 词组 + 高频地名预生成，
 *     覆盖全拼与简拼，如 yuhuan / yh → 玉环。
 *   · 只做「已输入拼音 → 候选中文词」的映射，不替换远端联想；两者在 UI 上并存，
 *     本地候选优先展示，点一下把中文**上屏**到输入框，远端联想点一下直接搜。
 *
 * 容量与性能：词库约 0.5MB，一次性读入内存 Map；老盒子也无压力。
 * 加载放在首次调用，线程安全（synchronized），失败时降级为空候选不影响原流程。
 */
object PinyinCandidates {

    private const val TAG = "PinyinCand"
    private const val FILE = "pinyin_dict.txt"

    /** 拼音（全拼/简拼，纯 a-z）→ 候选词列表，按常用度预排序 */
    private var dict: Map<String, List<String>>? = null

    /**
     * 查询候选词。
     * @param pinyin 用户已输入的字母（会转小写、去除非字母）
     * @return 候选中文词；无匹配返回空列表。文件未就绪时也返回空列表（不抛异常）。
     */
    @Synchronized
    fun candidates(context: Context, pinyin: String): List<String> {
        val key = pinyin.lowercase().filter { it in 'a'..'z' }
        if (key.isEmpty()) return emptyList()
        if (dict == null) dict = load(context)
        val d = dict ?: return emptyList()

        // ① 精确匹配（全拼 / 简拼）—— 最相关，优先
        val exact = d[key] ?: emptyList()
        if (exact.isNotEmpty()) return exact

        // ② 前缀匹配：用户还没打完，如打 "yuhua" 命中 "yuhuan"
        //    只取前若干键，按 key 长度（越短越相关）排序，避免候选爆炸
        val prefixHits = ArrayList<String>()
        d.keys.asSequence()
            .filter { it.startsWith(key) && it.length <= key.length + 4 }
            .sortedBy { it.length }
            .take(6)
            .forEach { prefixHits.addAll(d[it] ?: emptyList()) }
        return prefixHits.distinct().take(20)
    }

    /** 是否含中文字符（用于判断输入串是否已经是中文，避免对中文再做拼音查询） */
    fun hasChinese(s: String): Boolean {
        for (c in s) if (c in '\u4E00'..'\u9FFF') return true
        return false
    }

    @Synchronized
    private fun load(context: Context): Map<String, List<String>> {
        val map = HashMap<String, List<String>>()
        try {
            context.assets.open(FILE).use { input ->
                BufferedReader(InputStreamReader(input, "UTF-8")).use { br ->
                    var line: String?
                    while (br.readLine().also { line = it } != null) {
                        val l = line ?: continue
                        val tab = l.indexOf('\t')
                        if (tab <= 0) continue
                        val key = l.substring(0, tab)
                        val words = l.substring(tab + 1).split(' ')
                            .filter { it.isNotEmpty() }
                        if (key.isNotEmpty() && words.isNotEmpty()) map[key] = words
                    }
                }
            }
            Log.d(TAG, "词库加载完成：${map.size} 个拼音键")
        } catch (e: Exception) {
            Log.e(TAG, "词库加载失败，降级为空候选", e)
        }
        return map
    }
}
