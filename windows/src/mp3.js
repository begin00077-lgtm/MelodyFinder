// MP3 编码模块
//
// 安卓端的做法是：MediaExtractor 拆容器 → MediaCodec 解成 PCM → LAME 编成 MP3。
// 桌面端用等价方案：
//    Chromium 的 decodeAudioData 解码任意音频（含 MP4/AAC）→ PCM
//    → lamejs（纯 JS 的 LAME 移植）编成 MP3 192kbps
//
// 这样不需要任何外部二进制，打包体积也不增加。

const fs = require('fs');
const path = require('path');

const MP3_BITRATE = 192; // 和手机端一致

/**
 * 把音频文件转成 MP3。
 *
 * @param {string} srcPath  源音频（m4a / aac / mp4 / wav）
 * @param {string} dstPath  输出 mp3 路径
 * @param {(pct:number)=>void} [onProgress]
 */
async function toMp3(srcPath, dstPath, onProgress) {
  // 1) 读源文件并解码成 PCM
  const buf = fs.readFileSync(srcPath);

  // decodeAudioData 需要一个 ArrayBuffer，且会「转移」所有权，所以先切一份
  const ab = buf.buffer.slice(buf.byteOffset, buf.byteOffset + buf.byteLength);

  // Electron 主进程里没有 AudioContext，必须借道一个隐藏的渲染进程。
  // 这里通过全局注入的 decoder（见 main.js 注册）来完成。
  const { decodeToPcm } = require('./audio-decoder');
  const pcm = await decodeToPcm(ab);

  // 2) 用 lamejs 编码
  // 打包后路径会变成 app.asar.unpacked，这里逐个尝试
  const root = path.join(__dirname, '..');
  const candidates = [
    path.join(root, 'node_modules', '@breezystack', 'lamejs', 'dist', 'lamejs.js'),
    path.join(root, 'node_modules', '@breezystack', 'lamejs', 'dist', 'lamejs.js')
      .replace('app.asar', 'app.asar.unpacked'),
    path.join(
      root.replace(/app\.asar([\\/])?/, 'app.asar.unpacked$1'),
      'node_modules', '@breezystack', 'lamejs', 'dist', 'lamejs.js'
    ),
  ];

  let lame = null;
  for (const cand of candidates) {
    if (fs.existsSync(cand)) {
      try {
        lame = await import(pathToFileUrl(cand));
        break;
      } catch (_) {}
    }
  }
  if (!lame) {
    try {
      lame = await import('@breezystack/lamejs');
    } catch (_) {}
  }
  const Mp3Encoder = lame && (lame.Mp3Encoder || (lame.default && lame.default.Mp3Encoder));
  if (!Mp3Encoder) throw new Error('MP3 编码器加载失败（lamejs 未找到）');

  const channels = Math.min(2, pcm.numberOfChannels || 1);
  const sampleRate = pcm.sampleRate || 44100;
  const left = pcm.left;
  const right = channels > 1 ? pcm.right : pcm.left;

  const enc = new Mp3Encoder(channels, sampleRate, MP3_BITRATE);
  const blockSize = 1152;
  const total = left.length;
  const chunks = [];

  for (let i = 0; i < total; i += blockSize) {
    const l = left.subarray(i, Math.min(i + blockSize, total));
    const r = right.subarray(i, Math.min(i + blockSize, total));
    const out = channels > 1 ? enc.encodeBuffer(l, r) : enc.encodeBuffer(l);
    if (out.length > 0) chunks.push(Buffer.from(out));
    if (onProgress && (i / blockSize) % 40 === 0) {
      onProgress(Math.min(99, Math.round((i / total) * 100)));
    }
  }
  const tail = enc.flush();
  if (tail.length > 0) chunks.push(Buffer.from(tail));

  fs.writeFileSync(dstPath, Buffer.concat(chunks));
  if (onProgress) onProgress(100);
  return { size: fs.statSync(dstPath).size, sampleRate, channels };
}

function pathToFileUrl(p) {
  let s = p.replace(/\\/g, '/');
  if (!s.startsWith('/')) s = '/' + s;
  return 'file://' + encodeURI(s);
}

module.exports = { toMp3, MP3_BITRATE };
