CREATE TABLE local_presence (
    singleton INTEGER PRIMARY KEY CHECK (singleton = 1),
    secret BLOB NOT NULL CHECK (typeof(secret) = 'blob' AND length(secret) = 32),
    created_at_ms INTEGER NOT NULL CHECK (created_at_ms >= 0)
);

CREATE TABLE contact_presence (
    fingerprint TEXT PRIMARY KEY NOT NULL REFERENCES contacts(fingerprint) ON DELETE CASCADE,
    secret BLOB NOT NULL CHECK (typeof(secret) = 'blob' AND length(secret) = 32),
    received_at_ms INTEGER NOT NULL CHECK (received_at_ms >= 0)
);
