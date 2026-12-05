// Talks to the Reelm Helper extension's content script, which fetches for us from the viewer's own IP (no CORS, no datacenter block).
export type BridgeRes = { status: number; url: string; headers: Record<string, string>; text: string };
let n = 0;
export const bridge = (url: string, o: { headers?: Record<string, string>; probe?: boolean; method?: string; body?: string; vega?: boolean; jar?: boolean; type?: string; key?: string; value?: unknown; waitForCookie?: string; timeoutMs?: number } = {}, ms = 15000) =>
  // waitForCookie/timeoutMs: openWebView (type "webview") only
  new Promise<BridgeRes>((ok, no) => {
    const id = ++n, done = (f: () => void) => { clearTimeout(t); removeEventListener("message", on); f(); };
    const on = (e: MessageEvent) => {
      if (e.source !== window || e.data?.reelm !== "res" || e.data.id !== id) return;
      done(() => (e.data.error ? no(new Error(e.data.error)) : ok(e.data.res)));
    };
    const t = setTimeout(() => done(() => no(new Error("helper timeout"))), ms);
    addEventListener("message", on);
    postMessage({ reelm: "req", id, msg: { type: "fetch", url, ...o } }, location.origin);
  });
// dataset value is the helper version ("1" from the first releases, which can't bridge)
export const helperVersion = () => (typeof document === "undefined" ? "" : document.documentElement.dataset.reelmHelper ?? "");
export const helperOld = () => { const [a = 0, b = 0] = helperVersion().split(".").map(Number); return !!helperVersion() && (a < 1 || (a === 1 && b < 1)); };
// Helper 1.2+ (vega: any https host, Referer/Origin via a per-host header rule, also used for <video> playback)
export const helperVega = () => { const [a = 0, b = 0] = helperVersion().split(".").map(Number); return a > 1 || (a === 1 && b >= 2); };
// Helper 1.5+ (openWebView: opens a host in a background tab to clear Cloudflare / register the NetMirror ad-visit)
export const helperWebView = () => { const [a = 0, b = 0] = helperVersion().split(".").map(Number); return a > 1 || (a === 1 && b >= 5); };
export const setHeaders = (url: string, headers: Record<string, string>) => bridge(url, { type: "hdr", headers });
// Helper 1.3+: lets this page fetch one host's files (CORS headers added for Reelm's own requests), so the web player can
// read audio tracks itself. Older Helpers, or none: resolves anyway; the read just fails on hosts without CORS.
export const helperCors = () => { const [a = 0, b = 0] = helperVersion().split(".").map(Number); return a > 1 || (a === 1 && b >= 3); };
// Helper 1.4+: a cookie jar for `jar` fetches, Cookie on Reelm's own media requests, and a kvStore kept in the extension: what the NetMirror mirrors need.
export const helperMirror = () => { const [a = 0, b = 0] = helperVersion().split(".").map(Number); return a > 1 || (a === 1 && b >= 4); };
/** Mirror mode (same as Android's Mirrors): provider → service, in menu order. A mirror title's id is "nm:<provider>:<the mirror's own link>". */
export const MIRRORS: Record<string, string> = { netflixMirror: "Netflix", primeMirror: "Prime Video", disneyMirror: "Hotstar" };
export const mirrorOf = (id = "") => (id.startsWith("nm:") ? Object.keys(MIRRORS).find((p) => id.startsWith(`nm:${p}:`)) : undefined);
/** The source name a mirror's streams carry: "Netflix mirror". */
export const mirrorSource = (p: string) => `${MIRRORS[p] ?? p} mirror`;
export const allowRead = (url: string) => (helperCors() ? bridge(url, { type: "cors" }).then(() => {}, () => {}) : Promise.resolve());
