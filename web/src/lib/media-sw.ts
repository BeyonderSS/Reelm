"use client";
import { helperCors } from "./bridge";

// public/media-sw.js serves a direct file to the <video> and the libav audio decoder from one download (see there).
// localStorage "reelm.mediaSw" = "off" turns it off and unregisters it.
const off = () => { try { return localStorage.getItem("reelm.mediaSw") === "off"; } catch { return true; } };
const ours = (sw?: ServiceWorker | null) => !!sw?.scriptURL.endsWith("/media-sw.js");

export function registerMediaSw() {
  if (!("serviceWorker" in navigator)) return;
  if (off()) { navigator.serviceWorker.getRegistrations().then((rs) => rs.filter((r) => ours(r.active)).forEach((r) => r.unregister())).catch(() => {}); return; }
  navigator.serviceWorker.register("/media-sw.js").catch(() => {});
}

/** the address to play a direct file from: through the worker when it controls this page and the Helper can lend it CORS */
export const mediaUrl = (url: string) =>
  typeof navigator !== "undefined" && ours(navigator.serviceWorker?.controller) && helperCors() && !off() && /^https:\/\//.test(url) ? `/media/f?u=${encodeURIComponent(url)}` : url;
