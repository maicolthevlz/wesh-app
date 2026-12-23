-- WESH Zones, historial para quien entra tarde. Tipo 6 de WESH Content: la hora original de un mensaje
-- de zona que su autor reenvio a un miembro nuevo. SQLite no cambia un CHECK en su sitio, asi que la
-- tabla se rehace con los mismos datos.
CREATE TABLE content_outbox_next (
    conversation_id TEXT NOT NULL REFERENCES conversations(id) ON DELETE CASCADE,
    id TEXT NOT NULL CHECK (length(id) = 36),
    kind INTEGER NOT NULL CHECK (kind IN (1, 2, 3, 4, 5, 6)),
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

-- 1 marca una entrega de historial: el mensaje se escribio antes de que ese miembro entrara a la zona.
ALTER TABLE group_outbox ADD COLUMN history INTEGER NOT NULL DEFAULT 0 CHECK (history IN (0, 1));
