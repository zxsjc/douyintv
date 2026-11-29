# 2.45 改动说明（工程审查 + 修改交付）

> 本轮三件事：① 精选模块整体下线；② 新增锁屏后台播放；③ 修复审查发现的错误。
> 版本号 2.42 → 2.45（versionCode 142 → 145）。

## 一、删除「精选」分类模块（官方接口不通，按需求整条删除）

**结论依据（工程内多轮真机抓包已有实锤）：**
- 官方精选流 `POST /aweme/v2/web/module/feed/` 恒被网关拦截，返回伪装 404 纯文本
  `Unsupported path(Janus)`（非 JSON）；
- 综合搜索接口恒 `verify_check`（带签名更严、不带签名也被拦）；
- WebView 拦截桥（FeaturedBridge）依赖同一被风控的精选页，无法稳定出流；
- 此前所有「精选」内容实际全部来自降级链路（推荐流 + 本地关键词过滤），名不副实。

**删除清单：**
| 文件 | 删除内容 |
|---|---|
| `FeaturedBridge.kt` | 整个文件（隐藏 WebView 抓流桥） |
| `DouyinApi.kt` | `fetchFeatured` / `featuredFromFeed` / `featuredViaAuthors` / `fetchCourse` / `courseOnce` / `featuredCategories` / `FeaturedCategory` / `lastFeaturedFallback` / `featuredSeen` / `COURSE_FEED_URL`（约 250 行） |
| `MainActivity.kt` | 精选频道 Tab、二级分类条（subTab*）、`loadFeatured`、`markFeaturedCatSelected`、`featuredCatIndex` / `featuredPage`、`FeaturedBridge.init/release` 及全部焦点/翻页分支 |
| `activity_main.xml` | `subTabScroll` / `subTabContainer` 区块 |

保留：`VideoItem.playCount` 字段（通用播放量，网格卡片仍在用）。频道现为「推荐 / 直播」。

## 二、新增「锁屏后台播放」

- **行为**：播放页 / 直播页在锁屏（电源键）或切后台时视频继续播——只解绑视频层，
  声音照常；回前台重新绑定 Surface，画面恢复、播放不中断、不重播。
  按「返回」退出播放页仍然是正常停止（不受影响）。
- **开关**：设置页新增「锁屏后台播放」（默认开，点击切换，`Prefs.bg_play`）。
- **实现要点**：
  1. `VideoEngine` 新增 `detachSurface() / attachSurface(h)`；IJK / 系统 MediaPlayer
     实现 `setDisplay(null / holder)`；Exo 用 `setVideoSurfaceHolder` 自管 Surface，无需处理。
  2. `PlayerActivity.surfaceDestroyed`：开关开 + 已起播 → 不 release 引擎，仅解绑
     （旧逻辑直接 release，音频一起断）；`surfaceCreated` → 重新绑定不重播。
  3. `PlayerActivity.onPause`：开关开 + 非退出 → 不暂停；旧逻辑一律暂停。
     `LivePlayActivity` 同样处理（`playWhenReady` 保持 true）。
  4. `PlayService` 增加 `PARTIAL_WAKE_LOCK`：前台服务只保进程不死、不保 CPU，
     老盒子息屏几秒后 CPU 深睡会导致解码停摆、声音断——必须持锁；服务销毁时释放。
     直播页 onCreate 也拉起 PlayService，onDestroy 停掉。
- Manifest 已有 `WAKE_LOCK` 权限，无需改动。

## 三、修复审查发现的问题

1. `Prefs.inSet`：`if (!f.exists()) false` 是表达式语句而非 return（点赞文件不存在时
   依赖异常兜底才返回 false），改为显式 `return false`。
2. `PlayerActivity.togglePlayPause`：删除未使用的局部变量 `status`。
3. `MainActivity` 返回键占位恢复分支：非空 `lateinit` 上的多余安全调用
   `layoutManager?.` 改为直接调用。
4. `DouyinApi` 清理精选残留注释 2 处。

## 四、验证与遗留说明

- 全部 16 个核心 Kotlin 文件括号/圆括号平衡校验通过；`featured|jingxuan|subTab|FeaturedBridge`
  全工程代码引用已清零（仅保留 CHANGELOG 中的历史记录文字）。
- 沙箱内无 Android SDK（工程 `local.properties` 指向本机 `C:\AndroidSDK`），未做编译级验证，
  请在本机 Android Studio / 编译.bat 出包确认；本机构建后 `writeVersionJson` 会按
  CHANGELOG「## 2.45」小节自动生成新的 `version.json`。
- 根目录的 `FEATURED_FIX.md` / `FEATURED_REDESIGN.md` 为历史研究笔记，未删，可自行清理。
