// MelodyFinder 后端逻辑
//
// 这里是 Android 端 MusicSource.kt / SongCatalog.kt / LyricsRepo.kt 的移植，
// 所有踩过的坑都保留：
//  1. B站要先拿 buvid3/buvid4，否则搜索 412
//  2. B站 CDN 必须带 UA + Referer + Sec-Fetch-Mode: navigate，否则 403
//  3. B站 duration 是 "5:21" 字符串，不是数字
//  4. 歌词优先 QQ 音乐（录音室版），酷狗兜底
//  5. 酷狗大量只收现场版，长度对不上会整体错位

const fs = require('fs');
const path = require('path');
const fsp = require('fs/promises');
const { app } = require('electron');

// ---------------------------------------------------------------
// 通用 HTTP
// ---------------------------------------------------------------
const UA_MOBILE =
  'Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/123.0.0.0 Mobile Safari/537.36';
const UA_DESKTOP =
  'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/123.0.0.0 Safari/537.36';

async function httpGet(url, headers = {}, timeoutMs = 20000) {
  const ctrl = new AbortController();
  const timer = setTimeout(() => ctrl.abort(), timeoutMs);
  try {
    const res = await fetch(url, { headers, signal: ctrl.signal, redirect: 'follow' });
    if (!res.ok) throw new Error(`HTTP ${res.status} ${url}`);
    return await res.text();
  } finally {
    clearTimeout(timer);
  }
}

async function httpJson(url, headers = {}) {
  const text = await httpGet(url, headers);
  return JSON.parse(text);
}

function enc(s) {
  return encodeURIComponent(String(s));
}

// ---------------------------------------------------------------
// B 站
// ---------------------------------------------------------------
const bili = {
  cookie: '',
  warmed: false,
  searchCache: new Map(),
  viewCache: new Map(),
  streamCache: new Map(),
};

async function warmBilibili() {
  if (bili.warmed && bili.cookie) return;
  try {
    const j = await httpJson('https://api.bilibili.com/x/frontend/finger/spi', {
      'User-Agent': UA_MOBILE,
      Referer: 'https://www.bilibili.com/',
    });
    const b3 = j?.data?.b_3 || '';
    const b4 = j?.data?.b_4 || '';
    if (b3) {
      bili.cookie = `buvid3=${b3}; buvid4=${b4}`;
      bili.warmed = true;
    }
  } catch (_) {
    // 拿不到就下次再试，不要永久标记为已预热
    bili.warmed = false;
  }
}

function biliHeaders(extra = {}) {
  const h = {
    'User-Agent': UA_MOBILE,
    Referer: 'https://search.bilibili.com/',
    Origin: 'https://www.bilibili.com',
    Accept: 'application/json, text/plain, */*',
    'Accept-Language': 'zh-CN,zh;q=0.9,en;q=0.8',
    ...extra,
  };
  if (bili.cookie) h.Cookie = bili.cookie;
  return h;
}

/** B 站返回的 duration 可能是 "5:21" 或秒数，统一成分毫秒 */
function parseBiliDuration(v) {
  if (v == null) return 0;
  if (typeof v === 'number') return Math.round(v * 1000);
  const s = String(v).trim();
  if (/^\d+$/.test(s)) return parseInt(s, 10) * 1000;
  const parts = s.split(':').map((x) => parseInt(x, 10) || 0);
  if (parts.length === 2) return (parts[0] * 60 + parts[1]) * 1000;
  if (parts.length === 3) return (parts[0] * 3600 + parts[1] * 60 + parts[2]) * 1000;
  return 0;
}

// B 站会风控：连续请求会返回 412。这里做三件事：
//   1) 请求之间至少间隔 350ms
//   2) 412 时刷新 Cookie 并指数退避重试
//   3) 仍失败就抛出可识别的错误，由上层降级
let biliLastReqAt = 0;

function sleep(ms) {
  return new Promise((r) => setTimeout(r, ms));
}

async function biliThrottle() {
  const gap = Date.now() - biliLastReqAt;
  const min = 350;
  if (gap < min) await sleep(min - gap);
  biliLastReqAt = Date.now();
}

async function biliRequest(url, maxRetry = 4) {
  let lastErr = null;
  for (let attempt = 0; attempt < maxRetry; attempt++) {
    await biliThrottle();
    try {
      return await httpJson(url, biliHeaders());
    } catch (e) {
      lastErr = e;
      const msg = String(e && e.message ? e.message : e);
      if (msg.includes('412') || msg.includes('403')) {
        // 风控：清掉 Cookie 重新申请，并退避
        bili.cookie = '';
        bili.warmed = false;
        await sleep(1200 * (attempt + 1) + Math.random() * 600);
        try {
          await warmBilibili();
        } catch (_) {}
        continue;
      }
      // 其他错误也稍等再试
      await sleep(400 * (attempt + 1));
    }
  }
  throw lastErr || new Error('B站请求失败');
}

async function biliSearchPage(keyword, page) {
  await warmBilibili();
  // 注意：/search/type 接口风控极严，连续请求直接返回
  //   {"code":-412,"message":"request was banned"}
  // 而 /search/all/v2 几乎不封，结果结构里 video 分组同样是数组，改用它。
  const url =
    'https://api.bilibili.com/x/web-interface/search/all/v2?' +
    `keyword=${enc(keyword)}&page=${page}`;
  const j = await biliRequest(url);
  if (j.code !== 0) throw new Error(j.message || 'B站搜索暂不可用');

  const groups = j?.data?.result || [];
  for (const g of groups) {
    if (g.result_type === 'video') {
      return (g.data || []).filter(Boolean);
    }
  }
  return [];
}

/** 搜索 B 站，返回候选音源 */
async function searchBilibili(keyword) {
  const key = keyword.trim();
  if (bili.searchCache.has(key)) return bili.searchCache.get(key);

  const entries = [...(await biliSearchPage(key, 1)), ...(await biliSearchPage(key, 2))];
  const out = [];
  const seen = new Set();
  for (const item of entries) {
    const bvid = item.bvid || String(item.aid || '');
    let pageUrl = item.arcurl || (bvid ? `https://www.bilibili.com/video/${bvid}` : '');
    if (!pageUrl) continue;
    pageUrl = pageUrl.replace(/^http:/, 'https:');
    if (seen.has(pageUrl)) continue;
    seen.add(pageUrl);

    let title = String(item.title || '').replace(/<[^>]*>/g, '').trim();
    if (!title) title = `B站音乐视频（${bvid || '未知'}）`;
    let artist = String(item.author || item?.owner?.name || '').trim();
    if (!artist) artist = 'B站创作者';

    out.push({
      id: bvid || pageUrl,
      title,
      artist,
      plat: '哔哩哔哩',
      pageUrl,
      durationMs: parseBiliDuration(item.duration),
    });
  }
  const result = out.slice(0, 40);
  bili.searchCache.set(key, result);
  return result;
}

/** 取该视频的 cid 等信息 */
async function biliResolveData(bvid) {
  if (bili.viewCache.has(bvid)) return bili.viewCache.get(bvid);
  await warmBilibili();
  const view = await biliRequest(
    `https://api.bilibili.com/x/web-interface/view?bvid=${enc(bvid)}`
  );
  if (view.code !== 0) throw new Error(view.message || 'B站视频信息获取失败');
  const cid = view?.data?.cid;
  const data = { cid, bvid };
  bili.viewCache.set(bvid, data);
  return data;
}

/**
 * 解析出可播放的音频流地址。
 * fnval=4048 才包含 DASH，30280 = 192k AAC。
 */
async function biliResolveStream(track) {
  const cacheKey = track.id || track.pageUrl;
  const cached = bili.streamCache.get(cacheKey);
  if (cached && Date.now() - cached.t < 20 * 60 * 1000) return cached.stream;

  const bvid = track.id;
  const { cid } = await biliResolveData(bvid);
  const url =
    `https://api.bilibili.com/x/player/playurl?bvid=${enc(bvid)}&cid=${cid}` +
    `&fnval=4048&fourk=1&platform=html5&high_quality=1`;
  const j = await biliRequest(url);
  if (j.code !== 0) throw new Error(j.message || '无法获取播放地址');

  const dash = j?.data?.dash;
  let streamUrl = '';
  if (dash?.audio?.length) {
    // 挑码率最高的
    const best = dash.audio.reduce((a, b) =>
      (b.bandwidth || b.id || 0) > (a.bandwidth || a.id || 0) ? b : a
    );
    streamUrl = best.baseUrl || best.base_url || '';
  } else if (j?.data?.durl?.[0]?.url) {
    streamUrl = j.data.durl[0].url;
  }
  if (!streamUrl) throw new Error('该视频没有可用音轨');

  const stream = {
    url: streamUrl,
    referer: track.pageUrl,
    durationMs: track.durationMs || 0,
  };
  bili.streamCache.set(cacheKey, { stream, t: Date.now() });
  return stream;
}

/** 音频流请求头：CDN 只认这组 */
function streamHeaders(referer) {
  return {
    'User-Agent': UA_DESKTOP,
    Accept: 'text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8',
    'Accept-Language': 'en-us,en;q=0.5',
    'Sec-Fetch-Mode': 'navigate',
    Referer: referer || 'https://www.bilibili.com/',
  };
}

// ---------------------------------------------------------------
// 歌名清洗与匹配
// ---------------------------------------------------------------
function cleanTitle(raw) {
  let s = String(raw || '');
  s = s.replace(/【[^】]*】/g, ' ');
  s = s.replace(/\[[^\]]*\]/g, ' ');
  s = s.replace(/\([^)]*\)/g, ' ');
  s = s.replace(/（[^）]*）/g, ' ');
  s = s.replace(/(官方|MV|高清|无损|完整版|现场版|翻唱|伴奏|纯音乐|动态歌词|1080P|4K)/gi, ' ');
  s = s.replace(/[|｜/\\]/g, ' ');
  s = s.replace(/\s+/g, ' ').trim();
  return s || String(raw || '').trim();
}

/** 判断标题是否像合集/串烧，这类不该匹配单曲 */
function looksLikeCompilation(title) {
  const t = String(title || '');
  return /(合集|串烧|连播|歌单|一小时|1小时|30首|50首|100首|纯享版|精选)/.test(t);
}

function norm(s) {
  return String(s || '').toLowerCase().replace(/\s+/g, '');
}

function durationDiffMs(a, b) {
  if (!a || !b) return Number.MAX_SAFE_INTEGER;
  return Math.abs(a - b);
}

/**
 * 为榜单歌曲找到最合适的 B 站音源。
 * 关键：必须校验「歌名 + 歌手」，并按时长排序，避免匹配到翻唱/现场。
 */
// 非歌曲内容（器乐谱 / 教学 / 游戏谱等），匹配时一律排除
const NOT_A_SONG =
  /(鼓谱|琴谱|光遇|谱子|简谱|教学|教程|指弹|口琴|古筝|二胡|小提琴|萨克斯|和弦|打谱|扒谱|cover|翻唱|伴奏|纯音乐|八音盒|鬼畜|reaction|解说|盘点)/i;

async function matchSources(song, maxDiffMs = 12000) {
  const wantTitle = cleanTitle(song.title);
  const wantArtist = String(song.artist || '').trim();
  const wantDur = song.durationMs || 0;

  // 多轮搜索：先精确（歌名+歌手），再逐步放宽
  //  1) 歌名 + 歌手
  //  2) 只有歌名
  //  3) 歌名 + "歌曲"（召唤以歌名命名的视频）
  const queries = [];
  if (wantTitle && wantArtist) queries.push(`${wantTitle} ${wantArtist}`);
  if (wantTitle) queries.push(wantTitle);
  if (wantTitle && wantTitle.length <= 6) queries.push(`${wantTitle} 歌曲`);

  let candidates = [];
  for (const q of queries) {
    try {
      const got = await searchBilibili(q);
      if (got.length > 0) {
        candidates = got;
        break;
      }
    } catch (_) {}
  }

  const scored = [];
  for (const c of candidates) {
    if (looksLikeCompilation(c.title)) continue;

    const t = norm(cleanTitle(c.title));
    const wantN = norm(wantTitle);
    // 标题必须包含歌名
    if (!t.includes(wantN)) continue;
    // 歌名必须占标题的合理比例，避免匹配到只有部分歌名的长标题视频
    const extra = t.length - wantN.length;
    if (wantN.length >= 3 && extra > wantN.length * 3 + 12) continue;
    // 歌手必须出现在标题或作者里（榜单没给歌手时跳过这项校验）
    if (wantArtist) {
      const aN = norm(wantArtist);
      const hay = norm(c.title + ' ' + c.artist);
      // 支持「吴青峰/某某」这种多歌手的部分匹配
      const parts = String(wantArtist).split(/[\/&、,，]+/).map(norm).filter(Boolean);
      const ok = hay.includes(aN) || parts.some((q) => q && hay.includes(q));
      if (!ok) continue;
    }
    // 排除非歌曲内容
    if (NOT_A_SONG.test(c.title)) continue;
    // 排除明显变形版本
    if (/(8d|环绕声|夜店|蹦迪|dj版|dj\s*remix|加速版|减速版)/i.test(c.title)) continue;

    // 榜单没给时长时不做时长过滤，避免全部候选被排除
    const diff =
      wantDur && c.durationMs ? durationDiffMs(c.durationMs, wantDur) : 0;
    if (wantDur && c.durationMs && diff > maxDiffMs) continue;

    scored.push({ ...c, diff });
  }

  scored.sort((a, b) => a.diff - b.diff);

  // 兜底：榜单里的歌手信息有时是错的（例如「热爱就一起」标成王力宏，
  // 实际是邓紫棋 & 王嘉尔）。带歌手搜不到时，放弃歌手约束再试一次，
  // 否则这首歌永远播不了。
  if (scored.length === 0 && wantArtist && wantTitle) {
    let loose = [];
    try {
      loose = await searchBilibili(wantTitle);
    } catch (_) {}
    for (const c of loose) {
      if (looksLikeCompilation(c.title)) continue;
      const t = norm(cleanTitle(c.title));
      const wantN = norm(wantTitle);
      if (!t.includes(wantN)) continue;
      if (NOT_A_SONG.test(c.title)) continue;
      if (/(8d|环绕声|夜店|蹦迪|dj版|dj\s*remix|加速版|减速版)/i.test(c.title)) continue;
      const diff =
        wantDur && c.durationMs ? durationDiffMs(c.durationMs, wantDur) : 0;
      if (wantDur && c.durationMs && diff > maxDiffMs) continue;
      loose.push && scored.push({ ...c, diff: diff + 5000, loose: true });
    }
    scored.sort((a, b) => a.diff - b.diff);
  }

  return scored;
}

/** 解析一首歌的播放流 */
async function resolveSong(song) {
  const cands = await matchSources(song);
  if (cands.length === 0) throw new Error('没有找到匹配的音源');

  let lastErr = null;
  for (const c of cands.slice(0, 5)) {
    try {
      const stream = await biliResolveStream(c);
      return { stream, source: c };
    } catch (e) {
      lastErr = e;
    }
  }
  throw lastErr || new Error('音源解析失败');
}

// ---------------------------------------------------------------
// 榜单（QQ 音乐）
// ---------------------------------------------------------------
const QQ_SECTIONS = [
  { id: 'qq26', name: '热歌榜', topid: 26 },
  { id: 'qq4', name: '流行指数', topid: 4 },
  { id: 'qq27', name: '新歌榜', topid: 27 },
  { id: 'qq5', name: '内地榜', topid: 5 },
  { id: 'qq59', name: '香港地区榜', topid: 59 },
  { id: 'qq61', name: '台湾地区榜', topid: 61 },
  { id: 'qq62', name: '飙升榜', topid: 62 },
  { id: 'qq3', name: '欧美榜', topid: 3 },
  { id: 'qq17', name: '日语榜', topid: 17 },
  { id: 'qq16', name: '韩语榜', topid: 16 },
  { id: 'qq60', name: '抖音热歌', topid: 60 },
  { id: 'qq29', name: '影视金曲', topid: 29 },
  { id: 'qq65', name: '国风热歌', topid: 65 },
  { id: 'qq36', name: 'K歌金曲', topid: 36 },
  { id: 'qq57', name: '电音榜', topid: 57 },
  { id: 'qq58', name: '说唱榜', topid: 58 },
];

const MEM_CACHE = new Map();
const MEM_TTL = 30 * 60 * 1000;

function sections() {
  return QQ_SECTIONS.map((s) => ({ id: s.id, name: s.name }));
}

async function loadQQ(topid, force) {
  const key = `qq${topid}`;
  const hit = MEM_CACHE.get(key);
  if (!force && hit && Date.now() - hit.t < MEM_TTL) {
    return hit.list;
  }

  const url =
    'https://c.y.qq.com/v8/fcg-bin/fcg_v8_toplist_cp.fcg?' +
    `topid=${topid}&format=json&page=1&type=top&song_begin=0&song_num=100` +
    '&tpl=3&inCharset=utf8&outCharset=utf-8&notice=0&platform=yqq&needNewCode=0';

  const j = await httpJson(url, { 'User-Agent': UA_DESKTOP, Referer: 'https://y.qq.com/' });
  if (j.code !== 0) throw new Error(j.msg || '榜单加载失败');

  const arr = j.songlist || [];
  const list = [];
  for (const item of arr) {
    const d = item.data;
    if (!d) continue;
    const name = String(d.songname || '').trim();
    if (!name) continue;
    const singers = (d.singer || []).map((s) => s.name).filter(Boolean).join('/');
    list.push({
      title: name,
      artist: singers,
      album: String(d.albumname || ''),
      durationMs: Number(d.interval || 0) * 1000,
      chart: key,
    });
  }
  if (list.length === 0) throw new Error('榜单无有效单曲');

  // update_time 可能是 "2026-12-24" 或 "2017_37" 这种怪格式，只认标准日期
  let updateTime = String(j.update_time || '');
  let stale = false;
  const m = updateTime.match(/^(\d{4})-(\d{2})-(\d{2})$/);
  if (m) {
    const t = Date.parse(updateTime);
    if (!isNaN(t) && Date.now() - t > 30 * 24 * 3600 * 1000) {
      stale = true; // 超过 30 天没更新
    }
  } else if (updateTime) {
    // 非标准格式（如 2017_37），当作不可信
    updateTime = '';
  }
  const result = { list, updateTime, count: list.length, stale };
  MEM_CACHE.set(key, { list: result, t: Date.now() });
  return result;
}

async function loadChart(sectionId, force) {
  const sec = QQ_SECTIONS.find((s) => s.id === sectionId);
  if (!sec) throw new Error('未知榜单');
  return await loadQQ(sec.topid, force);
}

// ---------------------------------------------------------------
// 搜索（QQ 音乐曲库）
// ---------------------------------------------------------------
async function search(keyword) {
  const kw = String(keyword || '').trim();
  if (!kw) return { list: [] };
  const url =
    'https://c.y.qq.com/soso/fcgi-bin/client_search_cp?' +
    `p=1&n=30&w=${enc(kw)}&format=json&cr=1&new_json=1`;
  const j = await httpJson(url, { 'User-Agent': UA_DESKTOP, Referer: 'https://y.qq.com/' });
  const songs = j?.data?.song?.list || [];
  const list = songs.map((s) => ({
    title: String(s.title || s.name || '').trim(),
    artist: (s.singer || []).map((x) => x.name).join('/'),
    album: String(s.album?.name || ''),
    durationMs: Number(s.interval || 0) * 1000,
    chart: 'search',
    mid: s.mid,
  })).filter((s) => s.title);
  return { list };
}

// ---------------------------------------------------------------
// 歌词：QQ 优先，酷狗兜底
// ---------------------------------------------------------------
function parseLrc(raw) {
  const out = [];
  const lines = String(raw || '').split(/\r?\n/);
  for (const line of lines) {
    const m = line.match(/^\[(\d{1,3}):(\d{1,2})(?:[.:](\d{1,3}))?\]\s*(.*)$/);
    if (!m) continue;
    const mm = parseInt(m[1], 10);
    const ss = parseInt(m[2], 10);
    let frac = m[3] || '0';
    // 关键坑：.5 要 ×100，.50 要 ×10，.500 直接用
    frac = frac.padEnd(3, '0').slice(0, 3);
    const ms = mm * 60000 + ss * 1000 + parseInt(frac, 10);
    const text = (m[4] || '').trim();
    if (!text) continue;
    if (/^(\[|【)(ti|ar|al|by|offset|kana)(:|】|\])/.test(text)) continue;
    out.push({ timeMs: ms, text });
  }
  out.sort((a, b) => a.timeMs - b.timeMs);
  return out;
}

async function lyricsFromQQ(song) {
  const q = enc(`${song.title} ${song.artist}`);
  const searchUrl =
    'https://c.y.qq.com/soso/fcgi-bin/client_search_cp?' +
    `p=1&n=20&w=${q}&format=json&cr=1&new_json=1`;
  const sj = await httpJson(searchUrl, { 'User-Agent': UA_DESKTOP, Referer: 'https://y.qq.com/' });
  const songs = sj?.data?.song?.list || [];

  let best = null;
  let bestDiff = Number.MAX_SAFE_INTEGER;
  for (const s of songs) {
    const title = String(s.title || s.name || '');
    const singers = (s.singer || []).map((x) => x.name).join('/');
    // 排除现场/Live/伴奏等
    if (/(现场|live|演唱会|纯享|伴奏|翻唱|cover|氛围|加速|钢琴|吉他|dj)/i.test(title)) continue;
    if (norm(song.artist) && !norm(singers).includes(norm(song.artist))) continue;
    if (!norm(title).includes(norm(cleanTitle(song.title)))) continue;

    const diff = song.durationMs ? Math.abs(Number(s.interval || 0) * 1000 - song.durationMs) : 0;
    if (song.durationMs && diff > 20000) continue;
    if (diff < bestDiff) {
      bestDiff = diff;
      best = s;
    }
  }
  if (!best) return null;

  const lrcUrl =
    'https://c.y.qq.com/lyric/fcgi-bin/fcg_query_lyric_new.fcg?' +
    `songmid=${best.mid}&format=json&nobase64=1&g_tk=5381&loginUin=0&hostUin=0` +
    '&inCharset=utf8&outCharset=utf-8&notice=0&platform=yqq&needNewCode=0';
  const lj = await httpJson(lrcUrl, {
    'User-Agent': UA_DESKTOP,
    Referer: 'https://y.qq.com/portal/player.html',
  });
  const lines = parseLrc(lj.lyric || '');
  if (lines.length < 8) return null;
  return { lines, source: 'QQ音乐', matched: best.title, album: best.album?.name || '' };
}

async function lyricsFromKugou(song) {
  const kw = enc(`${song.artist}-${cleanTitle(song.title)}`);
  const url =
    'https://lyrics.kugou.com/search?ver=1&man=yes&client=mobi' +
    `&keyword=${kw}&duration=${song.durationMs || 0}&hash=`;
  const j = await httpJson(url, { 'User-Agent': UA_MOBILE, Referer: 'https://www.kugou.com/' });
  const cands = j.candidates || [];
  if (cands.length === 0) return null;

  const c = cands[0];
  const dl =
    'https://lyrics.kugou.com/download?ver=1&client=pc' +
    `&id=${c.id}&accesskey=${enc(c.accesskey)}&fmt=lrc&charset=utf8`;
  const dj = await httpJson(dl, { 'User-Agent': UA_MOBILE, Referer: 'https://www.kugou.com/' });
  if (!dj.content) return null;
  const raw = Buffer.from(dj.content, 'base64').toString('utf8');
  const lines = parseLrc(raw);
  if (lines.length < 8) return null;
  return { lines, source: '酷狗音乐', matched: c.song || '', album: '' };
}

async function fetchLyrics(song) {
  // QQ 优先：音源本身就来自 QQ 榜单，录音室版对得上
  try {
    const r = await lyricsFromQQ(song);
    if (r) return r;
  } catch (_) {}
  try {
    const r = await lyricsFromKugou(song);
    if (r) return r;
  } catch (_) {}
  return { lines: [], source: '', matched: '', album: '' };
}

// ---------------------------------------------------------------
// 缓存：每首歌一个文件，7 天不播放自动清理
// ---------------------------------------------------------------
const CACHE_KEEP_DAYS = 7;

function cacheDir() {
  const d = path.join(app.getPath('userData'), 'songcache');
  if (!fs.existsSync(d)) fs.mkdirSync(d, { recursive: true });
  return d;
}

function cacheKeyOf(song) {
  const safe = `${song.title}_${song.artist}`.replace(/[^\p{L}\p{N}_]/gu, '_').slice(0, 60);
  const h = hash32(`${song.title}|${song.artist}`).toString(36);
  return `${safe}_${h}.m4a`;
}

function hash32(s) {
  let h = 0;
  for (let i = 0; i < s.length; i++) {
    h = (h * 31 + s.charCodeAt(i)) | 0;
  }
  return Math.abs(h);
}

function cleanOldCache() {
  const dir = cacheDir();
  const deadline = Date.now() - CACHE_KEEP_DAYS * 24 * 3600 * 1000;
  let removed = 0;
  let freed = 0;
  try {
    for (const name of fs.readdirSync(dir)) {
      const full = path.join(dir, name);
      const st = fs.statSync(full);
      if (st.isFile() && st.mtimeMs < deadline) {
        freed += st.size;
        fs.unlinkSync(full);
        removed++;
      }
    }
  } catch (_) {}
  return { removed, freed };
}

function cacheStats() {
  const dir = cacheDir();
  let count = 0;
  let size = 0;
  try {
    for (const name of fs.readdirSync(dir)) {
      const st = fs.statSync(path.join(dir, name));
      if (st.isFile()) {
        count++;
        size += st.size;
      }
    }
  } catch (_) {}
  return { count, sizeMB: +(size / 1024 / 1024).toFixed(1), keepDays: CACHE_KEEP_DAYS };
}

async function clearCache() {
  const dir = cacheDir();
  let removed = 0;
  try {
    for (const name of fs.readdirSync(dir)) {
      fs.unlinkSync(path.join(dir, name));
      removed++;
    }
  } catch (_) {}
  return { removed };
}

/** 下载整首音频到指定路径 */
async function downloadSong(song, destPath, onProgress) {
  const os = require('os');
  const cands = await matchSources(song);
  if (cands.length === 0) throw new Error('没有找到匹配的音源');

  // 先下到临时文件（原始 m4a），再转码成 mp3
  const tmpM4a = path.join(
    os.tmpdir(),
    'mf_' + Date.now() + '_' + Math.random().toString(36).slice(2) + '.m4a'
  );

  let lastErr = null;
  let got = false;
  for (const c of cands.slice(0, 4)) {
    try {
      const stream = await biliResolveStream(c);
      const headers = streamHeaders(c.pageUrl);
      const res = await fetch(stream.url, { headers, redirect: 'follow' });
      if (!res.ok) throw new Error('下载失败 HTTP ' + res.status);

      const total = Number(res.headers.get('content-length') || 0);
      const reader = res.body.getReader();
      const fd = await fsp.open(tmpM4a, 'w');
      let received = 0;
      try {
        while (true) {
          const { done, value } = await reader.read();
          if (done) break;
          await fd.write(value);
          received += value.length;
          // 下载阶段占 0~70%
          if (onProgress && total > 0) {
            onProgress(Math.round((received / total) * 70));
          }
        }
      } finally {
        await fd.close();
      }
      got = true;
      break;
    } catch (e) {
      lastErr = e;
      try { fs.unlinkSync(tmpM4a); } catch (_) {}
    }
  }

  if (!got) throw lastErr || new Error('下载失败');

  // 转码成 MP3
  try {
    const { toMp3 } = require('./mp3');
    await toMp3(tmpM4a, destPath, (pct) => {
      // 转码阶段占 70~100%
      if (onProgress) onProgress(70 + Math.round(pct * 0.3));
    });
  } finally {
    try { fs.unlinkSync(tmpM4a); } catch (_) {}
  }

  cleanOldCache();
  return { bytes: fs.statSync(destPath).size, format: 'mp3' };
}

module.exports = {
  sections,
  loadChart,
  search,
  resolveSong,
  matchSources,
  fetchLyrics,
  streamHeaders,
  downloadSong,
  cacheStats,
  clearCache,
  cleanOldCache,
  parseLrc,
  cleanTitle,
};
