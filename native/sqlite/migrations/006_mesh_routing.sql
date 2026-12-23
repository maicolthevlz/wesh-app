ALTER TABLE relay_envelopes ADD COLUMN copies INTEGER NOT NULL DEFAULT 1 CHECK (copies BETWEEN 0 AND 16);

CREATE TABLE mesh_predictability (
    peer TEXT PRIMARY KEY NOT NULL CHECK (length(peer) = 64),
    p REAL NOT NULL CHECK (p > 0 AND p <= 1),
    updated_ms INTEGER NOT NULL CHECK (updated_ms >= 0)
);
