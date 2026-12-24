// 渲染进程与主进程之间的桥。
// contextIsolation: true，所以渲染进程看不到 Node，只能通过这里暴露的 API。

const { contextBridge, ipcRenderer } = require('electron');

contextBridge.exposeInMainWorld('mf', {
  // 榜单
  sections: () => ipcRenderer.invoke('chart:sections'),
  loadChart: (sectionId, force) => ipcRenderer.invoke('chart:load', sectionId, force),

  // 搜索
  search: (keyword) => ipcRenderer.invoke('search', keyword),

  // 播放
  resolve: (song) => ipcRenderer.invoke('resolve', song),
  lyrics: (song) => ipcRenderer.invoke('lyrics', song),

  // 下载
  download: (song, dir) => ipcRenderer.invoke('download', song, dir),
  chooseDir: () => ipcRenderer.invoke('chooseDir'),
  onDownloadProgress: (cb) => {
    ipcRenderer.on('download:progress', (_e, data) => cb(data));
  },

  // 缓存
  cacheStats: () => ipcRenderer.invoke('cache:stats'),
  clearCache: () => ipcRenderer.invoke('cache:clear'),

  // 窗口
  minimize: () => ipcRenderer.invoke('win:minimize'),
  maximize: () => ipcRenderer.invoke('win:maximize'),
  close: () => ipcRenderer.invoke('win:close'),

  openPath: (p) => ipcRenderer.invoke('shell:openPath', p),
});
