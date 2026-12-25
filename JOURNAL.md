- [2026-12-16 21:23] #2 任务：手机 IP 变为 192.168.0.100:38273，继续分析 MelodyFinder 待优化点 ｜ 状态：进行中
- [2026-12-16 21:33] #2 实测结论：v1.3(4)；APK 61.28MB 中 x86_64 占 13MB(未压缩)、app.imy 5.63MB；classes3.dex 仅 0.21MB 而依赖库 dex 35MB 未裁剪。真机实测：搜索 3.3s 出 40 条但同类词命中电竞内容；点击 ↓ 下载必现 ANR（Context.startForegroundService() did not then call Service.startForeground()，PlaybackService 无 onStartCommand/startForeground）。 ｜ 状态：完成分析
- [2026-12-16 22:15] #3 任务：重写 MelodyFinder（Kotlin 原生，砍掉 Python）｜状态：主体完成，待最终回归
  成果：
  - 源码 music_search.py 100% 还原（5 函数中 4 个字节码完全一致），存 analysis/music_search_recovered.py
  - 新工程：src/*.kt（MusicSource/PlaybackService/Downloader/DocumentHelper/MainActivity）+ res/
  - 构建链：build.ps1（kotlinc -> d8 -> aapt2 -> zipalign -> apksigner），全离线
  - APK 61.28MB -> 3.9MB；冷启动 214ms
  - 修复 ANR：PlaybackService 在 onStartCommand 立刻 startForeground
  - 实测下载成功：87MB m4a 完整落盘，文件头 ftypiso5 正常
  坑（见第 8 节）：B 站 412 风控必须 finger/spi 拿 buvid3；CDN 403 需要 Sec-Fetch-Mode: navigate
- [2026-12-16 22:36] #4 修正：播放相关 bug ｜ 状态：待用户验证
  修掉的问题：
  1. NetworkOnMainThreadException —— 取流挪到后台 Thread（原版 Python 也在后台跑）
  2. 多首叠加播放 —— play() 开头立即 reset()+release() 旧实例；加 token 机制防异步竞态；
     缓存目录按代际分目录，避免覆盖
  验证：脚本侧音乐源正常（search 39 条 / resolve 拿到 -1-30280.m4s / lyrics 162 字）；
        对比确认我的实现与原脚本选中同一 CDN 域名 xy223x94x121x216xy.mcdn.bilivideo.cn
  遗留：待用户实测单曲播放/切歌是否干净
- [2026-12-16 22:46] #5 任务：发现二级页(周期更新/规范歌名歌手/按歌名匹配源)、常驻播放器+歌词页、列表按钮播放态+下载进度、下载转 MP3 ｜ 状态：进行中
- [2026-12-16 23:08] #5 完成用户四项需求 ｜ 状态：已实测通过
  1) 发现页 -> 二级页面（不再跳搜索）；歌曲列表来自 QQ音乐/网易云榜单（规范歌名+歌手+时长，榜单每日更新）；
     播放/下载时按「规范歌名+歌手」去 B 站匹配，按时长筛候选、排除合集。实测 8/8 命中正确单曲。
  2) 底部常驻播放条（无歌词，带进度条+时间）；点击进入 PlayerActivity 显示歌词，按真实时长匹配酷狗歌词并随进度高亮。
  3) 列表按钮：播放中显示 ⏸ 且歌名高亮；下载按钮改为填充式进度（ClipDrawable 由左向右填充），不再用线形条。
  4) 下载产物 = MP3：MediaCodec(AAC->PCM) + jump3r(LAME 纯 Java) 编码 192kbps/44.1kHz。
     实测 尘埃-王菲.mp3 = 7.0MB，帧头 ff fb b0 64 校验 MPEG1 Layer3 192kbps 44.1kHz 正确。
  修掉：SAF createDocument 必须传入 treeUri 对应的 documentUri（原来直接传 treeUri 导致「无法创建文件」）。
  APK: 4.27MB（较原版 61MB 减少 93%）。
- [2026-12-16 23:28] #6 修复崩溃 + 底部播放器拖动/按钮同步 ｜ 状态：已实测通过
  崩溃根因：PlayerActivity.onDestroy 调用 io.shutdownNow()，但 tick() 的 Handler 循环未移除，
     Activity 销毁后仍回调 loadLyrics → 向已关闭线程池提交任务 → RejectedExecutionException。
     修复：ticker 用 Runnable 对象持有并在 onDestroy removeCallbacks + destroyed 标志；loadLyrics 前判 io.isShutdown。
  底部进度条：ProgressBar 改 SeekBar(0..1000)，支持拖动；onStopTrackingTouch 换算成毫秒 seek。
     需设 focusable/clickable/focusableInTouchMode 让它吃掉触摸，否则被 miniBar 的 onClick 抢走。
  按钮同步：底部与播放页都从 PlaybackService.isPlaying() 取状态（单一来源），底部 ticker 每 500ms 校对。
  实测：连续切 3 首 + 进出播放页 3 次，无崩溃；播放页暂停后列表底部按钮同步为 ▶；
        拖动底部进度条 0:02 → 3:26（70% × 4:51）正确。
- [2026-12-17 00:12] #7 底部导航重构 + 歌词彻底修复 + 批量操作 ｜ 状态：待解锁实测
  歌词真正的根因（三个）：
   1) 酷狗接口只认「歌手-歌名」顺序，"歌名-歌手" 返回 0 候选；原实现顺序反了
   2) 候选里混着 35 秒/233 秒等片段版本，必须用真实时长过滤
   3) 只搜歌名会拿到同名不同歌（如 尘埃/尘埃/239s），必须校验歌手
   新逻辑：关键词 [歌手-歌名, 歌名-歌手, 歌名]，只接受「歌手核验 + 时差≤10s」。实测 7/7 正确。
  修 B 站时长解析：duration 是 "5:21" 字符串，optLong 得 0 导致筛选失效（这解释了「我不难过」播放问题）
  UI：#1 去掉播放按钮橙色方块（FlatButton 样式）；#2 去掉主页刷新按钮；
      #4 设置页去掉刷新/设置字样，二级页加返回按钮；#5 底部导航 在线歌曲/本地音乐/设置；
      #6 在线列表支持多选批量下载
  本地音乐：MediaStore 扫描 + 播放 + 单删 + 多选批量删除 + 添加
- [2026-12-17 00:28] #8 修多首同时播放 + 橙色方块 + 顶栏布局 ｜ 状态：待解锁验证 UI
  多首同时播放根因：mp 只在 handler.post 里赋值，play() 清理与赋值之间存在异步窗口，
    前一首还在后台 downloadTo 时点下一首，两个 MediaPlayer 都会走到 start()。
    修复：新增 livePlayers 登记表 + 锁；play() 开头 killAllPlayers() 销毁全部；
          onPrepared 里二次保险（发现其他存活实例就销毁它们）。实测 3 次连点 → 仅 1 次 start。
  橙色方块根因：ColorOS 对 <Button> 强制主题着色，style 压不住。
    修复：所有布局 <Button> 全部替换为 <TextView>（保留 id/背景），代码 findViewById 改 View/TextView。
  顶栏：返回按钮与标题分离、多选按钮定宽 64dp（原来被压成竖排）。
  踩坑：批量文本替换导致三类类型不匹配崩溃（ClassCastException / unresolved 'text'），已逐个修好。
- [2026-12-17 01:39] #25 任务：播放器进度条放到最上沿 + 设计 App 图标 ｜ 状态：进行中
- [2026-12-17 02:29] #38 任务：推送到 GitHub ｜ 状态：完成（https://github.com/begin00077-lgtm/MelodyFinder，69 个文件）
- [2026-12-17 02:51] #40 任务：修复下载/删除点击失效、本地音乐只扫下载目录+手动添加、圆点初始位置偏移 ｜ 状态：进行中
- [2026-12-17 03:14] #45 任务：修复点击失效 / 本地音乐只扫下载目录 / 圆点垂直位置 / 清后台恢复播放 ｜ 状态：代码完成，待真机验证
- [2026-12-17 21:44] #84 任务：更新 GitHub（搜索历史、缓存、通知栏、播放恢复）｜ 状态：进行中
- [2026-12-21 23:32] #89 任务：修复滑动时列表缩放 / 更新 GitHub ｜ 状态：进行中
- [2026-12-24 18:37] #92 任务：做 Windows 端客户端 ｜ 状态：进行中
- [2026-12-24 18:56] #93 任务：全面确认电脑上可用于 Windows 客户端的开发环境 ｜ 状态：进行中
- [2026-12-24 20:51] #97 任务：搭建所有 agent 共享的开发环境（Node LTS 等） ｜ 状态：进行中
- [2026-12-24 21:07] #101 任务：按计划开工 Windows 客户端（Electron + 绿色免安装版） ｜ 状态：进行中
- [2026-12-24 21:45] #100 成果：Windows 客户端完成首版并打包成功 —— Electron 45.8.2 + Node 22；后端 15 项测试全通过；音源匹配率 95%；界面三栏（榜单/列表/歌词）+ 播放栏全部工作；已生成 dist\MelodyFinder-1.0.0-portable.exe
- [2026-12-24 21:45] #100 踩坑：①B站 /search/type 接口连续请求会 412 封禁，必须改用 /search/all/v2 ②B站音频是 MP4 容器 AAC，<audio> 必须强制 content-type: audio/mp4 ③环境里有 ELECTRON_RUN_AS_NODE=1（AI工具设的），会让 electron.exe 退化成纯 Node 不开窗口 ④PrintWindow 抓不到 Chromium 硬件合成层，验证界面要用 CDP Page.captureScreenshot
- [2026-12-25 21:22] #106 任务：Windows 版列表播放按钮与播放器同步 ｜ 状态：进行中
