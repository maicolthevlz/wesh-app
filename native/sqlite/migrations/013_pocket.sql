-- WESH Pocket (WESH NEXT Block E): the offline library. Each row describes one file kept in the
-- app's private storage. The licence is what the person stated when adding it, and it decides
-- whether WESH offers to pass the item on.
CREATE TABLE pocket_items (
    id TEXT PRIMARY KEY NOT NULL CHECK (length(id) = 36),
    title TEXT NOT NULL CHECK (length(title) BETWEEN 1 AND 120),
    category TEXT NOT NULL CHECK (category IN ('book', 'document', 'map', 'course', 'package', 'other')),
    license TEXT NOT NULL CHECK (license IN ('public-domain', 'cc0', 'cc-by', 'cc-by-sa', 'cc-by-nc', 'cc-by-nc-sa',
        'odbl', 'open-source', 'own', 'permission', 'personal', 'unknown')),
    author TEXT NOT NULL DEFAULT '' CHECK (length(author) <= 120),
    description TEXT NOT NULL DEFAULT '' CHECK (length(description) <= 1000),
    file_name TEXT NOT NULL CHECK (length(file_name) BETWEEN 1 AND 255),
    mime TEXT NOT NULL CHECK (length(mime) BETWEEN 3 AND 255),
    size INTEGER NOT NULL CHECK (size BETWEEN 1 AND 1073741824),
    sha256 TEXT NOT NULL CHECK (length(sha256) = 64),
    origin TEXT NOT NULL CHECK (origin IN ('import', 'group')),
    added_at_ms INTEGER NOT NULL CHECK (added_at_ms >= 0)
);

CREATE UNIQUE INDEX pocket_items_hash ON pocket_items (sha256);
CREATE INDEX pocket_items_category ON pocket_items (category, added_at_ms);
