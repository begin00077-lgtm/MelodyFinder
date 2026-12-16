# MelodyFinder

原生 Android 音乐应用：在线榜单 / 搜索 / 播放 / 歌词 / 下载 MP3 / 本地音乐管理。

从原版 Chaquopy + Python 实现（APK 61MB）整体重写为 Kotlin 原生，**APK 缩减到 4.4MB（体积减少 93%）**。

## 功能

- **在线歌曲**：QQ 音乐榜单（热歌/流行/飙升/新歌/欧美/日语/韩语）、网易云榜单，按歌名+歌手搜索
- **音源匹配**：B 站 DASH 音频（30280/30232/30216/FLAC）、网易云 320k 可选，按规范歌名自动匹配
- **歌词**：酷狗歌词，严格校验歌手与时长
- **MP3 下载**：MediaCodec 解 AAC → LAME 编码 192kbps/44.1kHz MP3，可写入任意 SAF 文件夹
- **本地音乐**：合并 MediaStore 与下载目录，支持多选删除
- **播放**：前台服务播放，可滑动歌词、按进度高亮居中

## 构建

全离线构建，**不使用 Gradle**。

```powershell
Set-Location .\melodyfinder
powershell -NoProfile -ExecutionPolicy Bypass -File .\build.ps1
```

流程：`aapt2 compile+link → kotlinc → d8 → 合并 dex → zipalign → apksigner`

依赖 jar 放在 `build\libs\`：okhttp、okio、coroutines、kotlin-stdlib、jump3r（纯 Java LAME）。

## 项目结构

```
AndroidManifest.xml          应用清单
build.ps1                    构建脚本
src/com/example/melodyfinder/
    MainActivity.kt          主界面（在线/本地/设置三 Tab）
    PlayerActivity.kt        播放页（歌词滚动）
    PlaybackService.kt       前台播放服务
    SongCatalog.kt           榜单与搜索
    MusicSource.kt           音源解析与匹配
    LyricsRepo.kt            歌词
    DownloadManager.kt       下载中心（进度/已下载状态）
    Mp3Encoder.kt            AAC → MP3
    AudioDuration.kt         纯 Java 的 MP3 时长解析
    LocalLibrary.kt          本地音乐扫描
res/                         布局、图标、资源
```

---

## 踩坑记录

### 播放条进度条：圆点必须与 SeekBar 彻底分离

这是整个项目耗时最久的一个 UI 问题，前后推翻重来十几次。

**需求**：进度条线条紧贴播放器上沿、背景全透明、圆点浮在播放器上层。

**核心约束**：`SeekBar` 的 `android:thumb` **永远绘制在控件自身边界内**。一旦为了让线条贴顶而把 SeekBar 压到 3~4dp 高，12dp 的圆点就必然被裁掉。

失败的尝试（全部记录，避免后人重踩）：

| 方案 | 结果 |
|---|---|
| 去掉 thumb，只留细线 | 没有圆点 |
| SeekBar 压到 3dp + `thumbOffset=0` | 圆点被裁成矩形 |
| 反射设置 `mThumbOffset` | 圆点卡死在左端不动 |
| 轨道画顶部 + 手动 `setBounds` 上移 thumb | 上半圆被削掉 |
| 外层 FrameLayout 设 `clipChildren=false` | 只对子 View 生效，圆点仍在 SeekBar 内被裁 |
| 圆点缩到 4dp 与线条同粗 | 能贴顶，但圆点几乎看不见 |

**最终方案：把圆点做成 FrameLayout 的最上层独立 View，坐标由代码计算。**

```xml
<FrameLayout android:id="@+id/miniBar"
    android:clipChildren="false"
    android:clipToPadding="false">

    <LinearLayout android:layout_height="64dp">...</LinearLayout>  <!-- 底层：歌名/按钮 -->

    <SeekBar android:id="@+id/miniProgress"
        android:layout_height="20dp"
        android:thumb="@null"              <!-- 关键：SeekBar 不再负责画圆点 -->
        android:background="@android:color/transparent"
        android:progressDrawable="@drawable/seekbar_mini_track" />

    <View android:id="@+id/miniProgressDot"
        android:layout_width="12dp"
        android:layout_height="12dp"
        android:layout_gravity="start|top"
        android:background="@drawable/seekbar_mini_thumb" />
</FrameLayout>
```

定位代码：

```kotlin
private fun syncProgressDot(progress0to1000: Int) {
    val w = miniProgress.width; if (w <= 0) { /* post 到下一帧重试 */ return }
    val dpi = resources.displayMetrics.density
    val dotW = miniProgressDot.width
    val dotH = miniProgressDot.height

    // 水平
    val padL = miniProgress.paddingLeft
    val p = progress0to1000.coerceIn(0, 1000) / 1000f
    val travel = w - padL - miniProgress.paddingRight - dotW
    miniProgressDot.translationX = padL + travel * p

    // 垂直：线条画在 SeekBar 顶部 3dp 内，中心在 1.5dp
    val lineCenterY = 1.5f * dpi
    miniProgressDot.translationY = lineCenterY - dotH / 2f
}
```

---

#### 三个必须记住的坑

**① 根布局也必须 `clipChildren="false"`**

`miniBar` 自己设了不管用 —— 真正裁剪圆点的是 `miniBar` 的父容器（根 `LinearLayout`）。圆点 `y` 为负数会溢出到 `miniBar` 上边界之外，被根布局裁成一条缝，现象是"圆点只剩中间一条"。

**② 定位必须用 `translationX/translationY`，不能直接赋 `x`/`y`**

赋给 View 的 `x`/`y` 如果算出负值（圆点 12dp、线条在 1.5dp 处时 `y = 1.5 - 6 = -4.5dp`），`FrameLayout.layout()` 会把它**钳回 0**，圆点于是贴在顶部而不是对齐线条。`translation` 是绘制阶段偏移，不受布局约束。

**③ 布局未测量完时 `width` 为 0，必须延迟重试**

`restoreFromService()` 在 Service 绑定时调用，那时 `miniProgress.width` 还是 0。直接 `return` 会让圆点停在默认位置，**直到播放开始后 ticker 再次调用才纠正**——表现就是"清后台重启后圆点位置不对，一播放又好了"。正确做法：

```kotlin
if (w <= 0) {
    if (!dotRetryScheduled) {
        dotRetryScheduled = true
        miniProgress.post { dotRetryScheduled = false; syncProgressDot(pendingDotProgress) }
    }
    return
}
```

**④ 恢复界面状态时要主动调用一次 `syncProgressDot`**

只恢复文字、不恢复进度和圆点，同样会出现"圆点停在最左端"。

### 其他坑

- **B 站 412 风控**：先调 `api.bilibili.com/x/frontend/finger/spi` 拿 buvid3/buvid4
- **B 站 CDN 403**：请求头要带全，尤其 `Sec-Fetch-Mode: navigate` 和 `Referer: https://www.bilibili.com/video/<bvid>`
- **B 站 `duration` 是字符串** `"5:21"`，`optLong` 得 0，必须专门解析
- **酷狗歌词**只认 `歌手-歌名` 顺序，还要校验歌手 + 时长差 ≤10s
- **MediaPlayer -38**：DASH 的 `.m4s` 分片不能直接播放，要先下载到本地
- **SAF 写完文件不触发媒体扫描**：MediaStore 查不到，需 `MediaScannerConnection.scanFile` 或直接列目录兜底
- **时长解析别用 `MediaMetadataRetriever`**：ColorOS 上读 SAF 的 mp3 返回 0，改用纯 Java 解析 MP3 帧头
- **ColorOS 对 `<Button>` 强制主题着色**，`style` 压不住，要换成 `<TextView>`/`<ImageView>`
- **`<TextView>` 当按钮必须加 `gravity="center"`**，否则文字贴左上角
- **多选类按钮不能用 `wrap_content`**，会被挤压换行，要定宽定高 + `maxLines=1`

## 应用图标

深色渐变底 + 绿色双八分音符，与应用主色 `#C8F03C` 一致，生成 mdpi~xxxhdpi 五套 + 圆形版本。

## License

MIT
