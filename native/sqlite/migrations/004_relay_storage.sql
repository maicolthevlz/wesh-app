CREATE TABLE relay_seen (
    id TEXT PRIMARY KEY NOT NULL CHECK (length(id) = 36),
    sender TEXT NOT NULL CHECK (length(sender) = 64),
    recipient TEXT NOT NULL CHECK (length(recipient) = 64 AND recipient <> sender),
    expires_at_ms INTEGER NOT NULL CHECK (expires_at_ms > 0),
    max_hops INTEGER NOT NULL CHECK (max_hops BETWEEN 1 AND 8),
    encoded_hash BLOB NOT NULL CHECK (typeof(encoded_hash) = 'blob' AND length(encoded_hash) = 32)
);

CREATE TABLE relay_envelopes (
    id TEXT PRIMARY KEY NOT NULL REFERENCES relay_seen(id) ON DELETE CASCADE,
    remaining_hops INTEGER NOT NULL CHECK (remaining_hops BETWEEN 0 AND 8),
    encoded BLOB NOT NULL CHECK (typeof(encoded) = 'blob' AND length(encoded) BETWEEN 1 AND 16384),
    created_at_ms INTEGER NOT NULL CHECK (created_at_ms >= 0)
);

CREATE TABLE relay_forwarded (
    id TEXT NOT NULL REFERENCES relay_envelopes(id) ON DELETE CASCADE,
    peer TEXT NOT NULL CHECK (length(peer) = 64),
    forwarded_at_ms INTEGER NOT NULL CHECK (forwarded_at_ms >= 0),
    PRIMARY KEY (id, peer)
);

CREATE INDEX relay_seen_expiry ON relay_seen(expires_at_ms);
CREATE INDEX relay_seen_recipient ON relay_seen(recipient);
CREATE INDEX relay_queue_age ON relay_envelopes(created_at_ms, id);
