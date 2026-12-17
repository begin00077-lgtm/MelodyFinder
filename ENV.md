# MelodyFinder 开发环境

## 1. 项目根目录

```
F:\DeepSeekHarness\default-workspace\melodyfinder\
├── AndroidManifest.xml         # 应用清单（含图标、权限、Activity 注册）
├── build.ps1                   # 全离线构建脚本（无 Gradle）
├── src\com\example\melodyfinder\*.kt   # Kotlin 源码
├── res\
│   ├── layout\                 # 布局 XML
│   ├── drawable\               # shape / vector 图标
│   ├── mipmap-*\               # 应用图标（多密度）
│   └── values\                 # values.xml（颜色、字符串）
├── build\
│   ├── libs\                   # 依赖 jar（okhttp/okio/coroutines/jump3r 等）
│   ├── out\                    # 中间产物（aapt2/dex）
│   └── melodyfinder-2.0.apk    # 构建产物
├── keystore\melodyfinder.p12   # 签名文件
├── analysis\                   # 调试脚本、截图、诊断工具（不发布）
├── tmp\                        # 临时文件
└── JOURNAL.md                  # 每轮开发记录
```

## 2. 怎么构建 / 运行 / 打包

**全离线构建，不使用 Gradle。**

```powershell
Set-Location 'F:\DeepSeekHarness\default-workspace\melodyfinder'
& powershell -NoProfile -ExecutionPolicy Bypass -File '.\build.ps1'
```

构建流程：

```
aapt2 compile+link  ->  kotlinc（embeddable 2.0.21）  ->  d8  ->  合并 dex  ->  zipalign  ->  apksigner
```

产物：`build\melodyfinder-2.0.apk`

**只校验资源用（比跑完整构建快得多，排查 XML 语法错误必用）：**

```powershell
$root='F:\DeepSeekHarness\default-workspace'
& "$root\tools\build-tools\android-14\aapt2.exe" compile --dir '.\res' -o '.\build\out\res_test.zip'
# exit=0 才算 XML 合法
```

安装：

```powershell
$adb='F:\DeepSeekHarness\default-workspace\tools\platform-tools\adb.exe'
& $adb -s <设备> install -r build\melodyfinder-2.0.apk
```

**坑：** 写完布局或 Kotlin 后务必先跑 aapt2 / 完整构建验证再装机，否则只能看到"应用已停止运行"。

## 3. 工具链位置

| 工具 | 绝对路径 |
|---|---|
| adb | `F:\DeepSeekHarness\default-workspace\tools\platform-tools\adb.exe` |
| build-tools(aapt2/d8/zipalign/apksigner) | `F:\DeepSeekHarness\default-workspace\tools\build-tools\android-14\` |
| kotlinc | 见 `build.ps1` 内部的 embeddable 路径 |
| Python（生成图标、分析 MP3） | `C:\Users\10166\.dsh\dsh-runtimes\dsh-primary-runtime\dependencies\python\python.exe` |

依赖全部放在 `build\libs\`：okhttp、okio、coroutines、kotlin-stdlib、jump3r（纯 Java LAME）、annotations。

## 4. 凭据 / 签名 / 密钥

- 签名文件：`keystore\melodyfinder.p12`
- alias：`melodyfinder`
- 口令：见 `build.ps1`（原文不写入本文档）
- **包名不能改**：`com.example.melodyfinder`，改了会导致无法覆盖安装

## 5. 设备 / 服务器 / 外部依赖

- 设备通过无线 adb 连接，**IP 和端口每次连接都可能变化**，需要时问用户。
- **手机经常自动锁屏**，锁屏时 `screencap` 只会得到黑屏。测试前先确认解锁状态：
  ```powershell
  & $adb -s $dev shell "dumpsys window | grep mDreamingLockscreen"
  ```

## 6. 项目关键事实与历史包袱

- 当前版本：`versionCode 5 / versionName 2.0`，APK 约 4.4MB
- 原版是 Chaquopy + Python 实现（APK 61MB），已整体重写为 Kotlin 原生
- 包名保持 `com.example.melodyfinder`
- **`AndroidManifest.xml` 里原本缺 `android:icon`**，导致桌面一直显示系统默认图标；已补 `@mipmap/ic_launcher` 和 `@mipmap/ic_launcher_round`

## 7. 业务规则与容易搞错的点

1. **B站 412 风控**：必须先调 `api.bilibili.com/x/frontend/finger/spi` 拿 buvid3/buvid4。
2. **B站 CDN 403**：请求头要带全 `User-Agent`(Windows Chrome)、`Accept`、`Accept-Language`、**`Sec-Fetch-Mode: navigate`**、`Referer: https://www.bilibili.com/video/<bvid>`。
3. **B站 `duration` 是字符串 `"5:21"`**，`optLong` 会得 0，必须用 `parseBiliDuration()`。
4. **酷狗歌词关键词只认 `歌手-歌名` 顺序**，并且要校验歌手 + 时长差 ≤10 秒。
5. **MediaPlayer -38**：DASH 的 `.m4s` 分片不能直接播放，必须先下载到本地。
6. **SAF 写完文件不会触发媒体扫描**：`MediaStore` 查不到，必须主动 `MediaScannerConnection.scanFile`，或者直接列 SAF 目录兜底（本项目用后者）。
7. **时长解析不要用 `MediaMetadataRetriever`**：在 ColorOS 上读 SAF 的 mp3 返回 0。本项目的 `AudioDuration.kt` 用纯 Java 解析 MP3 帧头 + CBR 计算，已验证与逐帧解析结果一致（291.7s）。
8. **ColorOS 对 `<Button>` 强制主题着色**，`style` 压不住，需换成 `<TextView>`/`<ImageView>`。
9. **`<TextView>` 当按钮用时必须加 `android:gravity="center"`**，否则文字贴左上角。
10. **多选按钮用 `wrap_content` 会被挤压换行**，要用定宽定高 + `maxLines=1`。

## 8. 已知限制 / 别浪费时间重试

### 8.1 播放条进度条圆点（重点，已解决）

**SeekBar 的 `android:thumb` 永远画在控件自身边界内**。一旦为了让线条贴顶而把 SeekBar 压到 3~4dp 高，12dp 的圆点就必然被裁掉。以下方案全部试过并失败：

| 尝试 | 结果 |
|---|---|
| 去掉 thumb，只留细线 | 没有圆点 |
| SeekBar 压到 3dp + `thumbOffset=0` | 圆点被裁成矩形 |
| 反射设 `mThumbOffset` | 圆点卡死在左端不动 |
| 轨道画顶部 + 手动 `setBounds` 上移 thumb | 上半圆被削掉 |
| 外层 FrameLayout 设 `clipChildren=false` | 只对子 View 生效，圆点仍在 SeekBar 内被裁 |
| 圆点缩到 4dp 与线条同粗 | 能贴顶，但圆点几乎看不见 |

**最终方案：圆点脱离 SeekBar，做成 FrameLayout 最上层的独立 View。**

```xml
<FrameLayout android:id="@+id/miniBar"
    android:clipChildren="false"
    android:clipToPadding="false">

    <LinearLayout android:layout_height="64dp">...</LinearLayout>

    <SeekBar android:id="@+id/miniProgress"
        android:layout_height="20dp"
        android:thumb="@null"
        android:background="@android:color/transparent"
        android:progressDrawable="@drawable/seekbar_mini_track" />

    <View android:id="@+id/miniProgressDot"
        android:layout_width="12dp" android:layout_height="12dp"
        android:layout_gravity="start|top"
        android:background="@drawable/seekbar_mini_thumb" />
</FrameLayout>
```

线条 drawable（`seekbar_mini_track.xml`）把线压在 SeekBar 的顶部 3dp：

```xml
<item android:id="@android:id/background" android:top="0dp" android:bottom="17dp">
    <solid android:color="#3A4048" />
<item android:id="@android:id/progress" android:top="0dp" android:bottom="17dp">
    <clip><solid android:color="#C8F03C" /></clip>
```

#### 四个必踩的坑（都实际踩过）

**① 根布局也必须 `clipChildren="false"`**

`miniBar` 设了不管用 —— 真正裁剪圆点的是 `miniBar` 的**父容器**。圆点 `y` 为负会溢出 `miniBar` 上边界，被根 `LinearLayout` 裁成一条缝，现象是"圆点只剩中间一条"。

**② 只能用 `translationX/translationY`，不能赋 `x`/`y`**

圆点 12dp、线条在 1.5dp 时，`y = 1.5 - 6 = -4.5dp`。负值会被 `FrameLayout.layout()` **钳回 0**，圆点就贴在顶部而不是对齐线条。`translation` 是绘制偏移，不受布局约束。

**③ `width == 0` 时必须延迟重试**

`restoreFromService()` 在 Service 绑定时调用，此时 `miniProgress.width` 还是 0。直接 `return` 会让圆点停在默认位置，**直到播放开始 ticker 再调用才纠正** —— 表现为"清后台重启后圆点位置不对，一播放又好了"。

```kotlin
if (w <= 0) {
    if (!dotRetryScheduled) {
        dotRetryScheduled = true
        miniProgress.post { dotRetryScheduled = false; syncProgressDot(pendingDotProgress) }
    }
    return
}
```

**④ 恢复播放状态时必须主动调一次 `syncProgressDot`**

只恢复文字、不恢复进度和圆点，同样会停在最左端。

#### 完整定位代码

```kotlin
private fun syncProgressDot(progress0to1000: Int) {
    if (!this::miniProgressDot.isInitialized) return
    pendingDotProgress = progress0to1000
    val w = miniProgress.width
    if (w <= 0) { /* 见坑③ */ return }

    val dpi = resources.displayMetrics.density
    val dotW = miniProgressDot.width
    val dotH = miniProgressDot.height

    val padL = miniProgress.paddingLeft
    val p = progress0to1000.coerceIn(0, 1000) / 1000f
    val travel = (w - padL - miniProgress.paddingRight - dotW).coerceAtLeast(0)
    miniProgressDot.translationX = padL + travel * p

    val lineCenterY = 1.5f * dpi          // 线条在 SeekBar 顶部 3dp 内
    miniProgressDot.translationY = lineCenterY - dotH / 2f
}
```

### 8.2 其他

- **PowerShell 里写 Kotlin/XML 不要用 `'''` 想表达多行字符串** —— PowerShell 没这个语法，会把 `'''` 原样写进文件，导致 Kotlin 语法错误、甚至把正常代码行误删。批量改文件请用 Python 或 `[IO.File]::WriteAllText`。
- **Clickable 的子 View 会吞掉父容器的点击事件**：列表项里的图标 `tvDlLabel` 设了 `clickable="true"`，导致外层 `btnDownload` 的 `setOnClickListener` 永远不触发（表现为"下载/删除点不了"）。子 View 应该 `clickable="false"`。
- **清后台重启后 Service 已被杀死**，`service` 为 null，任何 `service?.toggle()` 都静默失败。按钮逻辑必须有兜底：用持久化的 `currentSong` 重新 `playSong()`。
- **只恢复 UI 文字不够**，播放状态恢复要同时还原：歌名、歌手、播放状态、进度、圆点位置，并把恢复出的歌设成 `currentSong`（否则按钮拿不到可播的歌）。
- **`usesCleartextTraffic="false"` 会阻断所有 HTTP 接口**：网易云歌词接口是 `http://m701.music.126.net`，
  直接抛 `UnknownServiceException: CLEARTEXT communication not permitted`。
  需要 `res/xml/network_security_config.xml` 只对音乐域名放开：
  ```xml
  <domain-config cleartextTrafficPermitted="true">
      <domain includeSubdomains="true">music.126.net</domain>
  </domain-config>
  ```
- **前台服务的通知不能用 `NotificationManager.cancel()` 取消**，必须 `stopForeground(true)`；
  且 `onStartCommand` 里的 `startForeground` 会把刚停掉的状态恢复，需要判断 `appVisible`
- **`MediaPlayer.currentPosition` 比实际出声超前 100~300ms**，用系统时钟外推并减去延迟后更准
- **`shared_prefs` 用 `run-as` 读不到**（发布版非 debuggable），验证状态只能靠日志
- **歌曲缓存原来每播一首就清空整个目录**（`listFiles().forEach { deleteRecursively() }`），等于没缓存
- **列表项里的图标设了 `clickable="true"` 会吞掉父容器点击事件**，导致外层监听不触发
- **`<TextView>` 当按钮必须 `gravity="center"`**，否则文字贴左上
- **多选按钮用 `wrap_content` 会被挤压换行**，要定宽定高 + `maxLines=1`
- **Python 脚本改完代码要确认输出**：有几次脚本写好了但没执行，导致"改了却没生效"
- `Add-Content` 写中文必须带 `-Encoding UTF8`，否则 936 代码页乱码。
