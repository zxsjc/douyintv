package com.example.douyintv

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * 在线更新（GitHub Releases 渠道）
 * ==============================
 * 渠道设计：
 *   · 版本清单：仓库根目录 version.json（raw.githubusercontent.com 直读，无鉴权、无频率限制困扰）
 *   · APK 本体：GitHub Releases 的 assets（打 tag 发布时上传）
 *   · 客户端流程：拉清单 → 比对 versionCode → 有新版则弹窗（更新说明）→ 下载到
 *     filesDir/update.apk → 复用 FileProvider 唤起系统安装器（4.2 需手动确认，已知约束）
 *
 * 清单格式（version.json）：
 * {
 *   "versionCode": 116,
 *   "versionName": "2.16",
 *   "apkUrl": "https://github.com/<user>/<repo>/releases/download/v2.16/Dtv-2.16-release.apk",
 *   "notes": "1. xxx\n2. yyy",
 *   "force": false
 * }
 */
object UpdateChecker {

    private const val TAG = "Update"

    /** ★ 用户的发布渠道：https://github.com/zxsjc/douyintv/releases ★ */
    const val RELEASES_PAGE = "https://github.com/zxsjc/douyintv/releases"
    /** GitHub Releases API：取最新 release（tag=版本号 / assets=APK / body=更新说明） */
    const val RELEASES_API = "https://api.github.com/repos/zxsjc/douyintv/releases/latest"
    /** 兼容旧常量名（设置里若存过自定义清单地址仍走 version.json 通道） */
    const val DEFAULT_MANIFEST = "https://raw.githubusercontent.com/zxsjc/douyintv/main/version.json"
    const val CDN_MANIFEST = "https://cdn.jsdelivr.net/gh/zxsjc/douyintv@main/version.json"

    data class Info(
        val versionCode: Int,
        val versionName: String,
        val apkUrl: String,
        val notes: String,
        val sha256: String,
        val force: Boolean
    )

    /** 拉取版本清单；失败返回 null（静默失败，不打扰用户） */
    fun fetchManifest(ctx: Context): Info? {
        // ★ 默认走用户的 GitHub Releases（zxsjc/douyintv）。
        //   仅当用户在设置里显式配置了自定义 version.json 地址时，才走旧清单通道。
        val custom = Prefs.getUpdateUrl()
        if (custom.isNotBlank() && !custom.contains("CHANGE_ME")) {
            return fetchFromManifest(custom)
        }
        return fetchFromReleases()
    }

    /** 默认通道：GitHub Releases API 读最新 release，无需仓库里的 version.json */
    private fun fetchFromReleases(): Info? {
        return try {
            val conn = (URL(RELEASES_API).openConnection() as HttpURLConnection).apply {
                connectTimeout = 10000
                readTimeout = 10000
                setRequestProperty("User-Agent", "DTV-Updater")
                setRequestProperty("Accept", "application/vnd.github+json")
            }
            val text = conn.inputStream.bufferedReader().use { it.readText() }
            conn.disconnect()
            val o = JSONObject(text)
            // tag 形如 "2.31" / "v2.31" → versionName="2.31"，versionCode=231
            val tag = o.optString("tag_name", "")
            val vName = tag.removePrefix("v").removePrefix("V").ifBlank {
                o.optString("name", "").removePrefix("v")
            }
            if (vName.isBlank()) return null
            val vCode = versionNameToCode(vName)
            // 从 assets 里挑第一个 .apk
            var apkUrl = ""
            var sha256 = ""
            val assets = o.optJSONArray("assets")
            if (assets != null) {
                for (i in 0 until assets.length()) {
                    val a = assets.optJSONObject(i) ?: continue
                    val name = a.optString("name", "")
                    if (!name.endsWith(".apk", ignoreCase = true)) continue
                    val url = a.optString("browser_download_url", "")
                    // GitHub 返回形如 "sha256:xxxx"
                    val digest = a.optString("digest", "")
                        .removePrefix("sha256:").removePrefix("SHA256:")
                    // 本应用只打 armeabi-v7a：优先挑 32 位包，挑不到才退回第一个 apk
                    val prefer = name.contains("armeabi-v7a", true) ||
                        name.contains("arm32", true) || name.contains("v7a", true)
                    if (apkUrl.isBlank() || prefer) {
                        apkUrl = url
                        sha256 = digest
                        if (prefer) break
                    }
                }
            }
            if (apkUrl.isBlank()) {
                Log.w(TAG, "最新 release 未附带 APK，跳过更新")
                return null
            }
            val notes = o.optString("body", "")
            Info(vCode, vName, apkUrl, notes, sha256, false)
        } catch (e: Exception) {
            Log.w(TAG, "Releases 获取失败: ${e.message}")
            null
        }
    }

    /** 旧清单通道：用户自定义 version.json（保留兼容） */
    private fun fetchFromManifest(url: String): Info? {
        return try {
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 8000
                readTimeout = 8000
                setRequestProperty("User-Agent", "DTV-Updater")
            }
            val text = conn.inputStream.bufferedReader().use { it.readText() }
            conn.disconnect()
            val o = JSONObject(text)
            Info(
                o.optInt("versionCode", 0),
                o.optString("versionName", ""),
                o.optString("apkUrl", ""),
                o.optString("notes", ""),
                o.optString("sha256", ""),
                o.optBoolean("force", false)
            )
        } catch (e: Exception) {
            Log.w(TAG, "清单获取失败: ${e.message}")
            null
        }
    }

    /** 取语义化版本里的数字段：兼容 "v2.33" / "2.33-beta" / "2.33.1" */
    private fun numericParts(name: String): List<Int> {
        val cleaned = name.trim().removePrefix("v").removePrefix("V")
        val head = cleaned.split("-", "+", " ").firstOrNull()?.ifBlank { cleaned } ?: cleaned
        return head.split(".").mapNotNull { it.trim().toIntOrNull() }
    }

    /**
     * 版本号换算，必须与 app/build.gradle 的十进制小进位规则一致：
     * 1.99 → 99，2.00 → 100，2.31 → 131，2.33 → 133。
     * 旧实现算成 "2.33" → 233，和真实 versionCode 133 差 100，
     * 一旦走 versionCode 兜底比较就会「永远有新版」。
     */
    private fun versionNameToCode(name: String): Int {
        val p = numericParts(name)
        if (p.isEmpty()) return 0
        val major = p.getOrElse(0) { 0 }
        val minor = p.getOrElse(1) { 0 }
        return (major - 1).coerceAtLeast(0) * 100 + minor
    }

    /** 与当前安装版本比对；有新版返回 Info，否则 null */
    fun check(ctx: Context): Info? {
        val info = fetchManifest(ctx) ?: return null
        if (info.apkUrl.isBlank()) return null
        // 优先按 versionName 逐段比较（Releases 的 tag 与显示版本一致，最可靠）；
        // versionName 为空时退回 versionCode 比较（兼容旧清单）。
        val curName = try { BuildConfig.VERSION_NAME } catch (_: Throwable) { "" }
        val newer = if (info.versionName.isNotBlank() && curName.isNotBlank()) {
            compareVersion(info.versionName, curName) > 0
        } else {
            val cur = try { BuildConfig.VERSION_CODE } catch (_: Throwable) { 0 }
            info.versionCode > cur
        }
        return if (newer) info else null
    }

    /** 语义化版本比较："2.31" > "2.9" > "2.8"。返回 1/0/-1 */
    private fun compareVersion(a: String, b: String): Int {
        val pa = numericParts(a)
        val pb = numericParts(b)
        val n = maxOf(pa.size, pb.size)
        for (i in 0 until n) {
            val x = pa.getOrElse(i) { 0 }
            val y = pb.getOrElse(i) { 0 }
            if (x != y) return if (x > y) 1 else -1
        }
        return 0
    }

    /**
     * 下载 APK 到 filesDir/update.apk（覆盖旧文件）。
     * onProgress(0..100)；成功返回文件，失败返回 null。
     */
    /**
     * 下载地址候选：★ 2.45.2 改为「镜像优先」★。
     * 国内网络直连 GitHub 的 release 资源普遍只有几十 KB/s 甚至断流，
     * 镜像（反代加速）通常能跑满带宽 —— 所以镜像排前面，直连垫底兜底。
     * 镜像站点时有失效，多备几个，逐个换着试。
     */
    private fun mirrors(url: String): List<String> {
        if (url.isBlank()) return emptyList()
        val gh = url.contains("github.com", true) || url.contains("githubusercontent.com", true)
        if (!gh) return listOf(url)
        return listOf(
            "https://ghfast.top/" + url,
            "https://gh-proxy.com/" + url,
            "https://ghproxy.net/" + url,
            url                                    // 直连垫底：能翻墙 / 海外网络时也不差
        )
    }

    /** 粗校验：够大且是 zip(APK) 头。网关拦截/错误页会返回 HTML，绝不能拿去安装 */
    private fun looksLikeApk(f: File): Boolean {
        if (!f.exists() || f.length() < 3_000_000L) return false
        return try {
            f.inputStream().use { ins ->
                val b = ByteArray(2)
                ins.read(b)
                b[0] == 'P'.code.toByte() && b[1] == 'K'.code.toByte()
            }
        } catch (_: Throwable) { false }
    }

    /** 已下好且通过粗校验的 APK（不存在 / 损坏返回 null）——用于「已下载，直接安装」入口 */
    fun downloadedApk(ctx: Context): File? {
        val f = File(ctx.filesDir, "update.apk")
        return if (looksLikeApk(f)) f else null
    }

    fun download(ctx: Context, apkUrl: String, expectedSha256: String = "", onProgress: (Int) -> Unit = {}): File? {
        val target = File(ctx.filesDir, "update.apk")
        val list = mirrors(apkUrl)
        for ((idx, u) in list.withIndex()) {
            if (idx > 0) Log.w(TAG, "换镜像重试：$u")
            onProgress(0)
            val got = try {
                downOne(ctx, u, target, onProgress)
            } catch (e: Exception) {
                Log.w(TAG, "下载失败(${e.message})：$u")
                null
            }
            if (got == null || !got.exists()) continue
            if (!looksLikeApk(got)) {
                Log.e(TAG, "下到的不是 APK（${got.length()} 字节），丢弃换源")
                got.delete()
                continue
            }
            if (expectedSha256.isNotBlank() &&
                !sha256Of(got).equals(expectedSha256.trim().lowercase(), ignoreCase = true)) {
                Log.e(TAG, "SHA-256 校验失败，换源重下")
                got.delete()
                continue
            }
            onProgress(100)
            return got
        }
        Log.e(TAG, "所有下载地址均失败：$apkUrl")
        return null
    }

    /**
     * ★ 2.45.2 支持断点续传：已有半截文件时发 Range 请求接着下，不再从头重来。
     *   · 服务器返回 206 → 追加续传；
     *   · 服务器不支持（回 200）→ 删掉半截从头下；
     *   · 下完后 looksLikeApk + SHA-256 双重校验兜底，坏文件混不进来。
     */
    private fun downOne(ctx: Context, apkUrl: String, target: File, onProgress: (Int) -> Unit): File? {
        return try {
            val conn = (URL(apkUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = 10000
                readTimeout = 20000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "DTV-Updater")
            }
            var base = 0L                       // 已有字节数（续传起点）
            if (target.exists() && target.length() > 0) {
                base = target.length()
                conn.setRequestProperty("Range", "bytes=$base-")
            }
            conn.connect()
            // 206 = 支持续传；200 = 服务器从头发，半截文件必须作废
            val resuming = conn.responseCode == 206 && base > 0
            if (!resuming) base = 0L
            if (target.exists() && !resuming) target.delete()
            // ★ contentLengthLong 是 API 24；目标机 4.2 上没有。
            //   用 Content-Length 响应头解析（API 1 就有），拿不到再退化成 contentLength。
            val headerLen = conn.getHeaderField("Content-Length")?.trim()?.toLongOrNull()
            @Suppress("DEPRECATION")
            val legacyLen = conn.contentLength.toLong()
            val thisLeg = (headerLen ?: legacyLen).coerceAtLeast(0L)
            val total = (base + thisLeg).coerceAtLeast(0L)
            conn.inputStream.use { input ->
                java.io.FileOutputStream(target, resuming).use { out ->
                    val buf = ByteArray(256 * 1024)
                    var got = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        got += n
                        if (total > 0) onProgress(((base + got) * 100 / total).toInt())
                    }
                }
            }
            conn.disconnect()
            target
        } catch (e: Exception) {
            Log.e(TAG, "下载失败: ${e.message}")
            null
        }
    }

    /**
     * ★ 2.45.2 更新包导出：把已下载好的 update.apk 复制一份到【公开目录】，
     * 文件管理器 / U 盘都能直接看到并手动安装 —— 应对老盒子系统安装器
     * 闪退、或「一提示更新就退出」装不上的情况。
     * 目标目录依次尝试：公开 Download 目录 → 外存根目录 → 应用外部私有目录。
     * 成功返回导出文件绝对路径，失败（无包 / 无存储权限 / 无外存）返回 null。
     */
    fun exportApk(ctx: Context): String? {
        val src = downloadedApk(ctx) ?: return null
        val name = "Dtv-" + BuildConfig.VERSION_NAME + "-update.apk"
        val dirs = ArrayList<File>()
        try {
            @Suppress("DEPRECATION")
            dirs.add(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS))
        } catch (_: Throwable) {}
        try {
            @Suppress("DEPRECATION")
            dirs.add(Environment.getExternalStorageDirectory())
        } catch (_: Throwable) {}
        try { ctx.getExternalFilesDir(null)?.let { dirs.add(it) } } catch (_: Throwable) {}
        for (d in dirs) {
            try {
                if (!d.exists() && !d.mkdirs()) continue
                if (!d.canWrite()) continue
                val out = File(d, name)
                // 手写缓冲拷贝：老设备上最稳
                src.inputStream().use { ins ->
                    java.io.FileOutputStream(out).use { outs ->
                        val buf = ByteArray(256 * 1024)
                        while (true) {
                            val n = ins.read(buf)
                            if (n < 0) break
                            outs.write(buf, 0, n)
                        }
                    }
                }
                if (out.length() == src.length()) {
                    Log.i(TAG, "更新包已导出: ${out.absolutePath}")
                    return out.absolutePath
                }
            } catch (e: Throwable) {
                Log.w(TAG, "导出到 ${d.absolutePath} 失败: ${e.message}")
            }
        }
        return null
    }

    /** 计算文件 SHA-256（小写 hex） */
    private fun sha256Of(file: File): String {
        return try {
            val md = java.security.MessageDigest.getInstance("SHA-256")
            file.inputStream().use { ins ->
                val buf = ByteArray(128 * 1024)
                while (true) {
                    val n = ins.read(buf)
                    if (n < 0) break
                    md.update(buf, 0, n)
                }
            }
            md.digest().joinToString("") { String.format("%02x", it) }
        } catch (e: Exception) {
            Log.e(TAG, "SHA-256 计算失败: ${e.message}")
            ""
        }
    }

    /** Android 8+ 「安装未知应用」权限是否已授予（8 以下老系统没有这个开关，恒为可用） */
    fun needsInstallPermission(ctx: Context): Boolean {
        if (Build.VERSION.SDK_INT < 26) return false
        return try { !ctx.packageManager.canRequestPackageInstalls() } catch (_: Throwable) { false }
    }

    /** 跳到系统「安装未知应用」授权页（部分盒子没有这个页面，退回应用详情页） */
    fun openInstallSettings(ctx: Context) {
        try {
            val i = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES)
                .setData(Uri.parse("package:" + ctx.packageName))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(i)
            return
        } catch (_: Throwable) {}
        try {
            val i = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                .setData(Uri.parse("package:" + ctx.packageName))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(i)
        } catch (_: Throwable) {}
    }

    /** 唤起系统安装器（走 FileProvider，targetSdk 26 不允许裸 file://） */
    fun install(ctx: Context, expectedSha256: String = ""): Boolean {
        return try {
            val f = File(ctx.filesDir, "update.apk")
            if (!f.exists()) {
                Log.e(TAG, "安装包不存在，先下载")
                return false
            }
            if (!looksLikeApk(f)) {
                Log.e(TAG, "安装包已损坏（不是合法 APK），删除重下")
                f.delete()
                return false
            }
            // ★ Android 8+ 没有「安装未知应用」授权时，直接 startActivity 不会弹安装器
            if (needsInstallPermission(ctx)) {
                Log.w(TAG, "缺少安装未知应用权限，引导授权")
                openInstallSettings(ctx)
                return false
            }
            if (expectedSha256.isNotBlank() && !sha256Of(f).equals(expectedSha256.trim().lowercase(), ignoreCase = true)) {
                Log.e(TAG, "安装前 SHA-256 校验失败，拒绝安装")
                return false
            }
            val uri: Uri = androidx.core.content.FileProvider.getUriForFile(
                ctx, ctx.packageName + ".fileprovider", f)
            val i = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            ctx.startActivity(i)
            true
        } catch (e: Exception) {
            Log.e(TAG, "唤起安装器失败: ${e.message}")
            false
        }
    }
}
