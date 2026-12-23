-- Chats 2.0 (WESH NEXT Block C), local organisation. Nothing here leaves the phone.
-- Pinned and starred messages, archived or muted conversations, and temporary messages.
ALTER TABLE messages ADD COLUMN pinned_at_ms INTEGER CHECK (pinned_at_ms IS NULL OR pinned_at_ms >= 0);
ALTER TABLE messages ADD COLUMN starred_at_ms INTEGER CHECK (starred_at_ms IS NULL OR starred_at_ms >= 0);
-- Set when the message is stored, from the chat's timer at that moment.
ALTER TABLE messages ADD COLUMN expires_at_ms INTEGER CHECK (expires_at_ms IS NULL OR expires_at_ms >= 0);

CREATE TABLE chat_preferences (
    conversation_id TEXT PRIMARY KEY NOT NULL REFERENCES conversations(id) ON DELETE CASCADE,
    archived_at_ms INTEGER CHECK (archived_at_ms IS NULL OR archived_at_ms >= 0),
    -- 0 means muted until the person unmutes it.
    muted_until_ms INTEGER CHECK (muted_until_ms IS NULL OR muted_until_ms >= 0),
    -- Temporary messages: 0 off, or 1 day, 7 days or 90 days in seconds, agreed through WESH Content 1.
    timer_s INTEGER NOT NULL DEFAULT 0 CHECK (timer_s IN (0, 86400, 604800, 7776000)),
    -- Unsent text kept for later, sealed with the Keystore key like messages.
    draft BLOB CHECK (draft IS NULL OR length(draft) BETWEEN 29 AND 4124)
);

CREATE INDEX messages_starred ON messages(starred_at_ms) WHERE starred_at_ms IS NOT NULL;
CREATE INDEX messages_expiring ON messages(expires_at_ms) WHERE expires_at_ms IS NOT NULL;

-- Groups and channels can be muted on this phone too. 0 means until the person unmutes it.
ALTER TABLE chat_groups ADD COLUMN muted_until_ms INTEGER CHECK (muted_until_ms IS NULL OR muted_until_ms >= 0);
