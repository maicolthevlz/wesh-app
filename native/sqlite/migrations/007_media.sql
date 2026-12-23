CREATE TABLE media (
    conversation_id TEXT NOT NULL,
    message_id TEXT NOT NULL,
    mime TEXT NOT NULL CHECK (length(mime) BETWEEN 3 AND 102),
    name BLOB NOT NULL CHECK (length(name) > 0),
    size INTEGER NOT NULL CHECK (size BETWEEN 1 AND 26214400),
    sha256 BLOB NOT NULL CHECK (length(sha256) = 32),
    have BLOB,
    state TEXT NOT NULL CHECK (state IN ('sending', 'receiving', 'paused', 'complete', 'refused', 'cancelled')),
    attempts INTEGER NOT NULL DEFAULT 0 CHECK (attempts BETWEEN 0 AND 2),
    PRIMARY KEY (conversation_id, message_id),
    FOREIGN KEY (conversation_id, message_id)
        REFERENCES messages(conversation_id, id) ON DELETE CASCADE
);
