-- WESH Content 1 (WESH NEXT Block C, Chats 2.0), replies, reactions, edits and deletions.
-- A deleted or locally removed message keeps its row with a sealed placeholder body, so a late copy
-- of the same message cannot bring it back.
ALTER TABLE messages ADD COLUMN reply_to TEXT CHECK (reply_to IS NULL OR length(reply_to) = 36);
ALTER TABLE messages ADD COLUMN edited_at_ms INTEGER CHECK (edited_at_ms IS NULL OR edited_at_ms >= 0);
ALTER TABLE messages ADD COLUMN deleted_at_ms INTEGER CHECK (deleted_at_ms IS NULL OR deleted_at_ms >= 0);
ALTER TABLE messages ADD COLUMN hidden_at_ms INTEGER CHECK (hidden_at_ms IS NULL OR hidden_at_ms >= 0);

-- One reaction per person and message, sealed like the body.
CREATE TABLE message_reactions (
    conversation_id TEXT NOT NULL,
    message_id TEXT NOT NULL,
    author TEXT NOT NULL CHECK (author IN ('me', 'peer')),
    emoji BLOB NOT NULL CHECK (length(emoji) BETWEEN 29 AND 92),
    recorded_at_ms INTEGER NOT NULL CHECK (recorded_at_ms >= 0),
    PRIMARY KEY (conversation_id, message_id, author),
    FOREIGN KEY (conversation_id, message_id)
        REFERENCES messages(conversation_id, id) ON DELETE CASCADE
);

-- Actions this phone sent, until the other phone answers whether it applied them.
CREATE TABLE content_outbox (
    conversation_id TEXT NOT NULL REFERENCES conversations(id) ON DELETE CASCADE,
    id TEXT NOT NULL CHECK (length(id) = 36),
    kind INTEGER NOT NULL CHECK (kind IN (1, 2, 3, 4)),
    target TEXT NOT NULL CHECK (length(target) = 36),
    body BLOB CHECK (body IS NULL OR length(body) BETWEEN 29 AND 4124),
    state TEXT NOT NULL DEFAULT 'pending' CHECK (state IN ('pending', 'applied', 'refused')),
    created_at_ms INTEGER NOT NULL CHECK (created_at_ms >= 0),
    PRIMARY KEY (conversation_id, id)
);

CREATE INDEX content_outbox_pending ON content_outbox(conversation_id, state, created_at_ms);
CREATE INDEX content_outbox_target ON content_outbox(conversation_id, target);
