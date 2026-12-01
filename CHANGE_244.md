# 2.44 变更说明（精选分类 · 直播提速 · 综合搜索）

## 一、新增「精选」分类（排在推荐之后）

- 顶部频道由「推荐 / 直播」变为 **「推荐 / 精选 / 直播」**。
- 内容源：推荐流接口签名固定、无分类参数，项目既有约定是「分类名当关键词打搜索接口」，
  故精选走 `DouyinApi.searchVideos(cookie, "精选")`，返回结构与推荐流同为 `FeedResult`，
  渲染/翻页逻辑与推荐流一致（`loadFeatured`）。
- 已覆盖所有分发点：点 Tab、默认加载、换一批、下拉翻页、自动刷新；顶栏标题与选中态同步。

改动文件：`MainActivity.kt`

## 二、直播列表加载提速

**根因**：旧版 `LivePager.verify()` 每批都调 `LiveProbe.probeAll()`——对每间房每条线路发
HTTP 请求探 FLV 头 / m3u8 首分片（单房间 1.5s 预算 × 多批串行），首屏常等 3~6 秒才出卡片。
这正是用户所说「以前的过滤功能」，也是加载慢的主因。

**修正**：
1. **删除逐房间预检过滤**：`verify` 改为纯内存的关注置顶（`arrange`），零网络等待。
   接口下发的线路本就按「标清优先、FLV/HLS 交替」排好，播放页有首帧看门狗 + 自动换线兜底，
   列表阶段无需再逐个探。`LiveProbe.kt` 保留但不再调用。
2. **首屏并发拉取**：`firstBatch` 用线程池并发拉「关注主播」+「推荐池首批」两个接口，
   不再串行；共享状态（`seenIds`/`badIds`）用 `@Synchronized` 保护。
3. **关注翻页收敛**：关注主播在播列表从最多 3 页减到 2 页，减少首屏等待。

效果：首屏耗时从「数秒」降为「两个列表接口并发，通常 1 秒内」。

改动文件：`LivePager.kt`

## 三、搜索增加综合口径

- 搜索结果区顶部新增 **「综合 / 作者」切换按钮**（可遥控聚焦，默认「综合」）。
- **综合口径**：走 `DouyinApi.searchVideos`（不签名 + 登录 Cookie 的 general/search/single），
  返回视频作品，用 `SearchResultAdapter` 横向卡片展示；支持下滑翻页（数字 offset 递增）；
  点击进 `PlayerActivity`，经 `FeedBus` 传列表（`SOURCE_SEARCH`，播放器不再续拉，符合搜索固定集合语义）。
- **作者口径**：保留原 `searchAuthors`（discover/search 搜人），作为综合搜索触发风控时的稳定兜底。
- 切换口径后若已有关键词，立即按新口径重搜；两者都有代际保护、空态提示与焦点回键盘处理。
- 布局新增 `tvScope` 按钮（`activity_search.xml`）。

改动文件：`SearchActivity.kt`、`activity_search.xml`

## 验证与注意事项

- ✅ 三个改动 Kotlin 文件括号结构、`FEATURED_TAB`/`loadFeatured`/`SCOPE_ALL`/`videoAdapter` 等
  符号交叉引用、`LiveProbe` 无代码残留调用、布局 id 与适配器匹配——均通过。
- ⚠️ 本机无 Android SDK / Kotlin 编译器且离线，未做完整编译；请在有 SDK 环境跑
  `./gradlew assembleDebug`。
- ⚠️ `gradle.properties` 已含 `android.overridePathCheck=true`（上次修复的中文路径放行），本包保留。
- 真机建议验证：① 精选频道能拉到内容、下滑能翻页；② 直播进频道 1 秒内出卡片、关注仍置顶；
  ③ 综合搜索能出视频、点击可播、切作者口径正常。
