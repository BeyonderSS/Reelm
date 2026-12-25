-- Step 1: how much data recommendations have. Read-only.
-- npx wrangler d1 execute reelm --remote --command "$(grep -v '^--' scripts/recs-stats.sql)"
WITH h AS (SELECT profile_id p, key, updated_at, json_extract(payload, '$.mediaId') id FROM history
    WHERE deleted = 0 AND json_valid(payload) AND ((key GLOB 'anime:?*' AND key NOT GLOB 'anime:*:*') OR key GLOB 'media:movie:?*' OR key GLOB 'media:series:?*')),
  per AS (SELECT p, COUNT(*) n, MAX(updated_at) last FROM h GROUP BY p),
  items AS (SELECT key, COUNT(*) n FROM h GROUP BY key)
SELECT (SELECT COUNT(*) FROM profiles) profiles,
  (SELECT COUNT(*) FROM per) profiles_with_history,
  (SELECT COUNT(*) FROM per WHERE last > (unixepoch() - 30 * 86400) * 1000) active_30d,
  (SELECT COUNT(*) FROM per WHERE n >= 2) profiles_2plus,
  (SELECT COUNT(*) FROM per WHERE n >= 5) profiles_5plus,
  (SELECT ROUND(AVG(n), 1) FROM per) titles_per_profile,
  (SELECT COUNT(*) FROM h) watches,
  (SELECT COUNT(*) FROM items) titles,
  (SELECT COUNT(*) FROM items WHERE n >= 2) titles_2plus,
  (SELECT COUNT(*) FROM h WHERE key GLOB 'media:*') media_watches,
  (SELECT COUNT(*) FROM h WHERE key GLOB 'media:*' AND id GLOB 'tt[0-9]*') media_with_imdb_id;
