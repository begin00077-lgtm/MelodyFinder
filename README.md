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

这是整个项目耗时最久的一个 UI 问题。

**需求**：进度条线条紧贴播放器上沿，圆点浮在播放器上层，背景透明。

**关键约束**：`SeekBar` 的 `android:thumb` **永远绘制在控件自身边界内**。为了线条贴顶把 SeekBar 压到 3~4dp 高之后，12dp 的圆点必然被裁剪。

失败的尝试：

| 方案 | 结果 |
|---|---|
| 去掉 thumb，只留细线 | 没有圆点 |
| SeekBar 压到 3dp + `thumbOffset=0` | 圆点被裁成矩形 |
| 反射设置 `mThumbOffset` | 圆点卡死在左端不动 |
| 轨道画顶部 + 手动 `setBounds` 上移 thumb | 上半圆被削掉 |
| 外层 FrameLayout 设 `clipChildren=false` | 只对子 View 生效，圆点仍在 SeekBar 内被裁 |

**最终方案：把圆点做成 FrameLayout 的最上层独立 View。**

```xml
<FrameLayout android:id="@+id/miniBar"
    android:clipChildren="false"
    android:clipToPadding="false"
    android:paddingTop="4dp">              <!-- 给圆点上半部分留空间 -->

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

代码中按进度定位：

```kotlin
private fun syncProgressDot(progress0to1000: Int) {
    val w = miniProgress.width; if (w <= 0) return
    val dpi = resources.displayMetrics.density
    val dotW = miniProgressDot.width
    val p = progress0to1000.coerceIn(0, 1000) / 1000f
    val travel = w - miniProgress.paddingLeft - miniProgress.paddingRight - dotW
    miniProgressDot.x = miniProgress.paddingLeft + travel * p
    miniProgressDot.y = 1.5f * dpi - dotW / 2f   // 圆心对齐顶部 3dp 线条
}
```

线条用 layer-list 画在控件顶部，下方透明：

```xml
<item android:id="@android:id/background" android:top="0dp" android:bottom="17dp">
    <solid android:color="#3A4048" />
<item android:id="@android:id/progress" android:top="0dp" android:bottom="17dp">
    <clip><solid android:color="#C8F03C" /></clip>
```

**最容易忽略的一环：根布局也必须 `clipChildren="false"`。**

`miniBar` 自己设了不够 —— 真正裁剪圆点的是 `miniBar` 的父容器。圆点 `y` 为负数会溢出到 `miniBar` 上边界之外，被根 `LinearLayout` 裁成一条缝，现象就是"圆点只剩中间一条，看起来像没在最上层"。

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
