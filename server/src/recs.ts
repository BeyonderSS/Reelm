// Recommendation SQL, kept free of Worker APIs so scripts/recs-eval.mjs measures exactly what production runs.
// Item-item collaborative filtering over synced history (read through rec_history, see migrations/0008).
const DAY = 86_400_000;
// Only canonical title keys (`anime:<slug>`, `media:<movie|series>:<normtitle>`); legacy per-episode keys are skipped.
const REC_KEYS = `deleted = 0 AND json_valid(payload) AND ((key GLOB 'anime:?*' AND key NOT GLOB 'anime:*:*') OR key GLOB 'media:movie:?*' OR key GLOB 'media:series:?*')`;
const COMPLETION = "MIN(1.0, MAX(0.0, CASE WHEN duration > 0 THEN position * 1.0 / duration ELSE 0 END))";
const pj = (f: string) => `json_extract(payload, '$.${f}')`;
const CARD = `json_object('kind', ${pj("kind")}, 'id', ${pj("id")}, 'slug', ${pj("slug")}, 'mediaId', ${pj("mediaId")},
  'title', COALESCE(${pj("title")}, ${pj("animeTitle")}), 'poster', COALESCE(${pj("poster")}, ${pj("posterUrl")}), 'type', ${pj("type")}, 'year', ${pj("year")})`;

/** Statements that recompute rec_alias, item_meta, related and popular as of `t`; run in order, in one transaction. */
export function rebuildStatements(t: number): [string, ...number[]][] {
  return [
    // one key per IMDb id; a key whose rows disagree on the id (remakes sharing a title) is left alone
    ["DELETE FROM rec_alias"],
    [`INSERT INTO rec_alias (key, item)
      WITH m AS (SELECT key, ${pj("mediaId")} || ':' id FROM history WHERE ${REC_KEYS} AND key GLOB 'media:*'),
        ids AS (SELECT key, MIN(substr(id, 1, instr(id, ':') - 1)) tt FROM m WHERE id GLOB 'tt[0-9]*'
          GROUP BY key HAVING COUNT(DISTINCT substr(id, 1, instr(id, ':') - 1)) = 1),
        canon AS (SELECT tt, MIN(key) item FROM ids GROUP BY tt)
      SELECT key, item FROM ids JOIN canon USING (tt) WHERE key <> item`],
    ["DELETE FROM item_meta"],
    [`INSERT INTO item_meta (item, kind, payload, updated_at, kids)
      SELECT key, CASE WHEN key GLOB 'anime:*' THEN 'anime' WHEN key GLOB 'media:series:*' THEN 'series' ELSE 'movies' END, card, updated_at, kids
      FROM (SELECT key, ${CARD} card, updated_at, MAX(pr.kids) OVER (PARTITION BY key) kids, ROW_NUMBER() OVER (PARTITION BY key ORDER BY updated_at DESC) rn
        FROM rec_history JOIN profiles pr ON pr.id = profile_id WHERE ${REC_KEYS} AND updated_at > ?) WHERE rn = 1`, t - 365 * DAY],
    ["DELETE FROM related"],
    [`WITH h AS (SELECT profile_id p, key item, 0.3 + 0.7 * ${COMPLETION} w, ROW_NUMBER() OVER (PARTITION BY profile_id ORDER BY updated_at DESC) rn
          FROM rec_history WHERE ${REC_KEYS} AND updated_at > ?),
        cnt AS (SELECT item, COUNT(*) n FROM h WHERE rn <= 200 GROUP BY item HAVING COUNT(*) >= 2),
        v AS (SELECT p, item, w FROM h JOIN cnt USING (item) WHERE rn <= 200),
        pairs AS (SELECT a.item i, b.item j, SUM(a.w * b.w) s, COUNT(*) n FROM v a JOIN v b ON a.p = b.p AND a.item <> b.item
          GROUP BY a.item, b.item HAVING COUNT(*) >= 2),
        scored AS (SELECT i, j, pairs.s / sqrt(ci.n * cj.n) score, pairs.n n FROM pairs JOIN cnt ci ON ci.item = i JOIN cnt cj ON cj.item = j),
        ranked AS (SELECT *, ROW_NUMBER() OVER (PARTITION BY i ORDER BY score DESC) r FROM scored)
      INSERT INTO related (item, other, score, n) SELECT i, j, score, n FROM ranked WHERE r <= 30`, t - 365 * DAY],
    ["DELETE FROM popular"],
    // each viewer in the last 7 days counts 1, halving every 2 days of age
    [`INSERT INTO popular (item, score, viewers, meta)
      SELECT key, SUM(pow(0.5, (? - MIN(updated_at, ?)) / ?)), COUNT(*), (SELECT payload FROM item_meta WHERE item = key)
      FROM rec_history WHERE ${REC_KEYS} AND updated_at > ? GROUP BY key`, t, t, 2 * DAY, t - 7 * DAY],
  ];
}

export const SEEDS = `WITH s AS (SELECT key, ${COMPLETION} * pow(0.5, (? - MIN(updated_at, ?)) / ?) w FROM rec_history
  WHERE profile_id = ? AND deleted = 0 AND duration > 0 AND position > 0 ORDER BY w DESC LIMIT 30)`;
/** "Because you watched": bind now, now, half-life ms, profile, profile. */
export const CANDIDATES = `${SEEDS} SELECT r.other item, SUM(s.w * r.score) score, MAX(s.w * r.score) top, s.key because, sm.payload because_payload, m.kind, m.kids, m.payload
  FROM s JOIN related r ON r.item = s.key JOIN item_meta m ON m.item = r.other LEFT JOIN item_meta sm ON sm.item = s.key
  WHERE r.other NOT IN (SELECT key FROM rec_history WHERE profile_id = ?) GROUP BY r.other ORDER BY score DESC LIMIT 300`;
/** Bind profile. */
export const POPULAR = `SELECT p.item, p.score, p.viewers, m.kind, m.kids, m.payload FROM popular p JOIN item_meta m ON m.item = p.item
  WHERE p.viewers >= 3 AND p.item NOT IN (SELECT key FROM rec_history WHERE profile_id = ?) ORDER BY p.score DESC LIMIT 200`;
