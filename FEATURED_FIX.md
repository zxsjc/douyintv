# 精选 / 搜索 修复说明（第四版 · 官方精选流）

## 一、全面分析：网页版「精选」接口到底能不能用

结论：**能用，而且我实测拿到了真数据**。之前一直失败，不是接口或账号的问题，是**请求方式**的问题。

### 实测证据（沙箱有头 Chrome，免登录）

打开 `https://www.douyin.com/jingxuan`，页面自己发出的请求：

```
GET /aweme/v2/web/module/feed/?...module_id=3003101&count=20
→ status_code=0, aweme_list=20 条（封面 / 时长 / 话题 / 点赞字段齐全）
```

### 为什么 OkHttp 直连永远失败

这个接口强制校验**三件套签名**：

| 签名 | 说明 |
|---|---|
| `a_bogus` | bdms / JSVMP 混淆，SM3 + RC4 + 自定义 base64 |
| `timestamp` | 时间戳 |
| `x-secsdk-web-signature` | secsdk 生成 |

而且**签名密钥与浏览器会话（cookie / uifid）绑定**。用 OkHttp 自造签名过不了网关，网关回一个伪装的 404 纯文本 `Unsupported path(Janus)` —— 这正是最早那个 `Value Unsupported ... cannot be converted to JSONObject` 异常的来源。我实测过：补齐全套浏览器请求头、塞游客 cookie，依然是 `Unsupported path(Janus)`，说明补 header 无解。

关键旁证：onefeed、dsh-douyinxiaoqi 这两个 2026 年项目，以及 douyin.wtf 自建服务，**没有一个用纯 HTTP 硬刚**——全部是"让真实浏览器内核自己发请求，只拦截响应"，或维护一整套每周跟版的 Python 签名逆向。

### 为什么工程里之前那次 WebView 也失败了

`DouyinApi.kt` 注释记录的 WebView 失败，是针对**搜索接口**（`general/search/single` 的验证码中间页），跟精选 feed 完全无关，不能据此推断精选也不行。

## 二、本次方案：内嵌 WebView 拦截官方精选流

新增 `FeaturedBridge.kt`，用隐藏 WebView 复现已验证的机制：

1. **预热**：`MainActivity.onCreate` 里 `FeaturedBridge.init(this)`，提前加载精选页、拦截首批 `module/feed`，用户切到「精选」时数据通常已就绪。
2. **拦截**：注入幂等 JS hook（`evaluateJavascript`，不受页面 CSP 限制），同时 hook `XMLHttpRequest` 和 `fetch`，把含 `/aweme/v2/web/module/feed/` 的响应体通过 `@JavascriptInterface` 回传原生。
3. **解析**：`DouyinApi.fetchFeatured` 拿到官方 JSON → 复用 `parseFeed`/`parseItem` 转成 `VideoItem` → 按分类关键词本地过滤（网页版本身也是首屏数据本地筛选，不发分类请求）。
4. **下滑**：`loadMore()` 执行滚动 JS 触发下一批，按 `awemeId` 跨页去重。
5. **兜底**：官方流拿不到（WebView 被风控 / 初始化失败 / 超时）→ 自动降级到原来的「推荐流 + 本地分类过滤」，保证绝不空页。

### 为什么这样能绕过签名

WebView 是真实的 Chromium 内核，页面自己的 JS 会正常执行 JSVMP 算出 `a_bogus`、生成 secsdk 签名、维持会话 cookie —— 请求在浏览器内部发出，签名是"真的"。原生只做旁观拦截，不碰签名。这是目前唯一稳定、且不用每周跟版逆向的路子。

### 已验证

用与 `buildHookJs()` **完全一致**的 hook 代码在有头 Chrome 实测：拦截到 3 批响应，`status_code=0`、`aweme_list=10/20/20`、封面齐全。核心拦截逻辑无误。

## 三、诚实说明风险

- WebView 是真机 Chromium，抖音可能检测到 WebView 指纹并降级（这是真机才知道的事）。已经做了兜底：一旦官方流拿不到，自动退回推荐流，用户看到的仍是「（相关推荐）」，不会报错或空页。
- 精选页首批加载 6~15 秒不等。已在 onCreate 预热，正常切 tab 无需等待。

## 四、搜索

综合视频搜索 `general/search/single` 在本环境恒 `verify_check`，无法修复。按你的要求，搜索页默认口径为「作者」（人名搜索），走唯一稳定的 `discover/search`；仍可在页面手动切「综合」。

## 验证方法

`./gradlew assembleDebug` 后安装：
- 精选「全部」及非公开课分类：标题**不带**「（相关推荐）」= 官方精选流命中；带「（相关推荐）」= 走了兜底推荐流。
- 公开课：仍走 course 接口。
- 搜索默认人名搜索。
