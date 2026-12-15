#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later

"""Host-side unit tests for scripts/import-music.py against an iOS 27.2 MediaLibrary schema."""

import importlib.util
import os
import sqlite3
import tempfile
import unittest

REPO_ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
SCRIPT_PATH = os.path.join(REPO_ROOT, "scripts", "import-music.py")

spec = importlib.util.spec_from_file_location("import_music", SCRIPT_PATH)
assert spec is not None and spec.loader is not None
import_music = importlib.util.module_from_spec(spec)
import sys
sys.modules[spec.name] = import_music
spec.loader.exec_module(import_music)


# Minimal clean-room SQLite schema matching iOS 27.2 MediaLibrary.sqlitedb tables and triggers
# (user_version 2410000) so incremental inserts and trigger interactions are exercised directly.
SCHEMA_SQL = """
PRAGMA user_version = 2410000;
PRAGMA journal_mode = WAL;

CREATE TABLE _MLDatabaseProperties (key TEXT PRIMARY KEY, value TEXT);
CREATE TABLE base_location (base_location_id INTEGER PRIMARY KEY, path TEXT NOT NULL);
CREATE TABLE db_info (db_pid INTEGER PRIMARY KEY, primary_container_pid INTEGER, media_folder_url TEXT);
CREATE TABLE sort_map (name TEXT NOT NULL UNIQUE, name_order INTEGER UNIQUE, name_section INTEGER, sort_key BLOB NOT NULL DEFAULT x'');

CREATE TABLE item_artist (
    item_artist_pid INTEGER PRIMARY KEY, item_artist TEXT NOT NULL DEFAULT '',
    sort_item_artist TEXT, grouping_key BLOB, representative_item_pid INTEGER NOT NULL DEFAULT 0,
    sync_id INTEGER NOT NULL DEFAULT 0
);
CREATE TABLE album_artist (
    album_artist_pid INTEGER PRIMARY KEY, album_artist TEXT NOT NULL DEFAULT '',
    sort_album_artist TEXT, grouping_key BLOB, representative_item_pid INTEGER NOT NULL DEFAULT 0,
    sync_id INTEGER NOT NULL DEFAULT 0, sort_order INTEGER NOT NULL DEFAULT 0,
    sort_order_section INTEGER NOT NULL DEFAULT 0, name_order INTEGER NOT NULL DEFAULT 0
);
CREATE TABLE album (
    album_pid INTEGER PRIMARY KEY, album TEXT NOT NULL DEFAULT '', sort_album TEXT,
    album_artist_pid INTEGER NOT NULL DEFAULT 0, representative_item_pid INTEGER NOT NULL DEFAULT 0,
    grouping_key BLOB, album_year INTEGER NOT NULL DEFAULT 0,
    keep_local_status INTEGER NOT NULL DEFAULT 0, sync_id INTEGER NOT NULL DEFAULT 0
);
CREATE TABLE composer (
    composer_pid INTEGER PRIMARY KEY, composer TEXT NOT NULL DEFAULT '', sort_composer TEXT,
    grouping_key BLOB, representative_item_pid INTEGER NOT NULL DEFAULT 0,
    sync_id INTEGER NOT NULL DEFAULT 0
);
CREATE TABLE genre (
    genre_id INTEGER PRIMARY KEY, genre TEXT NOT NULL DEFAULT '', grouping_key BLOB,
    representative_item_pid INTEGER NOT NULL DEFAULT 0, sync_id INTEGER NOT NULL DEFAULT 0
);

CREATE TABLE item (
    item_pid INTEGER PRIMARY KEY, media_type INTEGER NOT NULL DEFAULT 0,
    title_order INTEGER NOT NULL DEFAULT 0, title_order_section INTEGER NOT NULL DEFAULT 0,
    item_artist_pid INTEGER NOT NULL DEFAULT 0, item_artist_order INTEGER NOT NULL DEFAULT 0,
    item_artist_order_section INTEGER NOT NULL DEFAULT 0,
    album_pid INTEGER NOT NULL DEFAULT 0, album_order INTEGER NOT NULL DEFAULT 0,
    album_order_section INTEGER NOT NULL DEFAULT 0,
    album_artist_pid INTEGER NOT NULL DEFAULT 0, album_artist_order INTEGER NOT NULL DEFAULT 0,
    album_artist_order_section INTEGER NOT NULL DEFAULT 0,
    composer_pid INTEGER NOT NULL DEFAULT 0, composer_order INTEGER NOT NULL DEFAULT 0,
    composer_order_section INTEGER NOT NULL DEFAULT 0,
    genre_id INTEGER NOT NULL DEFAULT 0, genre_order INTEGER NOT NULL DEFAULT 0,
    genre_order_section INTEGER NOT NULL DEFAULT 0,
    disc_number INTEGER NOT NULL DEFAULT 0, track_number INTEGER NOT NULL DEFAULT 0,
    episode_sort_id INTEGER NOT NULL DEFAULT 0, base_location_id INTEGER NOT NULL DEFAULT 0,
    remote_location_id INTEGER NOT NULL DEFAULT 0, in_my_library INTEGER NOT NULL DEFAULT 0,
    date_added INTEGER NOT NULL DEFAULT 0, date_downloaded INTEGER NOT NULL DEFAULT 0
);
CREATE TABLE item_extra (
    item_pid INTEGER PRIMARY KEY, title TEXT NOT NULL DEFAULT '', sort_title TEXT,
    disc_count INTEGER NOT NULL DEFAULT 0, track_count INTEGER NOT NULL DEFAULT 0,
    total_time_ms REAL NOT NULL DEFAULT 0, year INTEGER NOT NULL DEFAULT 0,
    location TEXT NOT NULL DEFAULT '', file_size INTEGER NOT NULL DEFAULT 0,
    date_modified INTEGER NOT NULL DEFAULT 0, media_kind INTEGER NOT NULL DEFAULT 0,
    content_rating INTEGER NOT NULL DEFAULT 0, location_kind_id INTEGER NOT NULL DEFAULT 0
);
CREATE TABLE item_store (
    item_pid INTEGER PRIMARY KEY, store_item_id INTEGER NOT NULL DEFAULT 0,
    store_playlist_id INTEGER NOT NULL DEFAULT 0, purchase_history_id INTEGER NOT NULL DEFAULT 0,
    purchase_history_redownload_params TEXT, store_saga_id INTEGER NOT NULL DEFAULT 0,
    match_redownload_params TEXT, sync_id INTEGER NOT NULL DEFAULT 0,
    home_sharing_id INTEGER NOT NULL DEFAULT 0, is_ota_purchased INTEGER NOT NULL DEFAULT 0,
    store_kind INTEGER NOT NULL DEFAULT 0, is_protected INTEGER NOT NULL DEFAULT 0,
    sync_redownload_params TEXT NOT NULL DEFAULT '',
    subscription_store_item_id INTEGER NOT NULL DEFAULT 0,
    playback_endpoint_type INTEGER NOT NULL DEFAULT 0,
    is_mastered_for_itunes INTEGER NOT NULL DEFAULT 0,
    cloud_asset_available INTEGER NOT NULL DEFAULT 0,
    is_subscription INTEGER NOT NULL DEFAULT 0,
    sync_in_my_library INTEGER NOT NULL DEFAULT 0,
    cloud_in_my_library INTEGER NOT NULL DEFAULT 0,
    cloud_universal_library_id TEXT NOT NULL DEFAULT '',
    reporting_store_item_id INTEGER NOT NULL DEFAULT 0,
    asset_store_item_id INTEGER NOT NULL DEFAULT 0
);
CREATE TABLE item_stats (
    item_pid INTEGER PRIMARY KEY, date_accessed INTEGER NOT NULL DEFAULT 0,
    liked_state INTEGER NOT NULL DEFAULT 0
);
CREATE TABLE item_playback (
    item_pid INTEGER PRIMARY KEY, audio_format INTEGER NOT NULL DEFAULT 0,
    bit_rate INTEGER NOT NULL DEFAULT 0, codec_type INTEGER NOT NULL DEFAULT 0,
    codec_subtype INTEGER NOT NULL DEFAULT 0, data_kind INTEGER NOT NULL DEFAULT 0,
    duration INTEGER NOT NULL DEFAULT 0, format TEXT, sample_rate REAL NOT NULL DEFAULT 0
);
CREATE TABLE item_video (item_pid INTEGER PRIMARY KEY, hls_asset_traits INTEGER NOT NULL DEFAULT 0);
CREATE TABLE chapter (item_pid INTEGER PRIMARY KEY, chapter_data BLOB);
CREATE TABLE lyrics (item_pid INTEGER PRIMARY KEY, lyrics TEXT NOT NULL DEFAULT '');
CREATE TABLE item_kvs (item_pid INTEGER PRIMARY KEY, key TEXT NOT NULL DEFAULT '');
CREATE TABLE item_search (
    item_pid INTEGER PRIMARY KEY, search_title INTEGER NOT NULL DEFAULT 0,
    search_album INTEGER NOT NULL DEFAULT 0, search_artist INTEGER NOT NULL DEFAULT 0,
    search_composer INTEGER NOT NULL DEFAULT 0, search_album_artist INTEGER NOT NULL DEFAULT 0
);
CREATE TABLE item_state (
    item_pid INTEGER PRIMARY KEY, database_id TEXT, persistent_id INTEGER NOT NULL DEFAULT 0,
    contained_persistent_id INTEGER, sync_id INTEGER, store_playlist_id TEXT,
    adam_id INTEGER, universal_cloud_library_id TEXT, purchased_adam_id INTEGER,
    subscription_adam_id INTEGER, reporting_adam_id INTEGER, asset_adam_id INTEGER,
    lyrics_adam_id INTEGER, exclude_from_shuffle INTEGER, is_placeholder INTEGER,
    is_valid_content_type INTEGER, is_library_added INTEGER, has_explicit_content INTEGER,
    is_library_add_eligible INTEGER, keep_local_enable_state INTEGER,
    keep_local_managed_status INTEGER, keep_local_managed_status_reason INTEGER,
    keep_local_constraints INTEGER, has_non_purgeable_asset INTEGER,
    is_store_redownloadable INTEGER, media_type INTEGER, title TEXT, location TEXT,
    hls_asset_traits INTEGER, is_mastered_for_itunes INTEGER,
    match_redownload_params TEXT, purchase_history_redownload_params TEXT,
    playback_endpoint_type INTEGER, is_protected INTEGER NOT NULL DEFAULT 0,
    liked_state INTEGER NOT NULL DEFAULT 0
);
CREATE TABLE container (
    container_pid INTEGER PRIMARY KEY, distinguished_kind INTEGER NOT NULL DEFAULT 0,
    date_created INTEGER NOT NULL DEFAULT 0, date_modified INTEGER NOT NULL DEFAULT 0,
    orig_date_modified INTEGER NOT NULL DEFAULT 0, name TEXT NOT NULL DEFAULT '',
    name_order INTEGER NOT NULL DEFAULT 0, is_owner INTEGER NOT NULL DEFAULT 1,
    is_editable INTEGER NOT NULL DEFAULT 0, contained_media_type INTEGER NOT NULL DEFAULT 0,
    is_hidden INTEGER NOT NULL DEFAULT 0, keep_local_status INTEGER NOT NULL DEFAULT 0,
    sync_id INTEGER NOT NULL DEFAULT 0, date_downloaded INTEGER NOT NULL DEFAULT 0
);
CREATE TABLE container_item (
    container_item_pid INTEGER PRIMARY KEY, container_pid INTEGER NOT NULL DEFAULT 0,
    item_pid INTEGER NOT NULL DEFAULT 0, position INTEGER NOT NULL DEFAULT 0
);
CREATE TABLE container_item_media_type (
    container_pid INTEGER PRIMARY KEY, media_type INTEGER NOT NULL DEFAULT 0,
    count INTEGER NOT NULL DEFAULT 0, UNIQUE (container_pid, media_type)
);
CREATE TABLE entity_revision (
    revision INTEGER PRIMARY KEY, entity_pid INTEGER NOT NULL DEFAULT 0,
    deleted INTEGER NOT NULL DEFAULT 0, class INTEGER NOT NULL DEFAULT 0,
    revision_type INTEGER NOT NULL DEFAULT 0, UNIQUE (entity_pid, class, revision_type)
);

CREATE TRIGGER on_insert_item_setInMyLibraryColumn AFTER INSERT ON item_store BEGIN
    UPDATE item SET in_my_library = (CASE WHEN new.sync_id != 0 THEN new.sync_in_my_library ELSE 0 END)
    WHERE item_pid = new.item_pid;
END;
CREATE TRIGGER item_state_extra_insert_sync AFTER INSERT ON item_extra FOR EACH ROW BEGIN
    INSERT INTO item_state (item_pid, persistent_id, title, location, has_explicit_content)
    VALUES (NEW.item_pid, NEW.item_pid, COALESCE(NEW.title, ''), COALESCE(NEW.location, ''),
            CASE WHEN NEW.content_rating = 1 THEN 1 ELSE 0 END)
    ON CONFLICT(item_pid) DO UPDATE SET
        title = excluded.title, location = excluded.location,
        has_explicit_content = excluded.has_explicit_content;
END;
CREATE TRIGGER item_state_video_insert_sync AFTER INSERT ON item_video FOR EACH ROW BEGIN
    INSERT INTO item_state (item_pid, persistent_id, hls_asset_traits)
    VALUES (NEW.item_pid, NEW.item_pid, COALESCE(NEW.hls_asset_traits, 0))
    ON CONFLICT(item_pid) DO UPDATE SET hls_asset_traits = excluded.hls_asset_traits;
END;
CREATE TRIGGER item_state_stats_insert_sync AFTER INSERT ON item_stats FOR EACH ROW BEGIN
    INSERT INTO item_state (item_pid, persistent_id, liked_state)
    VALUES (NEW.item_pid, NEW.item_pid, COALESCE(NEW.liked_state, 0))
    ON CONFLICT(item_pid) DO UPDATE SET liked_state = excluded.liked_state;
END;

INSERT INTO _MLDatabaseProperties VALUES ('_UUID', 'TEST-UUID-1234');
INSERT INTO base_location VALUES (0, '');
INSERT INTO sort_map VALUES ('Playback History', 4294967296, 15, x'706c617900');
INSERT INTO sort_map VALUES ('', 0, 27, x'');
INSERT INTO container(container_pid, distinguished_kind, name, name_order, is_hidden)
    VALUES (16777217, 10000, 'Playback History', 4294967296, 1);
INSERT INTO entity_revision VALUES (1, 16777217, 0, 1, 0);
"""


def make_db(path: str, migrated_item_state: bool = False) -> None:
    conn = sqlite3.connect(path)
    conn.executescript(SCHEMA_SQL)
    if migrated_item_state:
        conn.execute("ALTER TABLE item_state ADD COLUMN is_supported_type INTEGER NOT NULL DEFAULT 1")
    conn.commit()
    conn.close()


def sample_track(
    title: str,
    artist: str = "Artist One",
    album: str = "Album One",
    folder_index: int = 0,
    filename: str = "ABCD.m4a",
    fmt=import_music.FORMAT_ALAC,
    year: int = 2001,
    track_number: int = 1,
) -> import_music.TrackRecord:
    return import_music.TrackRecord(
        src_path=f"/tmp/{filename}",
        fmt=fmt,
        folder_index=folder_index,
        device_filename=filename,
        file_size=40_000_000,
        title=title,
        artist=artist,
        album=album,
        album_artist=artist,
        composer=artist,
        genre="Pop",
        year=year,
        track_number=track_number,
        track_count=10,
        disc_number=1,
        disc_count=1,
        duration_ms=250_000.0,
        duration_samples=11_025_000,
        sample_rate=44100,
        bit_rate_kbps=1350,
    )


class ImportMusicTests(unittest.TestCase):
    def test_format_detection(self) -> None:
        self.assertEqual(import_music.detect_format("a.m4a", "alac", "mov,mp4,m4a"), import_music.FORMAT_ALAC)
        self.assertEqual(import_music.detect_format("a.m4a", "aac", "mov,mp4,m4a"), import_music.FORMAT_AAC)
        self.assertEqual(import_music.detect_format("a.mp3", "mp3", "mp3"), import_music.FORMAT_MP3)
        self.assertEqual(import_music.detect_format("a.wav", "pcm_s16le", "wav"), import_music.FORMAT_WAV)
        self.assertEqual(import_music.detect_format("a.aiff", "pcm_s16be", "aiff"), import_music.FORMAT_AIFF)
        self.assertEqual(import_music.detect_format("a.flac", "flac", "flac"), import_music.FORMAT_FLAC)
        self.assertIsNone(import_music.detect_format("a.m4p", "aac", "mp4"))
        self.assertIsNone(import_music.detect_format("a.aac", "aac", "aac"))
        self.assertIsNone(import_music.detect_format("a.ogg", "opus", "ogg"))

    def test_fresh_and_incremental_import_preserves_library(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            db = os.path.join(td, "MediaLibrary.sqlitedb")
            make_db(db, migrated_item_state=False)

            # First batch: 2 ALAC tracks with playlist.
            batch1 = [
                sample_track("Beta Song", folder_index=0, filename="AAAA.m4a", track_number=1),
                sample_track("Gamma Song", folder_index=1, filename="BBBB.m4a", track_number=2),
            ]
            res1 = import_music.import_tracks_into_db(
                db, batch1, playlist_name="Favorites", now_unix=1_797_292_800
            )
            self.assertEqual(res1["imported"], 2)
            self.assertEqual(res1["total_items"], 2)
            self.assertEqual(res1["total_albums"], 1)

            # Second incremental batch: same artist/album (case-insensitive) + new album + MP3.
            batch2 = [
                sample_track(
                    "Alpha Song",
                    artist="artist one",
                    album="album one",
                    folder_index=0,
                    filename="CCCC.m4a",
                    track_number=3,
                ),
                sample_track(
                    "Delta Track",
                    artist="Artist Two",
                    album="Album Two",
                    folder_index=2,
                    filename="DDDD.mp3",
                    fmt=import_music.FORMAT_MP3,
                    track_number=1,
                ),
            ]
            res2 = import_music.import_tracks_into_db(
                db, batch2, playlist_name="Favorites", now_unix=1_797_293_000
            )
            self.assertEqual(res2["imported"], 2)
            self.assertEqual(res2["total_items"], 4)
            self.assertEqual(res2["total_albums"], 2)

            conn = sqlite3.connect(db)
            try:
                self.assertEqual(conn.execute("PRAGMA integrity_check").fetchone()[0], "ok")
                # Built-in Playback History container survived untouched.
                hist = conn.execute(
                    "SELECT name, is_hidden FROM container WHERE container_pid = 16777217"
                ).fetchone()
                self.assertEqual(hist, ("Playback History", 1))
                # db_info created once and preserved.
                self.assertEqual(conn.execute("SELECT count(*) FROM db_info").fetchone()[0], 1)
                # Artists and albums deduplicated across incremental batches.
                self.assertEqual(conn.execute("SELECT count(*) FROM item_artist").fetchone()[0], 2)
                self.assertEqual(conn.execute("SELECT count(*) FROM album_artist").fetchone()[0], 2)
                self.assertEqual(conn.execute("SELECT count(*) FROM album").fetchone()[0], 2)
                # Every item has non-purgeable base_location_id >= 250, filename-only location,
                # in_my_library = 1, and matching companion rows.
                rows = conn.execute(
                    "SELECT i.media_type, i.base_location_id, i.in_my_library, e.location,"
                    " e.location_kind_id, p.audio_format, st.has_non_purgeable_asset,"
                    " st.is_library_added, st.is_valid_content_type, st.title, st.hls_asset_traits,"
                    " b.path"
                    " FROM item i"
                    " JOIN item_extra e USING(item_pid)"
                    " JOIN item_playback p USING(item_pid)"
                    " JOIN item_state st USING(item_pid)"
                    " JOIN base_location b USING(base_location_id)"
                    " ORDER BY i.title_order ASC"
                ).fetchall()
                self.assertEqual(len(rows), 4)
                # Alpha added in batch 2 must still sort ahead of Beta/Delta/Gamma.
                self.assertEqual([r[9] for r in rows], ["Alpha Song", "Beta Song", "Delta Track", "Gamma Song"])
                for r in rows:
                    self.assertEqual(r[0], 8)
                    self.assertGreaterEqual(r[1], 250)
                    self.assertEqual(r[2], 1)
                    self.assertNotIn("/", r[3])  # filename only
                    self.assertEqual(r[6], 1)
                    self.assertEqual(r[7], 1)
                    self.assertEqual(r[8], 1)
                    self.assertEqual(r[10], 0)
                    self.assertTrue(r[11].startswith("iTunes_Control/Music/F"))

                # Playlist appended cleanly across both batches (positions 1..4).
                pl_pid = conn.execute(
                    "SELECT container_pid FROM container WHERE name = 'Favorites' AND is_hidden = 0"
                ).fetchone()[0]
                positions = [
                    r[0]
                    for r in conn.execute(
                        "SELECT position FROM container_item WHERE container_pid = ? ORDER BY position",
                        (pl_pid,),
                    )
                ]
                self.assertEqual(positions, [1, 2, 3, 4])
                pl_cnt = conn.execute(
                    "SELECT count FROM container_item_media_type WHERE container_pid = ?",
                    (pl_pid,),
                ).fetchone()[0]
                self.assertEqual(pl_cnt, 4)

                # Anchor incremented twice (0 -> 1 -> 2).
                anchor = conn.execute(
                    "SELECT value FROM _MLDatabaseProperties WHERE key = 'MLSyncClientSyncAnchor'"
                ).fetchone()[0]
                self.assertEqual(anchor, "2")
            finally:
                conn.close()

    def test_migrated_item_state_sets_is_supported_type(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            db = os.path.join(td, "MediaLibrary.sqlitedb")
            make_db(db, migrated_item_state=True)
            import_music.import_tracks_into_db(
                db, [sample_track("Migrated Track")], now_unix=1_797_292_800
            )
            conn = sqlite3.connect(db)
            try:
                val = conn.execute("SELECT is_supported_type FROM item_state").fetchone()[0]
                self.assertEqual(val, 1)
            finally:
                conn.close()

    def test_skips_unsynced_groups_and_survives_missing_triggers(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            db = os.path.join(td, "MediaLibrary.sqlitedb")
            make_db(db, migrated_item_state=False)
            conn = sqlite3.connect(db)
            # Pre-seed an unsynced streamed album_artist/album (sync_id = 0) and drop triggers.
            conn.execute(
                "INSERT INTO album_artist(album_artist_pid, album_artist, sync_id) VALUES(50, 'Artist One', 0)"
            )
            conn.execute(
                "INSERT INTO album(album_pid, album, album_artist_pid, sync_id) VALUES(60, 'Album One', 50, 0)"
            )
            for (trig,) in conn.execute("SELECT name FROM sqlite_master WHERE type='trigger'").fetchall():
                conn.execute(f"DROP TRIGGER {trig}")
            conn.commit()
            conn.close()

            import_music.import_tracks_into_db(
                db, [sample_track("Fallback State Track")], now_unix=1_797_292_800
            )
            conn = sqlite3.connect(db)
            try:
                # Synced track must create its own album_artist/album rather than joining sync_id=0 rows.
                row = conn.execute(
                    "SELECT i.album_artist_pid, i.album_pid, st.title, st.location,"
                    " st.has_non_purgeable_asset, st.is_library_added"
                    " FROM item i JOIN item_state st USING(item_pid)"
                ).fetchone()
                self.assertIsNotNone(row)
                self.assertNotEqual(row[0], 50)
                self.assertNotEqual(row[1], 60)
                self.assertEqual(row[2], "Fallback State Track")
                self.assertEqual(row[3], "ABCD.m4a")
                self.assertEqual(row[4], 1)
                self.assertEqual(row[5], 1)
            finally:
                conn.close()


if __name__ == "__main__":
    unittest.main()
