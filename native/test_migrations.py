"""Run with python3 -m unittest discover -s native -p 'test_*.py'."""

from pathlib import Path
import sqlite3
import tempfile
import unittest


MIGRATIONS = Path(__file__).resolve().parent / "sqlite" / "migrations"


def open_database(path):
    connection = sqlite3.connect(path)
    connection.execute("PRAGMA foreign_keys = ON")
    return connection


def apply_migrations(connection, directory=MIGRATIONS):
    version = connection.execute("PRAGMA user_version").fetchone()[0]
    files = sorted(directory.glob("[0-9][0-9][0-9]_*.sql"))
    numbers = [int(file.name[:3]) for file in files]
    if numbers != list(range(1, len(files) + 1)) or version > len(files):
        raise ValueError(f"Unsupported migration sequence at version {version}")
    for number, file in zip(numbers[version:], files[version:]):
        migration = file.read_text(encoding="utf-8")
        try:
            connection.executescript(
                f"BEGIN IMMEDIATE;\n{migration}\n"
                f"PRAGMA user_version = {number};\nCOMMIT;"
            )
        except sqlite3.Error:
            connection.rollback()
            raise


class MigrationTests(unittest.TestCase):
    def setUp(self):
        self.folder = tempfile.TemporaryDirectory()
        self.addCleanup(self.folder.cleanup)
        self.path = Path(self.folder.name) / "wesh.db"
        self.db = open_database(self.path)
        self.addCleanup(lambda: self.db.close())
        apply_migrations(self.db)

    def add_outgoing(self):
        self.db.execute(
            "INSERT INTO contacts (fingerprint, public_key, display_name) VALUES (?, ?, ?)",
            ("peer", b"public", "Contacto"),
        )
        self.db.execute(
            "INSERT INTO conversations VALUES (?, ?, ?)", ("chat", "peer", 1)
        )
        self.db.execute(
            """INSERT INTO messages
               (conversation_id, id, direction, body, recorded_at_ms, body_format)
               VALUES (?, ?, ?, ?, ?, ?)""",
            ("chat", "m1", "outgoing", b"opaque test blob", 2, 1),
        )
        self.db.execute(
            """INSERT INTO outbox
               (conversation_id, message_id, next_attempt_at_ms)
               VALUES (?, ?, ?)""",
            ("chat", "m1", 3),
        )

    def test_pending_message_survives_reopen_and_migration_rerun(self):
        with self.db:
            self.add_outgoing()
        self.db.close()

        self.db = open_database(self.path)
        apply_migrations(self.db)
        self.assertEqual(self.db.execute("PRAGMA user_version").fetchone(), (16,))
        self.assertEqual(
            self.db.execute("SELECT message_id, attempts, legacy_envelope FROM outbox").fetchall(),
            [("m1", 0, None)],
        )
        self.assertEqual(self.db.execute("PRAGMA foreign_key_check").fetchall(), [])

    def test_message_and_queue_roll_back_together(self):
        with self.assertRaises(sqlite3.IntegrityError), self.db:
            self.add_outgoing()
            self.db.execute("UPDATE outbox SET attempts = -1")
        self.assertEqual(self.db.execute("SELECT COUNT(*) FROM messages").fetchone(), (0,))
        self.assertEqual(self.db.execute("SELECT COUNT(*) FROM outbox").fetchone(), (0,))

    def test_receipt_remains_after_queue_entry_is_removed(self):
        with self.db:
            self.add_outgoing()
        with self.db:
            receipt = ("chat", "m1", "delivered", 4)
            self.db.execute("INSERT INTO receipts VALUES (?, ?, ?, ?)", receipt)
            self.db.execute("DELETE FROM outbox WHERE conversation_id = 'chat'")
        with self.assertRaises(sqlite3.IntegrityError), self.db:
            self.db.execute("INSERT INTO receipts VALUES (?, ?, ?, ?)", receipt)
        with self.assertRaises(sqlite3.IntegrityError), self.db:
            self.db.execute(
                "INSERT INTO receipts VALUES (?, ?, ?, ?)",
                ("other", "m1", "delivered", 5),
            )
        self.assertEqual(self.db.execute("SELECT * FROM receipts").fetchall(), [receipt])

    def test_existing_v1_database_keeps_identity_messages_and_outbox(self):
        legacy = open_database(Path(self.folder.name) / "legacy.db")
        self.addCleanup(legacy.close)
        legacy.executescript(
            (MIGRATIONS / "001_core.sql").read_text(encoding="utf-8")
            + "\nPRAGMA user_version = 1;"
        )
        with legacy:
            legacy.execute(
                "INSERT INTO local_identity VALUES (?, ?, ?, ?, ?, ?)",
                (1, "local", b"local-key", "keystore", "Maicol", 1),
            )
            legacy.execute(
                "INSERT INTO contacts VALUES (?, ?, ?, ?, ?)",
                ("peer", b"peer-key", "Contacto", 2, None),
            )
            legacy.execute("INSERT INTO conversations VALUES ('chat', 'peer', 3)")
            legacy.execute(
                "INSERT INTO messages VALUES (?, ?, ?, ?, ?)",
                ("chat", "m1", "outgoing", b"legacy body", 4),
            )
            legacy.execute(
                "INSERT INTO outbox VALUES (?, ?, ?, ?, ?)",
                ("chat", "m1", b"legacy envelope", 2, 6),
            )

        apply_migrations(legacy)
        self.assertEqual(legacy.execute("PRAGMA user_version").fetchone(), (16,))
        self.assertEqual(
            legacy.execute("SELECT display_name FROM local_identity").fetchone(), ("Maicol",)
        )
        self.assertEqual(
            legacy.execute("SELECT body, body_format FROM messages").fetchone(), (b"legacy body", 0)
        )
        self.assertEqual(
            legacy.execute("SELECT * FROM outbox").fetchone(),
            ("chat", "m1", 2, 6, b"legacy envelope"),
        )
        self.assertEqual(legacy.execute("PRAGMA foreign_key_check").fetchall(), [])

    def test_private_zone_notes_survive_restart(self):
        with self.db:
            self.db.execute("INSERT INTO private_zones VALUES (?, ?, ?, ?)",
                            ("zone", "Calle de Ceniza", bytes(range(28)), 100))
        self.db.close()
        self.db = open_database(self.path)
        apply_migrations(self.db)
        self.assertEqual(self.db.execute("SELECT name, notes FROM private_zones").fetchone(),
                         ("Calle de Ceniza", bytes(range(28))))

    def add_relay(self, message_id="00000000-0000-4000-8000-000000000001", remaining=2):
        self.db.execute(
            "INSERT INTO relay_seen VALUES (?, ?, ?, ?, ?, ?)",
            (message_id, "a" * 64, "b" * 64, 200, 3, bytes(range(32))),
        )
        self.db.execute(
            "INSERT INTO relay_envelopes (id, remaining_hops, encoded, created_at_ms) VALUES (?, ?, ?, ?)",
            (message_id, remaining, b"opaque encrypted envelope", 100),
        )
        return message_id

    def test_relay_queue_and_forward_history_survive_reopen(self):
        with self.db:
            message_id = self.add_relay()
            self.db.execute(
                "INSERT INTO relay_forwarded VALUES (?, ?, ?)", (message_id, "c" * 64, 120)
            )
        self.db.close()
        self.db = open_database(self.path)
        apply_migrations(self.db)
        self.assertEqual(
            self.db.execute("SELECT remaining_hops, encoded FROM relay_envelopes").fetchall(),
            [(2, b"opaque encrypted envelope")],
        )
        self.assertEqual(
            self.db.execute("SELECT peer FROM relay_forwarded").fetchall(), [("c" * 64,)]
        )
        self.assertEqual(self.db.execute("PRAGMA foreign_key_check").fetchall(), [])

    def test_relay_removal_retains_dedup_tombstone_and_expiry_cascades(self):
        with self.db:
            first = self.add_relay()
            second = self.add_relay(message_id="00000000-0000-4000-8000-000000000002")
            self.db.execute(
                "INSERT INTO relay_forwarded VALUES (?, ?, ?)", (first, "c" * 64, 120)
            )
            self.db.execute(
                "INSERT INTO relay_forwarded VALUES (?, ?, ?)", (second, "d" * 64, 120)
            )
            self.db.execute("DELETE FROM relay_envelopes WHERE id = ?", (first,))
        self.assertEqual(self.db.execute("SELECT id FROM relay_seen ORDER BY id").fetchall(), [(first,), (second,)])
        self.assertEqual(self.db.execute("SELECT id FROM relay_envelopes").fetchall(), [(second,)])
        self.assertEqual(self.db.execute("SELECT id FROM relay_forwarded").fetchall(), [(second,)])
        with self.assertRaises(sqlite3.IntegrityError), self.db:
            self.add_relay(message_id=first)
        with self.db:
            self.db.execute("DELETE FROM relay_seen WHERE expires_at_ms <= ?", (200,))
        for table in ("relay_seen", "relay_envelopes", "relay_forwarded"):
            self.assertEqual(self.db.execute(f"SELECT COUNT(*) FROM {table}").fetchone(), (0,))

    def test_relay_invalid_hop_or_blob_rolls_back_insert(self):
        with self.assertRaises(sqlite3.IntegrityError), self.db:
            self.add_relay(remaining=-1)
        self.assertEqual(self.db.execute("SELECT COUNT(*) FROM relay_seen").fetchone(), (0,))
        with self.db:
            self.add_relay()
        with self.assertRaises(sqlite3.IntegrityError), self.db:
            self.db.execute("UPDATE relay_envelopes SET encoded = ?", (bytes(16385),))
        with self.assertRaises(sqlite3.IntegrityError), self.db:
            self.db.execute("UPDATE relay_envelopes SET encoded = ?", ("not a blob",))

    def test_existing_v3_zone_retained_when_relay_migration_applied(self):
        legacy = open_database(Path(self.folder.name) / "v3.db")
        self.addCleanup(legacy.close)
        for version, migration in enumerate(sorted(MIGRATIONS.glob("00[1-3]_*.sql")), start=1):
            legacy.executescript(migration.read_text(encoding="utf-8") + f"\nPRAGMA user_version = {version};")
        with legacy:
            legacy.execute("INSERT INTO private_zones VALUES ('zone', 'Private', NULL, 100)")
        apply_migrations(legacy)
        self.assertEqual(legacy.execute("PRAGMA user_version").fetchone(), (16,))
        self.assertEqual(legacy.execute("SELECT id, name FROM private_zones").fetchall(), [("zone", "Private")])
        self.assertEqual(legacy.execute("SELECT COUNT(*) FROM relay_seen").fetchone(), (0,))

    def test_failed_migration_leaves_database_at_prior_version(self):
        directory = Path(self.folder.name)
        (directory / "001_core.sql").write_text("", encoding="utf-8")
        (directory / "002_chat_storage.sql").write_text("", encoding="utf-8")
        (directory / "003_private_zones.sql").write_text("", encoding="utf-8")
        (directory / "004_relay_storage.sql").write_text("", encoding="utf-8")
        (directory / "005_nexus_presence.sql").write_text("", encoding="utf-8")
        (directory / "006_mesh_routing.sql").write_text("", encoding="utf-8")
        (directory / "007_media.sql").write_text("", encoding="utf-8")
        (directory / "008_groups.sql").write_text("", encoding="utf-8")
        (directory / "009_content.sql").write_text("", encoding="utf-8")
        (directory / "010_chat_library.sql").write_text("", encoding="utf-8")
        (directory / "011_swarm.sql").write_text("", encoding="utf-8")
        (directory / "012_zones.sql").write_text("", encoding="utf-8")
        (directory / "013_pocket.sql").write_text("", encoding="utf-8")
        (directory / "014_safe.sql").write_text("", encoding="utf-8")
        (directory / "015_link.sql").write_text("", encoding="utf-8")
        (directory / "016_everywhere.sql").write_text("", encoding="utf-8")
        (directory / "017_broken.sql").write_text(
            "CREATE TABLE partial (id INTEGER);\nINVALID SQL;", encoding="utf-8"
        )
        with self.assertRaises(sqlite3.Error):
            apply_migrations(self.db, directory)
        self.assertEqual(self.db.execute("PRAGMA user_version").fetchone(), (16,))
        self.assertEqual(
            self.db.execute("SELECT name FROM sqlite_master WHERE name = 'partial'").fetchall(),
            [],
        )


    def test_mesh_copies_default_to_one_and_stay_bounded(self):
        legacy = open_database(Path(self.folder.name) / "v5.db")
        self.addCleanup(legacy.close)
        for version, migration in enumerate(sorted(MIGRATIONS.glob("00[1-5]_*.sql")), start=1):
            legacy.executescript(migration.read_text(encoding="utf-8") + f"\nPRAGMA user_version = {version};")
        with legacy:
            legacy.execute("INSERT INTO relay_seen VALUES (?, ?, ?, ?, ?, ?)",
                           ("00000000-0000-4000-8000-000000000009", "a" * 64, "b" * 64, 200, 3, bytes(range(32))))
            legacy.execute("INSERT INTO relay_envelopes VALUES (?, ?, ?, ?)",
                           ("00000000-0000-4000-8000-000000000009", 2, b"envelope", 100))
        apply_migrations(legacy)
        self.assertEqual(legacy.execute("SELECT copies FROM relay_envelopes").fetchall(), [(1,)])
        for value in (-1, 17):
            with self.assertRaises(sqlite3.IntegrityError), legacy:
                legacy.execute("UPDATE relay_envelopes SET copies = ?", (value,))

    def test_media_follows_its_message_and_stays_bounded(self):
        with self.db:
            self.add_outgoing()
            self.db.execute(
                "INSERT INTO media (conversation_id, message_id, mime, name, size, sha256, state) VALUES (?, ?, ?, ?, ?, ?, ?)",
                ("chat", "m1", "image/jpeg", b"sealed name", 1000, bytes(32), "sending"))
        bad = (
            ("chat", "m1", "image/jpeg", b"n", 0, bytes(32), "sending"),
            ("chat", "m1", "image/jpeg", b"n", 26214401, bytes(32), "sending"),
            ("chat", "m1", "image/jpeg", b"n", 10, bytes(31), "sending"),
            ("chat", "m1", "image/jpeg", b"n", 10, bytes(32), "lost"),
            ("chat", "missing", "image/jpeg", b"n", 10, bytes(32), "sending"),
        )
        for values in bad:
            with self.assertRaises(sqlite3.IntegrityError), self.db:
                self.db.execute("DELETE FROM media")
                self.db.execute(
                    "INSERT INTO media (conversation_id, message_id, mime, name, size, sha256, state) VALUES (?, ?, ?, ?, ?, ?, ?)",
                    values)
        with self.assertRaises(sqlite3.IntegrityError), self.db:
            self.db.execute("UPDATE media SET attempts = 3")
        with self.db:
            self.db.execute("DELETE FROM messages WHERE id = 'm1'")
        self.assertEqual(self.db.execute("SELECT COUNT(*) FROM media").fetchone(), (0,))

    def test_groups_are_bounded_and_clean_up(self):
        group = "00000000-0000-4000-8000-000000000001"
        message = "00000000-0000-4000-8000-000000000002"
        with self.db:
            self.db.execute("INSERT INTO chat_groups (id, version, name, admin, created_at_ms) VALUES (?, 1, ?, ?, 1)",
                            (group, bytes(40), "a" * 64))
            self.db.execute("INSERT INTO group_members (group_id, fingerprint) VALUES (?, ?)", (group, "b" * 64))
            self.db.execute("INSERT INTO group_messages VALUES (?, ?, ?, 'outgoing', ?, 1)", (group, message, "a" * 64, bytes(40)))
            self.db.execute("INSERT INTO group_outbox (group_id, message_id, recipient, updated_at_ms) VALUES (?, ?, ?, 1)",
                            (group, message, "b" * 64))
        for statement, values in (
            ("INSERT INTO chat_groups (id, version, name, admin, created_at_ms) VALUES (?, 0, ?, ?, 1)", ("x" * 36, bytes(40), "a" * 64)),
            ("INSERT INTO chat_groups (id, version, name, admin, created_at_ms) VALUES (?, 1, ?, ?, 1)", ("x" * 36, bytes(10), "a" * 64)),
            ("INSERT INTO chat_groups (id, version, name, admin, kind, created_at_ms) VALUES (?, 1, ?, ?, 'forum', 1)", ("x" * 36, bytes(40), "a" * 64)),
            ("UPDATE chat_groups SET muted_until_ms = -1 WHERE id = ?", (group,)),
            ("INSERT INTO group_members (group_id, fingerprint) VALUES (?, ?)", ("y" * 36, "c" * 64)),
            ("INSERT INTO group_messages VALUES (?, ?, ?, 'sideways', ?, 1)", (group, "z" * 36, "a" * 64, bytes(40))),
            ("INSERT INTO group_outbox (group_id, message_id, recipient, state, updated_at_ms) VALUES (?, ?, ?, 'lost', 1)",
             (group, message, "c" * 64)),
            ("INSERT INTO group_outbox (group_id, message_id, recipient, updated_at_ms) VALUES (?, ?, ?, 1)",
             (group, "w" * 36, "c" * 64)),
        ):
            with self.assertRaises(sqlite3.IntegrityError), self.db:
                self.db.execute(statement, values)
        with self.db:
            self.db.execute("DELETE FROM chat_groups WHERE id = ?", (group,))
        for table in ("group_members", "group_messages", "group_outbox"):
            self.assertEqual(self.db.execute(f"SELECT COUNT(*) FROM {table}").fetchone(), (0,))

    def test_content_actions_are_bounded_and_clean_up(self):
        chat, message, action = "f" * 64, "00000000-0000-4000-8000-000000000003", "00000000-0000-4000-8000-000000000004"
        with self.db:
            self.db.execute("INSERT INTO contacts (fingerprint, public_key, display_name) VALUES (?, ?, ?)", (chat, b"public", "Ana"))
            self.db.execute("INSERT INTO conversations VALUES (?, ?, 1)", (chat, chat))
            self.db.execute("INSERT INTO messages (conversation_id, id, direction, body, recorded_at_ms, reply_to) VALUES (?, ?, 'incoming', ?, 1, ?)",
                            (chat, message, bytes(40), action))
            self.db.execute("INSERT INTO message_reactions VALUES (?, ?, 'me', ?, 1)", (chat, message, bytes(30)))
            self.db.execute("INSERT INTO content_outbox (conversation_id, id, kind, target, body, created_at_ms) VALUES (?, ?, 2, ?, ?, 1)",
                            (chat, action, message, bytes(40)))
        for statement, values in (
            ("UPDATE messages SET reply_to = ? WHERE id = ?", ("short", message)),
            ("UPDATE messages SET edited_at_ms = -1 WHERE id = ?", (message,)),
            ("INSERT INTO message_reactions VALUES (?, ?, 'peer', ?, 1)", (chat, message, bytes(200))),
            ("INSERT INTO message_reactions VALUES (?, ?, 'other', ?, 1)", (chat, message, bytes(30))),
            ("INSERT INTO message_reactions VALUES (?, ?, 'peer', ?, 1)", (chat, "9" * 36, bytes(30))),
            ("INSERT INTO content_outbox (conversation_id, id, kind, target, created_at_ms) VALUES (?, ?, 5, ?, 1)", (chat, "8" * 36, message)),
            ("INSERT INTO content_outbox (conversation_id, id, kind, target, state, created_at_ms) VALUES (?, ?, 1, ?, 'lost', 1)",
             (chat, "7" * 36, message)),
        ):
            with self.assertRaises(sqlite3.IntegrityError), self.db:
                self.db.execute(statement, values)
        with self.db:
            self.db.execute("DELETE FROM messages WHERE id = ?", (message,))
        self.assertEqual(self.db.execute("SELECT COUNT(*) FROM message_reactions").fetchone(), (0,))
        with self.db:
            self.db.execute("DELETE FROM conversations WHERE id = ?", (chat,))
        self.assertEqual(self.db.execute("SELECT COUNT(*) FROM content_outbox").fetchone(), (0,))

    def test_chat_preferences_are_bounded_and_follow_the_conversation(self):
        chat = "e" * 64
        with self.db:
            self.db.execute("INSERT INTO contacts (fingerprint, public_key, display_name) VALUES (?, ?, ?)", (chat, b"public", "Eva"))
            self.db.execute("INSERT INTO conversations VALUES (?, ?, 1)", (chat, chat))
            self.db.execute("INSERT INTO chat_preferences (conversation_id, archived_at_ms, muted_until_ms, timer_s, draft) VALUES (?, 5, 0, 86400, ?)", (chat, bytes(40)))
            self.db.execute("INSERT INTO messages (conversation_id, id, direction, body, recorded_at_ms, starred_at_ms) VALUES (?, ?, 'incoming', ?, 1, 2)",
                            (chat, "00000000-0000-4000-8000-000000000005", bytes(40)))
        for statement, values in (
            ("INSERT INTO chat_preferences (conversation_id, archived_at_ms) VALUES (?, 1)", ("nadie",)),
            ("UPDATE chat_preferences SET draft = ? WHERE conversation_id = ?", (bytes(10), chat)),
            ("UPDATE chat_preferences SET timer_s = 60 WHERE conversation_id = ?", (chat,)),
            ("UPDATE messages SET expires_at_ms = -1 WHERE conversation_id = ?", (chat,)),
            ("UPDATE chat_preferences SET muted_until_ms = -1 WHERE conversation_id = ?", (chat,)),
            ("UPDATE messages SET pinned_at_ms = -1 WHERE conversation_id = ?", (chat,)),
        ):
            with self.assertRaises(sqlite3.IntegrityError), self.db:
                self.db.execute(statement, values)
        with self.db:
            self.db.execute("DELETE FROM conversations WHERE id = ?", (chat,))
        self.assertEqual(self.db.execute("SELECT COUNT(*) FROM chat_preferences").fetchone(), (0,))

    def test_group_files_are_bounded_and_follow_their_messages(self):
        group = "00000000-0000-4000-8000-0000000000a1"
        message = "00000000-0000-4000-8000-0000000000a2"
        root = bytes(range(32))
        with self.db:
            self.db.execute("INSERT INTO chat_groups (id, version, name, admin, created_at_ms) VALUES (?, 1, ?, ?, 1)", (group, bytes(40), "a" * 64))
            self.db.execute("INSERT INTO group_messages (group_id, id, sender, direction, body, recorded_at_ms) VALUES (?, ?, ?, 'incoming', ?, 1)",
                            (group, message, "b" * 64, bytes(40)))
            self.db.execute("INSERT INTO swarm_content (root, mime, name, size, have, state, created_at_ms) VALUES (?, 'image/png', ?, 5, ?, 'receiving', 1)",
                            (root, bytes(40), bytes(1)))
            self.db.execute("INSERT INTO swarm_shares (group_id, message_id, root) VALUES (?, ?, ?)", (group, message, root))
        self.assertEqual(self.db.execute("SELECT serve_copies FROM chat_groups").fetchone(), (1,))
        for statement, values in (
            ("INSERT INTO swarm_content (root, mime, name, size, state, created_at_ms) VALUES (?, 'image/png', ?, 5, 'receiving', 1)", (bytes(31), bytes(40))),
            ("UPDATE swarm_content SET size = 26214401", ()),
            ("UPDATE swarm_content SET have = ?", (bytes(268),)),
            ("UPDATE swarm_content SET state = 'sending'", ()),
            ("UPDATE chat_groups SET serve_copies = 2", ()),
            ("INSERT INTO swarm_shares (group_id, message_id, root) VALUES (?, 'nadie', ?)", (group, root)),
        ):
            with self.assertRaises(sqlite3.IntegrityError), self.db:
                self.db.execute(statement, values)
        with self.db:
            self.db.execute("DELETE FROM chat_groups WHERE id = ?", (group,))
        self.assertEqual(self.db.execute("SELECT COUNT(*) FROM swarm_shares").fetchone(), (0,))
        # The content row stays until the app removes files nobody shares any more.
        self.assertEqual(self.db.execute("SELECT COUNT(*) FROM swarm_content").fetchone(), (1,))

    def test_zone_logs_are_bounded_and_follow_their_group(self):
        zone = "00000000-0000-4000-8000-0000000000b1"
        with self.db:
            self.db.execute("INSERT INTO chat_groups (id, version, name, admin, created_at_ms) VALUES (?, 1, ?, ?, 1)", (zone, bytes(40), "a" * 64))
            self.db.execute("INSERT INTO zones (group_id, created_at_ms) VALUES (?, 1)", (zone,))
            self.db.execute("INSERT INTO zone_ops (zone_id, author, seq, lamport, op) VALUES (?, ?, 1, 1, ?)", (zone, "a" * 64, bytes(200)))
            self.db.execute("INSERT INTO zone_requests (zone_id, requester, requested_at_ms) VALUES (?, ?, 1)", (zone, "b" * 64))
            self.db.execute("INSERT INTO zone_invites (zone_id, admin, created_at_ms) VALUES (?, ?, 1)", ("00000000-0000-4000-8000-0000000000b2", "c" * 64))
        for statement, values in (
            ("INSERT INTO zones (group_id, created_at_ms) VALUES ('nadie', 1)", ()),
            ("INSERT INTO zone_ops (zone_id, author, seq, lamport, op) VALUES (?, ?, 1, 1, ?)", (zone, "a" * 64, bytes(200))),
            ("INSERT INTO zone_ops (zone_id, author, seq, lamport, op) VALUES (?, ?, 0, 1, ?)", (zone, "b" * 64, bytes(200))),
            ("INSERT INTO zone_ops (zone_id, author, seq, lamport, op) VALUES (?, ?, 2, 1, ?)", (zone, "a" * 64, bytes(7029))),
            ("INSERT INTO zone_ops (zone_id, author, seq, lamport, op) VALUES (?, ?, 2, 1, ?)", (zone, "short", bytes(200))),
            ("INSERT INTO zone_invites (zone_id, admin, sent, created_at_ms) VALUES ('x', ?, 0, 1)", ("c" * 64,)),
            ("UPDATE zone_invites SET sent = 2", ()),
        ):
            with self.assertRaises(sqlite3.IntegrityError), self.db:
                self.db.execute(statement, values)
        with self.db:
            self.db.execute("DELETE FROM chat_groups WHERE id = ?", (zone,))
        for table in ("zones", "zone_ops", "zone_requests"):
            self.assertEqual(self.db.execute(f"SELECT COUNT(*) FROM {table}").fetchone(), (0,))
        self.assertEqual(self.db.execute("SELECT COUNT(*) FROM zone_invites").fetchone(), (1,))

    def test_pocket_items_are_bounded_and_unique(self):
        row = ("00000000-0000-4000-8000-0000000000c1", "Álgebra", "book", "cc-by", "", "", "algebra.pdf",
               "application/pdf", 1000, "a" * 64, "import", 1)
        insert = ("INSERT INTO pocket_items (id, title, category, license, author, description, file_name, mime, size, sha256, origin, added_at_ms)"
                  " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")
        with self.db:
            self.db.execute(insert, row)
        for change in ({1: ""}, {2: "music"}, {3: "gpl"}, {8: 0}, {8: 1073741825}, {9: "short"}, {10: "web"}, {9: "a" * 64}):
            values = list(row)
            values[0] = "00000000-0000-4000-8000-0000000000c2"
            if 9 not in change:
                values[9] = "b" * 64
            for index, value in change.items():
                values[index] = value
            with self.assertRaises(sqlite3.IntegrityError), self.db:
                self.db.execute(insert, values)

    def test_safe_points_and_profile_are_bounded(self):
        insert = ("INSERT INTO safe_points (id, name, note, latitude, longitude, accuracy_m, created_at_ms)"
                  " VALUES (?, ?, ?, ?, ?, ?, ?)")
        row = ("00000000-0000-4000-8000-0000000000d1", "Parque", "", 4.6, -74.08, 25, 1)
        with self.db:
            self.db.execute(insert, row)
            self.db.execute(insert, ("00000000-0000-4000-8000-0000000000d2", "Iglesia", "", None, None, None, 1))
            self.db.execute("INSERT INTO safe_profile VALUES (1, ?, 1)", (bytes(40),))
        for change in ({1: ""}, {3: 91.0}, {4: -181.0}, {3: None}, {5: -1}, {0: "short"}):
            values = list(row)
            values[0] = "00000000-0000-4000-8000-0000000000d3" if 0 not in change else values[0]
            for index, value in change.items():
                values[index] = value
            with self.assertRaises(sqlite3.IntegrityError), self.db:
                self.db.execute(insert, values)
        for values in ((2, bytes(40), 1), (1, bytes(10), 1)):
            with self.assertRaises(sqlite3.IntegrityError), self.db:
                self.db.execute("INSERT OR REPLACE INTO safe_profile VALUES (?, ?, ?)", values)

    def test_link_gateway_is_bounded(self):
        with self.db:
            self.db.execute("INSERT INTO link_gateway (id, updated_at_ms) VALUES (1, 1)")
            self.db.execute("INSERT INTO link_sites VALUES ('example.org', 1)")
        row = self.db.execute("SELECT enabled, daily_requests, daily_bytes, unmetered_only FROM link_gateway").fetchone()
        self.assertEqual(row, (0, 20, 2097152, 1))
        for sql, values in (
            ("INSERT INTO link_gateway (id, updated_at_ms) VALUES (2, 1)", ()),
            ("UPDATE link_gateway SET daily_requests = 0", ()),
            ("UPDATE link_gateway SET daily_bytes = 10", ()),
            ("UPDATE link_gateway SET enabled = 2", ()),
            ("INSERT INTO link_sites VALUES (?, 1)", ("Example.COM",)),
            ("INSERT INTO link_sites VALUES (?, 1)", ("intranet",)),
            ("INSERT INTO link_usage (conversation_id, day, requests) VALUES ('missing', 1, 1)", ()),
        ):
            with self.assertRaises(sqlite3.IntegrityError), self.db:
                self.db.execute(sql, values)

    def test_own_notes_keep_text_or_tombstone(self):
        with self.db:
            self.db.execute("INSERT INTO own_notes (id, body, changed_at_ms, origin) VALUES (?, ?, 1, ?)",
                            ("0f8fad5b-d9cb-469f-a165-70867728950e", b"x" * 40, "a" * 64))
            self.db.execute("INSERT INTO own_notes (id, body, changed_at_ms, origin, removed) VALUES (?, NULL, 1, ?, 1)",
                            ("1f8fad5b-d9cb-469f-a165-70867728950e", "a" * 64))
        for sql, values in (
            ("INSERT INTO own_notes (id, body, changed_at_ms, origin) VALUES (?, NULL, 1, ?)", ("2f8fad5b-d9cb-469f-a165-70867728950e", "a" * 64)),
            ("INSERT INTO own_notes (id, body, changed_at_ms, origin, removed) VALUES (?, ?, 1, ?, 1)", ("3f8fad5b-d9cb-469f-a165-70867728950e", b"x" * 40, "a" * 64)),
            ("INSERT INTO own_notes (id, body, changed_at_ms, origin) VALUES (?, ?, 1, ?)", ("4f8fad5b-d9cb-469f-a165-70867728950e", b"x" * 5000, "a" * 64)),
            ("INSERT INTO own_notes (id, body, changed_at_ms, origin) VALUES (?, ?, 1, ?)", ("short", b"x" * 40, "a" * 64)),
            ("INSERT INTO contacts (fingerprint, public_key, display_name, own_device_at_ms) VALUES (?, x'01', 'Tablet', -1)", ("c" * 64,)),
        ):
            with self.assertRaises(sqlite3.IntegrityError), self.db:
                self.db.execute(sql, values)

    def test_mesh_predictability_is_bounded(self):
        with self.db:
            self.db.execute("INSERT INTO mesh_predictability VALUES (?, ?, ?)", ("b" * 64, 0.75, 1))
        for values in (("c" * 64, 0.0, 1), ("c" * 64, 1.5, 1), ("short", 0.5, 1), ("d" * 64, 0.5, -1)):
            with self.assertRaises(sqlite3.IntegrityError), self.db:
                self.db.execute("INSERT INTO mesh_predictability VALUES (?, ?, ?)", values)

    def test_presence_secrets_are_fixed_size_and_follow_contacts(self):
        with self.db:
            self.db.execute("INSERT INTO local_presence VALUES (1, ?, 1)", (bytes(32),))
            self.db.execute(
                "INSERT INTO contacts (fingerprint, public_key, display_name) VALUES (?, ?, ?)",
                ("e" * 64, b"public", "Contacto"),
            )
            self.db.execute("INSERT INTO contact_presence VALUES (?, ?, 2)", ("e" * 64, bytes(range(32))))
        for statement, values in (
            ("INSERT INTO local_presence VALUES (2, ?, 1)", (bytes(32),)),
            ("INSERT INTO contact_presence VALUES (?, ?, 2)", ("f" * 64, bytes(32))),
            ("UPDATE contact_presence SET secret = ?", (bytes(31),)),
        ):
            with self.assertRaises(sqlite3.IntegrityError), self.db:
                self.db.execute(statement, values)
        with self.db:
            self.db.execute("DELETE FROM contacts WHERE fingerprint = ?", ("e" * 64,))
        self.assertEqual(self.db.execute("SELECT COUNT(*) FROM contact_presence").fetchone(), (0,))


if __name__ == "__main__":
    unittest.main()
