// MelodyFinder Windows 客户端 —— 主进程
//
// 设计要点：
// 1. 所有网络请求都走主进程（Node 的 fetch），不经过渲染进程的浏览器沙箱，
//    这样不会有 CORS 问题，也能自定义 Referer / Cookie 等浏览器禁改的请求头。
// 2. 音频流用自定义协议 mf:// 代理，绕开 CDN 的 Referer 校验。
// 3. 渲染进程只负责 UI，通过 ipcRenderer.invoke 调用后端。
//
// 重要：如果环境里存在 ELECTRON_RUN_AS_NODE=1（某些 AI 工具会设），
// electron.exe 会退化成纯 Node 而不开窗口。启动前必须清掉。

// ---------------------------------------------------------------
// 关键：必须在 require('electron') 之前清掉这个变量。
// 某些 AI 工具（Claude Code / Codex 等）会设 ELECTRON_RUN_AS_NODE=1，
// 有它的时候 electron.exe 会退化成纯 Node，只会闪一下就退出、不显示窗口。
// ---------------------------------------------------------------
delete process.env.ELECTRON_RUN_AS_NODE;

const { app, BrowserWindow, ipcMain, protocol, dialog, shell } = require('electron');
const path = require('path');
const fs = require('fs');

// ---------------------------------------------------------------
// 绿色化：把用户数据（配置、缓存、下载记录）放在程序目录下的 data 里，
// 这样整个文件夹可以拷走，换电脑直接带上所有设置。
// ---------------------------------------------------------------
function setupPortableDataDir() {
  try {
    const exeDir = path.dirname(process.execPath);

    // 开发模式（electron .）：execPath 指向 node_modules/electron/dist/electron.exe，
    // 这时不要往那个目录写 data
    const isDev = exeDir.toLowerCase().includes('node_modules');
    if (isDev) return;

    const dataDir = path.join(exeDir, 'data');
    fs.mkdirSync(dataDir, { recursive: true });

    // 写权限检查：真的能写才切换
    const probe = path.join(dataDir, '.write_test');
    fs.writeFileSync(probe, 'ok');
    fs.unlinkSync(probe);

    app.setPath('userData', dataDir);
    app.setPath('sessionData', path.join(dataDir, 'session'));
    console.log('[MelodyFinder] 数据目录:', dataDir);
  } catch (e) {
    // 目录不可写（比如装在 Program Files）就退回默认的 AppData
    console.log('[MelodyFinder] 使用默认数据目录:', e.message);
  }
}

setupPortableDataDir();

const api = require('./api');

const isDev = process.argv.includes('--dev');
let mainWindow = null;

function createWindow() {
  mainWindow = new BrowserWindow({
    width: 1180,
    height: 800,
    minWidth: 940,
    minHeight: 680,
    backgroundColor: '#141619',
    title: 'MelodyFinder',
    show: false,
    autoHideMenuBar: true,
    // 无边框 + 自绘标题栏，避免系统白色标题栏和深色主题冲突
    frame: false,
    webPreferences: {
      preload: path.join(__dirname, 'preload.js'),
      contextIsolation: true,
      nodeIntegration: false,
      autoplayPolicy: 'no-user-gesture-required',
    },
  });

  // 彻底移除菜单栏
  mainWindow.setMenuBarVisibility(false);
  mainWindow.setMenu(null);

  mainWindow.loadFile(path.join(__dirname, 'renderer', 'index.html'));

  mainWindow.once('ready-to-show', () => {
    mainWindow.show();
    if (isDev) mainWindow.webContents.openDevTools({ mode: 'detach' });
  });

  mainWindow.on('closed', () => {
    mainWindow = null;
  });

  mainWindow.webContents.setWindowOpenHandler(({ url }) => {
    shell.openExternal(url);
    return { action: 'deny' };
  });

  // 窗口最大化状态变化时通知渲染进程（用于切换按钮图标）
  mainWindow.on('maximize', () => {
    mainWindow.webContents.send('win:state', { maximized: true });
  });
  mainWindow.on('unmaximize', () => {
    mainWindow.webContents.send('win:state', { maximized: false });
  });
}

// ---------------------------------------------------------------
// 自定义音频协议：mf://stream?u=<URL>&r=<Referer>
// ---------------------------------------------------------------
function registerStreamProtocol() {
  protocol.handle('mf', async (request) => {
    try {
      const u = new URL(request.url);
      if (u.hostname !== 'stream') {
        return new Response('not found', { status: 404 });
      }
      const target = decodeURIComponent(u.searchParams.get('u') || '');
      const referer = decodeURIComponent(u.searchParams.get('r') || '');
      if (!target) return new Response('missing url', { status: 400 });

      const headers = api.streamHeaders(referer);
      const range = request.headers.get('Range');
      if (range) headers['Range'] = range;

      const upstream = await fetch(target, { headers, redirect: 'follow' });

      const outHeaders = new Headers();
      for (const key of ['content-length', 'content-range', 'accept-ranges']) {
        const v = upstream.headers.get(key);
        if (v) outHeaders.set(key, v);
      }

      // B 站音频是 MP4 容器里的 AAC 轨道（m4s）。
      // 上游有时不给 content-type，或者给的是 application/octet-stream，
      // Chromium 的 <audio> 会因为「找不到受支持的源」直接报错。
      // 这里强制补成 audio/mp4，让它按 MP4 解析。
      let ct = upstream.headers.get('content-type') || '';
      if (!ct || ct.includes('octet-stream') || ct.includes('text/plain')) {
        ct = 'audio/mp4';
      }
      outHeaders.set('content-type', ct);
      outHeaders.set('Cache-Control', 'no-store');

      return new Response(upstream.body, { status: upstream.status, headers: outHeaders });
    } catch (e) {
      console.error('[mf protocol]', e);
      return new Response(String(e), { status: 502 });
    }
  });
}

protocol.registerSchemesAsPrivileged([
  {
    scheme: 'mf',
    privileges: {
      standard: true,
      secure: true,
      supportFetchAPI: true,
      stream: true,
      bypassCSP: true,
    },
  },
]);

// ---------------------------------------------------------------
// IPC
// ---------------------------------------------------------------
function registerIpc() {
  ipcMain.handle('chart:load', async (_e, sectionId, force) =>
    await api.loadChart(sectionId, !!force)
  );
  ipcMain.handle('chart:sections', () => api.sections());
  ipcMain.handle('search', async (_e, keyword) => await api.search(keyword));
  ipcMain.handle('resolve', async (_e, song) => await api.resolveSong(song));
  ipcMain.handle('lyrics', async (_e, song) => await api.fetchLyrics(song));
  ipcMain.handle('cache:stats', async () => api.cacheStats());
  ipcMain.handle('cache:clear', async () => api.clearCache());

  // 选择下载目录
  ipcMain.handle('chooseDir', async (e) => {
    const win = BrowserWindow.fromWebContents(e.sender);
    const { canceled, filePaths } = await dialog.showOpenDialog(win, {
      title: '选择下载目录',
      properties: ['openDirectory', 'createDirectory'],
    });
    if (canceled || !filePaths || filePaths.length === 0) return '';
    return filePaths[0];
  });

  // 下载：若设置了下载目录就直接存进去，否则弹保存对话框
  ipcMain.handle('download', async (e, song, presetDir) => {
    const win = BrowserWindow.fromWebContents(e.sender);
    const safeName = `${song.title} - ${song.artist}`.replace(/[\\/:*?"<>|]/g, '_');

    let filePath = '';
    if (presetDir && fs.existsSync(presetDir)) {
      filePath = path.join(presetDir, `${safeName}.mp3`);
      // 重名自动加序号
      let n = 1;
      while (fs.existsSync(filePath)) {
        filePath = path.join(presetDir, `${safeName} (${n}).mp3`);
        n++;
      }
    } else {
      const { canceled, filePath: chosen } = await dialog.showSaveDialog(win, {
        title: '保存音频',
        defaultPath: `${safeName}.mp3`,
        filters: [{ name: 'MP3 音频', extensions: ['mp3'] }],
      });
      if (canceled || !chosen) return { ok: false, reason: 'canceled' };
      filePath = chosen;
    }

    try {
      await api.downloadSong(song, filePath, (pct) => {
        if (win && !win.isDestroyed()) {
          win.webContents.send('download:progress', { title: song.title, pct });
        }
      });
      return { ok: true, path: filePath };
    } catch (err) {
      return { ok: false, reason: String(err && err.message ? err.message : err) };
    }
  });

  ipcMain.handle('shell:openPath', (_e, p) => shell.showItemInFolder(p));

  ipcMain.handle('win:minimize', () => mainWindow && mainWindow.minimize());
  ipcMain.handle('win:maximize', () => {
    if (!mainWindow) return false;
    if (mainWindow.isMaximized()) {
      mainWindow.unmaximize();
      return false;
    }
    mainWindow.maximize();
    return true;
  });
  ipcMain.handle('win:close', () => mainWindow && mainWindow.close());
  ipcMain.handle('win:isMaximized', () => (mainWindow ? mainWindow.isMaximized() : false));
}

// ---------------------------------------------------------------
// 绿色版允许同时跑多个副本（放在不同目录时），用程序路径区分锁
if (!app.requestSingleInstanceLock({ dir: path.dirname(process.execPath) })) {
  app.quit();
} else {
  app.on('second-instance', () => {
    if (mainWindow) {
      if (mainWindow.isMinimized()) mainWindow.restore();
      mainWindow.focus();
    }
  });

  app.whenReady().then(() => {
    registerStreamProtocol();
    registerIpc();
    createWindow();

    app.on('activate', () => {
      if (BrowserWindow.getAllWindows().length === 0) createWindow();
    });
  });
}

app.on('window-all-closed', () => {
  app.quit();
});
