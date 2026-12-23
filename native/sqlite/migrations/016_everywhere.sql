-- WESH Everywhere (WESH NEXT Block F): which verified contacts are the same person's other devices,
-- and the notes they keep in step. A note's text is sealed with the local chat key, like messages.
-- A removed note keeps its row without text so a late copy from another device can't bring it back.
ALTER TABLE contacts ADD COLUMN own_device_at_ms INTEGER CHECK (own_device_at_ms IS NULL OR own_device_at_ms >= 0);

CREATE TABLE own_notes (
    id TEXT PRIMARY KEY NOT NULL CHECK (length(id) = 36),
    body BLOB CHECK (body IS NULL OR (typeof(body) = 'blob' AND length(body) BETWEEN 29 AND 3828)),
    changed_at_ms INTEGER NOT NULL CHECK (changed_at_ms >= 0),
    origin TEXT NOT NULL CHECK (length(origin) = 64),
    removed INTEGER NOT NULL DEFAULT 0 CHECK (removed IN (0, 1)),
    CHECK ((removed = 1) = (body IS NULL))
);

CREATE INDEX own_notes_changed ON own_notes (removed, changed_at_ms DESC);
