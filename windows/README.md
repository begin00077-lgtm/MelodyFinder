# MelodyFinder · Windows 版

Electron + Node.js 写的音乐播放器。在线榜单、搜索、播放、歌词、下载 MP3。

> Android 版在 [`../android/`](../android/)。

---

## 产物

**免安装文件夹版**：`dist/win-unpacked/`，双击 `MelodyFinder.exe` 即可运行。

```
win-unpacked/
├── MelodyFinder.exe    ← 双击这个
├── data/               ← 你的数据（首次运行自动创建）
│   ├── session/        ← 会话数据
│   ├── songcache/      ← 歌曲缓存
│   └── lockfile
├── resources/
│   ├── app.asar        ← 程序代码
│   └── app.asar.unpacked/node_modules/@breezystack/lamejs/  ← MP3 编码器
├── locales/
└── *.dll
```

- **不用安装**，双击就跑
- **数据跟着文件夹走**：整个目录拷到别的电脑，设置和缓存都还在
- **卸载 = 删文件夹**

> ⚠️ 不要用 electron-builder 的 `portable` 单文件模式，那个包装器在这台机器上解压失败，
> 表现为「双击后进程出现但没有窗口」。用 `--win dir` 打文件夹版最稳。

---

## 构建

### 环境

| 工具 | 版本 | 位置 |
|---|---|---|
| Node.js | v22.22.0 | `F:\DeepSeekHarness\default-workspace\tools\nodejs\` |
| npm | 10.9.4 | 同上 |
| electron-builder | 26.18.0 | `tools\npm-global\` |

### 命令

```bash
cd windows

# 安装依赖
npm install

# 开发运行（带 DevTools）
npm start
# 或
npx electron . --dev

# 打包文件夹版
npm run dist
# 等价于 electron-builder --win dir --x64
```

### 镜像

这台机器网络拉 GitHub 不稳，装 Electron 二进制要指定镜像：

```powershell
$env:ELECTRON_MIRROR = "https://registry.npmmirror.com/-/binary/electron/"
$env:ELECTRON_BUILDER_BINARIES_MIRROR = "https://registry.npmmirror.com/-/binary/electron-builder-binaries/"
```

---

## 代码结构

```
src/
├── main.js            主进程：窗口、自定义协议、IPC
├── api.js             后端逻辑：榜单 / 搜索 / 音源 / 歌词 / 缓存（约 900 行，核心）
├── mp3.js             MP3 编码：PCM → lamejs → MP3 192kbps
├── audio-decoder.js   AAC 解码：开隐藏窗口用 decodeAudioData 转 PCM
├── preload.js         渲染进程与主进程的桥
└── renderer/
    ├── index.html     界面结构
    ├── app.js         界面逻辑：播放控制、歌词滚动、状态持久化
    ├── style.css      主样式（深色 + 荧光绿 #C8F03C）
    └── settings.css   设置面板、下载管理
```

### 为什么网络请求都在主进程

渲染进程受浏览器沙箱限制：

- **有 CORS**，跨域请求会被拦
- **不能改 `Referer` / `User-Agent`**，而 B 站 CDN 校验这两个头

所以所有请求走主进程的 Node `fetch`，渲染进程通过 `ipcRenderer.invoke` 调用。

### 为什么要自定义协议 `mf://`

`<audio>` 元素播放时无法自定义请求头，而 B 站 CDN 要求 `Referer` 必须是该视频页。

解法：注册一个 `mf://stream?u=<URL>&r=<Referer>` 协议，由主进程代理请求并补上请求头。

---

## 踩过的坑

### 1. B 站 `/search/type` 接口会封 IP

连续请求大约 20 次后开始返回：

```json
{"code":-412,"message":"request was banned","ttl":1}
```

**封的是 IP，换 Cookie、换 UA 都没用。** 等 10 分钟以上才会解封。

**解法**：改用 `/x/web-interface/search/all/v2`，这个接口几乎不封。返回结构不同：

```js
// all/v2 的结果在 result[].data 里，按 result_type 分组
const groups = j.data.result;
const videoGroup = groups.find(g => g.result_type === 'video');
const list = videoGroup.data;
```

另外加了节流（请求间隔 ≥350ms）+ 412 时指数退避重试。

### 2. 音频播放报「no supported source」

```
Failed to load because no supported source was found
```

**原因**：B 站返回的是 MP4 容器里的 AAC 轨道（`.m4s`），上游有时不给
`content-type`，或者给 `application/octet-stream`，Chromium 就不认。

**解法**：在代理响应里强制补 `content-type: audio/mp4`。

```js
let ct = upstream.headers.get('content-type') || '';
if (!ct || ct.includes('octet-stream') || ct.includes('text/plain')) {
  ct = 'audio/mp4';
}
```

### 3. `ELECTRON_RUN_AS_NODE=1` 导致窗口不出现

这个环境变量由某些 AI 工具（Claude Code / Codex 等）设置。
有它的时候，**任何 electron.exe 都会退化成纯 Node**，只执行 `main.js` 但不创建窗口。

**解法**：在 `main.js` 的第一行（`require('electron')` 之前）清掉：

```js
delete process.env.ELECTRON_RUN_AS_NODE;
```

### 4. 榜单 ID 是一堆历史包袱

QQ 音乐的榜单接口 `fcg_v8_toplist_cp.fcg` 靠 `topid` 区分，但很多老 ID 已废弃：

| 旧 ID | 状态 | 现在 |
|---|---|---|
| 1 飙升榜 | 下线 | **62** |
| 6 港台榜 | 数据停在 2019-04-18 | 拆成 **59 香港** + **61 台湾** |
| 18 粤语榜 | 下线（code=-1）| **没有替代**，用香港地区榜代 |

**权威来源**是榜单中心接口，它返回当前所有有效榜单：

```
https://c.y.qq.com/v8/fcg-bin/fcg_myqq_toplist.fcg?format=json&...
→ data.topList[]  // 每个元素有 topId + title
```

实现里用的 16 个 topid 全部从这个接口核对过，且实测都是当天更新的。

### 5. 音源匹配的三个边界

`matchSources()` 按「歌名 + 歌手 + 时长」三重校验，但榜单数据本身有脏数据：

| 情况 | 例子 | 处理 |
|---|---|---|
| **歌手字段是错的** | 「热爱就一起」标成王力宏，实际是邓紫棋 & 王嘉尔 | 带歌手搜不到就**放弃歌手约束**重搜一次（结果 diff +5000 排在后面）|
| **歌手为空** | 「歌颂者」（吴青峰）歌手字段是 `""` | 跳过歌手校验 |
| **时长为 0** | 部分榜单数据没给 interval | 不做时长过滤（否则全部候选被排除）|

另外要排除非歌曲内容，用正则黑名单：

```js
const NOT_A_SONG = /(鼓谱|琴谱|光遇|谱子|简谱|教学|教程|指弹|口琴|古筝|
  二胡|小提琴|萨克斯|和弦|打谱|扒谱|cover|翻唱|伴奏|纯音乐|八音盒|
  鬼畜|reaction|解说|盘点)/i;
```

> 这个黑名单**不能写太宽**。曾经加过「钢琴|吉他」，结果把正常的歌全误杀了，
> 匹配率从 95% 掉到 75%。只该挡「明确不是歌曲」的。

### 6. 歌词对不上的两种原因

**原因 A：版本不同**

酷狗的《愿与愁》只有现场版（`[ti:愿与愁 (2023马栏山芒果节现场)]`），
和录音室版差 1.4~1.7 秒，而且长句被拆成两行。

**解法**：优先 QQ 音乐歌词（音源本身来自 QQ 榜单，录音室版对得上）。

**原因 B：音源有片头**

B 站视频经常有 2~10 秒开场白（「百万豪装录音棚」「每日推荐」），
歌词却从歌曲真正开始的位置计时。

**解法**：自动校准 —— 比较「歌词最后一行时间」和「音频实际时长」，
差值超过 20 秒就按 1/3 比例补偿到开头，上限 15 秒。

### 7. 打包后 lamejs 加载失败

`@breezystack/lamejs` 是 ESM 包，用动态 `import()` 加载。
打包后文件在 `app.asar` 里，`import()` 读不到，必须解包：

```json
"asarUnpack": ["node_modules/@breezystack/**/*"]
```

同时代码里要尝试多个路径（开发目录 / asar / asar.unpacked）。

### 8. MP3 编码：为什么不用 ffmpeg

`ffmpeg-static` 要从 GitHub 下二进制，这台机器拉不动（ETIMEDOUT / 404）。

改用**纯 JS** 方案，零外部依赖、零打包体积增加：

```
下载 m4a → Chromium 的 decodeAudioData 解码成 PCM → lamejs 编码 → MP3 192kbps
```

`decodeAudioData` 在主进程里没有，所以 `audio-decoder.js` 开了一个隐藏 BrowserWindow 来跑。

---

## 验证方法

### 界面验证（截图）

**Windows 的 `PrintWindow` / `CopyFromScreen` 抓不到 Chromium 的硬件合成层**，
截图会是空白或不完整。必须用 CDP：

```bash
# 1. 带调试端口启动
MelodyFinder.exe --remote-debugging-port=9333

# 2. 通过 CDP 截图（Python）
# GET http://127.0.0.1:9333/json  → 取 page 的 webSocketDebuggerUrl
# → Page.captureScreenshot
```

### 状态验证

同样通过 CDP 的 `Runtime.evaluate` 注入 JS 读真实状态：

```js
const a = document.getElementById('audio');
JSON.stringify({
  playing: !a.paused,
  t: a.currentTime,
  dur: a.duration,
  lyrics: document.querySelectorAll('.lyric-line').length,
  active: document.querySelector('.lyric-line.active')?.textContent,
})
```

### 后端验证

`src/api.js` 不依赖 Electron 的窗口，可以在纯 Node 里测（stub 掉 `electron` 模块）：

```js
require.cache[require.resolve('electron')] = {
  id: 'electron', filename: 'electron', loaded: true,
  exports: { app: { getPath: () => './tmp' } },
};
const api = require('./src/api.js');
await api.loadChart('qq26', true);      // 榜单
await api.matchSources({ title: '江南', artist: '林俊杰', durationMs: 0 });  // 音源
await api.fetchLyrics({ title: '愿与愁', artist: '林俊杰', durationMs: 231000 });
```

---

## 已知限制

| 限制 | 说明 |
|---|---|
| 粤语榜 | QQ 音乐没有独立粤语榜（2019 年下线），用香港地区榜代替 |
| 外语歌匹配 | 韩文/日文歌名在 B 站搜索结果差，匹配率明显低于中文歌 |
| 冷门歌曲 | B 站没有对应视频的歌无法播放 |
| 体积 | Electron 自带 Chromium，最小 100MB+，这是技术栈的固有成本 |
| 无代码签名 | 首次运行 Windows SmartScreen 可能提示「未知发布者」，选「仍要运行」|

---

## 许可证

MIT。音源来自哔哩哔哩公开视频，榜单与歌词来自 QQ 音乐公开接口，仅供个人学习研究。
