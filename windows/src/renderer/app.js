// MelodyFinder 桌面端 —— 渲染进程
//
// 负责：界面渲染、播放控制、歌词滚动、状态持久化。
// 所有网络请求都通过 window.mf.* 走主进程。

const $ = (id) => document.getElementById(id);

// ============ 全局状态 ============
const state = {
  sections: [],
  currentSection: null,
  songs: [],
  currentIndex: -1,
  playing: false,
  lyrics: [],
  activeLyricIdx: -1,
  offsetMs: 0,        // 用户手动微调（正数 = 歌词提前）
  autoOffsetMs: 0,    // 自动校准（音源片头）
  calibrated: false,
  loadingLyric: false,
  playSeq: 0,
  currentSong: null,
};

const audio = $('audio');

// ============ 工具 ============
function fmtTime(ms) {
  if (!ms || ms < 0) ms = 0;
  const total = Math.floor(ms / 1000);
  const m = Math.floor(total / 60);
  const s = total % 60;
  return `${m}:${String(s).padStart(2, '0')}`;
}

let toastTimer = null;
function toast(msg) {
  const el = $('toast');
  el.textContent = msg;
  el.classList.add('show');
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => el.classList.remove('show'), 2200);
}

function songKey(s) {
  return `${s.title}|${s.artist}`;
}

// ============ 本地持久化 ============
const LS_KEY = 'melodyfinder_desktop_state';

function saveState() {
  try {
    const data = {
      sectionId: state.currentSection?.id || '',
      songs: state.songs.slice(0, 200),
      currentIndex: state.currentIndex,
      pos: audio.currentTime ? Math.round(audio.currentTime * 1000) : 0,
      playing: state.playing,
      volume: audio.volume,
      offsetMs: state.offsetMs,
      savedAt: Date.now(),
    };
    localStorage.setItem(LS_KEY, JSON.stringify(data));
  } catch (_) {}
}

function loadState() {
  try {
    const raw = localStorage.getItem(LS_KEY);
    if (!raw) return null;
    return JSON.parse(raw);
  } catch (_) {
    return null;
  }
}

// ============ 榜单 ============
async function initSections() {
  state.sections = await window.mf.sections();
  const box = $('sectionList');
  box.innerHTML = '';
  for (const s of state.sections) {
    const d = document.createElement('div');
    d.className = 'section-item';
    d.textContent = s.name;
    d.dataset.id = s.id;
    d.addEventListener('click', () => loadChart(s.id, false));
    box.appendChild(d);
  }
}

async function loadChart(sectionId, force) {
  state.currentSection = state.sections.find((s) => s.id === sectionId) || null;
  document.querySelectorAll('.section-item').forEach((el) => {
    el.classList.toggle('active', el.dataset.id === sectionId);
  });

  $('listTitle').textContent = state.currentSection?.name || '榜单';
  $('listSub').textContent = '加载中…';
  $('songList').innerHTML = '<div class="loading">正在加载…</div>';

  try {
    const res = await window.mf.loadChart(sectionId, force);
    state.songs = res.list || [];
    renderSongs();
    $('listSub').textContent =
      `共 ${state.songs.length} 首` + (res.updateTime ? ` · 更新于 ${res.updateTime}` : '');
    saveState();
  } catch (e) {
    $('listSub').textContent = '加载失败';
    $('songList').innerHTML = `<div class="loading">加载失败：${e.message || e}</div>`;
    toast('榜单加载失败');
  }
}

function renderSongs() {
  const box = $('songList');
  box.innerHTML = '';
  if (state.songs.length === 0) {
    box.innerHTML = '<div class="loading">这个榜单还没有歌曲</div>';
    return;
  }

  state.songs.forEach((song, i) => {
    const row = document.createElement('div');
    row.className = 'song-row';
    if (state.currentSong && songKey(state.currentSong) === songKey(song)) {
      row.classList.add('playing');
    }

    const idx = document.createElement('div');
    idx.className = 'idx';
    idx.textContent = String(i + 1);

    const meta = document.createElement('div');
    meta.className = 'meta';
    const t = document.createElement('div');
    t.className = 's-title';
    t.textContent = song.title;
    const a = document.createElement('div');
    a.className = 's-artist';
    a.textContent = song.artist || '';
    meta.appendChild(t);
    meta.appendChild(a);

    const btns = document.createElement('div');
    btns.className = 'row-btns';

    const playBtn = document.createElement('button');
    playBtn.className = 'row-btn';
    playBtn.title = '播放';
    playBtn.textContent = '▶';
    playBtn.addEventListener('click', (e) => {
      e.stopPropagation();
      playIndex(i);
    });

    const dlBtn = document.createElement('button');
    dlBtn.className = 'row-btn';
    dlBtn.title = '下载';
    dlBtn.textContent = '⬇';
    dlBtn.addEventListener('click', async (e) => {
      e.stopPropagation();
      doDownload(song);
    });

    btns.appendChild(playBtn);
    btns.appendChild(dlBtn);

    row.appendChild(idx);
    row.appendChild(meta);
    row.appendChild(btns);
    row.addEventListener('dblclick', () => playIndex(i));

    box.appendChild(row);
  });
}

// ============ 播放 ============
async function playIndex(i) {
  const song = state.songs[i];
  if (!song) return;

  const seq = ++state.playSeq;
  state.currentIndex = i;
  state.currentSong = song;

  $('nowTitle').textContent = song.title;
  $('nowArtist').textContent = song.artist || '';
  $('barTitle').textContent = song.title;
  $('barArtist').textContent = song.artist || '';
  $('lyricBox').innerHTML = '<div class="loading">歌词加载中…</div>';
  $('lyricSource').textContent = '';
  state.lyrics = [];
  state.activeLyricIdx = -1;
  state.calibrated = false;
  state.autoOffsetMs = 0;
  renderSongs();

  // 先取歌词（并行），再解析音源
  const lyricPromise = window.mf.lyrics(song).catch(() => ({ lines: [] }));

  try {
    const res = await window.mf.resolve(song);
    if (seq !== state.playSeq) return; // 用户已切歌

    const { stream } = res;
    const srcUrl =
      `mf://stream?u=${encodeURIComponent(stream.url)}` +
      `&r=${encodeURIComponent(stream.referer || '')}`;

    audio.src = srcUrl;
    audio.load();
    try {
      await audio.play();
      state.playing = true;
      updatePlayBtn();
    } catch (err) {
      console.error('play error', err);
      toast('播放失败：' + (err.message || err));
    }
  } catch (e) {
    if (seq !== state.playSeq) return;
    toast('找不到音源：' + (e.message || e));
    $('nowArtist').textContent = '音源不可用';
  }

  // 处理歌词
  const lyr = await lyricPromise;
  if (seq !== state.playSeq) return;
  applyLyrics(lyr);
  saveState();
}

function applyLyrics(lyr) {
  state.lyrics = (lyr && lyr.lines) || [];
  state.activeLyricIdx = -1;
  const box = $('lyricBox');
  box.innerHTML = '';
  if (state.lyrics.length === 0) {
    box.innerHTML = '<div class="loading">没有找到歌词</div>';
    $('lyricSource').textContent = '';
    return;
  }
  for (let i = 0; i < state.lyrics.length; i++) {
    const d = document.createElement('div');
    d.className = 'lyric-line';
    d.dataset.idx = String(i);
    d.textContent = state.lyrics[i].text;
    box.appendChild(d);
  }
  $('lyricSource').textContent =
    `${lyr.source || ''}${lyr.matched ? ' · ' + lyr.matched : ''}`;
}

let lyricRaf = null;

/**
 * 歌词时间轴校准。
 *
 * 问题的根源：歌词来自 QQ 音乐（录音室版），音源来自 B 站视频。
 * B 站视频开头经常有 2~10 秒的片头（"每日推荐""百万豪装录音棚"之类的开场白），
 * 而歌词是从歌曲真正开始的位置记时的。两者一叠加，就出现
 * 「歌都唱完了歌词还没走完」或者「歌词总是慢半拍」。
 *
 * 这里用总时长做一次校准：
 *   若歌词末尾时间 ≈ 音频时长，说明时间轴一致，偏移 = 0
 *   若歌词末尾明显小于音频时长，说明音频里有多余的头/尾，把差值摊到开头
 */
function calibrateLyrics() {
  if (state.lyrics.length === 0) return;
  const audioDur = (audio.duration || 0) * 1000;
  if (audioDur <= 0) return;

  const lastLyric = state.lyrics[state.lyrics.length - 1].timeMs;
  if (lastLyric <= 0) return;

  // 歌词一般结束在歌曲长度前 5~15 秒（有尾奏）
  // 若音频比歌词末尾长出太多（>20 秒），说明音源里有额外内容（片头/片尾）
  const gap = audioDur - lastLyric;
  let auto = 0;
  if (gap > 20000) {
    // 把多出来的部分按「头 1/3、尾 2/3」摊掉，这是经验比例
    auto = Math.round(gap / 3);
    // 限制在 15 秒内，避免离谱校准
    auto = Math.max(0, Math.min(auto, 15000));
  }
  state.autoOffsetMs = auto === state.autoOffsetMs ? auto : auto;
}

function effectiveOffset() {
  return state.offsetMs + (state.autoOffsetMs || 0);
}

function updateLyric() {
  if (state.lyrics.length === 0) return;

  // 每次更新前若还没校准过，先校准一次
  if (!state.calibrated && audio.duration > 0) {
    if (settings.autoCalibrate !== false) calibrateLyrics();
    state.calibrated = true;
  }

  const pos = audio.currentTime * 1000 - effectiveOffset();
  let idx = -1;
  for (let i = 0; i < state.lyrics.length; i++) {
    if (state.lyrics[i].timeMs <= pos) idx = i;
    else break;
  }
  // 音频已经播完，就不再往下推歌词，避免出现「唱完了还在走」
  if (audio.duration > 0 && audio.currentTime >= audio.duration - 0.25) {
    idx = state.lyrics.length - 1;
  }
  if (idx === state.activeLyricIdx) return;
  state.activeLyricIdx = idx;

  const box = $('lyricBox');
  const prev = box.querySelector('.lyric-line.active');
  if (prev) prev.classList.remove('active');
  if (idx >= 0) {
    const el = box.querySelector(`.lyric-line[data-idx="${idx}"]`);
    if (el) {
      el.classList.add('active');
      const boxRect = box.getBoundingClientRect();
      const elRect = el.getBoundingClientRect();
      const delta = elRect.top - boxRect.top - boxRect.height / 2 + elRect.height / 2;
      box.scrollTo({ top: box.scrollTop + delta, behavior: 'smooth' });
    }
  }
}

// ============ 播放控制 ============
function updatePlayBtn() {
  $('btnPlay').textContent = state.playing ? '⏸' : '▶';
}

function togglePlay() {
  if (!state.currentSong) {
    if (state.songs.length > 0) playIndex(0);
    else toast('请先选择一个榜单');
    return;
  }
  if (audio.paused) {
    audio.play().then(() => {
      state.playing = true;
      updatePlayBtn();
    }).catch((e) => toast('播放失败：' + e.message));
  } else {
    audio.pause();
    state.playing = false;
    updatePlayBtn();
  }
}

function playNext() {
  if (state.songs.length === 0) return;
  const next = state.currentIndex + 1;
  if (next >= state.songs.length) {
    toast('已经是最后一首');
    return;
  }
  playIndex(next);
}

function playPrev() {
  if (state.songs.length === 0) return;
  const prev = state.currentIndex - 1;
  if (prev < 0) {
    toast('已经是第一首');
    return;
  }
  playIndex(prev);
}

// ============ 进度条 ============
function updateProgress() {
  const dur = audio.duration || 0;
  const cur = audio.currentTime || 0;
  const pct = dur > 0 ? (cur / dur) * 100 : 0;
  $('progressFill').style.width = pct + '%';
  $('progressDot').style.left = pct + '%';
  $('curTime').textContent = fmtTime(cur * 1000);
  $('totTime').textContent = fmtTime(dur * 1000);
  updateLyric();
  if (state.playing) requestAnimationFrame(updateProgress);
  else scheduleProgressWhenPlaying();
}

function scheduleProgressWhenPlaying() {
  cancelAnimationFrame(lyricRaf);
  lyricRaf = requestAnimationFrame(() => {
    if (state.playing) updateProgress();
    else scheduleProgressWhenPlaying();
  });
}

function startProgressLoop() {
  cancelAnimationFrame(lyricRaf);
  requestAnimationFrame(updateProgress);
}

function seekToClientX(clientX) {
  const track = $('progressTrack');
  const rect = track.getBoundingClientRect();
  const ratio = Math.min(1, Math.max(0, (clientX - rect.left) / rect.width));
  const dur = audio.duration || 0;
  if (dur > 0) {
    audio.currentTime = ratio * dur;
    state.activeLyricIdx = -1;
    updateProgress();
  }
}

// ============ 缓存 ============
async function refreshCacheInfo() {
  try {
    const s = await window.mf.cacheStats();
    $('cacheInfo').textContent = `已缓存 ${s.count} 首\n共 ${s.sizeMB} MB\n${s.keepDays} 天未播放自动清理`;
  } catch (_) {}
}

// ============ 事件绑定 ============
function bindEvents() {
  $('btnPlay').addEventListener('click', togglePlay);
  $('btnPrev').addEventListener('click', playPrev);
  $('btnNext').addEventListener('click', playNext);

  $('btnSearch').addEventListener('click', doSearch);
  $('searchInput').addEventListener('keydown', (e) => {
    if (e.key === 'Enter') doSearch();
  });

  $('btnRefresh').addEventListener('click', () => {
    if (state.currentSection) loadChart(state.currentSection.id, true);
  });

  $('btnClearCache').addEventListener('click', async () => {
    const r = await window.mf.clearCache();
    toast(`已清除 ${r.removed} 个缓存文件`);
    refreshCacheInfo();
  });

  // 进度条
  const track = $('progressTrack');
  let dragging = false;
  track.addEventListener('mousedown', (e) => {
    dragging = true;
    seekToClientX(e.clientX);
  });
  window.addEventListener('mousemove', (e) => {
    if (dragging) seekToClientX(e.clientX);
  });
  window.addEventListener('mouseup', () => { dragging = false; });

  // 音量
  const vol = $('volume');
  vol.addEventListener('input', () => {
    audio.volume = vol.value / 100;
    $('btnMute').textContent = audio.volume === 0 ? '🔇' : '🔊';
    saveState();
  });
  $('btnMute').addEventListener('click', () => {
    if (audio.volume > 0) {
      audio.dataset.prevVol = String(audio.volume);
      audio.volume = 0;
      vol.value = 0;
      $('btnMute').textContent = '🔇';
    } else {
      const v = Number(audio.dataset.prevVol || 0.8);
      audio.volume = v;
      vol.value = String(v * 100);
      $('btnMute').textContent = '🔊';
    }
    saveState();
  });

  // 下载当前歌曲
  $('btnDownload').addEventListener('click', () => doDownload(state.currentSong));

  // 歌词偏移
  $('btnOffsetUp').addEventListener('click', () => changeOffset(-100));
  $('btnOffsetDown').addEventListener('click', () => changeOffset(100));

  // 音频事件
  audio.addEventListener('timeupdate', () => {
    if (!state.playing) updateProgress();
  });
  audio.addEventListener('play', () => {
    state.playing = true;
    updatePlayBtn();
    startProgressLoop();
  });
  audio.addEventListener('pause', () => {
    state.playing = false;
    updatePlayBtn();
    saveState();
  });
  audio.addEventListener('ended', () => {
    state.playing = false;
    updatePlayBtn();
    // 自动下一首（受设置开关控制）
    if (!settings.autoNext) {
      toast('播放结束');
      return;
    }
    if (state.currentIndex + 1 < state.songs.length) {
      playIndex(state.currentIndex + 1);
    } else {
      toast('榜单播放完毕');
    }
  });
  audio.addEventListener('error', () => {
    if (!audio.src) return;
    console.error('audio error', audio.error);
    toast('音频加载失败');
  });

  // 窗口按钮
  $('btnMin').addEventListener('click', () => window.mf.minimize());
  $('btnMax').addEventListener('click', () => window.mf.maximize());
  $('btnClose').addEventListener('click', () => window.mf.close());

  // 快捷键
  window.addEventListener('keydown', (e) => {
    if (e.target.tagName === 'INPUT') return;
    if (e.code === 'Space') { e.preventDefault(); togglePlay(); }
    else if (e.code === 'ArrowRight' && e.ctrlKey) playNext();
    else if (e.code === 'ArrowLeft' && e.ctrlKey) playPrev();
  });

  // 退出前保存
  window.addEventListener('beforeunload', saveState);
  setInterval(saveState, 5000);
}

function changeOffset(delta) {
  state.offsetMs += delta;
  $('offsetLabel').textContent = (state.offsetMs / 1000).toFixed(1) + 's';
  state.activeLyricIdx = -1;
  updateLyric();
  saveState();
}

async function doSearch() {
  const kw = $('searchInput').value.trim();
  if (!kw) return toast('请输入歌名或歌手');
  state.currentSection = { id: 'search', name: '搜索结果' };
  document.querySelectorAll('.section-item').forEach((el) => el.classList.remove('active'));
  $('listTitle').textContent = '搜索结果';
  $('listSub').textContent = kw;
  $('songList').innerHTML = '<div class="loading">搜索中…</div>';
  try {
    const res = await window.mf.search(kw);
    state.songs = res.list || [];
    renderSongs();
    $('listSub').textContent = `「${kw}」共 ${state.songs.length} 首`;
    saveState();
  } catch (e) {
    $('songList').innerHTML = `<div class="loading">搜索失败：${e.message || e}</div>`;
  }
}


// ==================== 设置 ====================
const SETTINGS_KEY = 'melodyfinder_desktop_settings';

const settings = {
  downloadDir: '',
  openAfterDownload: true,
  autoCalibrate: true,
  autoNext: true,
};

function loadSettings() {
  try {
    const raw = localStorage.getItem(SETTINGS_KEY);
    if (raw) Object.assign(settings, JSON.parse(raw));
  } catch (_) {}
  $('dlDirText').textContent = settings.downloadDir || '尚未设置（将每次询问）';
  $('chkOpenAfterDownload').checked = settings.openAfterDownload;
  $('chkAutoCalibrate').checked = settings.autoCalibrate;
  $('chkAutoNext').checked = settings.autoNext;
}

function saveSettings() {
  try {
    localStorage.setItem(SETTINGS_KEY, JSON.stringify(settings));
  } catch (_) {}
}

function openSettings() {
  $('settingsModal').classList.remove('hidden');
  $('settingsVolume').value = String(Math.round(audio.volume * 100));
  $('volText').textContent = Math.round(audio.volume * 100) + '%';
  window.mf.cacheStats().then((s) => {
    $('settingsCacheInfo').textContent = `${s.count} 首 · ${s.sizeMB} MB`;
  }).catch(() => {});
}

function closeSettings() {
  $('settingsModal').classList.add('hidden');
}

function bindSettings() {
  $('btnOpenSettings').addEventListener('click', openSettings);
  $('btnCloseSettings').addEventListener('click', closeSettings);
  $('settingsModal').addEventListener('click', (e) => {
    if (e.target.id === 'settingsModal') closeSettings();
  });

  $('btnChooseDir').addEventListener('click', async () => {
    const dir = await window.mf.chooseDir();
    if (dir) {
      settings.downloadDir = dir;
      $('dlDirText').textContent = dir;
      saveSettings();
      toast('下载目录已设置');
    }
  });

  $('chkOpenAfterDownload').addEventListener('change', (e) => {
    settings.openAfterDownload = e.target.checked;
    saveSettings();
  });
  $('chkAutoCalibrate').addEventListener('change', (e) => {
    settings.autoCalibrate = e.target.checked;
    if (!settings.autoCalibrate) {
      state.autoOffsetMs = 0;
      state.calibrated = true;
    } else {
      state.calibrated = false;
    }
    state.activeLyricIdx = -1;
    updateLyric();
    saveSettings();
  });
  $('chkAutoNext').addEventListener('change', (e) => {
    settings.autoNext = e.target.checked;
    saveSettings();
  });

  $('settingsVolume').addEventListener('input', (e) => {
    const v = Number(e.target.value);
    audio.volume = v / 100;
    $('volume').value = String(v);
    $('volText').textContent = v + '%';
    saveSettings();
    saveState();
  });

  $('btnClearCache2').addEventListener('click', async () => {
    const r = await window.mf.clearCache();
    toast(`已清除 ${r.removed} 个缓存文件`);
    refreshCacheInfo();
    const s = await window.mf.cacheStats();
    $('settingsCacheInfo').textContent = `${s.count} 首 · ${s.sizeMB} MB`;
  });
}

// ==================== 下载管理 ====================
const DL_KEY = 'melodyfinder_desktop_downloads';
let downloadRecords = [];

function loadDownloads() {
  try {
    const raw = localStorage.getItem(DL_KEY);
    if (raw) downloadRecords = JSON.parse(raw);
  } catch (_) {
    downloadRecords = [];
  }
}

function saveDownloads() {
  try {
    localStorage.setItem(DL_KEY, JSON.stringify(downloadRecords.slice(0, 100)));
  } catch (_) {}
}

function renderDownloads() {
  const box = $('downloadList');
  if (downloadRecords.length === 0) {
    box.innerHTML = '<div class="loading">还没有下载记录</div>';
    return;
  }
  box.innerHTML = '';
  for (const r of downloadRecords) {
    const item = document.createElement('div');
    item.className = 'dl-item';

    const top = document.createElement('div');
    top.className = 'dl-item-top';
    const name = document.createElement('div');
    name.className = 'dl-name';
    name.textContent = r.name;
    const st = document.createElement('div');
    st.className = 'dl-status';
    st.textContent = r.ok ? '已完成' : r.pending ? `${r.pct || 0}%` : '失败';
    top.appendChild(name);
    top.appendChild(st);

    const bar = document.createElement('div');
    bar.className = 'dl-bar';
    const fill = document.createElement('div');
    fill.className = 'dl-bar-fill';
    fill.style.width = (r.ok ? 100 : r.pct || 0) + '%';
    fill.style.background = r.ok ? 'var(--accent)' : r.pending ? 'var(--accent)' : '#d33';
    bar.appendChild(fill);

    item.appendChild(top);
    item.appendChild(bar);

    if (r.path) {
      const p = document.createElement('div');
      p.className = 'dl-path';
      p.textContent = r.path;
      item.appendChild(p);

      if (r.ok) {
        const open = document.createElement('span');
        open.className = 'dl-open';
        open.textContent = '在文件夹中显示';
        open.addEventListener('click', () => window.mf.openPath(r.path));
        item.appendChild(open);
      }
    }
    box.appendChild(item);
  }
}

function openDownloads() {
  renderDownloads();
  $('downloadsModal').classList.remove('hidden');
}

function closeDownloads() {
  $('downloadsModal').classList.add('hidden');
}

function bindDownloads() {
  $('btnOpenDownloads').addEventListener('click', openDownloads);
  $('btnCloseDownloads').addEventListener('click', closeDownloads);
  $('downloadsModal').addEventListener('click', (e) => {
    if (e.target.id === 'downloadsModal') closeDownloads();
  });

  window.mf.onDownloadProgress((data) => {
    const rec = downloadRecords.find((r) => r.name === data.title && r.pending);
    if (rec) {
      rec.pct = data.pct;
      saveDownloads();
      if (!$('downloadsModal').classList.contains('hidden')) renderDownloads();
    }
  });
}

async function doDownload(song) {
  if (!song) return toast('没有选中的歌曲');
  const name = `${song.title} - ${song.artist}`;

  // 先占位一条记录
  const rec = { name, pct: 0, pending: true, ok: false, path: '', time: Date.now() };
  downloadRecords.unshift(rec);
  saveDownloads();

  toast('开始下载：' + song.title);
  let r;
  try {
    r = await window.mf.download(song, settings.downloadDir);
  } catch (e) {
    r = { ok: false, reason: String(e && e.message ? e.message : e) };
  }

  rec.pending = false;
  if (r.ok) {
    rec.ok = true;
    rec.path = r.path;
    rec.pct = 100;
    toast('已保存 MP3：' + r.path);
    if (settings.openAfterDownload) {
      window.mf.openPath(r.path);
    }
  } else {
    rec.ok = false;
    rec.pct = 0;
    if (r.reason === 'canceled') {
      toast('已取消');
      downloadRecords = downloadRecords.filter((x) => x !== rec);
    } else {
      toast('下载失败：' + r.reason);
    }
  }
  saveDownloads();
  if (!$('downloadsModal').classList.contains('hidden')) renderDownloads();
}

// ============ 启动 ============
async function boot() {
  bindEvents();
  loadSettings();
  bindSettings();
  loadDownloads();
  bindDownloads();
  await initSections();
  refreshCacheInfo();

  // 恢复上次状态
  const saved = loadState();
  if (saved) {
    audio.volume = typeof saved.volume === 'number' ? saved.volume : 0.8;
    $('volume').value = String(audio.volume * 100);
    state.offsetMs = saved.offsetMs || 0;
    $('offsetLabel').textContent = (state.offsetMs / 1000).toFixed(1) + 's';

    if (saved.sectionId && saved.songs?.length) {
      state.songs = saved.songs;
      state.currentSection = state.sections.find((s) => s.id === saved.sectionId) || null;
      document.querySelectorAll('.section-item').forEach((el) => {
        el.classList.toggle('active', el.dataset.id === saved.sectionId);
      });
      $('listTitle').textContent = state.currentSection?.name || '榜单';
      $('listSub').textContent = `共 ${saved.songs.length} 首（已恢复）`;

      if (typeof saved.currentIndex === 'number' && saved.currentIndex >= 0) {
        const song = saved.songs[saved.currentIndex];
        if (song) {
          state.currentIndex = saved.currentIndex;
          state.currentSong = song;
          $('nowTitle').textContent = song.title;
          $('nowArtist').textContent = song.artist || '';
          $('barTitle').textContent = song.title;
          $('barArtist').textContent = song.artist || '';
          if (saved.pos > 0) {
            $('curTime').textContent = fmtTime(saved.pos);
          }
        }
      }
      renderSongs();
      // 后台静默刷新榜单，保持最新
      if (state.currentSection?.id && state.currentSection.id !== 'search') {
        window.mf.loadChart(state.currentSection.id, false).then((res) => {
          if (res?.list?.length) {
            // 保留播放位置
            const curKey = state.currentSong ? songKey(state.currentSong) : null;
            state.songs = res.list;
            const ni = curKey ? state.songs.findIndex((s) => songKey(s) === curKey) : -1;
            if (ni >= 0) state.currentIndex = ni;
            renderSongs();
            $('listSub').textContent =
              `共 ${state.songs.length} 首` + (res.updateTime ? ` · 更新于 ${res.updateTime}` : '');
          }
        }).catch(() => {});
      }
    } else {
      // 没有保存的榜单，默认加载第一个
      if (state.sections.length > 0) loadChart(state.sections[0].id, false);
    }
  } else if (state.sections.length > 0) {
    loadChart(state.sections[0].id, false);
  }

  startProgressLoop();
}

boot();
