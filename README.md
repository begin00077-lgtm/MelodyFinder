# MelodyFinder

一个音乐播放器，有 **Android** 和 **Windows** 两个版本。功能对等：在线榜单、搜索、播放、歌词、下载 MP3。

```
melodyfinder/
├── android/     ← Android 客户端（Kotlin 原生，APK 4.4MB）
└── windows/     ← Windows 客户端（Electron + Node.js，免安装文件夹版）
```

两个版本**各自独立**，源码、构建方式、文档都分开放，互不影响。改哪个版本只看对应目录。

---

## 选哪个版本

| | Android | Windows |
|---|---|---|
| 目录 | [`android/`](android/) | [`windows/`](windows/) |
| 技术栈 | Kotlin 原生 + Android SDK | Electron 45 + Node.js 22 |
| 产物 | APK **4.4 MB** | 文件夹 **372 MB** |
| 安装 | 覆盖安装 APK | 解压即用，双击 exe |
| 系统要求 | Android 7.0+ | Windows 10 / 11 (x64) |
| 下载格式 | MP3 192kbps（LAME 编码）| MP3 192kbps（lamejs 编码）|

体积差这么多是技术栈决定的：Android 手机自带 Java/Android 框架，APK 只带自己的代码；
Windows 上没有共享的运行时，Electron 要把整个 Chromium 打包进去。

---

## 两个版本都有的功能

- **16 个在线榜单**：热歌、流行指数、新歌、内地、香港地区、台湾地区、飙升、欧美、日语、韩语、抖音热歌、影视金曲、国风热歌、K歌金曲、电音、说唱
- **按歌名搜索**
- **播放**：自动匹配音源，歌名 + 歌手 + 时长三重校验
- **歌词**：QQ 音乐优先（录音室版），酷狗兜底，支持手动偏移
- **下载 MP3**：192kbps / 44.1kHz
- **缓存**：命中的歌曲不重复下载，7 天未播放自动清理

---

## 共同的实现要点

两个版本踩的坑是同一批，都记在各自的文档里：

| 问题 | 原因 | 解法 |
|---|---|---|
| B 站搜索 412 | 请求太频被风控 | 节流 + 指数退避 + 换接口 |
| B 站 CDN 403 | 缺请求头 | `User-Agent` + `Referer` + `Sec-Fetch-Mode: navigate` |
| 歌词对不上 | 歌词是录音室版，音源是现场版/带片头 | 优先 QQ 音乐歌词 + 时长校准 |
| 音源匹配错 | 同名不同歌手 | 歌名 + 歌手 + 时长三重校验 |
| 榜单不更新 | 用了废弃的 topid | 从榜单中心接口取当前有效 ID |
| 歌词小数位 | `.5` / `.50` / `.500` 含义不同 | 统一补齐到三位 |

---

## 快速开始

### Android

```bash
cd android
# 需要 Android SDK 和 JDK 17
powershell -NoProfile -ExecutionPolicy Bypass -File build.ps1
# 产物：build/melodyfinder-2.0.apk
```

详见 [`android/README.md`](android/README.md)。

### Windows

```bash
cd windows
npm install
npm start          # 开发运行
npm run dist       # 打包
# 产物：dist/win-unpacked/MelodyFinder.exe
```

详见 [`windows/README.md`](windows/README.md)。

---

## 说明

音源来自哔哩哔哩的公开视频音轨，榜单与歌词来自 QQ 音乐公开接口。
仅供个人学习研究，请勿用于商业用途或再分发。
