// Offline score for the recommender: hide each profile's latest title, ask for 20 picks, see if it comes back.
//   npm run recs:eval -- --self-test
//   npx wrangler d1 execute reelm --remote --json --command "SELECT profile_id, key, json_object('mediaId', json_extract(payload, '$.mediaId')) payload,
//     position, duration, updated_at, deleted FROM history WHERE json_valid(payload)" > recs-data/history.json
//   npm run recs:eval -- recs-data/history.json
// Scores the server's co-watch model only; the TF-IDF ranking inside the apps calls TMDB and isn't replayed here.
// shortcut: other profiles' later watches stay in training; split by date once there's enough data to spare.
import assert from "node:assert";
import { readdirSync, readFileSync } from "node:fs";
import { DatabaseSync } from "node:sqlite";
import { CANDIDATES, rebuildStatements } from "../src/recs.ts";

const K = 20, DAY = 86_400_000;

function load(rows) {
  const db = new DatabaseSync(":memory:"), dir = new URL("../migrations/", import.meta.url);
  for (const f of readdirSync(dir).sort()) db.exec(readFileSync(new URL(f, dir), "utf8"));
  db.exec("PRAGMA foreign_keys = OFF");
  const profile = db.prepare("INSERT OR IGNORE INTO profiles (id, user_id, name, avatar, created_at) VALUES (?, 'u', 'p', 'x', 0)");
  const watch = db.prepare("INSERT OR REPLACE INTO history (profile_id, key, payload, position, duration, updated_at, synced_at, deleted) VALUES (?,?,?,?,?,?,0,?)");
  for (const r of rows) { profile.run(r.profile_id); watch.run(r.profile_id, r.key, r.payload, r.position, r.duration, r.updated_at, r.deleted); }
  return db;
}
const rebuild = (db, t) => { for (const [sql, ...b] of rebuildStatements(t)) db.prepare(sql).run(...b); };

export function evaluate(raw) {
  const t = raw.reduce((m, r) => Math.max(m, r.updated_at), 0);
  const all = load(raw);
  rebuild(all, t); // fills rec_alias, so the split below is made on merged titles
  const rows = all.prepare("SELECT v.* FROM rec_history v JOIN item_meta m ON m.item = v.key WHERE v.deleted = 0 ORDER BY v.updated_at DESC").all();

  const by = Map.groupBy(rows, (r) => r.profile_id);
  const held = new Map([...by].filter(([, r]) => r.length >= 2).map(([p, r]) => [p, r[0].key]));
  const train = rows.filter((r) => held.get(r.profile_id) !== r.key);
  const db = load(train);
  rebuild(db, t);

  const count = new Map();
  for (const r of train) count.set(r.key, (count.get(r.key) ?? 0) + 1);
  const popular = [...count].sort((a, b) => b[1] - a[1] || (a[0] < b[0] ? -1 : 1)).map(([k]) => k);
  const seen = (p) => new Set(by.get(p).map((r) => r.key).filter((k) => k !== held.get(p)));
  const query = db.prepare(CANDIDATES);
  const coWatch = (p) => query.all(t, t, 30 * DAY, p, p).map((r) => r.item);
  const unseen = (p, list) => { const s = seen(p); return list.filter((k) => !s.has(k)).slice(0, K); };
  const models = {
    popular: (p) => unseen(p, popular),
    "co-watch": (p) => unseen(p, coWatch(p)),
    "co-watch, then popular": (p) => unseen(p, [...new Set([...coWatch(p), ...popular])]),
  };

  const catalog = new Set(rows.map((r) => r.key)).size;
  const scores = Object.fromEntries(Object.entries(models).map(([name, model]) => {
    let hits = 0, gain = 0;
    const shown = new Set();
    for (const [p, key] of held) {
      const picks = model(p), i = picks.indexOf(key);
      picks.forEach((k) => shown.add(k));
      if (i >= 0) { hits++; gain += 1 / Math.log2(i + 2); }
    }
    const n = held.size || 1;
    return [name, { [`recall@${K}`]: +(hits / n).toFixed(3), [`ndcg@${K}`]: +(gain / n).toFixed(3), coverage: +(shown.size / (catalog || 1)).toFixed(3) }];
  }));
  return { profiles: held.size, titles: catalog, scores };
}

/** 10 taste groups with their own 30 titles: a co-watch model must beat plain popularity. */
function selfTest() {
  let s = 1;
  const rand = (n) => (s = (s * 48271) % 2147483647) % n;
  const rows = [];
  for (let p = 0; p < 200; p++) for (let i = 0; i < 12; i++)
    rows.push({ profile_id: `p${p}`, key: `media:movie:g${p % 10}t${rand(30)}`, payload: "{}", position: 900, duration: 1000, updated_at: 1e12 + rand(1e6), deleted: 0 });
  const r = evaluate(rows);
  assert.equal(r.profiles, 200);
  assert.ok(r.scores["co-watch"]["recall@20"] > 2 * r.scores.popular["recall@20"], JSON.stringify(r.scores));
  return r;
}

const arg = process.argv[2];
if (!arg) throw new Error("usage: recs-eval.mjs <history.json> | --self-test");
const json = arg === "--self-test" ? null : JSON.parse(readFileSync(arg, "utf8"));
const r = json ? evaluate(json[0]?.results ?? json) : selfTest();
console.log(`${r.profiles} profiles scored, ${r.titles} titles`);
console.table(r.scores);
