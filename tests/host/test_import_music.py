#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later

"""Host-side unit tests for scripts/import-music.py against an iOS 27.2 MediaLibrary schema."""

import hashlib
import importlib.util
import io
import json
import os
import shlex
import shutil
import sqlite3
import subprocess
import sys
import tarfile
import tempfile
import threading
import unittest
from unittest import mock

REPO_ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
SCRIPT_PATH = os.path.join(REPO_ROOT, "scripts", "import-music.py")
FIXTURE_PATH = os.path.join(REPO_ROOT, "tests", "fixtures", "music_import_cases.tsv")

spec = importlib.util.spec_from_file_location("import_music", SCRIPT_PATH)
assert spec is not None and spec.loader is not None
import_music = importlib.util.module_from_spec(spec)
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
    series_name_order INTEGER NOT NULL DEFAULT 0, series_name_order_section INTEGER NOT NULL DEFAULT 0,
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
    sync_id INTEGER NOT NULL DEFAULT 0, date_downloaded INTEGER NOT NULL DEFAULT 0,
    smart_is_folder INTEGER NOT NULL DEFAULT 0, smart_is_dynamic INTEGER NOT NULL DEFAULT 0,
    smart_is_filtered INTEGER NOT NULL DEFAULT 0, smart_is_genius INTEGER NOT NULL DEFAULT 0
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
INSERT INTO sort_map VALUES ('', 0, 27, '');
INSERT INTO container(container_pid, distinguished_kind, name, name_order, is_hidden)
    VALUES (16777217, 10000, 'Playback History', 4294967296, 1);
INSERT INTO entity_revision VALUES (1, 16777217, 0, 1, 0);
"""


def make_db(path: str, migrated_item_state: bool = False) -> None:
    conn = sqlite3.connect(path)
    conn.executescript(SCHEMA_SQL)
    if migrated_item_state:
        # Use a non-success default (0) so tests verify the importer explicitly writes 1.
        conn.execute(
            "ALTER TABLE item_state ADD COLUMN is_supported_type INTEGER NOT NULL DEFAULT 0"
        )
        # Model additional migrated item_extra/item_state columns present on later migrations.
        conn.execute("ALTER TABLE item_extra ADD COLUMN description_long TEXT NOT NULL DEFAULT ''")
        conn.execute("ALTER TABLE item_extra ADD COLUMN extended_content_rating TEXT NOT NULL DEFAULT ''")
        conn.execute("ALTER TABLE item_extra ADD COLUMN classical_work TEXT NOT NULL DEFAULT ''")
        conn.execute("ALTER TABLE item_state ADD COLUMN audio_traits INTEGER NOT NULL DEFAULT 0")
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


class _FakeExecInProc:
    """In-memory stdin pipe for FakeAdbRunner.open_exec_in."""

    def __init__(self, handler):
        self._handler = handler
        self._buf = io.BytesIO()
        self.stdin = _ClosingBuffer(self._buf)
        self._rc = 0

    def wait(self) -> int:
        self._rc = self._handler(self._buf.getvalue())
        return self._rc


class _ClosingBuffer:
    def __init__(self, buf: io.BytesIO):
        self._buf = buf

    def write(self, data: bytes) -> int:
        return self._buf.write(data)

    def flush(self) -> None:
        pass

    def close(self) -> None:
        pass


class FakeAdbRunner:
    """Cross-platform local-FS runner emulating AdbRunner for commit/verification fault tests."""

    def __init__(self, home_dir: str, mode: str = "run-as"):
        self.serial = "FAKE-SERIAL"
        self.mode = mode
        self.home_dir = home_dir
        self.device_clock = 1_800_000_000
        self.truncate_push_bytes = None
        self.fail_mv_once = False
        self.fail_mv_always = False
        self.mutate_live_db_before_commit_once = False
        self.drop_transport_on_commit = False
        self.drop_transport_after_mv = False
        self.mutate_wal_on_drop_after_mv = False
        self.revoke_lock_before_commit = False
        self.fail_lock_release = False
        self.lock_refresh_count = 0
        self.shell_calls = []

    def _fp_line(self, path: str) -> str:
        if not os.path.isfile(path):
            return "ABSENT"
        st = os.stat(path)
        with open(path, "rb") as f:
            h = hashlib.sha256(f.read()).hexdigest()
        return f"PRESENT {st.st_dev}:{st.st_ino}:{st.st_size}:{int(st.st_mtime)} sha256:{h}"

    def open_exec_in(self, script: str) -> _FakeExecInProc:
        if script.startswith("tar -xf - -C "):
            dest = shlex.split(script)[-1]

            def handle_tar(payload: bytes) -> int:
                with tarfile.open(fileobj=io.BytesIO(payload), mode="r|") as tf:
                    for member in tf:
                        target = os.path.join(dest, member.name)
                        if member.isdir():
                            os.makedirs(target, exist_ok=True)
                        else:
                            os.makedirs(os.path.dirname(target), exist_ok=True)
                            f = tf.extractfile(member)
                            assert f is not None
                            with open(target, "wb") as out:
                                shutil.copyfileobj(f, out)
                return 0

            return _FakeExecInProc(handle_tar)

        if script.startswith("cat > "):
            dest = shlex.split(script)[2]

            def handle_cat(payload: bytes) -> int:
                if self.truncate_push_bytes is not None and ".import." in dest:
                    payload = payload[: self.truncate_push_bytes]
                with open(dest, "wb") as out:
                    out.write(payload)
                return 0  # Emulates adb exec-in swallowing remote ENOSPC exit status!

            return _FakeExecInProc(handle_cat)

        raise AssertionError(f"unexpected open_exec_in script: {script}")

    def exec_out(self, script: str) -> bytes:
        tokens = shlex.split(script)
        assert tokens[0] == "cat" and len(tokens) == 2
        with open(tokens[1], "rb") as f:
            return f.read()

    def shell(self, script: str, check: bool = True) -> subprocess.CompletedProcess:
        self.shell_calls.append(script)

        # Lock acquire (with simulated device-clock stale detection)
        if "mkdir " in script and import_music.LOCK_DIR_NAME in script:
            lock_dir = os.path.join(
                self.home_dir,
                "root/private/var/mobile/Media/iTunes_Control/iTunes",
                import_music.LOCK_DIR_NAME,
            )
            owner_path = os.path.join(lock_dir, "owner")
            # Extract token from final `printf '%s:%s:%s\n' <prefix> "$now" <token>`
            tok = shlex.split(script.rsplit('"$now" ', 1)[1])[0]
            if os.path.exists(lock_dir):
                stale = False
                if os.path.isfile(owner_path):
                    with open(owner_path, encoding="utf-8") as f:
                        cur = f.read().strip()
                    parts = cur.split(":")
                    if len(parts) >= 5 and parts[0] == "cli":
                        lease = int(parts[3])
                        if self.device_clock - lease > import_music.CLI_LOCK_STALE_SECONDS:
                            stale = True
                if not stale:
                    return subprocess.CompletedProcess(script, 1, b"", b"locked")
                shutil.rmtree(lock_dir, ignore_errors=True)
            os.mkdir(lock_dir)
            with open(owner_path, "w", encoding="utf-8") as f:
                f.write(f"cli:fake:1:{self.device_clock}:{tok}\n")
            return subprocess.CompletedProcess(script, 0, b"", b"")

        # Lock lease refresh (honors exact temp filename + atomic rename so overlaps are tested!)
        if import_music.LOCK_DIR_NAME in script and "owner.tmp." in script:
            lock_dir = os.path.join(
                self.home_dir,
                "root/private/var/mobile/Media/iTunes_Control/iTunes",
                import_music.LOCK_DIR_NAME,
            )
            owner_path = os.path.join(lock_dir, "owner")
            tok = script.split("case \"$cur\" in *:", 1)[1].split(")", 1)[0]
            tmp_path = shlex.split(script.split("mv ", 1)[1])[0]
            if not os.path.isfile(owner_path):
                return subprocess.CompletedProcess(script, 1, b"", b"missing")
            with open(owner_path, encoding="utf-8") as f:
                cur = f.read().strip()
            if not cur.endswith(f":{tok}"):
                return subprocess.CompletedProcess(script, 1, b"", b"not owner")
            with open(tmp_path, "w", encoding="utf-8") as f:
                f.write(f"cli:fake:1:{self.device_clock}:{tok}\n")
            if getattr(self, "refresh_barrier", None) is not None:
                self.refresh_barrier.wait(timeout=5.0)
            try:
                os.replace(tmp_path, owner_path)
            except FileNotFoundError:
                return subprocess.CompletedProcess(script, 1, b"", b"tmp vanished")
            self.lock_refresh_count += 1
            return subprocess.CompletedProcess(script, 0, b"", b"")

        # Lock release
        if import_music.LOCK_DIR_NAME in script and "rm -rf" in script:
            if self.fail_lock_release:
                raise RuntimeError("simulated adb drop during lock release")
            lock_dir = os.path.join(
                self.home_dir,
                "root/private/var/mobile/Media/iTunes_Control/iTunes",
                import_music.LOCK_DIR_NAME,
            )
            owner_path = os.path.join(lock_dir, "owner")
            tok = script.split("case \"$cur\" in *:", 1)[1].split(")", 1)[0]
            if os.path.isfile(owner_path):
                with open(owner_path, encoding="utf-8") as f:
                    cur = f.read().strip()
                if cur.endswith(f":{tok}"):
                    shutil.rmtree(lock_dir, ignore_errors=True)
            return subprocess.CompletedProcess(script, 0, b"", b"")

        # Stop daemons
        if "for p in /proc/[0-9]*" in script:
            return subprocess.CompletedProcess(script, 0, b"", b"")

        # Guarded stale-WAL cleanup during recovery
        if import_music.WAL_CLEANED_MARKER in script:
            itunes = os.path.join(
                self.home_dir, "root/private/var/mobile/Media/iTunes_Control/iTunes"
            )
            live_db = os.path.join(itunes, "MediaLibrary.sqlitedb")
            live_wal = live_db + "-wal"
            live_shm = live_db + "-shm"
            exp_db = shlex.split(script.split('if [ "$d" = ', 1)[1].split(" ] &&", 1)[0])[0]
            exp_wal = shlex.split(script.split('[ "$w" = ', 1)[1].split(" ]; then", 1)[0])[0]
            if self._fp_line(live_db) == exp_db and self._fp_line(live_wal) == exp_wal:
                for extra in (live_wal, live_shm):
                    if os.path.exists(extra):
                        os.unlink(extra)
                return subprocess.CompletedProcess(
                    script, 0, (import_music.WAL_CLEANED_MARKER + "\n").encode(), b""
                )
            return subprocess.CompletedProcess(script, 0, b"", b"")

        # Atomic commit script
        if import_music.COMMIT_MARKER in script:
            itunes = os.path.join(
                self.home_dir, "root/private/var/mobile/Media/iTunes_Control/iTunes"
            )
            live_db = os.path.join(itunes, "MediaLibrary.sqlitedb")
            live_wal = live_db + "-wal"
            live_shm = live_db + "-shm"
            owner_path = os.path.join(itunes, import_music.LOCK_DIR_NAME, "owner")

            if self.revoke_lock_before_commit:
                self.revoke_lock_before_commit = False
                with open(owner_path, "w", encoding="utf-8") as f:
                    f.write("cli:other:99:1800009999:other_tok\n")

            staged = None
            for tok in shlex.split(script):
                if ".import." in tok:
                    staged = tok
                    break
            assert staged is not None

            # Verify lock ownership before mv
            exp_tok = script.split('case "$cur_owner" in *:', 1)[1].split(")", 1)[0]
            cur_owner = ""
            if os.path.isfile(owner_path):
                with open(owner_path, encoding="utf-8") as f:
                    cur_owner = f.read().strip()
            if not cur_owner.endswith(f":{exp_tok}"):
                if os.path.exists(staged):
                    os.unlink(staged)
                return subprocess.CompletedProcess(script, import_music.RC_LOCK_LOST, b"", b"")

            if self.mutate_live_db_before_commit_once:
                self.mutate_live_db_before_commit_once = False
                conn = sqlite3.connect(live_db)
                conn.execute(
                    "INSERT INTO _MLDatabaseProperties(key, value) VALUES('UserEditMarker', 'kept')"
                )
                conn.commit()
                conn.close()

            cur_db = self._fp_line(live_db)
            cur_wal = self._fp_line(live_wal)
            exp_db = script.split('cur_db" != ', 1)[1].split(" ] ||", 1)[0]
            exp_wal = script.split('cur_wal" != ', 1)[1].split(" ]; then", 1)[0]
            exp_db = shlex.split(exp_db)[0]
            exp_wal = shlex.split(exp_wal)[0]
            if cur_db != exp_db or cur_wal != exp_wal:
                if os.path.exists(staged):
                    os.unlink(staged)
                return subprocess.CompletedProcess(
                    script, import_music.RC_CONCURRENT_MODIFICATION, b"", b""
                )

            if self.drop_transport_on_commit:
                raise RuntimeError("simulated adb disconnect before mv")

            if self.fail_mv_once or self.fail_mv_always:
                self.fail_mv_once = False
                return subprocess.CompletedProcess(script, 1, b"", b"mv: permission denied")

            os.replace(staged, live_db)
            if self.drop_transport_after_mv:
                self.drop_transport_after_mv = False
                if self.mutate_wal_on_drop_after_mv and os.path.exists(live_wal):
                    with open(live_wal, "ab") as wf:
                        wf.write(b"NEW-GUEST-WAL-FRAME")
                raise RuntimeError("simulated adb disconnect right after mv")
            for extra in (live_wal, live_shm):
                if os.path.exists(extra):
                    os.unlink(extra)
            return subprocess.CompletedProcess(
                script,
                0,
                (import_music.MOVE_MARKER + "\n" + import_music.COMMIT_MARKER + "\n").encode(),
                b"",
            )

        # Remote snapshot / fp_file
        if "fp_file " in script:
            out_lines = []
            # Find every fp_file <path> invocation after the function definition.
            tail = script.split("}; ", 1)[1]
            for stmt in tail.split(";"):
                toks = shlex.split(stmt.strip())
                if len(toks) == 2 and toks[0] == "fp_file":
                    out_lines.append(self._fp_line(toks[1]))
            return subprocess.CompletedProcess(
                script, 0, ("\n".join(out_lines) + "\n").encode(), b""
            )

        # File existence check `[ -f ... ]`
        if script.startswith("[ -f "):
            p = shlex.split(script)[2]
            rc = 0 if os.path.isfile(p) else 1
            return subprocess.CompletedProcess(script, rc, b"", b"")

        # Backup publish `[ -e ... ] && rm -f ... || mv ...`
        if script.startswith("if [ -e "):
            toks = shlex.split(script)
            backup_path = toks[3].rstrip(";")
            mv_idx = toks.index("mv")
            tmp_path = toks[mv_idx + 1]
            if os.path.exists(backup_path):
                if os.path.exists(tmp_path):
                    os.unlink(tmp_path)
            else:
                os.replace(tmp_path, backup_path)
            return subprocess.CompletedProcess(script, 0, b"", b"")

        # Music dir setup
        if script.startswith("mkdir -p "):
            p = shlex.split(script)[2]
            os.makedirs(p, exist_ok=True)
            return subprocess.CompletedProcess(script, 0, b"", b"")

        # Existing music listing
        if "find . -maxdepth 2 -type f" in script:
            return subprocess.CompletedProcess(script, 0, b"", b"")

        # Stat verification of uploaded audio files
        if "stat -c '%n %s'" in script:
            base = shlex.split(script.split(" && ")[0])[1]
            rels = shlex.split(script.split("stat -c '%n %s' ", 1)[1])
            lines = []
            for rp in rels:
                full = os.path.join(base, rp)
                if os.path.isfile(full):
                    lines.append(f"{rp} {os.path.getsize(full)}")
            return subprocess.CompletedProcess(script, 0, ("\n".join(lines) + "\n").encode(), b"")

        # rm -f cleanup / rollback
        if script.startswith("rm -f "):
            for p in shlex.split(script)[2:]:
                if os.path.exists(p):
                    os.unlink(p)
            return subprocess.CompletedProcess(script, 0, b"", b"")

        # chmod / chown no-op on temp dir
        if "chmod " in script or "chown " in script:
            return subprocess.CompletedProcess(script, 0, b"", b"")

        raise AssertionError(f"unhandled FakeAdbRunner shell command: {script}")


class ImportMusicTests(unittest.TestCase):
    def test_shared_fixtures(self) -> None:
        self.assertTrue(os.path.isfile(FIXTURE_PATH))
        count = 0
        with open(FIXTURE_PATH, encoding="utf-8") as f:
            for raw in f:
                line = raw.rstrip("\n")
                if not line or line.startswith("#"):
                    continue
                parts = line.split("\t")
                kind = parts[0]
                count += 1
                if kind == "format":
                    got = import_music.detect_format(parts[1], parts[2], parts[3])
                    if parts[4] == "REJECT":
                        self.assertIsNone(got, f"expected REJECT for {parts[1]}")
                    else:
                        self.assertIsNotNone(got, f"expected {parts[4]} for {parts[1]}")
                        self.assertEqual(got.name.upper(), parts[4])
                elif kind == "track":
                    self.assertEqual(
                        import_music.parse_track_or_disc(parts[1]),
                        (int(parts[2]), int(parts[3])),
                    )
                elif kind == "year":
                    self.assertEqual(import_music.parse_year(parts[1]), int(parts[2]))
                elif kind == "sortkey":
                    key = import_music.normalize_sort_key(parts[1])
                    sec = import_music.section_for_sort_key(key)
                    self.assertEqual(key, parts[2])
                    self.assertEqual(sec, int(parts[3]))
                elif kind == "cmdline_root":
                    cmdline = parts[1].replace("|", "\x00").encode("utf-8")
                    got = import_music.extract_root_from_cmdline(cmdline, parts[2])
                    exp = parts[3] or None
                    self.assertEqual(got, exp)
                else:
                    self.fail(f"unknown fixture kind: {kind}")
        self.assertGreaterEqual(count, 20)

    def test_mp3_ffprobe_timebase_to_samples(self) -> None:
        # MP3 commonly reports time_base = 1/14112000 (320 ticks per 44.1 kHz sample).
        samples = import_music.compute_duration_samples(2_822_400_000, "1/14112000", 200_000.0, 44100)
        self.assertEqual(samples, 8_820_000)

        # ALAC reports time_base = 1/44100.
        self.assertEqual(
            import_music.compute_duration_samples(11_025_000, "1/44100", 250_000.0, 44100),
            11_025_000,
        )

        # Missing or degenerate time_base falls back to duration_ms * sample_rate / 1000.
        self.assertEqual(
            import_music.compute_duration_samples(999_999, None, 200_000.0, 44100),
            8_820_000,
        )
        self.assertEqual(
            import_music.compute_duration_samples(999_999, "0/0", 100_000.0, 48000),
            4_800_000,
        )

        # Full probe_audio_file test with a mocked MP3 ffprobe payload.
        with tempfile.TemporaryDirectory() as td:
            mp3_path = os.path.join(td, "sample.mp3")
            with open(mp3_path, "wb") as f:
                f.write(b"\x00" * 4_000_000)
            payload = json.dumps(
                {
                    "streams": [
                        {
                            "codec_type": "audio",
                            "codec_name": "mp3",
                            "sample_rate": "44100",
                            "time_base": "1/14112000",
                            "duration_ts": 2_822_400_000,
                            "duration": "200.000000",
                            "bit_rate": "320000",
                        }
                    ],
                    "format": {
                        "format_name": "mp3",
                        "duration": "200.000000",
                        "bit_rate": "320000",
                        "tags": {"title": "MP3 Song", "artist": "Band", "album": "LP"},
                    },
                }
            ).encode("utf-8")
            with mock.patch.object(subprocess, "check_output", return_value=payload):
                probed = import_music.probe_audio_file(mp3_path, "/usr/bin/ffprobe")
            self.assertIsNotNone(probed)
            self.assertEqual(probed["fmt"], import_music.FORMAT_MP3)
            self.assertEqual(probed["duration_samples"], 8_820_000)
            self.assertEqual(probed["bit_rate_kbps"], 320)

    def test_fresh_and_incremental_import_preserves_library(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            db = os.path.join(td, "MediaLibrary.sqlitedb")
            make_db(db, migrated_item_state=False)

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
                hist = conn.execute(
                    "SELECT name, is_hidden FROM container WHERE container_pid = 16777217"
                ).fetchone()
                self.assertEqual(hist, ("Playback History", 1))
                self.assertEqual(conn.execute("SELECT count(*) FROM db_info").fetchone()[0], 1)
                self.assertEqual(conn.execute("SELECT count(*) FROM item_artist").fetchone()[0], 2)
                self.assertEqual(conn.execute("SELECT count(*) FROM album_artist").fetchone()[0], 2)
                self.assertEqual(conn.execute("SELECT count(*) FROM album").fetchone()[0], 2)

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
                self.assertEqual([r[9] for r in rows], ["Alpha Song", "Beta Song", "Delta Track", "Gamma Song"])
                for r in rows:
                    self.assertEqual(r[0], 8)
                    self.assertGreaterEqual(r[1], 250)
                    self.assertEqual(r[2], 1)
                    self.assertNotIn("/", r[3])
                    self.assertEqual(r[6], 1)
                    self.assertEqual(r[7], 1)
                    self.assertEqual(r[8], 1)
                    self.assertEqual(r[10], 0)
                    self.assertTrue(r[11].startswith("iTunes_Control/Music/F"))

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

                anchor = conn.execute(
                    "SELECT value FROM _MLDatabaseProperties WHERE key = 'MLSyncClientSyncAnchor'"
                ).fetchone()[0]
                self.assertEqual(anchor, "2")
            finally:
                conn.close()

    def test_shared_six_byte_prefix_reverse_incremental_and_rebalance(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            db = os.path.join(td, "MediaLibrary.sqlitedb")
            make_db(db, migrated_item_state=False)

            # Batch 1 imports "Summer Z" BEFORE "Summer A" (both share >6-byte prefix "summer ").
            import_music.import_tracks_into_db(
                db, [sample_track("Summer Z", filename="AAAA.m4a")], now_unix=1_797_292_800
            )
            import_music.import_tracks_into_db(
                db, [sample_track("Summer A", filename="BBBB.m4a")], now_unix=1_797_292_900
            )
            import_music.import_tracks_into_db(
                db,
                [
                    sample_track("Summer M", filename="CCCC.m4a"),
                    sample_track("Summer A0", filename="DDDD.m4a"),
                ],
                now_unix=1_797_293_000,
            )

            conn = sqlite3.connect(db)
            try:
                titles = [
                    r[0]
                    for r in conn.execute(
                        "SELECT e.title FROM item i JOIN item_extra e USING(item_pid)"
                        " ORDER BY i.title_order ASC"
                    )
                ]
                self.assertEqual(titles, ["Summer A", "Summer A0", "Summer M", "Summer Z"])

                # Force a zero-gap collision (orders 100 and 101) to test full rebalance propagation!
                conn.execute("UPDATE sort_map SET name_order = -10 WHERE name = 'Summer A'")
                conn.execute("UPDATE sort_map SET name_order = -11 WHERE name = 'Summer A0'")
                conn.execute("UPDATE sort_map SET name_order = 100 WHERE name = 'Summer A'")
                conn.execute("UPDATE sort_map SET name_order = 101 WHERE name = 'Summer A0'")
                conn.execute(
                    "UPDATE item SET title_order = 100 WHERE item_pid IN "
                    "(SELECT item_pid FROM item_extra WHERE title = 'Summer A')"
                )
                conn.execute(
                    "UPDATE item_search SET search_title = 100 WHERE item_pid IN "
                    "(SELECT item_pid FROM item_extra WHERE title = 'Summer A')"
                )
                conn.execute(
                    "UPDATE item SET title_order = 101 WHERE item_pid IN "
                    "(SELECT item_pid FROM item_extra WHERE title = 'Summer A0')"
                )
                conn.execute(
                    "UPDATE item_search SET search_title = 101 WHERE item_pid IN "
                    "(SELECT item_pid FROM item_extra WHERE title = 'Summer A0')"
                )
                conn.commit()
            finally:
                conn.close()

            # Inserting "Summer A " (between "Summer A" and "Summer A0") triggers rebalance.
            import_music.import_tracks_into_db(
                db, [sample_track("Summer A!", filename="EEEE.m4a")], now_unix=1_797_293_100
            )
            conn = sqlite3.connect(db)
            try:
                self.assertEqual(conn.execute("PRAGMA integrity_check").fetchone()[0], "ok")
                ordered = conn.execute(
                    "SELECT e.title, i.title_order, s.search_title, sm.name_order"
                    " FROM item i"
                    " JOIN item_extra e USING(item_pid)"
                    " JOIN item_search s USING(item_pid)"
                    " JOIN sort_map sm ON sm.name = e.title"
                    " ORDER BY i.title_order ASC"
                ).fetchall()
                self.assertEqual(
                    [r[0] for r in ordered],
                    ["Summer A", "Summer A!", "Summer A0", "Summer M", "Summer Z"],
                )
                # Every item, item_search, and sort_map reference must match after rebalance.
                for title, i_ord, s_ord, sm_ord in ordered:
                    self.assertEqual(i_ord, sm_ord, f"item order mismatch for {title}")
                    self.assertEqual(s_ord, sm_ord, f"item_search order mismatch for {title}")
                # album_artist order columns must also stay synced with sort_map.
                aa_rows = conn.execute(
                    "SELECT aa.name_order, aa.sort_order, sm.name_order"
                    " FROM album_artist aa JOIN sort_map sm ON sm.name = aa.album_artist"
                ).fetchall()
                for n_ord, s_ord, sm_ord in aa_rows:
                    self.assertEqual(n_ord, sm_ord)
                    self.assertEqual(s_ord, sm_ord)
            finally:
                conn.close()

    def test_playlist_skips_non_editable_and_rejects_ambiguous(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            db = os.path.join(td, "MediaLibrary.sqlitedb")
            make_db(db, migrated_item_state=False)
            conn = sqlite3.connect(db)
            # Pre-seed non-editable, non-owned, and smart playlists all named "Favorites".
            conn.execute(
                "INSERT INTO container(container_pid, name, is_owner, is_editable,"
                " contained_media_type, is_hidden, date_modified) VALUES(501, 'Favorites', 1, 0, 8, 0, 111)"
            )
            conn.execute(
                "INSERT INTO container(container_pid, name, is_owner, is_editable,"
                " contained_media_type, is_hidden, date_modified) VALUES(502, 'Favorites', 0, 1, 8, 0, 222)"
            )
            conn.execute(
                "INSERT INTO container(container_pid, name, is_owner, is_editable,"
                " contained_media_type, is_hidden, smart_is_dynamic, date_modified)"
                " VALUES(503, 'Favorites', 1, 1, 8, 0, 1, 333)"
            )
            conn.commit()
            conn.close()

            # Batch 1 must NOT modify 501/502/503; it creates a new editable owned playlist.
            import_music.import_tracks_into_db(
                db, [sample_track("Song 1", filename="AAAA.m4a")], playlist_name="Favorites"
            )
            conn = sqlite3.connect(db)
            try:
                for pid, orig_mod in ((501, 111), (502, 222), (503, 333)):
                    cnt = conn.execute(
                        "SELECT count(*) FROM container_item WHERE container_pid = ?", (pid,)
                    ).fetchone()[0]
                    mod = conn.execute(
                        "SELECT date_modified FROM container WHERE container_pid = ?", (pid,)
                    ).fetchone()[0]
                    self.assertEqual(cnt, 0, f"ineligible playlist {pid} must remain untouched")
                    self.assertEqual(mod, orig_mod)
                owned = conn.execute(
                    "SELECT container_pid FROM container WHERE name = 'Favorites'"
                    " AND is_owner = 1 AND is_editable = 1 AND smart_is_dynamic = 0"
                ).fetchall()
                self.assertEqual(len(owned), 1)
                created_pid = owned[0][0]
                self.assertNotIn(created_pid, (501, 502, 503))
            finally:
                conn.close()

            # Batch 2 appends cleanly to that single editable owned playlist.
            import_music.import_tracks_into_db(
                db, [sample_track("Song 2", filename="BBBB.m4a")], playlist_name="Favorites"
            )
            conn = sqlite3.connect(db)
            try:
                cnt = conn.execute(
                    "SELECT count(*) FROM container_item WHERE container_pid = ?", (created_pid,)
                ).fetchone()[0]
                self.assertEqual(cnt, 2)

                # Adding a second editable owned playlist named "Favorites" makes lookup ambiguous.
                conn.execute(
                    "INSERT INTO container(container_pid, name, is_owner, is_editable,"
                    " contained_media_type, is_hidden) VALUES(504, 'Favorites', 1, 1, 8, 0)"
                )
                conn.commit()
            finally:
                conn.close()

            with self.assertRaisesRegex(RuntimeError, "ambiguous playlist name"):
                import_music.import_tracks_into_db(
                    db, [sample_track("Song 3", filename="CCCC.m4a")], playlist_name="Favorites"
                )

    def test_migrated_schema_explicitly_sets_is_supported_type(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            # 1) Trigger-present path on migrated schema (DEFAULT 0 must be updated to 1).
            db1 = os.path.join(td, "migrated_with_triggers.sqlitedb")
            make_db(db1, migrated_item_state=True)
            import_music.import_tracks_into_db(
                db1, [sample_track("Migrated Track")], now_unix=1_797_292_800
            )
            conn = sqlite3.connect(db1)
            try:
                val = conn.execute("SELECT is_supported_type FROM item_state").fetchone()[0]
                self.assertEqual(val, 1)
            finally:
                conn.close()

            # 2) Trigger-absent fallback path on migrated schema (DEFAULT 0 must be inserted as 1).
            db2 = os.path.join(td, "migrated_no_triggers.sqlitedb")
            make_db(db2, migrated_item_state=True)
            conn = sqlite3.connect(db2)
            for (trig,) in conn.execute("SELECT name FROM sqlite_master WHERE type='trigger'").fetchall():
                conn.execute(f"DROP TRIGGER {trig}")
            conn.commit()
            conn.close()
            import_music.import_tracks_into_db(
                db2, [sample_track("Fallback Migrated")], now_unix=1_797_292_800
            )
            conn = sqlite3.connect(db2)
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

    def _setup_fake_guest(self, td: str, mode: str = "run-as"):
        home = os.path.join(td, "files")
        itunes = os.path.join(home, "root/private/var/mobile/Media/iTunes_Control/iTunes")
        music = os.path.join(home, "root/private/var/mobile/Media/iTunes_Control/Music")
        os.makedirs(itunes, exist_ok=True)
        os.makedirs(music, exist_ok=True)
        live_db = os.path.join(itunes, "MediaLibrary.sqlitedb")
        make_db(live_db)
        src_audio = os.path.join(td, "track.m4a")
        with open(src_audio, "wb") as f:
            f.write(b"ALAC-AUDIO-BYTES" * 100)
        probe = {
            "src_path": src_audio,
            "fmt": import_music.FORMAT_ALAC,
            "file_size": os.path.getsize(src_audio),
            "title": "Runner Song",
            "artist": "Runner Artist",
            "album": "Runner Album",
            "album_artist": "Runner Artist",
            "composer": "",
            "genre": "Pop",
            "year": 2026,
            "track_number": 1,
            "track_count": 1,
            "disc_number": 1,
            "disc_count": 1,
            "duration_ms": 100_000.0,
            "duration_samples": 4_410_000,
            "sample_rate": 44100,
            "bit_rate_kbps": 1000,
        }
        return FakeAdbRunner(home, mode=mode), [probe], live_db, music

    def _list_audio_files(self, music_dir: str):
        found = []
        for root, _, files in os.walk(music_dir):
            for fn in files:
                if fn.endswith(".m4a"):
                    found.append(os.path.join(root, fn))
        return found

    def test_truncated_db_upload_rejected_and_rolls_back_audio(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            runner, probes, live_db, music_dir = self._setup_fake_guest(td)
            with open(live_db, "rb") as f:
                orig_bytes = f.read()
            runner.truncate_push_bytes = 512  # Truncated upload even though cat exits 0!
            with self.assertRaisesRegex(RuntimeError, "size verification failed"):
                import_music.import_with_runner(runner, probes)
            # Live DB must remain untouched and uploaded audio must be rolled back.
            with open(live_db, "rb") as f:
                self.assertEqual(f.read(), orig_bytes)
            self.assertEqual(self._list_audio_files(music_dir), [])

    def test_concurrent_edit_retries_and_preserves_guest_edit(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            runner, probes, live_db, music_dir = self._setup_fake_guest(td)
            runner.mutate_live_db_before_commit_once = True
            summary = import_music.import_with_runner(runner, probes)
            self.assertEqual(summary["imported"], 1)
            self.assertEqual(len(self._list_audio_files(music_dir)), 1)
            conn = sqlite3.connect(live_db)
            try:
                # Both the guest's concurrent edit AND our imported track must survive!
                marker = conn.execute(
                    "SELECT value FROM _MLDatabaseProperties WHERE key = 'UserEditMarker'"
                ).fetchone()
                self.assertEqual(marker, ("kept",))
                self.assertEqual(conn.execute("SELECT count(*) FROM item").fetchone()[0], 1)
            finally:
                conn.close()

    def test_su_mode_mv_failure_not_masked_and_rolls_back(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            runner, probes, live_db, music_dir = self._setup_fake_guest(td, mode="su")
            runner.fail_mv_always = True
            with self.assertRaisesRegex(RuntimeError, "failed to replace MediaLibrary.sqlitedb"):
                import_music.import_with_runner(runner, probes)
            # Confirmed uncommitted: audio rolled back and DB still empty.
            self.assertEqual(self._list_audio_files(music_dir), [])
            conn = sqlite3.connect(live_db)
            try:
                self.assertEqual(conn.execute("SELECT count(*) FROM item").fetchone()[0], 0)
            finally:
                conn.close()

    def test_post_commit_or_uncertain_failure_retains_uploaded_audio(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            # 1) Transport drops right after mv succeeded -> confirmed committed, audio retained!
            runner1, probes1, live_db1, music1 = self._setup_fake_guest(os.path.join(td, "g1"))
            runner1.drop_transport_after_mv = True
            summary = import_music.import_with_runner(runner1, probes1)
            self.assertEqual(summary["imported"], 1)
            self.assertEqual(len(self._list_audio_files(music1)), 1)

            # 2) Post-commit lock release fails -> audio retained and import still succeeds!
            runner2, probes2, live_db2, music2 = self._setup_fake_guest(os.path.join(td, "g2"))
            runner2.fail_lock_release = True
            summary2 = import_music.import_with_runner(runner2, probes2)
            self.assertEqual(summary2["imported"], 1)
            self.assertEqual(len(self._list_audio_files(music2)), 1)

            # 3) Transport drops during commit and stays down (uncertain) -> audio NOT deleted!
            runner3, probes3, _, music3 = self._setup_fake_guest(os.path.join(td, "g3"))
            runner3.drop_transport_on_commit = True
            orig_snapshot = import_music.remote_db_snapshot

            def fail_recheck(r, itunes_dir):
                if r is runner3 and any(import_music.COMMIT_MARKER in c for c in r.shell_calls):
                    raise RuntimeError("device offline")
                return orig_snapshot(r, itunes_dir)

            with mock.patch.object(import_music, "remote_db_snapshot", side_effect=fail_recheck):
                with self.assertRaisesRegex(RuntimeError, "database commit interrupted"):
                    import_music.import_with_runner(runner3, probes3)
            self.assertEqual(len(self._list_audio_files(music3)), 1)

    def test_disconnect_after_mv_with_nonempty_wal_cleans_stale_wal_before_success(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            # 1) Create a live DB with an uncheckpointed non-empty WAL frame.
            runner1, probes1, live_db1, music1 = self._setup_fake_guest(os.path.join(td, "g1"))
            wal_conn = sqlite3.connect(live_db1)
            wal_conn.execute("PRAGMA wal_autocheckpoint = 0")
            wal_conn.execute(
                "INSERT INTO _MLDatabaseProperties(key, value) VALUES('WalOrigin', 'present')"
            )
            wal_conn.commit()
            # Keep a snapshot of the non-empty WAL on disk (SQLite checkpoints on clean close).
            live_wal1 = live_db1 + "-wal"
            self.assertTrue(os.path.isfile(live_wal1) and os.path.getsize(live_wal1) > 0)
            with open(live_wal1, "rb") as f:
                wal_bytes = f.read()
            with open(live_db1, "rb") as f:
                db_bytes = f.read()
            wal_conn.close()
            with open(live_db1, "wb") as f:
                f.write(db_bytes)
            with open(live_wal1, "wb") as f:
                f.write(wal_bytes)

            runner1.drop_transport_after_mv = True
            summary = import_music.import_with_runner(runner1, probes1)
            self.assertEqual(summary["imported"], 1)
            self.assertEqual(len(self._list_audio_files(music1)), 1)
            # Stale original WAL must have been removed before reporting success!
            self.assertFalse(os.path.exists(live_wal1))
            conn = sqlite3.connect(live_db1)
            try:
                self.assertEqual(conn.execute("PRAGMA integrity_check").fetchone()[0], "ok")
                self.assertEqual(
                    conn.execute(
                        "SELECT value FROM _MLDatabaseProperties WHERE key = 'WalOrigin'"
                    ).fetchone(),
                    ("present",),
                )
                self.assertEqual(conn.execute("SELECT count(*) FROM item").fetchone()[0], 1)
            finally:
                conn.close()

            # 2) If a DIFFERENT non-empty WAL appears after disconnect-after-mv, recovery must NOT
            # delete it or falsely report success, while still retaining the uploaded audio!
            runner2, probes2, live_db2, music2 = self._setup_fake_guest(os.path.join(td, "g2"))
            wal_conn2 = sqlite3.connect(live_db2)
            wal_conn2.execute("PRAGMA wal_autocheckpoint = 0")
            wal_conn2.execute(
                "INSERT INTO _MLDatabaseProperties(key, value) VALUES('WalOrigin', 'present')"
            )
            wal_conn2.commit()
            live_wal2 = live_db2 + "-wal"
            with open(live_wal2, "rb") as f:
                wal_bytes2 = f.read()
            with open(live_db2, "rb") as f:
                db_bytes2 = f.read()
            wal_conn2.close()
            with open(live_db2, "wb") as f:
                f.write(db_bytes2)
            with open(live_wal2, "wb") as f:
                f.write(wal_bytes2)

            runner2.drop_transport_after_mv = True
            runner2.mutate_wal_on_drop_after_mv = True
            with self.assertRaisesRegex(RuntimeError, "database commit interrupted"):
                import_music.import_with_runner(runner2, probes2)
            self.assertTrue(os.path.exists(live_wal2))
            self.assertEqual(len(self._list_audio_files(music2)), 1)

    def test_cli_lock_lease_refresh_and_ownership_verification(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            runner, probes, live_db, music_dir = self._setup_fake_guest(td)
            itunes_dir = os.path.dirname(live_db)

            # Importer 1 acquires lock at t0; simulate a 40-minute transfer with lease refreshes.
            import_music.acquire_remote_lock(runner, itunes_dir, "tok1")
            runner.device_clock += 1200  # +20 min
            # Deterministic concurrent overlap between two refreshes of the same lease (both succeed).
            runner.refresh_barrier = threading.Barrier(2)
            results = []
            threads = [
                threading.Thread(
                    target=lambda: results.append(
                        import_music.refresh_remote_lock(runner, itunes_dir, "tok1")
                    )
                )
                for _ in range(2)
            ]
            for t in threads:
                t.start()
            for t in threads:
                t.join(timeout=5.0)
            runner.refresh_barrier = None
            self.assertEqual(results, [True, True])

            # Also verify serialized refresh with shared threading.Lock keeps ownership intact.
            shared_lock = threading.Lock()
            self.assertTrue(import_music.refresh_remote_lock(runner, itunes_dir, "tok1", shared_lock))
            runner.device_clock += 1200  # +40 min total (> 30 min TTL, but refreshed at +20 min!)

            # Importer 2 must NOT be able to reclaim the active refreshed lock!
            with self.assertRaisesRegex(RuntimeError, "already in progress"):
                import_music.acquire_remote_lock(runner, itunes_dir, "tok2")

            # Advance past TTL without refreshing -> lock is now stale and reclaimable.
            runner.device_clock += import_music.CLI_LOCK_STALE_SECONDS + 10
            import_music.acquire_remote_lock(runner, itunes_dir, "tok2")
            self.assertFalse(import_music.refresh_remote_lock(runner, itunes_dir, "tok1"))
            import_music.release_remote_lock(runner, itunes_dir, "tok2")

            # If ownership is lost right before commit, publication aborts cleanly without touching DB.
            with open(live_db, "rb") as f:
                orig_bytes = f.read()
            runner.revoke_lock_before_commit = True
            with self.assertRaisesRegex(RuntimeError, "lost library import lock"):
                import_music.import_with_runner(runner, probes)
            with open(live_db, "rb") as f:
                self.assertEqual(f.read(), orig_bytes)
            self.assertEqual(self._list_audio_files(music_dir), [])

    def test_stop_daemons_script_scopes_to_selected_guest_root(self) -> None:
        pad_script = import_music.build_stop_daemons_script("/data/user/0/dev.idroid.panel/files/pad")
        self.assertIn("TARGET_ROOT=", pad_script)
        self.assertIn("/files/pad/root", pad_script)
        self.assertIn('if [ "$proc_root" = "$TARGET_ROOT" ]', pad_script)
        self.assertIn('"$ctgt" = "$TARGET_DB"', pad_script)


if __name__ == "__main__":
    unittest.main()
