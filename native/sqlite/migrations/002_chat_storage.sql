ALTER TABLE messages ADD COLUMN body_format INTEGER NOT NULL DEFAULT 0
    CHECK (body_format IN (0, 1));

DROP INDEX outbox_due;
ALTER TABLE outbox RENAME TO outbox_v1;

CREATE TABLE outbox (
    conversation_id TEXT NOT NULL,
    message_id TEXT NOT NULL,
    attempts INTEGER NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    next_attempt_at_ms INTEGER NOT NULL CHECK (next_attempt_at_ms >= 0),
    legacy_envelope BLOB,
    PRIMARY KEY (conversation_id, message_id),
    FOREIGN KEY (conversation_id, message_id)
        REFERENCES messages(conversation_id, id) ON DELETE CASCADE
);

INSERT INTO outbox (conversation_id, message_id, attempts, next_attempt_at_ms, legacy_envelope)
SELECT conversation_id, message_id, attempts, next_attempt_at_ms, envelope FROM outbox_v1;

DROP TABLE outbox_v1;
CREATE INDEX outbox_due ON outbox(next_attempt_at_ms);
