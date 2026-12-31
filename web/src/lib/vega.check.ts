import assert from "node:assert/strict";
import { oneVisit, makeAxios, makeFetch, pickSeason, pickQualities, pickEpisode, NOT_MEDIA, TRIAL, kindOf, casesFor, checkProvider, order, enough, tripped, nextBreaker, fanOut, remember, seriesYear, accept, dated, streams } from "./vega.ts";
assert.ok(NOT_MEDIA.test("https://x.y/config-ab12.json") && !NOT_MEDIA.test("https://x.y/f.mkv?t=1") && !NOT_MEDIA.test("https://pixeldrain.com/api/file/abc"));
assert.ok(TRIAL.test("Gangs of Wasseypur - Hindi - 1080p - preview") && !TRIAL.test("Gangs of Wasseypur - Hindi - 1080p") && !TRIAL.test("Dhurandhar - Hindi, Tamil, Telugu - 720p")); // castle trial clips
const R = (status: number, url: string, text = "", headers = {}) => ({ status, url, text, headers });
const calls: any[] = [];
const f = async (u: string, o: any = {}) => { calls.push([u, o]);
  return u.includes("/redir") ? R(200, "https://cdn.x/file.mkv") : u.includes("/404") ? R(404, u, "nope") : u.includes("/json") ? R(200, u, '{"a":1}', { "content-type": "application/json" }) : R(200, u, "<p>hi</p>"); };
const ax = makeAxios(f), tx = (p: Promise<any>) => p.then(() => null, (e) => e);
// redirect: maxRedirects:0 reads Location off the final URL; without it the page body is returned
const r = await ax.get("https://a.x/redir", { maxRedirects: 0, validateStatus: (s: number) => s >= 200 && s < 400 });
assert.equal(r.status, 302); assert.equal(r.headers.location, "https://cdn.x/file.mkv");
assert.equal((await ax.get("https://a.x/page", { maxRedirects: 0 })).data, "<p>hi</p>");
// validateStatus: default rejects non-2xx with .response; a custom one accepts
assert.equal((await tx(ax.get("https://a.x/404"))).response.status, 404);
assert.equal((await ax.get("https://a.x/404", { validateStatus: () => true })).status, 404);
assert.equal((await tx(ax.get("https://a.x/redir", { maxRedirects: 0 }))).response.status, 302);
// a redirect the browser can't follow (NetMirror's userver 301s to an ad host) rejects "Failed to fetch": with maxRedirects:0 that's the 3xx
const dead = makeAxios(async (u: string, o: any = {}) => { if (o.probe) throw new Error("Failed to fetch"); return R(200, u, "body"); });
assert.equal((await dead.get("https://userver.x/?h=1", { maxRedirects: 0, validateStatus: () => true })).status, 302);
assert.equal((await tx(makeAxios(async () => { throw new Error("helper timeout"); }).get("https://a.x/", { maxRedirects: 0 }))).message, "helper timeout"); // other errors still throw
// callable forms, params, post body, JSON parsing
assert.deepEqual((await ax("https://a.x/json")).data, { a: 1 });
assert.equal((await ax({ url: "https://a.x/p", method: "post", data: { k: 1 }, params: { q: "x y" } })).status, 200);
const c = calls.at(-1); assert.equal(c[0], "https://a.x/p?q=x+y"); assert.equal(c[1].method, "POST"); assert.equal(c[1].body, '{"k":1}');
await ax.post("https://a.x/p", new URLSearchParams({ a: "1" })); assert.equal(calls.at(-1)[1].body, "a=1");
const ac = new AbortController(); ac.abort(); assert.equal((await tx(ax.get("https://a.x/p", { signal: ac.signal }))).code, "ERR_CANCELED");
// fetch shim
const fr = await makeFetch(f)("https://a.x/json"); assert.ok(fr.ok); assert.equal(fr.url, "https://a.x/json"); assert.deepEqual(await fr.json(), { a: 1 });
assert.equal((await makeFetch(f)("https://a.x/404")).ok, false);
// season / episode / quality picking
const L = (title: string, extra = {}) => ({ title, ...extra });
const ll = [L("Season 1 1080p 10bit HEVC [20GB]"), L("Season 1 1080p x264 [30GB]"), L("Season 1 720p [8GB]"), L("Season 1 480p [4GB]"), L("S02 1080p [25GB]"), L("Season 1-3 Pack 720p"), L("S03 720p")];
assert.deepEqual(pickSeason(ll, 1).map((l) => l.title).slice(0, 5), ll.slice(0, 4).concat(ll[5]).map((l) => l.title));
assert.deepEqual(pickSeason(ll, 3).map((l) => l.title), ["Season 1-3 Pack 720p", "S03 720p"]);
assert.equal(pickSeason([L("1080p [2GB]"), L("720p [1GB]")], 4).length, 2); // no season tags: one-season show
assert.deepEqual(pickQualities(pickSeason(ll, 1)).map((l) => l.title), ["Season 1 1080p x264 [30GB]", "Season 1 720p [8GB]"]); // lightest codec at 1080, then ~720
assert.equal(pickQualities([L("480p [1GB]"), L("1080p [2GB]")]).length, 2);
assert.equal(pickQualities([L("1080p [2GB]")]).length, 1);
const eps = [{ title: "Episode 1", link: "a" }, { title: "Episode 2", link: "b" }, { title: "S01E10 x", link: "c" }];
assert.equal(pickEpisode(eps, 2)?.link, "b"); assert.equal(pickEpisode(eps, 10)?.link, "c");
assert.equal(pickEpisode([{ title: "Ep one", link: "x" }, { title: "Ep two", link: "y" }], 2)?.link, "y"); // index fallback
// 4khdhub / autoEmbed season directLinks; a lone "Season Pack" (hdhub4u) is not episode 1
assert.equal(pickEpisode([{ title: "Episode-01 2.88 GB", link: "a" }, { title: "Episode-02 1 GB", link: "x" }, { title: "Episode-11 2.9 GB", link: "b" }], 11)?.link, "b");
assert.equal(pickEpisode([{ title: "1. The Desert Rose", link: "a" }, { title: "11. White Lines", link: "b" }], 11)?.link, "b");
assert.equal(pickEpisode([{ title: "Season Pack", link: "p" }], 1), undefined);
// a post for another season is skipped (hdhub4u has one post per season)
assert.equal(pickSeason([L("The Mentalist (Season 4) WEB-DL 1080p")], 6).length, 0); assert.equal(pickSeason([L("The Mentalist (Season 1 – 7)")], 6).length, 1);
// Vega-app parity: one content-type whatever the provider's casing (kickAssAnime/castle sent "application/json, application/json" → 415/500)
await ax.post("https://a.x/p", { a: 1 }, { headers: { "Content-Type": "application/json; charset=utf-8" } });
assert.deepEqual(calls.at(-1)[1].headers, { "content-type": "application/json; charset=utf-8" });
const rr = await ax.get("https://a.x/json", { responseType: "text" }); assert.equal(rr.data, '{"a":1}'); assert.equal(rr.request.res.responseUrl, "https://a.x/json"); // uhd/mod read res.responseUrl
assert.equal(new TextDecoder().decode((await ax.get("https://a.x/json", { responseType: "arraybuffer" })).data), '{"a":1}');
await makeFetch(f)("https://a.x/p", { headers: new Headers({ Referer: "https://r.x/" }) }); assert.equal(calls.at(-1)[1].headers.referer, "https://r.x/");
const slow = makeAxios(() => new Promise(() => {})); assert.equal((await tx(slow.get("https://a.x/", { timeout: 20 }))).code, "ECONNABORTED");
// test titles by provider kind
assert.equal(kindOf("kissKh", "english"), "kdrama"); assert.equal(kindOf("anikoto", "anime"), "anime"); assert.equal(kindOf("x"), "global");
assert.equal(casesFor("live"), null); assert.equal(casesFor("italy")?.movie.title, "Spider-Man: Into the Spider-Verse"); assert.equal(casesFor("anime")?.series.title, "Jujutsu Kaisen");
const nm = await checkProvider("x", "primeMirror", "movie", async () => { throw new Error("no network expected"); }); assert.ok(nm.skipped && nm.error?.startsWith("Needs Reelm Helper 1.4")); // no Helper here
// fan-out: reliability first, admin order on ties; early stop; breaker
assert.deepEqual(order(["a", "b", "c", "d"], (p) => ({ c: 0.9, d: 0.2 } as any)[p] ?? 0.5), ["c", "a", "b", "d"]);
const H = (...hs: number[]) => hs.map((height) => ({ height }));
assert.ok(enough(H(1080, 2160, 1080)) && enough(H(480, 480, 480, 480, 480)) && !enough(H(1080, 1080, 720, 720)));
const hr = 36e5; let e: string | undefined;
for (let i = 0; i < 2; i++) e = nextBreaker(e, true, 0);
assert.ok(!tripped(e, 0)); e = nextBreaker(e, true, 0); assert.ok(tripped(e, 5 * hr) && !tripped(e, 6 * hr + 1));
assert.ok(tripped(nextBreaker(e, true, 7 * hr), 8 * hr)); // a failed retry after the cool-off trips it again
assert.equal(nextBreaker(e, false, 0), undefined); // a working search resets it
{ // limit 3; once 3 sources at 1080p are in, only 1 worker keeps going, and every result still lands
  const wait = (ms: number) => new Promise((r) => setTimeout(r, ms)); let live = 0, found = 0, liveAfter = 0, peakAfter = 0, peak = 0; const seen: string[] = [];
  const got = await fanOut(["a", "b", "c", "d", "e", "f", "g"], async (p) => { // in-flight ones finish; only new starts are limited
    const after = found >= 3; seen.push(p); live++; peak = Math.max(peak, live); if (after) peakAfter = Math.max(peakAfter, ++liveAfter);
    await wait(10 + seen.length); live--; if (after) liveAfter--; found++; return [{ height: 1080 }]; },
    { limit: 3, after: 1, deadline: 5000, enough, on: () => {} });
  assert.equal(got.length, 7); assert.equal(peak, 3); assert.equal(peakAfter, 1); assert.deepEqual(seen, ["a", "b", "c", "d", "e", "f", "g"]);
  const t = Date.now(), cut = await fanOut(["slow", "x"], async (p) => (p === "slow" ? new Promise<any[]>(() => {}) : [{ height: 720 }]), { limit: 1, after: 1, deadline: 50, enough, on: () => {} });
  assert.equal(cut.length, 0); assert.ok(Date.now() - t < 500); // nothing outlives the deadline
}
{ // remember: one call per key, failures and empty lists asked again, off = always asked
  let n = 0; const one = (v: any) => () => (n++, v instanceof Error ? Promise.reject(v) : Promise.resolve(v));
  await remember("k1", true, one([1])); await remember("k1", true, one([2]));
  assert.deepEqual(await remember("k1", true, one([3])), [1]); assert.equal(n, 1);
  await tx(remember("k2", true, one(new Error("x")))); await new Promise((r) => setTimeout(r)); assert.deepEqual(await remember("k2", true, one([4])), [4]);
  await remember("k3", true, one([])); await new Promise((r) => setTimeout(r)); assert.deepEqual(await remember("k3", true, one([5])), [5]);
  assert.deepEqual(await remember("k1", false, one([6])), [6]);
}
assert.ok(!seriesYear("Download Squid Game: The Challenge (2023) Season 1 [S01]", 2021, 1)); // another show
assert.ok(seriesYear("Download Squid Game – Season 2 (2024) Multi Audio", 2021, 2) && seriesYear("Squid Game (Season 1) Dual Audio", 2021, 1) && seriesYear("Squid Game S01 2021", 2021, 1) && seriesYear("X 2023", 0, 1));
assert.ok(seriesYear("Panchayat (Season 01-03) 2024 Complete Amazon Prime WEB-Series", 2020, 1) && !seriesYear("Panchayat (Season 1) 2025", 2020, 1)); // a pack carries its latest season's year
{ // accept: one real case or more per rule of the contract (40 titles x 29 providers replay)
  const A = (title: string, year: number, imdb: string, post: string, page = "", type: "movie" | "series" = "movie") => accept({ title, year, type, imdb }, post, page);
  assert.ok(A("Solo Leveling", 2024, "tt21209876", "Ore Dake Level Up na Ken", "tt21209876", "series")); // 1: same id
  assert.ok(A("Animal", 2023, "tt13751694", "Animal 2023 Hindi Download 2160p HEVC WEB-DL", "tt21376524")); // 3: other id, same name and year
  assert.ok(!A("The Odyssey", 2026, "tt33764258", "The Odyssey", "tt0118414") && !A("Avatar: The Last Airbender", 2005, "tt0417299", "Avatar: The Last Airbender (Season 1) WEB-DL", "tt9018736", "series"));
  assert.ok(!A("Digger", 2026, "", "Digger (2020)")); // 4: another year
  assert.ok(A("Jawan", 2023, "tt15354916", "Jawan (2023) Hindi") && A("Dark", 2017, "", "Dark (Season 2) [2019]", "", "series")); // 5: same name
  assert.ok(A("RRR", 2022, "tt8178634", "RRR: Rise Roar Revolt (2022) Hindi") && A("Jawan", 2023, "tt15354916", "Jawan – Netflix (2023) Hindi ORG. DD5.1")); // 6: name, then a tagline
  assert.ok(A("Dhurandhar: The Revenge", 2026, "tt39139925", "Dhurandhar 2 The Revenge (2026) Full Hindi Dubbed Movie")); // 7: 3+ words, close
  assert.ok(!A("Dhurandhar: The Revenge", 2026, "tt39139925", "Jaws: The Revenge") && !A("The Boys", 2019, "tt1190634", "The Big Boys", "", "series") && !A("Zootopia 2", 2025, "tt26443597", "Zootopia 2 Announcement")); // 8
  // a year in the name; a series with a dash tagline; other scripts
  assert.ok(A("Blade Runner 2049", 2017, "", "Blade Runner 2049 (2017) Dual Audio") && !A("Blade Runner 2049", 2017, "", "Blade Runner (1982)"));
  assert.ok(A("1917", 2019, "", "1917 (2019) BluRay") && A("1917", 2019, "", "1917") && !A("1917", 2019, "", "1917 (1970)"));
  assert.ok(A("Squid Game", 2021, "", "Squid Game – Netflix Original (Season 1)", "", "series") && !A("Squid Game", 2021, "", "Squid Game: The Challenge (Season 1)", "", "series") && !A("Friends", 1994, "", "Friends - 2", "", "series"));
  assert.ok(!A("Leo", 2023, "", "लियो") && !A("लियो", 2023, "", "जवान") && A("लियो", 2023, "", "लियो (2023)") && !A("???", 2023, "", "!!!"));
}
{ // the id search and the second search may fail without tripping the breaker; the title search still counts; an id hit wins and its meta is asked once
  const store: Record<string, string> = {}, real = globalThis.fetch, asked: string[] = []; let bad = /tt1234567|You%202018/, hits: Record<string, any[]> = {};
  const ls = Object.getOwnPropertyDescriptor(globalThis, "localStorage");
  Object.defineProperty(globalThis, "localStorage", { configurable: true, value: { getItem: (k: string) => store[k] ?? null, setItem: (k: string, v: string) => void (store[k] = v) } });
  globalThis.fetch = (async (u: any) => new Response(/manifest/.test(u) ? "[]" : `
    exports.getSearchPosts = async ({ searchQuery: q, providerContext: { axios } }) => (await axios.get("https://s.x/?s=" + encodeURIComponent(q))).data;
    exports.getMeta = async ({ link, providerContext: { axios } }) => (await axios.get(link)).data;`)) as typeof fetch;
  const net = async (u: string) => { asked.push(u); return bad.test(u) ? R(403, u) : R(200, u, JSON.stringify(hits[u] ?? []), { "content-type": "application/json" }); };
  const run = (title: string) => streams(title, 2018, "movie", 0, 0, net, undefined, undefined, "tt1234567");
  await run("You");
  assert.ok(asked.some((u) => u.includes("tt1234567")) && asked.some((u) => u.includes("You%202018"))); assert.deepEqual(JSON.parse(store["reelm.vegaBreaker"] ?? "{}"), {});
  bad = /s=Me/; await run("Me"); assert.ok(Object.values(JSON.parse(store["reelm.vegaBreaker"])).every((x) => x === "1,0") && store["reelm.vegaBreaker"].includes("hdhub4u"));
  bad = /none/; asked.length = 0; hits = { "https://s.x/?s=tt1234567": [{ title: "Them", link: "https://s.x/them" }], "https://s.x/?s=Them": [{ title: "Them (2018)", link: "https://s.x/b" }], "https://s.x/them": { imdbId: "tt1234567", linkList: [] } as any };
  await run("Them"); assert.equal(asked.filter((u) => u === "https://s.x/them").length, 5); assert.ok(!asked.includes("https://s.x/b")); // 5 providers, once each
  // posts the cleaner cuts at the title's own year still get as far as their meta
  asked.length = 0; hits = { "https://s.x/?s=1917": [{ title: "1917 (2018) BluRay", link: "https://s.x/1917" }], "https://s.x/1917": { linkList: [] } as any };
  await run("1917"); assert.ok(asked.includes("https://s.x/1917"));
  asked.length = 0; hits = { "https://s.x/?s=1923": [{ title: "1923 (Season 1) Dual Audio", link: "https://s.x/1923" }], "https://s.x/1923": { linkList: [] } as any };
  await streams("1923", 2022, "series", 1, 1, net); assert.ok(asked.includes("https://s.x/1923") && !asked.some((u) => u.includes("Season")));
  globalThis.fetch = real; if (ls) Object.defineProperty(globalThis, "localStorage", ls); else delete (globalThis as any).localStorage;
}

// one visible tab per host at a time and none again for 2 min: concurrent and repeated unlocks share the first visit
{ let runs = 0; const run = async () => ++runs, t = 1_000_000;
  const [a, b] = await Promise.all([oneVisit("userver.x", run, t), oneVisit("userver.x", run, t + 50)]);
  assert.equal(runs, 1); assert.equal(a, b);
  await oneVisit("userver.x", run, t + 119_000); assert.equal(runs, 1);
  await oneVisit("other.x", run, t + 100); assert.equal(runs, 2);
  await oneVisit("userver.x", run, t + 121_000); assert.equal(runs, 3); }
{ const king = { title: "King", year: 2026, type: "movie" as const }; // a film page's year tag dates a post that names none
  assert.ok(!accept(king, dated("King", ["India", "2002"])) && accept(king, dated("King", ["2026"])) && accept(king, dated("King")) && accept(king, dated("King (2026)", ["2002"]))); }
