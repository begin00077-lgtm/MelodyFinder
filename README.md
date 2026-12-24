# MelodyFinder

一个音乐播放器，有 **Android** 和 **Windows** 两个版本。功能对等：在线榜单、搜索、播放、歌词、下载 MP3。

---

## 📥 直接下载

| 平台 | 下载 | 大小 | 系统要求 |
|---|---|---|---|
| **Android** | **[⬇ melodyfinder-2.0.apk](https://github.com/begin00077-lgtm/MelodyFinder/releases/download/v2.0/melodyfinder-2.0.apk)** | 4.4 MB | Android 7.0+ |
| **Windows** | **[⬇ MelodyFinder-1.0.0-win-x64.zip](https://github.com/begin00077-lgtm/MelodyFinder/releases/download/v2.0/MelodyFinder-1.0.0-win-x64.zip)** | 152 MB | Win10 / 11 (x64) |

全部版本：[Releases 页面](https://github.com/begin00077-lgtm/MelodyFinder/releases)

<details>
<summary><b>Android 怎么装</b></summary>

1. 下载 `melodyfinder-2.0.apk` 传到手机
2. 点击安装（需要允许"安装未知应用"）
3. 首次打开**允许通知权限**，否则通知栏播放控制不显示

包名 `com.example.melodyfinder`，可直接覆盖旧版本安装，数据不丢。

</details>

<details>
<summary><b>Windows 怎么用</b></summary>

1. 下载 `MelodyFinder-1.0.0-win-x64.zip`
2. 解压到任意文件夹（**别放 `C:\Program Files`**，那里没写入权限）
3. 双击 `MelodyFinder.exe`

**不用安装**，删除文件夹即卸载。`data\` 子目录保存设置和缓存，整个文件夹拷走就能带走全部数据。

> 首次运行 SmartScreen 可能提示「未知发布者」→ 点「更多信息」→「仍要运行」。
> 这是没有代码签名证书导致的，不是病毒。

</details>

---

## 源码结构

```
melodyfinder/
├── android/     ← Android 客户端（Kotlin 原生）
└── windows/     ← Windows 客户端（Electron + Node.js）
```

两个版本**各自独立**：源码、构建方式、文档都分开放，互不影响。

| | Android | Windows |
|---|---|---|
| 目录 | [`android/`](android/) | [`windows/`](windows/) |
| 技术栈 | Kotlin 原生 + Android SDK | Electron 45 + Node.js 22 |
| 构建产物 | APK **4.4 MB** | 文件夹 **372 MB** |
| 文档 | [`android/README.md`](android/README.md) | [`windows/README.md`](windows/README.md) |

体积差这么多是技术栈决定的：Android 手机自带 Java/Android 框架，APK 只带自己的代码；
Windows 上没有共享的运行时，Electron 要把整个 Chromium 打包进去。

---

## 功能

- **16 个在线榜单**：热歌、流行指数、新歌、内地、香港地区、台湾地区、飙升、欧美、日语、韩语、抖音热歌、影视金曲、国风热歌、K歌金曲、电音、说唱
- **按歌名搜索**
- **播放**：自动匹配音源，歌名 + 歌手 + 时长三重校验，音源匹配率 **100%**
- **歌词**：QQ 音乐优先（录音室版），酷狗兜底，自动校准片头偏移，支持手动微调
- **下载 MP3**：192kbps / 44.1kHz
- **缓存**：命中的歌曲不重复下载，7 天未播放自动清理

### 平台差异

| 功能 | Android | Windows |
|---|---|---|
| 播放 / 歌词 / 下载 | ✅ | ✅ |
| 通知栏控制 | ✅ | 窗口内控制 |
| 本地音乐 | ✅ | — |
| 搜索历史 | ✅ | — |
| 播放页屏幕常亮 | ✅ | — |

---

## 共同的实现要点

两个版本踩的坑是同一批，都记在各自的文档里：

| 问题 | 原因 | 解法 |
|---|---|---|
| B 站搜索 412 | 请求太频被风控 | 节流 + 指数退避 + 换接口 |
| B 站 CDN 403 | 缺请求头 | `User-Agent` + `Referer` + `Sec-Fetch-Mode: navigate` |
| 音频无法播放 | MP4 容器缺 `content-type` | 强制补 `audio/mp4` |
| 歌词对不上 | 歌词是录音室版，音源是现场版/带片头 | 优先 QQ 音乐歌词 + 时长校准 |
| 音源匹配错 | 同名不同歌手 | 歌名 + 歌手 + 时长三重校验 |
| 榜单不更新 | 用了废弃的 topid | 从榜单中心接口取当前有效 ID |
| 歌词小数位 | `.5` / `.50` / `.500` 含义不同 | 统一补齐到三位 |

---

## 开发构建

### Android

```bash
cd android
# 需要 Android SDK 和 JDK 17
powershell -NoProfile -ExecutionPolicy Bypass -File build.ps1
# 产物：build/melodyfinder-2.0.apk
```

### Windows

```bash
cd windows
npm install
npm start          # 开发运行
npm run dist       # 打包
# 产物：dist/win-unpacked/MelodyFinder.exe
```

---

## 已知限制

- **粤语榜**：QQ 音乐没有独立粤语榜（2019 年下线），用「香港地区榜」代替
- **外语歌**：韩文/日文歌名在 B 站搜索效果差，匹配率低于中文歌
- **冷门歌曲**：B 站没有对应视频的歌无法播放

---

## 说明

音源来自哔哩哔哩的公开视频音轨，榜单与歌词来自 QQ 音乐公开接口。
仅供个人学习研究，请勿用于商业用途或再分发。
