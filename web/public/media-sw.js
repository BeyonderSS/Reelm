// Reelm media service worker: one download feeds both the <video> and the libav.js audio decoder.
// The watch page points both at /media/f?u=<file url>; this worker answers their Range requests from one shared cache of
// blocks it fetches once (CORS from the Reelm Helper's cors() rule). Before it, a file whose audio Chrome can't play
// (E-AC-3, or a second language track) was downloaded twice, so a 9.6 Mbps 1080p needed ~19 Mbps and the decoded
// language never caught up on a 7-9 Mbps line. Any other request passes through untouched.
// Not an open proxy: only Reelm's own pages are clients, navigations and non-media requests are refused, https only,
// and every answer is a nosniff video type. No Referer, like the pages (the MovieBox CDN answers 429 to any). Anything that fails falls back to fetching the file directly.
// 512 KB blocks, 8 read ahead (4 MB in flight): opening a file reads three spots in a row (header, index at the end, seek point)
const BLOCK = 512 << 10, AHEAD = 8, CAP = 96 << 20, SMALL = 128 << 10; // block, blocks read ahead of a stream, cache bytes, small read
const files = new Map(); // url -> { size, blocks: Map<index, { buf, got (bytes arrived), done, err, wake (waiting readers), at (LRU) }> }
let held = 0, clock = 0;
const stats = { up: 0, video: 0, other: 0, fallback: 0, reqs: 0 }; const recent = []; // recent: the last 30 requests, for debugging
const T0 = Date.now(); // bytes fetched upstream, bytes served to <video> / fetch(), passthroughs

self.addEventListener("install", () => self.skipWaiting());
self.addEventListener("activate", (e) => e.waitUntil(self.clients.claim()));
self.addEventListener("message", (e) => { if (e.data === "stats") e.source?.postMessage({ type: "media-sw-stats", stats, held, files: files.size,
  recent, open: [...files.values()].map((f) => ({ size: f.size, readers: f.readers, loading: [...f.blocks.values()].filter((x) => !x.done).length })) }); });

self.addEventListener("fetch", (e) => {
  const r = e.request, u = new URL(r.url);
  if (u.origin !== location.origin || u.pathname !== "/media/f") return;
  const real = u.searchParams.get("u") ?? "";
  if (r.mode === "navigate" || !["video", "audio", ""].includes(r.destination) || !/^https:\/\//.test(real)) return e.respondWith(new Response("", { status: 403 }));
  e.respondWith(serve(real, r).catch(() => direct(real, r)));
});

/** the file straight from its host, as the element would have fetched it (an opaque answer is fine for <video>) */
function direct(real, r) {
  stats.fallback++;
  const range = r.headers.get("range");
  return fetch(real, { headers: range ? { Range: range } : {}, mode: r.destination ? "no-cors" : "cors", credentials: "omit", referrerPolicy: "no-referrer" });
}

/** the response once its headers are in (206 only) */
async function up(real, a, b, signal) {
  for (let k = 0; ; k++) { // one retry: a blip shouldn't cost the stream
    try {
      stats.reqs++;
      const res = await fetch(real, { headers: { Range: `bytes=${a}-${b}` }, credentials: "omit", referrerPolicy: "no-referrer", signal });
      if (res.status !== 206) throw new Error(`HTTP ${res.status}`); // a host that ignores Range: direct() streams it whole
      return res;
    } catch (err) { if (k || signal?.aborted) throw err; await new Promise((ok) => setTimeout(ok, 500)); } // also covers the page's CORS rule landing a moment late
  }
}

// A block fills as its bytes arrive and readers take them as they land: waiting for whole blocks made a cold start
// several seconds slower than the <video>'s own streaming read.
const wake = (x) => { const w = x.wake; x.wake = []; for (const f of w) f(); };
/** resolves once byte `off` of the block has arrived (or the block is complete) */
const until = (x, off) => new Promise((ok, no) => {
  const check = () => (x.err ? no(x.err) : x.got > off || x.done ? ok() : x.wake.push(check));
  check();
});
function fill(f, i, res) {
  const x = f.blocks.get(i), len = Math.min(f.size, (i + 1) * BLOCK) - i * BLOCK;
  x.buf = new Uint8Array(len);
  return (async () => {
    const rd = res.body.getReader();
    for (;;) {
      const { done, value } = await rd.read();
      if (done) break;
      const v = value.subarray(0, len - x.got);
      x.buf.set(v, x.got); x.got += v.length; stats.up += v.length; wake(x);
    }
    if (x.got < len) throw new Error("short read");
    x.done = true; held += len; trim(); wake(x);
  })().catch((e) => { x.err = e; f.blocks.delete(i); wake(x); });
}

function trim() {
  while (held > CAP) {
    let old, of;
    for (const f of files.values()) for (const [i, x] of f.blocks) if (x.done && (!old || x.at < old.at)) { old = x; of = [f, i]; }
    if (!old) return;
    of[0].blocks.delete(of[1]); held -= old.buf.length;
  }
}

// At most 6 block downloads at once (the browser's per-host connection limit), and the blocks a <video> is waiting on
// go first: queued behind read-ahead and the audio decoder's reads, a labelled-Dolby file took ~3 s longer to start.
const urgent = [], later = [];
let busy = 0;
function run() {
  while (busy < 6 && (urgent.length || later.length)) {
    const x = urgent.shift() ?? later.shift();
    if (!x.go) continue; // started already (moved up the queue) or dropped
    const go = x.go; x.go = null; busy++;
    go().finally(() => { busy--; run(); });
  }
}
function block(real, f, i, now = false) {
  if (i * BLOCK >= f.size) return null;
  let x = f.blocks.get(i);
  if (!x) {
    x = { got: 0, done: false, err: null, wake: [], at: 0, ac: new AbortController() };
    f.blocks.set(i, x);
    x.go = () => up(real, i * BLOCK, Math.min(f.size, (i + 1) * BLOCK) - 1, x.ac.signal).then((res) => fill(f, i, res), (e) => { x.err = e; f.blocks.delete(i); wake(x); });
    (now ? urgent : later).push(x);
    run();
  } else if (now && x.go) { urgent.push(x); run(); } // waiting in the queue and now needed: to the front
  x.at = ++clock;
  return x;
}

const opening = new Map();
/** size from block 0's Content-Range (the Helper exposes it), as soon as its headers are in; block 0 keeps filling */
function file(real) {
  if (files.has(real)) return Promise.resolve(files.get(real));
  if (!opening.has(real)) opening.set(real, up(real, 0, BLOCK - 1).then((res) => {
    const size = +(res.headers.get("content-range") ?? "").split("/")[1];
    if (!size) throw new Error("no size");
    const f = { size, readers: 0, idle: 0, blocks: new Map([[0, { got: 0, done: false, err: null, wake: [], at: ++clock }]]) };
    files.set(real, f); fill(f, 0, res);
    return f;
  }).finally(() => opening.delete(real)));
  return opening.get(real);
}

async function serve(real, r) {
  const f = await file(real);
  const m = /^bytes=(\d+)-(\d*)$/.exec(r.headers.get("range") ?? "");
  const start = m ? +m[1] : 0, end = Math.min(f.size - 1, m?.[2] ? +m[2] : f.size - 1);
  if (start >= f.size) return new Response("", { status: 416, headers: { "Content-Range": `bytes */${f.size}` } });
  const who = r.destination ? "video" : "other";
  const headers = { "Content-Type": "video/mp4", "X-Content-Type-Options": "nosniff", "Accept-Ranges": "bytes", "Content-Length": String(end - start + 1), ...(m ? { "Content-Range": `bytes ${start}-${end}/${f.size}` } : {}) };
  // a small read nothing has cached (an index lookup): just those bytes, not a whole block
  if (end - start < SMALL && !f.blocks.has(Math.floor(start / BLOCK)) && !f.blocks.has(Math.floor(end / BLOCK))) {
    const data = new Uint8Array(await (await up(real, start, end)).arrayBuffer());
    stats.up += data.length; stats[who] += data.length;
    return new Response(data, { status: m ? 206 : 200, headers });
  }
  const note = { at: Date.now() - T0, who, start, end: m?.[2] ? end : "", first: -1 }; recent.push(note); if (recent.length > 30) recent.shift();
  let pos = start, open = true;
  f.readers++; clearTimeout(f.idle);
  // the last reader gone (another source picked): stop this file's unfinished downloads so they don't slow the next one
  // down; 2 s of grace, as Chrome drops and reopens streams while it opens or seeks a file
  const leave = () => {
    if (!open) return;
    open = false;
    if (--f.readers) return;
    f.idle = setTimeout(() => { if (f.readers) return; for (const [i, x] of f.blocks) if (!x.done) { x.go = null; x.ac?.abort(); f.blocks.delete(i); } }, 2000);
  };
  const body = new ReadableStream({
    // pulled only as fast as the reader reads: a paused video stops the downloads (plus AHEAD blocks of read-ahead,
    // which also hides each block request's wait for its first byte: a <video> opening a file reads seconds of it
    // from the start before the page seeks it, and holding that back made a cold open ~3 s slower than a direct read)
    async pull(c) {
      if (pos > end) { leave(); return c.close(); }
      const i = Math.floor(pos / BLOCK);
      const x = block(real, f, i, who === "video"), off = pos - i * BLOCK; // the block being read first: behind the read-ahead
      for (let k = 1; k <= AHEAD && (i + k) * BLOCK <= end; k++) block(real, f, i + k); // it waited ~2.3 s for its first byte
      await until(x, off).catch((e) => { leave(); throw e; });
      const s = x.buf.slice(off, Math.min(x.got, end - i * BLOCK + 1)); // what has arrived so far
      if (note.first < 0) note.first = Date.now() - T0 - note.at;
      pos += s.length; stats[who] += s.length;
      c.enqueue(s);
    },
    cancel: leave,
  }, { highWaterMark: 0 });
  return new Response(body, { status: m ? 206 : 200, headers });
}
