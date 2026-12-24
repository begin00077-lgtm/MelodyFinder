// AAC/MP4 → PCM 解码
//
// Electron 主进程没有 Web Audio API，所以开一个隐藏的 BrowserWindow，
// 在里面用 decodeAudioData 解码，再把 PCM 数据传回来。
//
// 这是唯一在不引入 ffmpeg 二进制的前提下解码 AAC 的办法。

const { BrowserWindow } = require('electron');

let decoderWin = null;
let decoderReady = null;
let pending = new Map();
let seq = 0;

const DECODER_HTML = `<!DOCTYPE html><html><head><meta charset="utf-8"></head><body>
<script>
const { ipcRenderer } = require('electron');

window.__decode = async (buffer) => {
  const ctx = new (window.AudioContext || window.webkitAudioContext)();
  const audioBuf = await ctx.decodeAudioData(buffer);
  const ch = audioBuf.numberOfChannels;
  const len = audioBuf.length;
  const left = audioBuf.getChannelData(0);
  const right = ch > 1 ? audioBuf.getChannelData(1) : left;

  // 转成 Int16，减少传输开销
  const l16 = new Int16Array(len);
  const r16 = new Int16Array(len);
  for (let i = 0; i < len; i++) {
    const a = Math.max(-1, Math.min(1, left[i]));
    const b = Math.max(-1, Math.min(1, right[i]));
    l16[i] = a < 0 ? a * 0x8000 : a * 0x7fff;
    r16[i] = b < 0 ? b * 0x8000 : b * 0x7fff;
  }
  await ctx.close();
  return {
    sampleRate: audioBuf.sampleRate,
    numberOfChannels: ch,
    length: len,
    left: l16.buffer,
    right: r16.buffer,
  };
};

ipcRenderer.on('decoder:work', async (_e, id, arrayBuffer) => {
  try {
    const r = await window.__decode(arrayBuffer);
    ipcRenderer.send('decoder:done', id, true, r);
  } catch (err) {
    ipcRenderer.send('decoder:done', id, false, String(err && err.message ? err.message : err));
  }
});

ipcRenderer.send('decoder:ready');
</script></body></html>`;

function ensureDecoder() {
  if (decoderReady) return decoderReady;

  decoderReady = new Promise((resolve, reject) => {
    const { ipcMain } = require('electron');

    decoderWin = new BrowserWindow({
      show: false,
      width: 200,
      height: 200,
      webPreferences: {
        nodeIntegration: true,
        contextIsolation: false,
        backgroundThrottling: false,
      },
    });

    const onReady = () => {
      ipcMain.removeListener('decoder:ready', onReady);
      resolve();
    };
    ipcMain.on('decoder:ready', onReady);

    ipcMain.on('decoder:done', (_e, id, ok, data) => {
      const p = pending.get(id);
      if (!p) return;
      pending.delete(id);
      if (ok) p.resolve(data);
      else p.reject(new Error(data));
    });

    decoderWin.loadURL(
      'data:text/html;charset=utf-8,' + encodeURIComponent(DECODER_HTML)
    );

    decoderWin.on('closed', () => {
      decoderWin = null;
      decoderReady = null;
    });

    setTimeout(() => reject(new Error('解码器初始化超时')), 15000);
  });

  return decoderReady;
}

/**
 * 把音频文件内容解码成 PCM。
 * @param {ArrayBuffer} arrayBuffer
 * @returns {Promise<{sampleRate:number, numberOfChannels:number, left:Int16Array, right:Int16Array}>}
 */
async function decodeToPcm(arrayBuffer) {
  await ensureDecoder();
  const id = ++seq;
  const { ipcRenderer } = decoderWin.webContents;

  const result = await new Promise((resolve, reject) => {
    pending.set(id, { resolve, reject });
    // 通过 webContents.send 把数据送进去
    decoderWin.webContents.send('decoder:work', id, arrayBuffer);
    setTimeout(() => {
      if (pending.has(id)) {
        pending.delete(id);
        reject(new Error('解码超时'));
      }
    }, 120000);
  });

  return {
    sampleRate: result.sampleRate,
    numberOfChannels: result.numberOfChannels,
    left: new Int16Array(result.left),
    right: new Int16Array(result.right),
  };
}

function disposeDecoder() {
  if (decoderWin && !decoderWin.isDestroyed()) decoderWin.destroy();
  decoderWin = null;
  decoderReady = null;
}

module.exports = { decodeToPcm, disposeDecoder };
