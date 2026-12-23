-- WESH Groups 1 (WESH NEXT Block C), groups and one-voice channels. Groups travel over each member's own verified session,
-- names and bodies are sealed with the Keystore key like every other message.
CREATE TABLE chat_groups (
    id TEXT PRIMARY KEY NOT NULL CHECK (length(id) = 36),
    version INTEGER NOT NULL CHECK (version >= 1),
    name BLOB NOT NULL CHECK (length(name) BETWEEN 29 AND 188),
    admin TEXT NOT NULL CHECK (length(admin) = 64),
    kind TEXT NOT NULL DEFAULT 'group' CHECK (kind IN ('group', 'channel')),
    active INTEGER NOT NULL DEFAULT 1 CHECK (active IN (0, 1)),
    created_at_ms INTEGER NOT NULL CHECK (created_at_ms >= 0)
);

-- member = 0 keeps a removed person only until they have acknowledged the version that removed them.
CREATE TABLE group_members (
    group_id TEXT NOT NULL REFERENCES chat_groups(id) ON DELETE CASCADE,
    fingerprint TEXT NOT NULL CHECK (length(fingerprint) = 64),
    member INTEGER NOT NULL DEFAULT 1 CHECK (member IN (0, 1)),
    acked_version INTEGER NOT NULL DEFAULT 0 CHECK (acked_version >= 0),
    PRIMARY KEY (group_id, fingerprint)
);

CREATE TABLE group_messages (
    group_id TEXT NOT NULL REFERENCES chat_groups(id) ON DELETE CASCADE,
    id TEXT NOT NULL CHECK (length(id) = 36),
    sender TEXT NOT NULL CHECK (length(sender) = 64),
    direction TEXT NOT NULL CHECK (direction IN ('incoming', 'outgoing')),
    body BLOB NOT NULL CHECK (length(body) BETWEEN 29 AND 4124),
    recorded_at_ms INTEGER NOT NULL CHECK (recorded_at_ms >= 0),
    PRIMARY KEY (group_id, id)
);

CREATE INDEX group_messages_by_time ON group_messages(group_id, recorded_at_ms, id);

CREATE TABLE group_outbox (
    group_id TEXT NOT NULL,
    message_id TEXT NOT NULL,
    recipient TEXT NOT NULL CHECK (length(recipient) = 64),
    state TEXT NOT NULL DEFAULT 'pending' CHECK (state IN ('pending', 'delivered')),
    updated_at_ms INTEGER NOT NULL CHECK (updated_at_ms >= 0),
    PRIMARY KEY (group_id, message_id, recipient),
    FOREIGN KEY (group_id, message_id) REFERENCES group_messages(group_id, id) ON DELETE CASCADE
);

CREATE INDEX group_outbox_pending ON group_outbox(recipient, state);
