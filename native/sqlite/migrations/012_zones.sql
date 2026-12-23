-- WESH Zones 2.0 (WESH NEXT Block E). A zone is a group (chat_groups) that also has a shared log of
-- small operations, each signed by its author with their WESH identity, so any member can pass the
-- log on to any other member. The zone's content is rebuilt from the log and never stored apart.
CREATE TABLE zones (
    group_id TEXT PRIMARY KEY NOT NULL REFERENCES chat_groups(id) ON DELETE CASCADE,
    created_at_ms INTEGER NOT NULL CHECK (created_at_ms >= 0)
);

-- Each operation exactly as signed, sealed with the Keystore key. Only the next sequence number of
-- each author is ever stored, so (zone_id, author, seq) has no gaps.
CREATE TABLE zone_ops (
    zone_id TEXT NOT NULL REFERENCES zones(group_id) ON DELETE CASCADE,
    author TEXT NOT NULL CHECK (length(author) = 64),
    seq INTEGER NOT NULL CHECK (seq >= 1),
    lamport INTEGER NOT NULL CHECK (lamport >= 1),
    op BLOB NOT NULL CHECK (length(op) BETWEEN 29 AND 7028),
    PRIMARY KEY (zone_id, author, seq)
);

-- Requests to join, kept on the creator's phone until the creator decides. Only verified contacts ask.
CREATE TABLE zone_requests (
    zone_id TEXT NOT NULL REFERENCES zones(group_id) ON DELETE CASCADE,
    requester TEXT NOT NULL CHECK (length(requester) = 64),
    requested_at_ms INTEGER NOT NULL CHECK (requested_at_ms >= 0),
    PRIMARY KEY (zone_id, requester)
);

-- Zones this phone asked to join with an invitation code, until the creator adds it or it is withdrawn.
CREATE TABLE zone_invites (
    zone_id TEXT PRIMARY KEY NOT NULL CHECK (length(zone_id) = 36),
    admin TEXT NOT NULL CHECK (length(admin) = 64),
    sent INTEGER NOT NULL DEFAULT 0 CHECK (sent IN (0, 1)),
    created_at_ms INTEGER NOT NULL CHECK (created_at_ms >= 0)
);
