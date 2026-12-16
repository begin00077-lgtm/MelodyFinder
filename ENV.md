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

**最终方案：把圆点从 SeekBar 里彻底剥离，做成 FrameLayout 的最上层独立 View。**

```xml
<FrameLayout android:id="@+id/miniBar"
    android:clipChildren="false"
    android:clipToPadding="false"
    android:paddingTop="4dp">          <!-- 给圆点上半部分留空间 -->

    <LinearLayout 64dp>...</LinearLayout>   <!-- 底层：封面/歌名/按钮 -->

    <SeekBar android:id="@+id/miniProgress"
        android:layout_height="20dp"
        android:thumb="@null"                <!-- 关键：SeekBar 不再画圆点 -->
        android:background="@android:color/transparent"
        android:progressDrawable="@drawable/seekbar_mini_track" />

    <View android:id="@+id/miniProgressDot"
        android:layout_width="12dp"
        android:layout_height="12dp"
        android:layout_gravity="start|top"
        android:background="@drawable/seekbar_mini_thumb" />
</FrameLayout>
```

代码里按进度定位：

```kotlin
private fun syncProgressDot(progress0to1000: Int) {
    val w = miniProgress.width; if (w <= 0) return
    val dotW = miniProgressDot.width
    val p = progress0to1000.coerceIn(0, 1000) / 1000f
    val travel = (w - miniProgress.paddingLeft - miniProgress.paddingRight - dotW)
    miniProgressDot.x = miniProgress.paddingLeft + travel * p
    miniProgressDot.y = 1.5f * dpi - dotW / 2f   // 圆心对齐顶部 3dp 线条
}
```

**还有一个致命细节：根布局也必须 `clipChildren="false"`。**
`miniBar` 设了不管用 —— 真正裁剪圆点的是 `miniBar` 的父容器（根 `LinearLayout`）。圆点 `y` 为负数会溢出到 `miniBar` 上边界之外，被根布局裁成一条缝，看起来就像"圆点没了"。

`seekbar_mini_track.xml` 用 layer-list 把线条画在**控件顶部**：

```xml
<item android:id="@android:id/background" android:top="0dp" android:bottom="17dp">
    <solid android:color="#3A4048" />
<item android:id="@android:id/progress" android:top="0dp" android:bottom="17dp">
    <clip><solid android:color="#C8F03C" /></clip>
```

### 8.2 其他

- **PowerShell 里写 Kotlin/XML 不要用 `'''` 想表达多行字符串** —— PowerShell 没这个语法，会把 `'''` 原样写进文件，导致 Kotlin 语法错误、甚至把正常代码行误删。批量改文件请用 Python 或 `[IO.File]::WriteAllText`。
- `Add-Content` 写中文必须带 `-Encoding UTF8`，否则 936 代码页乱码。
