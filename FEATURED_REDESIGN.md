# 精选频道对标网页版改造说明

## 目标
让 TV 端「精选」真正对标抖音网页版 `douyin.com/jingxuan`，而不只是拿「精选」当关键词搜普通短视频。

## 网页版实测（浏览器抓取真实接口）
用无头浏览器渲染 `douyin.com/jingxuan` 并抓包，确认网页版精选是**独立的横屏中长视频流**：

| 项 | 网页版真实实现 |
|---|---|
| 列表接口 | `GET /aweme/v2/web/module/feed/`，`module_id=3003101`，`tag_id` 区分分类 |
| 公开课 | 独立接口 `GET /aweme/v1/web/douyin/select/tab/course/catagory/video/`，`offset` 分页 |
| 分类 | 17 个：全部/公开课/游戏/二次元/音乐/影视/美食/知识/小剧场/生活vlog/体育/旅行/亲子/动物/三农/汽车/美妆穿搭 |
| 内容形态 | 横屏封面、10~40 分钟中长视频，卡片显示标题+作者+时长+播放量 |
| 签名 | `a_bogus`；实测干净请求 + 登录 Cookie 也可放行 |

## 本次改动

### 1. 新增精选专用接口（DouyinApi.kt）
- `fetchFeatured(cookie, tagId, page)`：走 `module/feed`，公开课自动转发课程接口。
- 两路兜底：先试无签名干净请求，失败再用工程已有的 `ABogus` 签名重试（兼容两种风控策略）。
- `featuredCategories`：17 个分类 → tag_id 映射（全部来自抓包，已校验一致）。
- `parseFeaturedBody` / `courseOnce`：复用 `parseItem` 解析 aweme 结构。
- `VideoItem` 新增 `playCount` 字段，`parseItem` 解析 `statistics.play_count`。

### 2. 二级分类切换条（MainActivity.kt + activity_main.xml）
- 顶部频道栏下方新增横向二级分类条，**仅精选频道显示**。
- 17 个分类 chip，可点击切换、可遥控聚焦（左右循环、↓进网格、↑回频道栏）。
- 焦点拓扑：频道Tab↓ → 二级分类条 → 网格；网格↑ → 二级分类条当前项。

### 3. 卡片显示播放量（VideoGridAdapter.kt）
- meta 行优先显示播放量（`▶ x.x万`），接口没给则回退显示点赞数。
- 时长角标、竖屏角标沿用既有实现（中长视频时长完整显示）。

## 验证情况
- ✅ 17 个分类 tag_id 与抓包逐项一致
- ✅ 三个改动 Kotlin 文件括号结构完整
- ✅ 新符号交叉引用一致；旧的关键词搜索式精选调用已清除
- ✅ 二级分类条布局 id 与代码 findViewById 匹配
- ⚠️ 本机无 Android SDK / Kotlin 编译器且离线，**未做完整编译**；请跑 `./gradlew assembleDebug` 确认

## 真机待办
1. 进入「精选」：确认首屏出横屏中长视频、有分类条、卡片显示时长和播放量。
2. 逐个点分类：确认每个分类都能出对应内容（尤其「公开课」走的是独立接口）。
3. 下滑翻页：确认能续拉、到底提示正常。
4. 遥控器：频道Tab↓进分类条、分类条↓进网格、网格↑回分类条。
5. 若某分类返回空：看 logcat 里 `精选 status_code` / `课程精选 status_code`，多为 Cookie 过期或无签名被拒（代码已自动重试带签名）。

## 改动文件
- `DouyinApi.kt`（精选接口、分类映射、播放量字段）
- `MainActivity.kt`（分类条构建/切换、loadFeatured 改造、焦点接线）
- `activity_main.xml`（二级分类条布局）
- `VideoGridAdapter.kt`（播放量显示）
