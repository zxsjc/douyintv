package com.example.douyintv

import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.os.Bundle
import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager

/** 所有页面的统一全屏基类：隐藏状态栏与导航栏，内容延伸到屏幕边缘。 */
open class FullscreenActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        // 必须在 super.onCreate 前设置，避免首帧闪出状态栏。
        applyFullscreen()
        super.onCreate(savedInstanceState)
        applyFullscreen()
    }

    override fun onCreateView(name: String, context: Context, attrs: android.util.AttributeSet): View? {
        val view = super.onCreateView(name, context, attrs)
        // 内容容器（列表/滚动区）即便作为焦点兜底，也不应出现整块蓝色焦点高亮；
        // 真正的可操作项使用各自的 focus_* 背景高亮，不受影响。
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            view is ViewGroup && !view.isClickable) {
            view.defaultFocusHighlightEnabled = false
        }
        return view
    }

    override fun onResume() {
        super.onResume()
        applyFullscreen()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applyFullscreen()
    }

    @Suppress("DEPRECATION")
    private fun applyFullscreen() {
        val window = window ?: return
        window.addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
        window.clearFlags(WindowManager.LayoutParams.FLAG_FORCE_NOT_FULLSCREEN)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

        val decor = window.decorView ?: return
        decor.systemUiVisibility = buildSystemUiFlags(decor.systemUiVisibility)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false)
        }
    }

    private fun buildSystemUiFlags(current: Int): Int {
        var flags = current or View.SYSTEM_UI_FLAG_FULLSCREEN
        flags = flags or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT) {
            flags = flags or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            flags = flags or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
            flags = flags or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
            flags = flags or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
        }
        return flags
    }
}
