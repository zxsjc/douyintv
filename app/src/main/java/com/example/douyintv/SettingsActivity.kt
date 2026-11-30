package com.example.douyintv

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.media.MediaCodecList
import android.util.Log
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.TextView

/**
 * 设置页（只留诊断）
 * ==================
 * 登录相关的全部搬到 LoginActivity：
 *   · 扫码推送 Cookie、手动输入、退出登录  →  登录页
 *   · 这一页不再启动 ConfigServer（谁开谁关，避免和登录页抢 8088 端口）
 */
class SettingsActivity : Activity() {

    private companion object {
        private const val TAG = "Settings"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            setContentView(R.layout.activity_settings)

            val btnDiag = findViewById(R.id.btnDiag) as TextView
            val btnProbe = findViewById(R.id.btnProbe) as TextView
            val btnAbout = findViewById(R.id.btnAbout) as TextView
            val btnGear = findViewById(R.id.btnGear) as TextView
            val btnBgPlay = findViewById(R.id.btnBgPlay) as TextView
            val btnAmbientBg = findViewById(R.id.btnAmbientBg) as TextView
            val btnGreenEdge = findViewById(R.id.btnGreenEdge) as TextView
            val btnDmLines = findViewById(R.id.btnDmLines) as TextView
            val btnDmPos = findViewById(R.id.btnDmPos) as TextView

            setupTvFocus(btnDiag, btnGear, btnBgPlay, btnAmbientBg, btnGreenEdge, btnProbe, btnDmLines, btnDmPos, btnAbout)
            // 黑方块来源诊断页入口（判定方法见 WhiteTestActivity 注释）
            btnDiag.setOnClickListener {
                startActivity(Intent(this, WhiteTestActivity::class.java))
            }
            // 接口自检：热搜 / 搜索 / 联想的真实可用性，结果直接打在屏幕上
            btnProbe.setOnClickListener {
                startActivity(Intent(this, ApiProbeActivity::class.java))
            }
            // 关于：只保留版本号与签名指纹（作者信息已移除）
            btnAbout.setOnClickListener {
                startActivity(Intent(this, AboutActivity::class.java))
            }
            // ★ 画质档位：1080P 起步，点击循环 1080 -> 720 -> 480 -> 自动
            val gearOrder = arrayOf("1080", "720", "480", "auto")
            fun gearLabel(v: String): String = when (v) {
                "1080" -> "1080P（默认，H.264 硬解档）"
                "720" -> "720P"
                "480" -> "480P（省流量）"
                else -> "自动（选最高可用档）"
            }
            btnGear.text = "画质档位：" + gearLabel(Prefs.getQualityGear()) + "（点击切换）"
            btnGear.setOnClickListener {
                val cur = Prefs.getQualityGear()
                val idx = gearOrder.indexOf(cur).let { if (it < 0) 0 else it }
                val next = gearOrder[(idx + 1) % gearOrder.size]
                Prefs.setQualityGear(next)
                btnGear.text = "画质档位：" + gearLabel(next) + "（点击切换）"
                CustomToast.show(this, "画质已切换：" + gearLabel(next))
            }

            // ★ 2.45 锁屏后台播放：锁屏 / 退后台是否继续播（默认开）
            fun bgLabel(v: Boolean): String =
                "锁屏后台播放：" + (if (v) "开" else "关") + "（锁屏 / 退后台继续播，点击切换）"
            btnBgPlay.text = bgLabel(Prefs.getBgPlay(this))
            btnBgPlay.setOnClickListener {
                val v = !Prefs.getBgPlay(this)
                Prefs.setBgPlay(this, v)
                btnBgPlay.text = bgLabel(v)
                CustomToast.show(this, if (v) "锁屏后台播放已开：锁屏 / 切后台视频继续播"
                    else "锁屏后台播放已关：离开播放页即暂停")
            }

            // ★ 2.45.3 幕光背景：竖屏视频两侧用封面模糊图代替黑边（★ 2.46.4 默认关，真机反馈黑边更自然）
            btnAmbientBg.text = "幕光背景：" + (if (Prefs.getAmbientBg()) "开" else "关") +
                "（竖屏视频两侧用封面代替黑边，点击切换）"
            btnAmbientBg.setOnClickListener {
                val v = !Prefs.getAmbientBg()
                Prefs.setAmbientBg(this, v)
                btnAmbientBg.text = "幕光背景：" + (if (v) "开" else "关") +
                    "（竖屏视频两侧用封面代替黑边，点击切换）"
                CustomToast.show(this, "幕光背景已" + (if (v) "开" else "关") + "（下次进入播放生效）")
            }

            // ★ 2.45.3 绿边修复：Surface 缓冲宽 64 对齐，消除边缘绿条（默认关）
            btnGreenEdge.text = "绿边修复：" + (if (Prefs.getGreenEdgeFix()) "开" else "关") +
                "（消除画面边缘绿条，点击切换）"
            btnGreenEdge.setOnClickListener {
                val v = !Prefs.getGreenEdgeFix()
                Prefs.setGreenEdgeFix(this, v)
                btnGreenEdge.text = "绿边修复：" + (if (v) "开" else "关") +
                    "（消除画面边缘绿条，点击切换）"
                CustomToast.show(this, "绿边修复已" + (if (v) "开" else "关") + "（下次进入播放生效）")
            }

            // ★ 弹幕显示：行数（默认 3 行）与位置（默认顶部）
            fun dmPosLabel(v: String): String = when (v) {
                "middle" -> "画面中部"
                "bottom" -> "屏幕底部"
                else -> "屏幕顶部"
            }
            btnDmLines.text = "弹幕行数：" + Prefs.getDanmakuLines() + " 行（点击切换 1~5）"
            btnDmLines.setOnClickListener {
                val next = if (Prefs.getDanmakuLines() >= 5) 1 else Prefs.getDanmakuLines() + 1
                Prefs.setDanmakuLines(this, next)
                btnDmLines.text = "弹幕行数：" + next + " 行（点击切换 1~5）"
                CustomToast.show(this, "弹幕行数：" + next + " 行（下次进入播放生效）")
            }
            btnDmPos.text = "弹幕位置：" + dmPosLabel(Prefs.getDanmakuPos()) + "（点击切换 顶部/中部/底部）"
            btnDmPos.setOnClickListener {
                val order = arrayOf("top", "middle", "bottom")
                val cur = Prefs.getDanmakuPos()
                val idx = order.indexOf(cur).let { if (it < 0) 0 else it }
                val next = order[(idx + 1) % order.size]
                Prefs.setDanmakuPos(this, next)
                btnDmPos.text = "弹幕位置：" + dmPosLabel(next) + "（点击切换 顶部/中部/底部）"
                CustomToast.show(this, "弹幕位置：" + dmPosLabel(next))
            }

            // 解码器探测：这台电视到底有没有可用的视频硬解，一看便知。
            // 创维酷开是定制系统（带自研「图强引擎」），第三方 APK 的标准
            // MediaCodec 接口有可能拿不到硬件解码器 —— 那就是卡顿的根因。
            (findViewById(R.id.tvCodecs) as? TextView)?.text = probeVideoDecoders()

            btnDiag.post { btnDiag.requestFocus() }
        } catch (t: Throwable) {
            Log.e(TAG, "onCreate 失败", t)
        }
    }

    /**
     * 列出本机所有【视频解码器】，用来判断硬解到底能不能用。
     *
     * 为什么要看这个：本机是创维酷开定制系统（Cortex-A7 1.2GHz + Mali450，Android 4.2 兼容层），
     * 视频硬解很可能走厂商私有引擎（「图强引擎」）。如果这里列不出 H.264 解码器，
     * 就说明第三方 App 只能软解 —— 而软解 540p@30fps 对这颗 CPU 正好是极限，
     * 表现就是「卡 + 音画不同步」。有了这份清单就能定死方案。
     */
    private fun probeVideoDecoders(): String {
        val sb = StringBuilder()
        try {
            // ★ API 兼容：MediaCodecList(int) / codecInfos 是 API 21 才有的，
            //   目标机 Android 4.2(API 17) 上直接调 = NoSuchMethodError（这里只会显示"探测失败"，
            //   等于诊断功能在老设备上永远失效）。低版本改走 API 16 的静态枚举。
            val codecs = ArrayList<Triple<String, Boolean, List<String>>>()  // name / isEncoder / video types
            if (android.os.Build.VERSION.SDK_INT >= 21) {
                val list = MediaCodecList(MediaCodecList.ALL_CODECS)
                for (info in list.codecInfos) {
                    val vt = info.supportedTypes.filter { it.startsWith("video/") }
                    if (vt.isNotEmpty()) codecs.add(Triple(info.name, info.isEncoder, vt))
                }
            } else {
                @Suppress("DEPRECATION")
                for (i in 0 until MediaCodecList.getCodecCount()) {
                    val info = MediaCodecList.getCodecInfoAt(i)
                    val vt = info.supportedTypes.filter { it.startsWith("video/") }
                    if (vt.isNotEmpty()) codecs.add(Triple(info.name, info.isEncoder, vt))
                }
            }

            val items = ArrayList<String>()
            var hasAvc = false
            var hasHevc = false
            for ((name, isEncoder, vt) in codecs) {
                if (isEncoder) continue
                val short = vt.joinToString(",") { it.removePrefix("video/") }
                items.add("$name  [$short]")
                if (vt.any { it.contains("avc", true) || it.contains("h264", true) }) hasAvc = true
                if (vt.any { it.contains("hevc", true) || it.contains("h265", true) }) hasHevc = true
            }
            if (items.isEmpty()) {
                sb.append("⚠ 系统没有报告任何视频解码器\n")
                sb.append("→ 第三方 App 拿不到硬解，只能软解\n")
                sb.append("→ 这就是卡顿与音画不同步的根因")
            } else {
                sb.append("视频解码器 ${items.size} 个：\n")
                items.take(10).forEach { sb.append("· ").append(it).append("\n") }
                if (items.size > 10) sb.append("…（还有 ${items.size - 10} 个）\n")
                sb.append("\n")
                sb.append(if (hasAvc) "✓ 有 H.264 解码器（抖音主要格式）" else "⚠ 没找到 H.264 解码器")
                sb.append("\n")
                sb.append(if (hasHevc) "✓ 有 H.265 解码器" else "· 无 H.265")
            }
        } catch (t: Throwable) {
            sb.append("探测失败：").append(t.javaClass.simpleName).append(": ").append(t.message)
        }
        return sb.toString()
    }

    /** TV 焦点态：轻微放大 + 允许在 touch mode 下被方向键聚焦 */
    private fun setupTvFocus(vararg views: View) {
        views.forEach { v ->
            v.isFocusable = true
            v.isFocusableInTouchMode = true
            v.setOnFocusChangeListener { view, hasFocus -> FocusAnim.scaleTo(view, hasFocus, 1.03f) }
        }
    }

    /** 遥控器: dispatchKeyEvent 比 onKeyDown 可靠 */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_BACK) {
            finish(); return true
        }
        return super.dispatchKeyEvent(event)
    }
}
