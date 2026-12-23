-- WESH Link (WESH NEXT Block F). Off until the owner turns it on, names the sites and the contacts.
-- A conversation marked here may ask this phone for pages from the allowed sites.
ALTER TABLE chat_preferences ADD COLUMN link_at_ms INTEGER CHECK (link_at_ms IS NULL OR link_at_ms >= 0);

CREATE TABLE link_gateway (
    id INTEGER PRIMARY KEY NOT NULL CHECK (id = 1),
    enabled INTEGER NOT NULL DEFAULT 0 CHECK (enabled IN (0, 1)),
    daily_requests INTEGER NOT NULL DEFAULT 20 CHECK (daily_requests BETWEEN 1 AND 500),
    daily_bytes INTEGER NOT NULL DEFAULT 2097152 CHECK (daily_bytes BETWEEN 1024 AND 104857600),
    -- 1 means pages are only fetched while the phone is on a network that does not charge by use.
    unmetered_only INTEGER NOT NULL DEFAULT 1 CHECK (unmetered_only IN (0, 1)),
    updated_at_ms INTEGER NOT NULL CHECK (updated_at_ms >= 0)
);

-- Sites the owner allows. A site also covers its subdomains.
CREATE TABLE link_sites (
    host TEXT PRIMARY KEY NOT NULL CHECK (length(host) BETWEEN 3 AND 253 AND host = lower(host) AND instr(host, '.') > 0),
    added_at_ms INTEGER NOT NULL CHECK (added_at_ms >= 0)
);

-- What each contact used per UTC day, to keep to the quota. Old days are removed as new ones start.
CREATE TABLE link_usage (
    conversation_id TEXT NOT NULL REFERENCES conversations(id) ON DELETE CASCADE,
    day INTEGER NOT NULL CHECK (day >= 0),
    requests INTEGER NOT NULL DEFAULT 0 CHECK (requests >= 0),
    bytes INTEGER NOT NULL DEFAULT 0 CHECK (bytes >= 0),
    PRIMARY KEY (conversation_id, day)
);
