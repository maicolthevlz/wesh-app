-- WESH Swarm 1, Air 1 and Network Memory (WESH NEXT Block D).
-- A file shared in a group is named by the Merkle root of its chunks (RFC 9162, SHA-256).
-- The chunks live as sealed files in the app's private storage, never in this database.
CREATE TABLE swarm_content (
    root BLOB PRIMARY KEY NOT NULL CHECK (length(root) = 32),
    mime TEXT NOT NULL CHECK (length(mime) BETWEEN 3 AND 102),
    -- The file name, sealed with the Keystore key.
    name BLOB NOT NULL CHECK (length(name) BETWEEN 29 AND 508),
    size INTEGER NOT NULL CHECK (size BETWEEN 1 AND 26214400),
    -- Bitmap of the chunks already here, NULL once the file is complete.
    have BLOB CHECK (have IS NULL OR length(have) <= 267),
    state TEXT NOT NULL CHECK (state IN ('receiving', 'paused', 'complete')),
    created_at_ms INTEGER NOT NULL CHECK (created_at_ms >= 0)
);

-- Where each file was shared. A phone only serves a file to members of a group it was shared in.
CREATE TABLE swarm_shares (
    group_id TEXT NOT NULL,
    message_id TEXT NOT NULL,
    root BLOB NOT NULL REFERENCES swarm_content(root) ON DELETE CASCADE,
    PRIMARY KEY (group_id, message_id),
    FOREIGN KEY (group_id, message_id) REFERENCES group_messages(group_id, id) ON DELETE CASCADE
);

CREATE INDEX swarm_shares_by_root ON swarm_shares(root);

-- Network Memory: whether this phone serves its copies of group files to other members.
ALTER TABLE chat_groups ADD COLUMN serve_copies INTEGER NOT NULL DEFAULT 1 CHECK (serve_copies IN (0, 1));
