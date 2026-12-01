package com.example.douyintv

import android.content.Context
import android.net.Uri
import android.view.SurfaceView
import com.google.android.exoplayer2.DefaultLoadControl
import com.google.android.exoplayer2.MediaItem
import com.google.android.exoplayer2.PlaybackException
import com.google.android.exoplayer2.Player
import com.google.android.exoplayer2.SimpleExoPlayer
import com.google.android.exoplayer2.ext.okhttp.OkHttpDataSource
import com.google.android.exoplayer2.source.MediaSource
import com.google.android.exoplayer2.source.ProgressiveMediaSource
import com.google.android.exoplayer2.source.hls.HlsMediaSource
import com.google.android.exoplayer2.video.VideoSize
import okhttp3.OkHttpClient

/**
 * ★ 2.49 直播双引擎抽象。
 *
 * 背景：这台设备（安卓 10 盒子）MediaCodec 硬解某些直播流（多为 HEVC）时
 * 会输出【纯色帧却不报错】——首帧回调正常触发、音频正常，画面却是纯紫/纯蓝块，
 * 换一个房间（编码不同）就好了。硬解路径无解，必须用 FFmpeg 软解绕开。
 *
 * 本接口把直播页对播放器的依赖收敛到最小集合，让 Exo（硬解）与 IJK（软解）
 * 可以热切换；直播页所有看门狗/换线/暂停逻辑只面向本接口，不再碰具体播放器。
 */
interface LiveEngine {
    val name: String
    var listener: Listener?

    /** 绑定显示层（直播页用 SurfaceView） */
    fun bindSurface(sv: SurfaceView)

    /** 起播/换源：url 是直播流地址，isHls 决定走 HLS 还是 Progressive */
    fun prepare(url: String, isHls: Boolean)
    fun play()
    fun pause()
    fun stop()
    fun release()
    fun isPlaying(): Boolean

    /** 是否有视频轨（语音房没有）——替代原 ExoPlayer.videoFormat != null */
    fun hasVideoTrack(): Boolean

    /** 是否正在缓冲——替代原 player.playbackState == STATE_BUFFERING */
    fun isBuffering(): Boolean

    /** 落后直播窗口时原地恢复（仅 Exo 支持，返回 true 表示已处理） */
    fun seekToLiveEdge(): Boolean

    /** 锁屏后台播放：只解绑视频层、音频继续（IJK 需要；Exo 自管无需处理） */
    fun detachSurface() {}
    /** 回前台重新绑定视频层 */
    fun attachSurface(h: SurfaceView?) {}

    interface Listener {
        /** 第一帧真正渲染出来（Exo=onRenderedFirstFrame；IJK=onPrepared 后首帧） */
        fun onFirstFrame()
        /** 播放器 READY */
        fun onReady()
        /** 缓冲开始/结束 */
        fun onBuffering(on: Boolean)
        /** 视频真实尺寸 */
        fun onVideoSize(w: Int, h: Int)
        /** 播放错误；behindLiveWindow=落后直播窗口（Exo 特有，可原地恢复） */
        fun onError(msg: String, behindLiveWindow: Boolean)
    }
}

private const val LIVE_UA =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/122.0.0.0 Safari/537.36"
private const val LIVE_REFERER = "https://live.douyin.com/"

// ============================================================
// 引擎 A：ExoPlayer —— 原路径，MediaCodec 硬解（保留给不想用软解的用户）
// ============================================================
class ExoLiveEngine(
    private val ctx: Context,
    private val liveHttp: OkHttpClient,
    private val bufMin: Int,
    private val bufMax: Int,
    private val bufFor: Int,
    private val bufAfter: Int
) : LiveEngine {

    override val name = "ExoPlayer(硬解)"
    override var listener: LiveEngine.Listener? = null

    private var player: SimpleExoPlayer? = null
    private var surface: SurfaceView? = null
    private var buffering = false

    override fun bindSurface(sv: SurfaceView) {
        surface = sv
        try { player?.setVideoSurfaceView(sv) } catch (_: Throwable) {}
    }

    private fun ensurePlayer(): SimpleExoPlayer {
        player?.let { return it }
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(bufMin, bufMax, bufFor, bufAfter)
            .setPrioritizeTimeOverSizeThresholds(true)
            .build()
        val p = SimpleExoPlayer.Builder(ctx).setLoadControl(loadControl).build()
        surface?.let { try { p.setVideoSurfaceView(it) } catch (_: Throwable) {} }
        p.addListener(object : Player.Listener {
            override fun onRenderedFirstFrame() {
                listener?.onFirstFrame()
            }

            override fun onPlaybackStateChanged(state: Int) {
                when (state) {
                    Player.STATE_BUFFERING -> {
                        buffering = true
                        listener?.onBuffering(true)
                    }
                    Player.STATE_READY -> {
                        buffering = false
                        listener?.onBuffering(false)
                        listener?.onReady()
                    }
                    else -> buffering = false
                }
            }

            override fun onVideoSizeChanged(v: VideoSize) {
                if (v.width > 0 && v.height > 0) listener?.onVideoSize(v.width, v.height)
            }

            override fun onPlayerError(error: PlaybackException) {
                val behind = try {
                    error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW
                } catch (_: Throwable) { false }
                val code = try { error.errorCodeName } catch (_: Throwable) { "?" }
                listener?.onError("$code: ${error.message ?: ""}", behind)
            }
        })
        player = p
        return p
    }

    override fun prepare(url: String, isHls: Boolean) {
        val p = ensurePlayer()
        val http = OkHttpDataSource.Factory(liveHttp)
            .setDefaultRequestProperties(
                mapOf("User-Agent" to LIVE_UA, "Referer" to LIVE_REFERER)
            )
        val item = MediaItem.fromUri(Uri.parse(url))
        val source: MediaSource = if (isHls) {
            HlsMediaSource.Factory(http).setAllowChunklessPreparation(true).createMediaSource(item)
        } else {
            ProgressiveMediaSource.Factory(http).createMediaSource(item)
        }
        try {
            p.stop()
            p.clearMediaItems()
        } catch (_: Throwable) {}
        p.setMediaSource(source)
        p.prepare()
        p.playWhenReady = true
        buffering = false
    }

    override fun play() { try { player?.playWhenReady = true } catch (_: Throwable) {} }
    override fun pause() { try { player?.playWhenReady = false } catch (_: Throwable) {} }
    override fun stop() { try { player?.stop(); player?.clearMediaItems() } catch (_: Throwable) {} }
    override fun release() {
        val p = player
        player = null
        try { p?.stop(); p?.release() } catch (_: Throwable) {}
    }
    override fun isPlaying() = try { player?.isPlaying == true } catch (_: Throwable) { false }
    override fun hasVideoTrack() = try { player?.videoFormat != null } catch (_: Throwable) { false }
    override fun isBuffering() = buffering
    override fun seekToLiveEdge(): Boolean {
        val p = player ?: return false
        return try {
            p.seekToDefaultPosition()
            p.prepare()
            true
        } catch (_: Throwable) { false }
    }
}
