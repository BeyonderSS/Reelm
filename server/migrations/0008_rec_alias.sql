-- History keys are made from title text, so one film can sit under several. rebuildRecs() maps keys that carry the same
-- IMDb id to one of them; rec_history is history as recommendations see it. Clients keep syncing their own keys.
CREATE TABLE rec_alias (key TEXT PRIMARY KEY, item TEXT NOT NULL);
CREATE VIEW rec_history AS
  SELECT h.profile_id, COALESCE(a.item, h.key) key, h.payload, h.position, h.duration, MAX(h.updated_at) updated_at, h.deleted
  FROM history h LEFT JOIN rec_alias a ON a.key = h.key
  GROUP BY h.profile_id, COALESCE(a.item, h.key), h.deleted;
