-- WESH Content 1, tipo 5: avisar a quien envió una nota de voz o foto de una vez que ya se escuchó o se vio.
-- SQLite no cambia un CHECK en su sitio, así que la tabla se rehace con los mismos datos.
CREATE TABLE content_outbox_next (
    conversation_id TEXT NOT NULL REFERENCES conversations(id) ON DELETE CASCADE,
    id TEXT NOT NULL CHECK (length(id) = 36),
    kind INTEGER NOT NULL CHECK (kind IN (1, 2, 3, 4, 5)),
    target TEXT NOT NULL CHECK (length(target) = 36),
    body BLOB CHECK (body IS NULL OR length(body) BETWEEN 29 AND 4124),
    state TEXT NOT NULL DEFAULT 'pending' CHECK (state IN ('pending', 'applied', 'refused')),
    created_at_ms INTEGER NOT NULL CHECK (created_at_ms >= 0),
    PRIMARY KEY (conversation_id, id)
);

INSERT INTO content_outbox_next (conversation_id, id, kind, target, body, state, created_at_ms)
    SELECT conversation_id, id, kind, target, body, state, created_at_ms FROM content_outbox;

DROP TABLE content_outbox;

ALTER TABLE content_outbox_next RENAME TO content_outbox;

CREATE INDEX content_outbox_pending ON content_outbox(conversation_id, state, created_at_ms);

CREATE INDEX content_outbox_target ON content_outbox(conversation_id, target);
