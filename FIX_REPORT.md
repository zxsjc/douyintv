# Dtv 2.42 工程审查与修复报告

本次审查聚焦最近改动（直播模块、文本兼容层、版本清单生成）。共定位并修复 **8 处真实 bug**，均在源码中留有 `★` 注释说明原因。

> 说明：本机无 Android SDK / Kotlin 编译器且处于离线环境，**无法执行完整 gradle 编译**。已通过的验证：Kotlin 括号结构检查、TextCompat 逻辑用例（11/11 通过）、version.json JSON 合法性。建议在有 SDK 的环境跑一次 `./gradlew assembleDebug` 做最终确认。

---

## 严重

### 1. 直播网格被整个清空（自引用别名）
- **位置**：`MainActivity.syncLiveRoomsFromPager()`
- **原因**：`adapter.items` 与 `items` 是同一个 `ArrayList` 实例。`adapter.replaceAll(items)` 内部先 `items.clear()`，再 `accept(newItems=items, ...)`——此时 newItems 已被清空，遍历结果为空，整个网格变 0 条。
- **修复**：传入快照副本 `adapter.replaceAll(ArrayList(items))`。同源问题共修 3 处：撤掉判死房间、reset 直播列表、以及同步续拉房间时的**重复添加**（`items.addAll(extra)` + `adapter.append(extra)` 会让同一批房间进两次，已去掉多余的 addAll）。

### 2. 语音房提示不可达 → 一片纯黑无提示
- **位置**：`LivePlayActivity.onPlaybackStateChanged()` + `blackWatch`
- **原因**：语音房无视频轨，永远不会触发 `onRenderedFirstFrame`，因此 `blackWatch`（唯一含语音房提示的地方）根本不启动；而 `STATE_READY` 的 1.2 秒回调会 `hideCover()` 并把状态文字设为 `GONE`，净效果就是"黑着、没有任何提示"——正是 2.42 第⑪条声称修掉的现象。
- **修复**：在 `STATE_READY` 时直接判定 `videoFormat == null && isPlaying` → 显示"只有声音，没有画面"并保留状态文字；仅视频房才走 1.2 秒撤罩逻辑。

---

## 中等

### 3. `loadingMore` 永久卡死 + 续拉覆盖手动切台（两处异步竞态）
- **位置**：`LivePlayActivity.giveUpCurrent()` / `loadMoreRooms()`
- **原因**：判死时用 `removeCallbacksAndMessages(null)`「核弹」清掉所有回调，把在途的 `loadMoreRooms` 回调一并删除 → `loadingMore` 永远停在 `true`，再也无法续拉；另外续拉回调无条件 `index = from`，会把用户期间按 ↑ 的手动切换覆盖回去。
- **修复**：
  - onFail 的换线回调**具名化**为 `urlSwitchRunnable`，判死时只精确移除它，不再用核弹；
  - 引入**房间代际 `roomGen`**（每次 `playRoom()` +1），续拉回调与 1.2 秒提示回调发起时记录代际，执行时若已变则丢弃；
  - `loadingMore` 在回调开头无条件释放，杜绝锁残留。

### 4. 旧房间提示覆盖新房间
- **位置**：`LivePlayActivity.onPlaybackStateChanged()` 的 1.2 秒回调
- **原因**：手动按 ↑↓ 切房只移除 `connectWatch`，不取消这个回调；旧回调执行时把新房间的状态文字与黑罩清掉。
- **修复**：回调增加 `roomDead || gen != roomGen` 校验，过期即丢弃。

### 5. 文本兼容层大量符号过滤失效
- **位置**：`TextCompat.renderable()`
- **原因**：第 70 行 `if (cp <= 0x2FFF) return true` 无条件提前放行，使 `0x2600..0x27BF`（天气/星座/装饰符）与 `0x200D`（ZWJ）的屏蔽规则成为死代码，☀♈ 等符号在 Android 4.2 上画成豆腐块。
- **修复**：重排判断顺序——不可显示段与白名单优先于基础平面放行。已用 11 个用例验证（★♥✓保留、☀♈/ZWJ/emoji折叠、汉字/ASCII保留）。

### 6. version.json 第 11 条带多余圈号
- **位置**：`app/build.gradle` 的 `writeVersionJson` 任务 + 已生成的 `version.json`
- **原因**：正则 `^[\u2460-\u2469]` 上界是 ⑩（U+2469），漏掉 ⑪（U+246A），导致输出 "11. ⑪ 修掉…"。
- **修复**：上界扩到 `\u2473`（覆盖 ①–⑳），并同步修正当前 `version.json` 产物。

---

## 复核后判定为非 bug（未改动）
- 构建日志中的大量 deprecation 警告（DialogFragment / getColor 等）：仅警告，不影响功能。
- `onDestroy()` 中的 `removeCallbacksAndMessages(null)`：Activity 销毁时清理全部回调，正确。
- 资源 ID、Manifest、file_paths.xml、签名与 multidex 配置：未发现当前生效的缺陷。
