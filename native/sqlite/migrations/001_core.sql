CREATE TABLE local_identity (
    singleton INTEGER PRIMARY KEY CHECK (singleton = 1),
    fingerprint TEXT NOT NULL UNIQUE CHECK (length(fingerprint) > 0),
    public_key BLOB NOT NULL CHECK (length(public_key) > 0),
    keystore_alias TEXT NOT NULL CHECK (length(keystore_alias) > 0),
    display_name TEXT NOT NULL CHECK (length(trim(display_name)) > 0),
    created_at_ms INTEGER NOT NULL CHECK (created_at_ms >= 0)
);

CREATE TABLE contacts (
    fingerprint TEXT PRIMARY KEY NOT NULL CHECK (length(fingerprint) > 0),
    public_key BLOB NOT NULL CHECK (length(public_key) > 0),
    display_name TEXT NOT NULL CHECK (length(trim(display_name)) > 0),
    verified_at_ms INTEGER CHECK (verified_at_ms >= 0),
    blocked_at_ms INTEGER CHECK (blocked_at_ms >= 0)
);

CREATE TABLE conversations (
    id TEXT PRIMARY KEY NOT NULL CHECK (length(id) > 0),
    peer_fingerprint TEXT NOT NULL UNIQUE REFERENCES contacts(fingerprint),
    created_at_ms INTEGER NOT NULL CHECK (created_at_ms >= 0)
);

CREATE TABLE messages (
    conversation_id TEXT NOT NULL REFERENCES conversations(id) ON DELETE CASCADE,
    id TEXT NOT NULL CHECK (length(id) > 0),
    direction TEXT NOT NULL CHECK (direction IN ('incoming', 'outgoing')),
    body BLOB NOT NULL CHECK (length(body) > 0),
    recorded_at_ms INTEGER NOT NULL CHECK (recorded_at_ms >= 0),
    PRIMARY KEY (conversation_id, id)
);

CREATE INDEX messages_by_conversation_time
    ON messages(conversation_id, recorded_at_ms, id);

CREATE TABLE outbox (
    conversation_id TEXT NOT NULL,
    message_id TEXT NOT NULL,
    envelope BLOB NOT NULL CHECK (length(envelope) > 0),
    attempts INTEGER NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    next_attempt_at_ms INTEGER NOT NULL CHECK (next_attempt_at_ms >= 0),
    PRIMARY KEY (conversation_id, message_id),
    FOREIGN KEY (conversation_id, message_id)
        REFERENCES messages(conversation_id, id) ON DELETE CASCADE
);

CREATE INDEX outbox_due ON outbox(next_attempt_at_ms);

CREATE TABLE receipts (
    conversation_id TEXT NOT NULL,
    message_id TEXT NOT NULL,
    kind TEXT NOT NULL CHECK (kind IN ('delivered', 'read')),
    recorded_at_ms INTEGER NOT NULL CHECK (recorded_at_ms >= 0),
    PRIMARY KEY (conversation_id, message_id, kind),
    FOREIGN KEY (conversation_id, message_id)
        REFERENCES messages(conversation_id, id) ON DELETE CASCADE
);
