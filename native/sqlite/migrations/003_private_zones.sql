CREATE TABLE private_zones (
    id TEXT PRIMARY KEY NOT NULL,
    name TEXT NOT NULL CHECK (length(trim(name)) BETWEEN 1 AND 60),
    notes BLOB CHECK (notes IS NULL OR (typeof(notes) = 'blob' AND length(notes) BETWEEN 28 AND 16028)),
    created_at_ms INTEGER NOT NULL CHECK (created_at_ms >= 0)
);

CREATE INDEX private_zones_created ON private_zones(created_at_ms DESC, id);
