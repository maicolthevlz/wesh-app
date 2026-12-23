-- WESH Safe (WESH NEXT Block F). Nothing here leaves the phone unless the person sends it.
-- A conversation marked as an emergency contact receives SOS and wellbeing messages.
ALTER TABLE chat_preferences ADD COLUMN emergency_at_ms INTEGER CHECK (emergency_at_ms IS NULL OR emergency_at_ms >= 0);

-- Meeting points the person saved. Coordinates are optional and come from the person or from one
-- location reading they asked for.
CREATE TABLE safe_points (
    id TEXT PRIMARY KEY NOT NULL CHECK (length(id) = 36),
    name TEXT NOT NULL CHECK (length(name) BETWEEN 1 AND 80),
    note TEXT NOT NULL DEFAULT '' CHECK (length(note) <= 1000),
    latitude REAL CHECK (latitude IS NULL OR latitude BETWEEN -90 AND 90),
    longitude REAL CHECK (longitude IS NULL OR longitude BETWEEN -180 AND 180),
    accuracy_m INTEGER CHECK (accuracy_m IS NULL OR accuracy_m BETWEEN 0 AND 100000),
    created_at_ms INTEGER NOT NULL CHECK (created_at_ms >= 0),
    CHECK ((latitude IS NULL) = (longitude IS NULL))
);

-- Optional emergency information the person wrote about themselves, sealed with the Keystore key.
CREATE TABLE safe_profile (
    id INTEGER PRIMARY KEY NOT NULL CHECK (id = 1),
    body BLOB NOT NULL CHECK (length(body) BETWEEN 29 AND 6100),
    updated_at_ms INTEGER NOT NULL CHECK (updated_at_ms >= 0)
);
