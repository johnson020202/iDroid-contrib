#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later

"""Import local audio files from a host computer into iDroid's iOS Apple Music library.

Transfers ALAC/AAC (.m4a), MP3, WAV, AIFF, or FLAC files over adb into
/var/mobile/Media/iTunes_Control/Music/F00..F49/ and incrementally updates
MediaLibrary.sqlitedb so Apple Music plays them offline immediately.

Usage:
  scripts/import-music.py [--serial SERIAL] [--device auto|phone|pad]
                          [--playlist NAME] [--dry-run] <file-or-dir> [...]
"""

import argparse
import concurrent.futures
import ctypes
import hashlib
import json
import os
import random
import shlex
import shutil
import socket
import sqlite3
import subprocess
import sys
import tarfile
import tempfile
import threading
import time
import unicodedata
import uuid
from dataclasses import dataclass
from fractions import Fraction
from typing import Callable, Dict, Iterable, List, Optional, Sequence, Set, Tuple

MEDIA_TYPE_SONG = 8
MEDIA_KIND_SONG = 1
MIN_USER_VERSION = 2_350_000
MIN_NON_PURGEABLE_BASE_LOCATION_ID = 250
BASE_LOCATION_MUSIC_START = 3840
MUSIC_FOLDER_COUNT = 50
APPLE_EPOCH_OFFSET_SECONDS = 978_307_200
INITIAL_ALLOC_ID = 100_000_000
SORT_ORDER_STEP = 1 << 32
SECTION_SYMBOL = 27
MAX_DB_COMMIT_ATTEMPTS = 3
LOCK_DIR_NAME = ".idroid-music-import.lock"
CLI_LOCK_STALE_SECONDS = 1800
LOCK_LEASE_REFRESH_SECONDS = 60
MOVE_MARKER = "IDROID_DB_MOVED=1"
COMMIT_MARKER = "IDROID_DB_COMMITTED=1"
WAL_CLEANED_MARKER = "IDROID_WAL_CLEANED=1"
RC_CONCURRENT_MODIFICATION = 42
RC_LOCK_LOST = 43

REV_CLASS_ITEM = 0
REV_CLASS_CONTAINER = 1
REV_CLASS_ITEM_ARTIST = 2
REV_CLASS_GENRE = 3
REV_CLASS_ALBUM = 4
REV_CLASS_COMPOSER = 5
REV_CLASS_ALBUM_ARTIST = 7

REQUIRED_TABLES = (
    "item",
    "item_extra",
    "item_store",
    "item_stats",
    "item_state",
    "item_playback",
    "item_video",
    "chapter",
    "lyrics",
    "item_kvs",
    "item_search",
    "album",
    "album_artist",
    "item_artist",
    "composer",
    "genre",
    "base_location",
    "sort_map",
    "container",
    "container_item",
    "container_item_media_type",
    "db_info",
    "entity_revision",
    "_MLDatabaseProperties",
)

MEDIA_DAEMON_COMMS = (
    "Music",
    "medialibraryd",
    "atc",
    "itunescloudd",
    "bookdatastored",
    "Books",
    "mediaplaybackd",
    "mediaparserd",
    "mediaremoted",
)


@dataclass(frozen=True)
class AudioFormat:
    name: str
    extension: str
    audio_format: int
    location_kind_id: int


FORMAT_ALAC = AudioFormat("alac", "m4a", 601, 26)
FORMAT_AAC = AudioFormat("aac", "m4a", 502, 12)
FORMAT_MP3 = AudioFormat("mp3", "mp3", 301, 42)
FORMAT_WAV = AudioFormat("wav", "wav", 701, 45)
FORMAT_AIFF = AudioFormat("aiff", "aif", 701, 44)
FORMAT_FLAC = AudioFormat("flac", "flac", 602, 0)

SUPPORTED_EXTENSIONS = {".m4a", ".mp3", ".wav", ".aif", ".aiff", ".flac"}


@dataclass
class TrackRecord:
    src_path: str
    fmt: AudioFormat
    folder_index: int
    device_filename: str
    file_size: int
    title: str
    artist: str
    album: str
    album_artist: str
    composer: str
    genre: str
    year: int
    track_number: int
    track_count: int
    disc_number: int
    disc_count: int
    duration_ms: float
    duration_samples: int
    sample_rate: int
    bit_rate_kbps: int


def detect_format(path: str, codec_name: str, format_name: str = "") -> Optional[AudioFormat]:
    """Map probed codec + file extension to a supported Apple Music AudioFormat."""
    ext = os.path.splitext(path)[1].lower().lstrip(".")
    codec = (codec_name or "").strip().lower()
    fmt = (format_name or "").strip().lower()

    if ext in {"m4p", "aa", "aax"} or "drms" in codec or "drm" in codec:
        return None
    if codec in {"opus", "vorbis", "wmav1", "wmav2", "wmapro", "ac3", "eac3"}:
        return None

    if codec == "alac":
        return FORMAT_ALAC
    if codec == "flac":
        return FORMAT_FLAC
    if codec == "aac":
        if ext == "aac" and "mp4" not in fmt and "m4a" not in fmt and "mov" not in fmt:
            return None
        return FORMAT_AAC
    if codec == "mp3":
        return FORMAT_MP3
    if codec.startswith("pcm_"):
        if ext in {"aif", "aiff"} or "aiff" in fmt:
            return FORMAT_AIFF
        return FORMAT_WAV
    return None


def _build_mac_transliterator() -> Optional[Callable[[str], str]]:
    if sys.platform != "darwin":
        return None
    try:
        cf = ctypes.CDLL("/System/Library/Frameworks/CoreFoundation.framework/CoreFoundation")
        cf.CFStringCreateMutableCopy.argtypes = [ctypes.c_void_p, ctypes.c_long, ctypes.c_void_p]
        cf.CFStringCreateMutableCopy.restype = ctypes.c_void_p
        cf.CFStringCreateWithBytes.argtypes = [
            ctypes.c_void_p,
            ctypes.c_char_p,
            ctypes.c_long,
            ctypes.c_uint32,
            ctypes.c_bool,
        ]
        cf.CFStringCreateWithBytes.restype = ctypes.c_void_p
        cf.CFStringTransform.argtypes = [
            ctypes.c_void_p,
            ctypes.c_void_p,
            ctypes.c_void_p,
            ctypes.c_bool,
        ]
        cf.CFStringTransform.restype = ctypes.c_bool
        cf.CFStringGetCString.argtypes = [
            ctypes.c_void_p,
            ctypes.c_char_p,
            ctypes.c_long,
            ctypes.c_uint32,
        ]
        cf.CFStringGetCString.restype = ctypes.c_bool
        cf.CFRelease.argtypes = [ctypes.c_void_p]
        utf8 = 0x08000100

        def _cfstr(text: str):
            raw = text.encode("utf-8")
            return cf.CFStringCreateWithBytes(None, raw, len(raw), utf8, False)

        trans_id = _cfstr("Any-Latin; Latin-ASCII; Lower()")

        def transliterate(text: str) -> str:
            s_ref = _cfstr(text)
            m_ref = cf.CFStringCreateMutableCopy(None, 0, s_ref)
            cf.CFStringTransform(m_ref, None, trans_id, False)
            buf = ctypes.create_string_buffer(2048)
            ok = cf.CFStringGetCString(m_ref, buf, 2048, utf8)
            cf.CFRelease(m_ref)
            cf.CFRelease(s_ref)
            return buf.value.decode("utf-8", errors="ignore") if ok else text

        return transliterate
    except Exception:
        return None


_DEFAULT_TRANSLITERATOR = _build_mac_transliterator()


def clean_text(text: Optional[str]) -> str:
    if not text:
        return ""
    return "".join(ch for ch in text if ord(ch) >= 0x20 and ord(ch) != 0x7F).strip()


def normalize_sort_key(name: str, transliterator: Optional[Callable[[str], str]] = None) -> str:
    cleaned = clean_text(name)
    if not cleaned:
        return ""
    fn = transliterator if transliterator is not None else _DEFAULT_TRANSLITERATOR
    if fn is not None:
        converted = fn(cleaned)
        if converted and converted.strip():
            cleaned = converted
    nfd = unicodedata.normalize("NFD", cleaned)
    stripped = "".join(ch for ch in nfd if unicodedata.category(ch) not in {"Mn", "Mc"})
    return " ".join(stripped.lower().split())


def section_for_sort_key(sort_key: str) -> int:
    for ch in sort_key:
        if "a" <= ch <= "z":
            return ord(ch) - ord("a")
        if ch.isdigit():
            return SECTION_SYMBOL
    return SECTION_SYMBOL


@dataclass(frozen=True)
class SortEntry:
    name: str
    name_order: int
    name_section: int
    sort_key: bytes


@dataclass
class SortPlan:
    entries: Dict[str, SortEntry]
    inserted: List[SortEntry]
    updated_existing: List[SortEntry]
    remapped_orders: Dict[int, int]


def plan_sort_map(
    existing_rows: Iterable[SortEntry],
    requested_names: Iterable[str],
    transliterator: Optional[Callable[[str], str]] = None,
) -> SortPlan:
    """Plan sort_map insertions preserving full-key UTF-8 order across batches.

    Mirrors MusicLibraryPlan.planSortMap bit-for-bit: spaces new entries cleanly between
    neighboring name_order values when room exists, and triggers a full SORT_ORDER_STEP
    rebalance (returning old->new order remaps) when existing rows are out of order or a
    gap runs out of integer room.
    """
    existing_by_name: Dict[str, SortEntry] = {}
    for row in existing_rows:
        existing_by_name[row.name] = SortEntry(
            row.name, row.name_order, row.name_section, row.sort_key or b""
        )

    entries: Dict[str, SortEntry] = {}
    inserted: List[SortEntry] = []
    updated_existing: List[SortEntry] = []
    remapped_orders: Dict[int, int] = {}

    need_empty = False
    new_non_empty: List[str] = []
    seen_new: Set[str] = set()
    for raw in requested_names:
        name = raw or ""
        if not name:
            need_empty = True
        elif name not in existing_by_name and name not in seen_new:
            seen_new.add(name)
            new_non_empty.append(name)

    if "" in existing_by_name:
        entries[""] = existing_by_name[""]
    elif need_empty:
        empty = SortEntry("", 0, SECTION_SYMBOL, b"")
        entries[""] = empty
        inserted.append(empty)

    # Tuple layout: (section, sort_key, name_utf8, name, existing_order, is_existing)
    candidates: List[Tuple[int, bytes, bytes, str, int, bool]] = []
    for row in existing_by_name.values():
        if not row.name:
            continue
        candidates.append(
            (row.name_section, row.sort_key, row.name.encode("utf-8"), row.name, row.name_order, True)
        )
    for name in new_non_empty:
        key = normalize_sort_key(name, transliterator)
        sec = section_for_sort_key(key)
        key_bytes = (key + "\x00").encode("utf-8")
        candidates.append((sec, key_bytes, name.encode("utf-8"), name, -1, False))

    candidates.sort(key=lambda c: (c[0], c[1], c[2]))

    max_int64 = (1 << 63) - 1
    needs_rebalance = False
    prev_existing_order = 0
    for c in candidates:
        if c[5]:
            if c[4] <= 0 or c[4] <= prev_existing_order:
                needs_rebalance = True
                break
            prev_existing_order = c[4]

    if not needs_rebalance:
        i = 0
        n = len(candidates)
        while i < n:
            if candidates[i][5]:
                i += 1
                continue
            start = i
            while i < n and not candidates[i][5]:
                i += 1
            count = i - start
            lo = 0 if start == 0 else candidates[start - 1][4]
            if i < n:
                hi = candidates[i][4]
                if hi - lo <= count:
                    needs_rebalance = True
                    break
            else:
                if count > (max_int64 - lo) // SORT_ORDER_STEP:
                    needs_rebalance = True
                    break

    if needs_rebalance:
        for idx, c in enumerate(candidates):
            sec, key_bytes, _, name, old_order, is_existing = c
            new_order = (idx + 1) * SORT_ORDER_STEP
            entry = SortEntry(name, new_order, sec, key_bytes)
            entries[name] = entry
            if is_existing:
                if old_order != new_order:
                    remapped_orders[old_order] = new_order
                    updated_existing.append(entry)
            else:
                inserted.append(entry)
    else:
        i = 0
        n = len(candidates)
        while i < n:
            if candidates[i][5]:
                name = candidates[i][3]
                entries[name] = existing_by_name[name]
                i += 1
                continue
            start = i
            while i < n and not candidates[i][5]:
                i += 1
            count = i - start
            lo = 0 if start == 0 else candidates[start - 1][4]
            if i < n:
                hi = candidates[i][4]
                gap = hi - lo
                for k in range(1, count + 1):
                    sec, key_bytes, _, name, _, _ = candidates[start + k - 1]
                    order = lo + (gap * k) // (count + 1)
                    entry = SortEntry(name, order, sec, key_bytes)
                    entries[name] = entry
                    inserted.append(entry)
            else:
                for k in range(1, count + 1):
                    sec, key_bytes, _, name, _, _ = candidates[start + k - 1]
                    order = lo + k * SORT_ORDER_STEP
                    entry = SortEntry(name, order, sec, key_bytes)
                    entries[name] = entry
                    inserted.append(entry)

    return SortPlan(
        entries=entries,
        inserted=inserted,
        updated_existing=updated_existing,
        remapped_orders=remapped_orders,
    )


def extract_root_from_cmdline(cmdline: bytes, cwd: str = "") -> Optional[str]:
    """Extract the --root argument from NUL-separated /proc/<pid>/cmdline bytes."""
    if not cmdline:
        return None
    tokens = [tok.decode("utf-8", errors="surrogateescape") for tok in cmdline.split(b"\x00") if tok]
    for i in range(len(tokens) - 1):
        if tokens[i] == "--root":
            val = tokens[i + 1]
            if not val:
                return None
            if val.startswith("/"):
                return val
            if cwd:
                return cwd.rstrip("/") + "/" + val
            return val
    return None


def compute_duration_samples(
    duration_ts: Optional[object],
    time_base: Optional[str],
    duration_ms: float,
    sample_rate: int,
) -> int:
    """Convert ffprobe duration_ts using stream time_base into audio sample count."""
    if sample_rate <= 0:
        return 0
    if duration_ts is not None and time_base:
        try:
            ts = int(duration_ts)
            tb = Fraction(str(time_base).strip())
            if ts > 0 and tb > 0:
                return int(round(ts * tb * sample_rate))
        except (ValueError, ZeroDivisionError):
            pass
    return int(round(duration_ms * sample_rate / 1000.0)) if duration_ms > 0 else 0


def group_lookup_key(name: str) -> str:
    return clean_text(name).lower()


def grouping_key_bytes(name: str, transliterator: Optional[Callable[[str], str]] = None) -> bytes:
    return (normalize_sort_key(name, transliterator) + "\x00").encode("utf-8")


def parse_track_or_disc(raw: Optional[str]) -> Tuple[int, int]:
    if not raw:
        return 0, 0
    parts = str(raw).strip().split("/", 1)
    try:
        num = max(0, int(parts[0].strip()))
    except ValueError:
        num = 0
    total = 0
    if len(parts) == 2:
        try:
            total = max(0, int(parts[1].strip()))
        except ValueError:
            total = 0
    return num, total


def parse_year(raw: Optional[str]) -> int:
    if not raw:
        return 0
    s = str(raw).strip()
    if len(s) < 4:
        return 0
    try:
        y = int(s[:4])
        return y if 1000 <= y <= 2999 else 0
    except ValueError:
        return 0


def music_folder_name(folder_index: int) -> str:
    return f"F{folder_index % MUSIC_FOLDER_COUNT:02d}"


def music_base_path(folder_index: int) -> str:
    return f"iTunes_Control/Music/{music_folder_name(folder_index)}"


def generate_device_filename(ext: str, existing_names: Set[str], rng: random.Random) -> str:
    ext = (ext or "m4a").lower().lstrip(".")
    for attempt in range(128):
        length = 4 if attempt < 64 else 6
        stem = "".join(chr(ord("A") + rng.randrange(26)) for _ in range(length))
        candidate = f"{stem}.{ext}"
        if candidate not in existing_names:
            existing_names.add(candidate)
            return candidate
    n = 1
    while True:
        candidate = f"T{n}.{ext}"
        if candidate not in existing_names:
            existing_names.add(candidate)
            return candidate
        n += 1


class IdAllocator:
    def __init__(self, max_existing: int, used_ids: Iterable[int]):
        self.used = set(used_ids)
        self.next_id = max(INITIAL_ALLOC_ID, max_existing)

    def next(self) -> int:
        while True:
            self.next_id += 1
            if self.next_id > 0 and self.next_id not in self.used:
                self.used.add(self.next_id)
                return self.next_id


def find_ffprobe() -> str:
    for cand in (shutil.which("ffprobe"), "/opt/homebrew/bin/ffprobe", "/usr/local/bin/ffprobe"):
        if cand and os.path.isfile(cand):
            return cand
    raise RuntimeError("ffprobe not found in PATH; install ffmpeg to inspect audio metadata")


def probe_audio_file(path: str, ffprobe_bin: str) -> Optional[dict]:
    """Probe one local audio file with ffprobe and return normalized metadata dict or None."""
    try:
        out = subprocess.check_output(
            [
                ffprobe_bin,
                "-v",
                "quiet",
                "-print_format",
                "json",
                "-show_format",
                "-show_streams",
                path,
            ],
            stderr=subprocess.DEVNULL,
        )
    except subprocess.CalledProcessError:
        return None
    info = json.loads(out.decode("utf-8", errors="replace"))
    streams = info.get("streams") or []
    audio_stream = next((s for s in streams if s.get("codec_type") == "audio"), None)
    if audio_stream is None:
        return None

    fmt_info = info.get("format") or {}
    codec_name = audio_stream.get("codec_name") or ""
    fmt_name = fmt_info.get("format_name") or ""
    audio_fmt = detect_format(path, codec_name, fmt_name)
    if audio_fmt is None:
        return None

    # Merge tags case-insensitively (format tags take precedence, stream tags as fallback).
    tags: Dict[str, str] = {}
    for src in (audio_stream.get("tags") or {}, fmt_info.get("tags") or {}):
        for k, v in src.items():
            if v is not None:
                tags[k.lower()] = str(v)

    file_size = os.path.getsize(path)
    dur_s = float(fmt_info.get("duration") or audio_stream.get("duration") or 0.0)
    dur_ms = round(dur_s * 1000.0, 3)
    sample_rate = int(audio_stream.get("sample_rate") or 44100)
    duration_samples = compute_duration_samples(
        audio_stream.get("duration_ts"),
        audio_stream.get("time_base"),
        dur_ms,
        sample_rate,
    )

    raw_br = audio_stream.get("bit_rate") or fmt_info.get("bit_rate")
    if raw_br and int(raw_br) > 0:
        bit_rate_kbps = max(1, int(round(int(raw_br) / 1000.0)))
    elif dur_ms > 0 and file_size > 0:
        bit_rate_kbps = max(1, int(round((file_size * 8.0) / dur_ms)))
    else:
        bit_rate_kbps = 0

    stem = os.path.splitext(os.path.basename(path))[0]
    title = clean_text(tags.get("title")) or clean_text(stem) or "Unknown Track"
    artist = clean_text(tags.get("artist")) or "Unknown Artist"
    album_artist = clean_text(tags.get("album_artist") or tags.get("albumartist")) or artist
    album = clean_text(tags.get("album")) or "Unknown Album"
    composer = clean_text(tags.get("composer"))
    genre = clean_text(tags.get("genre")) or "Music"
    year = parse_year(tags.get("date") or tags.get("year"))
    track_num, track_cnt = parse_track_or_disc(tags.get("track"))
    disc_num, disc_cnt = parse_track_or_disc(tags.get("disc"))

    return {
        "src_path": path,
        "fmt": audio_fmt,
        "file_size": file_size,
        "title": title,
        "artist": artist,
        "album": album,
        "album_artist": album_artist,
        "composer": composer,
        "genre": genre,
        "year": year,
        "track_number": track_num,
        "track_count": track_cnt,
        "disc_number": disc_num if disc_num > 0 else 1,
        "disc_count": disc_cnt if disc_cnt > 0 else 1,
        "duration_ms": dur_ms,
        "duration_samples": duration_samples,
        "sample_rate": sample_rate,
        "bit_rate_kbps": bit_rate_kbps,
    }


def collect_input_files(inputs: Sequence[str]) -> List[str]:
    paths: List[str] = []
    for raw in inputs:
        if os.path.isdir(raw):
            for root, dirs, files in os.walk(raw):
                dirs.sort()
                for name in sorted(files):
                    if name.startswith("."):
                        continue
                    if os.path.splitext(name)[1].lower() in SUPPORTED_EXTENSIONS:
                        paths.append(os.path.join(root, name))
        elif os.path.isfile(raw):
            paths.append(raw)
        else:
            raise FileNotFoundError(f"input path not found: {raw}")
    return paths


def import_tracks_into_db(
    db_path: str,
    tracks: Sequence[TrackRecord],
    playlist_name: Optional[str] = None,
    now_unix: Optional[int] = None,
    transliterator: Optional[Callable[[str], str]] = None,
) -> Dict[str, int]:
    """Incrementally insert tracks into a MediaLibrary.sqlitedb copy and checkpoint it."""
    conn = sqlite3.connect(db_path)
    try:
        user_version = conn.execute("PRAGMA user_version").fetchone()[0]
        if user_version < MIN_USER_VERSION:
            raise RuntimeError(f"unsupported MediaLibrary schema version: {user_version}")

        tables = {
            row[0]
            for row in conn.execute("SELECT name FROM sqlite_master WHERE type='table'")
        }
        missing = [t for t in REQUIRED_TABLES if t not in tables]
        if missing:
            raise RuntimeError(f"MediaLibrary.sqlitedb missing tables: {', '.join(missing)}")

        item_state_cols = {
            row[1] for row in conn.execute("PRAGMA table_info(item_state)")
        }
        has_supported_type = "is_supported_type" in item_state_cols

        row = conn.execute(
            "SELECT value FROM _MLDatabaseProperties WHERE key='_UUID'"
        ).fetchone()
        db_uuid = row[0] if row and row[0] is not None else ""

        anchor_row = conn.execute(
            "SELECT value FROM _MLDatabaseProperties WHERE key='MLSyncClientSyncAnchor'"
        ).fetchone()
        try:
            anchor = int(anchor_row[0]) if anchor_row and anchor_row[0] else 0
        except ValueError:
            anchor = 0

        base_path_to_id: Dict[str, int] = {}
        used_base_ids: Set[int] = set()
        for bl_id, bl_path in conn.execute("SELECT base_location_id, path FROM base_location"):
            used_base_ids.add(bl_id)
            if bl_path is not None:
                base_path_to_id[bl_path] = bl_id

        existing_sort_rows: List[SortEntry] = []
        for s_name, s_order, s_sec, s_key in conn.execute(
            "SELECT name, name_order, name_section, sort_key FROM sort_map"
        ):
            if s_name is not None:
                if isinstance(s_key, (bytes, bytearray, memoryview)):
                    key_bytes = bytes(s_key)
                elif isinstance(s_key, str):
                    key_bytes = s_key.encode("utf-8")
                else:
                    key_bytes = b""
                existing_sort_rows.append(SortEntry(s_name, s_order, s_sec, key_bytes))

        container_cols = {
            row[1] for row in conn.execute("PRAGMA table_info(container)")
        }

        existing_item_artists: Dict[str, int] = {}
        for pid, name in conn.execute("SELECT item_artist_pid, item_artist FROM item_artist"):
            if name is not None:
                existing_item_artists.setdefault(group_lookup_key(name), pid)

        existing_album_artists: Dict[str, int] = {}
        for pid, name in conn.execute(
            "SELECT album_artist_pid, album_artist FROM album_artist WHERE sync_id != 0"
        ):
            if name is not None:
                existing_album_artists.setdefault(group_lookup_key(name), pid)

        existing_composers: Dict[str, int] = {}
        for pid, name in conn.execute("SELECT composer_pid, composer FROM composer"):
            if name is not None:
                existing_composers.setdefault(group_lookup_key(name), pid)

        existing_genres: Dict[str, int] = {}
        for gid, name in conn.execute("SELECT genre_id, genre FROM genre"):
            if name is not None:
                existing_genres.setdefault(group_lookup_key(name), gid)

        existing_albums: Dict[Tuple[int, str], int] = {}
        for pid, name, art_pid in conn.execute(
            "SELECT album_pid, album, album_artist_pid FROM album WHERE sync_id != 0"
        ):
            if name is not None:
                existing_albums.setdefault((art_pid, group_lookup_key(name)), pid)

        used_ids: Set[int] = set()
        max_pid = 0
        for sql in (
            "SELECT item_pid FROM item",
            "SELECT sync_id FROM item_store WHERE sync_id != 0",
            "SELECT album_pid FROM album",
            "SELECT sync_id FROM album WHERE sync_id != 0",
            "SELECT album_artist_pid FROM album_artist",
            "SELECT sync_id FROM album_artist WHERE sync_id != 0",
            "SELECT item_artist_pid FROM item_artist",
            "SELECT composer_pid FROM composer",
            "SELECT genre_id FROM genre",
            "SELECT container_pid FROM container",
            "SELECT sync_id FROM container WHERE sync_id != 0",
            "SELECT container_item_pid FROM container_item",
            "SELECT db_pid FROM db_info",
            "SELECT primary_container_pid FROM db_info WHERE primary_container_pid IS NOT NULL",
        ):
            for (val,) in conn.execute(sql):
                if val is not None:
                    used_ids.add(val)
                    if val > max_pid:
                        max_pid = val

        ids = IdAllocator(max_pid, used_ids)
        rev = conn.execute("SELECT COALESCE(MAX(revision), 0) FROM entity_revision").fetchone()[0]
        now_cf = int((now_unix if now_unix is not None else time.time()) - APPLE_EPOCH_OFFSET_SECONDS)
        has_db_info = conn.execute("SELECT count(*) FROM db_info").fetchone()[0] > 0
        clean_pl = clean_text(playlist_name)

        needed_sort_names: List[str] = []
        if not has_db_info:
            needed_sort_names.append("Library")
        if clean_pl:
            needed_sort_names.append(clean_pl)
        for tr in tracks:
            needed_sort_names.extend(
                (tr.title, tr.artist, tr.album_artist, tr.album, tr.genre)
            )
            if tr.composer:
                needed_sort_names.append(tr.composer)
        sort_plan = plan_sort_map(existing_sort_rows, needed_sort_names, transliterator)

        def sort_order_of(name: str) -> Tuple[int, int]:
            entry = sort_plan.entries[name]
            return entry.name_order, entry.name_section

        def apply_sort_plan() -> None:
            if sort_plan.remapped_orders:
                # Two-phase update avoids UNIQUE(name_order) collisions during rebalance.
                for idx, entry in enumerate(sort_plan.updated_existing):
                    conn.execute(
                        "UPDATE sort_map SET name_order = ? WHERE name = ?",
                        (-(idx + 1), entry.name),
                    )
                for entry in sort_plan.updated_existing:
                    conn.execute(
                        "UPDATE sort_map SET name_order = ? WHERE name = ?",
                        (entry.name_order, entry.name),
                    )
                conn.execute(
                    "CREATE TEMP TABLE _idroid_sort_remap("
                    "old_order INTEGER PRIMARY KEY, new_order INTEGER NOT NULL)"
                )
                try:
                    conn.executemany(
                        "INSERT INTO _idroid_sort_remap(old_order, new_order) VALUES(?,?)",
                        list(sort_plan.remapped_orders.items()),
                    )
                    table_col_cache: Dict[str, Set[str]] = {}
                    for tbl, col in (
                        ("item", "title_order"),
                        ("item", "item_artist_order"),
                        ("item", "series_name_order"),
                        ("item", "album_order"),
                        ("item", "album_artist_order"),
                        ("item", "composer_order"),
                        ("item", "genre_order"),
                        ("item_search", "search_title"),
                        ("item_search", "search_album"),
                        ("item_search", "search_artist"),
                        ("item_search", "search_composer"),
                        ("item_search", "search_album_artist"),
                        ("container", "name_order"),
                        ("album_artist", "sort_order"),
                        ("album_artist", "name_order"),
                    ):
                        if tbl not in table_col_cache:
                            table_col_cache[tbl] = {
                                r[1] for r in conn.execute(f"PRAGMA table_info({tbl})")
                            }
                        if col in table_col_cache[tbl]:
                            conn.execute(
                                f"UPDATE {tbl} SET {col} = ("
                                f"SELECT new_order FROM _idroid_sort_remap WHERE old_order = {col}"
                                f") WHERE {col} IN (SELECT old_order FROM _idroid_sort_remap)"
                            )
                finally:
                    conn.execute("DROP TABLE IF EXISTS _idroid_sort_remap")

            for entry in sort_plan.inserted:
                conn.execute(
                    "INSERT INTO sort_map(name, name_order, name_section, sort_key) VALUES(?,?,?,?)",
                    (entry.name, entry.name_order, entry.name_section, entry.sort_key),
                )

        def add_rev(entity_pid: int, entity_class: int) -> None:
            nonlocal rev
            rev += 1
            conn.execute(
                "INSERT OR REPLACE INTO entity_revision"
                "(revision, entity_pid, deleted, class, revision_type) VALUES(?,?,?,?,?)",
                (rev, entity_pid, 0, entity_class, 0),
            )

        with conn:
            apply_sort_plan()

            if not has_db_info:
                db_pid = ids.next()
                primary_cont_pid = ids.next()
                lib_ord, _ = sort_order_of("Library")
                conn.execute(
                    "INSERT INTO db_info(db_pid, primary_container_pid, media_folder_url)"
                    " VALUES(?,?,?)",
                    (db_pid, primary_cont_pid, "file:///var/mobile/Media/"),
                )
                conn.execute(
                    "INSERT INTO container("
                    "container_pid, distinguished_kind, date_created, date_modified,"
                    " orig_date_modified, name, name_order, is_owner, is_editable,"
                    " contained_media_type, is_hidden, keep_local_status, sync_id, date_downloaded"
                    ") VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                    (
                        primary_cont_pid,
                        0,
                        now_cf,
                        now_cf,
                        now_cf,
                        "Library",
                        lib_ord,
                        1,
                        0,
                        MEDIA_TYPE_SONG,
                        1,
                        2,
                        primary_cont_pid,
                        now_cf,
                    ),
                )
                add_rev(primary_cont_pid, REV_CLASS_CONTAINER)

            playlist_pid: Optional[int] = None
            playlist_pos = 0
            if clean_pl:
                # Restrict append targets to owned, editable, non-smart music playlists.
                filters = [
                    "is_hidden = 0",
                    "distinguished_kind = 0",
                    "is_owner = 1",
                    "is_editable = 1",
                    f"contained_media_type IN (0, {MEDIA_TYPE_SONG})",
                    "name = ?",
                ]
                for smart_col in (
                    "smart_is_dynamic",
                    "smart_is_folder",
                    "smart_is_filtered",
                    "smart_is_genius",
                ):
                    if smart_col in container_cols:
                        filters.append(f"{smart_col} = 0")
                matches = conn.execute(
                    "SELECT container_pid FROM container WHERE " + " AND ".join(filters),
                    (clean_pl,),
                ).fetchall()
                if len(matches) > 1:
                    raise RuntimeError(
                        f"ambiguous playlist name {clean_pl!r}: "
                        f"{len(matches)} editable playlists match"
                    )
                if len(matches) == 1:
                    playlist_pid = matches[0][0]
                    playlist_pos = conn.execute(
                        "SELECT COALESCE(MAX(position), 0) FROM container_item"
                        " WHERE container_pid = ?",
                        (playlist_pid,),
                    ).fetchone()[0]
                    conn.execute(
                        "UPDATE container SET date_modified = ?, orig_date_modified = ?,"
                        " contained_media_type = ?"
                        " WHERE container_pid = ?",
                        (now_cf, now_cf, MEDIA_TYPE_SONG, playlist_pid),
                    )
                else:
                    playlist_pid = ids.next()
                    pl_ord, _ = sort_order_of(clean_pl)
                    conn.execute(
                        "INSERT INTO container("
                        "container_pid, distinguished_kind, date_created, date_modified,"
                        " orig_date_modified, name, name_order, is_owner, is_editable,"
                        " contained_media_type, is_hidden, keep_local_status, sync_id,"
                        " date_downloaded"
                        ") VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                        (
                            playlist_pid,
                            0,
                            now_cf,
                            now_cf,
                            now_cf,
                            clean_pl,
                            pl_ord,
                            1,
                            1,
                            MEDIA_TYPE_SONG,
                            0,
                            2,
                            playlist_pid,
                            now_cf,
                        ),
                    )

            for idx, tr in enumerate(tracks):
                item_pid = ids.next()
                ts = now_cf - (len(tracks) - 1 - idx)

                bl_path = music_base_path(tr.folder_index)
                bl_id = base_path_to_id.get(bl_path)
                if bl_id is None or bl_id < MIN_NON_PURGEABLE_BASE_LOCATION_ID:
                    bl_id = BASE_LOCATION_MUSIC_START + (tr.folder_index % MUSIC_FOLDER_COUNT)
                    while bl_id < MIN_NON_PURGEABLE_BASE_LOCATION_ID or bl_id in used_base_ids:
                        bl_id += 1
                    used_base_ids.add(bl_id)
                    base_path_to_id[bl_path] = bl_id
                    conn.execute(
                        "INSERT OR REPLACE INTO base_location(base_location_id, path) VALUES(?,?)",
                        (bl_id, bl_path),
                    )

                title_ord, title_sec = sort_order_of(tr.title)
                art_ord, art_sec = sort_order_of(tr.artist)
                al_art_ord, al_art_sec = sort_order_of(tr.album_artist)
                al_ord, al_sec = sort_order_of(tr.album)
                gen_ord, gen_sec = sort_order_of(tr.genre)
                if tr.composer:
                    comp_ord, comp_sec = sort_order_of(tr.composer)
                else:
                    comp_ord, comp_sec = 0, SECTION_SYMBOL

                art_key = group_lookup_key(tr.artist)
                item_artist_pid = existing_item_artists.get(art_key)
                if item_artist_pid is None:
                    item_artist_pid = ids.next()
                    conn.execute(
                        "INSERT INTO item_artist("
                        "item_artist_pid, item_artist, sort_item_artist, grouping_key,"
                        " representative_item_pid, sync_id"
                        ") VALUES(?,?,?,?,?,?)",
                        (
                            item_artist_pid,
                            tr.artist,
                            tr.artist,
                            grouping_key_bytes(tr.artist, transliterator),
                            item_pid,
                            0,
                        ),
                    )
                    existing_item_artists[art_key] = item_artist_pid
                    add_rev(item_artist_pid, REV_CLASS_ITEM_ARTIST)

                al_art_key = group_lookup_key(tr.album_artist)
                album_artist_pid = existing_album_artists.get(al_art_key)
                if album_artist_pid is None:
                    album_artist_pid = ids.next()
                    conn.execute(
                        "INSERT INTO album_artist("
                        "album_artist_pid, album_artist, sort_album_artist, grouping_key,"
                        " representative_item_pid, sync_id, sort_order, sort_order_section,"
                        " name_order"
                        ") VALUES(?,?,?,?,?,?,?,?,?)",
                        (
                            album_artist_pid,
                            tr.album_artist,
                            tr.album_artist,
                            grouping_key_bytes(tr.album_artist, transliterator),
                            item_pid,
                            album_artist_pid,
                            al_art_ord,
                            al_art_sec,
                            al_art_ord,
                        ),
                    )
                    existing_album_artists[al_art_key] = album_artist_pid
                    add_rev(album_artist_pid, REV_CLASS_ALBUM_ARTIST)

                al_key = (album_artist_pid, group_lookup_key(tr.album))
                album_pid = existing_albums.get(al_key)
                if album_pid is None:
                    album_pid = ids.next()
                    conn.execute(
                        "INSERT INTO album("
                        "album_pid, album, sort_album, album_artist_pid, representative_item_pid,"
                        " grouping_key, album_year, keep_local_status, sync_id"
                        ") VALUES(?,?,?,?,?,?,?,?,?)",
                        (
                            album_pid,
                            tr.album,
                            tr.album,
                            album_artist_pid,
                            item_pid,
                            grouping_key_bytes(tr.album, transliterator),
                            tr.year,
                            2,
                            album_pid,
                        ),
                    )
                    existing_albums[al_key] = album_pid
                    add_rev(album_pid, REV_CLASS_ALBUM)

                gen_key = group_lookup_key(tr.genre)
                genre_id = existing_genres.get(gen_key)
                if genre_id is None:
                    genre_id = ids.next()
                    conn.execute(
                        "INSERT INTO genre("
                        "genre_id, genre, grouping_key, representative_item_pid, sync_id"
                        ") VALUES(?,?,?,?,?)",
                        (
                            genre_id,
                            tr.genre,
                            grouping_key_bytes(tr.genre, transliterator),
                            item_pid,
                            0,
                        ),
                    )
                    existing_genres[gen_key] = genre_id
                    add_rev(genre_id, REV_CLASS_GENRE)

                composer_pid = 0
                if tr.composer:
                    comp_key = group_lookup_key(tr.composer)
                    existing_comp = existing_composers.get(comp_key)
                    if existing_comp is None:
                        composer_pid = ids.next()
                        conn.execute(
                            "INSERT INTO composer("
                            "composer_pid, composer, sort_composer, grouping_key,"
                            " representative_item_pid, sync_id"
                            ") VALUES(?,?,?,?,?,?)",
                            (
                                composer_pid,
                                tr.composer,
                                tr.composer,
                                grouping_key_bytes(tr.composer, transliterator),
                                item_pid,
                                0,
                            ),
                        )
                        existing_composers[comp_key] = composer_pid
                        add_rev(composer_pid, REV_CLASS_COMPOSER)
                    else:
                        composer_pid = existing_comp

                conn.execute(
                    "INSERT INTO item("
                    "item_pid, media_type,"
                    " title_order, title_order_section,"
                    " item_artist_pid, item_artist_order, item_artist_order_section,"
                    " album_pid, album_order, album_order_section,"
                    " album_artist_pid, album_artist_order, album_artist_order_section,"
                    " composer_pid, composer_order, composer_order_section,"
                    " genre_id, genre_order, genre_order_section,"
                    " disc_number, track_number, episode_sort_id,"
                    " base_location_id, remote_location_id,"
                    " in_my_library, date_added, date_downloaded"
                    ") VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                    (
                        item_pid,
                        MEDIA_TYPE_SONG,
                        title_ord,
                        title_sec,
                        item_artist_pid,
                        art_ord,
                        art_sec,
                        album_pid,
                        al_ord,
                        al_sec,
                        album_artist_pid,
                        al_art_ord,
                        al_art_sec,
                        composer_pid,
                        comp_ord,
                        comp_sec,
                        genre_id,
                        gen_ord,
                        gen_sec,
                        tr.disc_number,
                        tr.track_number,
                        tr.track_number,
                        bl_id,
                        0,
                        1,
                        ts,
                        ts,
                    ),
                )

                conn.execute(
                    "INSERT INTO item_extra("
                    "item_pid, title, sort_title, disc_count, track_count, total_time_ms,"
                    " year, location, location_kind_id, file_size, date_modified, media_kind"
                    ") VALUES(?,?,?,?,?,?,?,?,?,?,?,?)",
                    (
                        item_pid,
                        tr.title,
                        tr.title,
                        tr.disc_count,
                        tr.track_count,
                        tr.duration_ms,
                        tr.year,
                        tr.device_filename,
                        tr.fmt.location_kind_id,
                        tr.file_size,
                        ts,
                        MEDIA_KIND_SONG,
                    ),
                )

                conn.execute(
                    "INSERT INTO item_store("
                    "item_pid, sync_id, sync_in_my_library, playback_endpoint_type,"
                    " is_protected, store_kind"
                    ") VALUES(?,?,?,?,?,?)",
                    (item_pid, item_pid, 1, 0, 0, 0),
                )

                conn.execute(
                    "INSERT INTO item_stats(item_pid, date_accessed) VALUES(?,?)",
                    (item_pid, ts),
                )
                conn.execute("INSERT INTO item_video(item_pid) VALUES(?)", (item_pid,))
                conn.execute("INSERT INTO chapter(item_pid) VALUES(?)", (item_pid,))
                conn.execute("INSERT INTO lyrics(item_pid) VALUES(?)", (item_pid,))
                conn.execute("INSERT INTO item_kvs(item_pid) VALUES(?)", (item_pid,))

                conn.execute(
                    "INSERT INTO item_playback("
                    "item_pid, audio_format, bit_rate, codec_type, codec_subtype, data_kind,"
                    " duration, format, sample_rate"
                    ") VALUES(?,?,?,?,?,?,?,?,?)",
                    (
                        item_pid,
                        tr.fmt.audio_format,
                        tr.bit_rate_kbps,
                        0,
                        0,
                        0,
                        tr.duration_samples,
                        None,
                        float(tr.sample_rate),
                    ),
                )

                conn.execute(
                    "INSERT INTO item_search("
                    "item_pid, search_title, search_album, search_artist,"
                    " search_composer, search_album_artist"
                    ") VALUES(?,?,?,?,?,?)",
                    (item_pid, title_ord, al_ord, art_ord, comp_ord, al_art_ord),
                )

                supported_clause = ", is_supported_type = 1" if has_supported_type else ""
                cur = conn.execute(
                    "UPDATE item_state SET"
                    " database_id = ?, persistent_id = ?, contained_persistent_id = NULL,"
                    " sync_id = ?, lyrics_adam_id = NULL, exclude_from_shuffle = 0,"
                    " is_placeholder = 0, is_valid_content_type = 1, is_library_added = 1,"
                    " keep_local_enable_state = 0, keep_local_managed_status = 0,"
                    " keep_local_managed_status_reason = 0, keep_local_constraints = 0,"
                    f" has_non_purgeable_asset = 1, media_type = ?{supported_clause}"
                    " WHERE item_pid = ?",
                    (db_uuid, item_pid, item_pid, MEDIA_TYPE_SONG, item_pid),
                )
                if cur.rowcount == 0:
                    extra_col = ", is_supported_type" if has_supported_type else ""
                    extra_val = ", 1" if has_supported_type else ""
                    conn.execute(
                        "INSERT INTO item_state("
                        "item_pid, database_id, persistent_id, contained_persistent_id, sync_id,"
                        " lyrics_adam_id, exclude_from_shuffle, is_placeholder,"
                        " is_valid_content_type, is_library_added, has_explicit_content,"
                        " keep_local_enable_state, keep_local_managed_status,"
                        " keep_local_managed_status_reason, keep_local_constraints,"
                        " has_non_purgeable_asset, media_type, title, location, hls_asset_traits,"
                        f" playback_endpoint_type, is_protected, liked_state{extra_col}"
                        ") VALUES(?,?,?,NULL,?,NULL,0,0,1,1,0,0,0,0,0,1,?,?,?,0,0,0,0"
                        f"{extra_val})",
                        (
                            item_pid,
                            db_uuid,
                            item_pid,
                            item_pid,
                            MEDIA_TYPE_SONG,
                            tr.title,
                            tr.device_filename,
                        ),
                    )

                add_rev(item_pid, REV_CLASS_ITEM)

                if playlist_pid is not None:
                    playlist_pos += 1
                    conn.execute(
                        "INSERT INTO container_item("
                        "container_item_pid, container_pid, item_pid, position"
                        ") VALUES(?,?,?,?)",
                        (ids.next(), playlist_pid, item_pid, playlist_pos),
                    )

            if playlist_pid is not None:
                total_pl = conn.execute(
                    "SELECT count(*) FROM container_item WHERE container_pid = ?",
                    (playlist_pid,),
                ).fetchone()[0]
                conn.execute(
                    "INSERT OR REPLACE INTO container_item_media_type("
                    "container_pid, media_type, count"
                    ") VALUES(?,?,?)",
                    (playlist_pid, MEDIA_TYPE_SONG, total_pl),
                )
                add_rev(playlist_pid, REV_CLASS_CONTAINER)

            for k, v in (
                ("MLSyncClientSyncAnchor", str(anchor + 1)),
                ("MLSyncClientLastSyncedRevision", str(rev)),
                ("MLSyncClientGenerationID", str(int(time.time() * 1000))),
                ("createdBuiltInSmartPlaylists", "1"),
                ("autoCreatedSmartPlaylistsDeleted", "1"),
            ):
                conn.execute(
                    "INSERT OR REPLACE INTO _MLDatabaseProperties(key, value) VALUES(?,?)",
                    (k, v),
                )

        integrity = conn.execute("PRAGMA integrity_check").fetchone()[0]
        if str(integrity).lower() != "ok":
            raise RuntimeError(f"MediaLibrary integrity check failed: {integrity}")
        conn.execute("PRAGMA wal_checkpoint(TRUNCATE)").fetchall()

        return {
            "imported": len(tracks),
            "total_items": conn.execute("SELECT count(*) FROM item").fetchone()[0],
            "total_albums": conn.execute("SELECT count(*) FROM album").fetchone()[0],
        }
    finally:
        conn.close()


class AdbRunner:
    def __init__(self, serial: str, mode: str, home_dir: str):
        self.serial = serial
        self.mode = mode  # "run-as" or "su"
        self.home_dir = home_dir

    def _wrap(self, script: str) -> str:
        quoted = script.replace("'", "'\"'\"'")
        if self.mode == "su":
            return f"su -c '{quoted}'"
        return f"run-as dev.idroid.panel sh -c '{quoted}'"

    def shell(self, script: str, check: bool = True) -> subprocess.CompletedProcess:
        return subprocess.run(
            ["adb", "-s", self.serial, "shell", self._wrap(script)],
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            check=check,
        )

    def exec_out(self, script: str) -> bytes:
        return subprocess.check_output(
            ["adb", "-s", self.serial, "exec-out", self._wrap(script)]
        )

    def open_exec_in(self, script: str) -> subprocess.Popen:
        return subprocess.Popen(
            ["adb", "-s", self.serial, "exec-in", self._wrap(script)],
            stdin=subprocess.PIPE,
        )


def detect_serial(explicit: str) -> str:
    if explicit:
        return explicit
    out = subprocess.check_output(["adb", "devices", "-l"]).decode("utf-8", errors="replace")
    usb_match = ""
    any_match = ""
    for line in out.splitlines()[1:]:
        parts = line.split()
        if len(parts) >= 2 and parts[1] == "device":
            if not any_match:
                any_match = parts[0]
            if "usb:" in line and not usb_match:
                usb_match = parts[0]
    serial = usb_match or any_match
    if not serial:
        raise RuntimeError("no connected adb device found")
    return serial


def detect_adb_runner(serial: str, device_opt: str) -> AdbRunner:
    mode = ""
    files_base = ""
    if subprocess.run(
        ["adb", "-s", serial, "shell", "run-as dev.idroid.panel true"],
        stdout=subprocess.DEVNULL,
        stderr=subprocess.DEVNULL,
    ).returncode == 0:
        mode = "run-as"
        files_base = "files"
    elif subprocess.run(
        ["adb", "-s", serial, "shell", "su -c true"],
        stdout=subprocess.DEVNULL,
        stderr=subprocess.DEVNULL,
    ).returncode == 0:
        mode = "su"
        files_base = "/data/data/dev.idroid.panel/files"
    else:
        raise RuntimeError(
            f"neither debuggable run-as dev.idroid.panel nor root su is available on {serial}"
        )

    probe = AdbRunner(serial, mode, files_base)
    if device_opt == "pad":
        home_dir = f"{files_base}/pad"
    elif device_opt == "phone":
        home_dir = files_base
    else:
        res = probe.shell(f"cat {files_base}/device 2>/dev/null || true", check=False)
        model = res.stdout.decode("utf-8", errors="ignore").strip()
        if model == "iPad14,1":
            home_dir = f"{files_base}/pad"
        elif model and model != "iPhone14,7":
            raise RuntimeError(f"selected iDroid device ({model}) is not iPhone or iPad")
        else:
            home_dir = files_base

    runner = AdbRunner(serial, mode, home_dir)
    check = runner.shell(
        f"[ -f '{home_dir}/root/private/var/mobile/Media/iTunes_Control/iTunes/MediaLibrary.sqlitedb' ]",
        check=False,
    )
    if check.returncode != 0:
        raise RuntimeError(
            "MediaLibrary.sqlitedb not found in iDroid root; open Apple Music once in iOS first"
        )
    return runner


_FP_FUNC_SH = (
    "fp_file() { "
    "  f=\"$1\"; "
    "  if [ ! -f \"$f\" ]; then printf 'ABSENT\\n'; return 0; fi; "
    "  meta=$(stat -c '%d:%i:%s:%Y' \"$f\"); "
    "  if command -v sha256sum >/dev/null 2>&1; then "
    "    set -- $(sha256sum \"$f\"); h=\"sha256:$1\"; "
    "  elif command -v md5sum >/dev/null 2>&1; then "
    "    set -- $(md5sum \"$f\"); h=\"md5:$1\"; "
    "  elif command -v cksum >/dev/null 2>&1; then "
    "    set -- $(cksum \"$f\"); h=\"cksum:$1:$2\"; "
    "  else "
    "    h='none'; "
    "  fi; "
    "  printf 'PRESENT %s %s\\n' \"$meta\" \"$h\"; "
    "}; "
)


def parse_remote_fingerprint(line: str) -> Dict[str, object]:
    text = line.strip()
    if text == "ABSENT":
        return {"exists": False, "size": 0, "hash": "", "raw": "ABSENT"}
    parts = text.split()
    if len(parts) < 3 or parts[0] != "PRESENT":
        raise RuntimeError(f"unexpected remote fingerprint: {line!r}")
    meta = parts[1].split(":")
    if len(meta) != 4:
        raise RuntimeError(f"unexpected remote stat metadata: {line!r}")
    return {
        "exists": True,
        "dev": int(meta[0]),
        "ino": int(meta[1]),
        "size": int(meta[2]),
        "mtime": int(meta[3]),
        "hash": parts[2],
        "raw": text,
    }


def local_file_hashes(path: str) -> Tuple[int, str, str]:
    sha = hashlib.sha256()
    md5 = hashlib.md5()
    size = 0
    with open(path, "rb") as f:
        while True:
            chunk = f.read(65536)
            if not chunk:
                break
            size += len(chunk)
            sha.update(chunk)
            md5.update(chunk)
    return size, sha.hexdigest(), md5.hexdigest()


def verify_fingerprint_matches_local(
    fp: Dict[str, object], local_size: int, local_sha256: str, local_md5: str, label: str
) -> None:
    if not fp.get("exists"):
        raise RuntimeError(f"verification failed for {label}: file missing")
    if fp.get("size") != local_size:
        raise RuntimeError(
            f"size verification failed for {label}: "
            f"remote={fp.get('size')}, expected={local_size}"
        )
    remote_hash = str(fp.get("hash") or "")
    if remote_hash.startswith("sha256:") and remote_hash != f"sha256:{local_sha256}":
        raise RuntimeError(f"SHA-256 verification failed for {label}")
    if remote_hash.startswith("md5:") and remote_hash != f"md5:{local_md5}":
        raise RuntimeError(f"MD5 verification failed for {label}")


def build_stop_daemons_script(home_dir: str) -> str:
    """Build a POSIX shell script that quiesces ONLY the selected guest's media daemons."""
    comm_pattern = "|".join(MEDIA_DAEMON_COMMS)
    q_home = shlex.quote(home_dir)
    q_root = shlex.quote(f"{home_dir}/root")
    q_itunes = shlex.quote(f"{home_dir}/root/private/var/mobile/Media/iTunes_Control/iTunes")
    return (
        f"APP_UID=$(stat -c %u {q_home} 2>/dev/null || id -u); "
        f"TARGET_ROOT=$( (cd {q_root} 2>/dev/null && pwd -P) || printf '%s' {q_root} ); "
        f"TARGET_DB_DIR=$( (cd {q_itunes} 2>/dev/null && pwd -P) || printf '%s' {q_itunes} ); "
        "TARGET_DB=\"$TARGET_DB_DIR/MediaLibrary.sqlitedb\"; "
        "PIDS=''; "
        "for p in /proc/[0-9]*; do "
        "  [ \"$(stat -c %u \"$p\" 2>/dev/null)\" = \"$APP_UID\" ] || continue; "
        "  case \"$(readlink \"$p/exe\" 2>/dev/null)\" in "
        "    */libikernel.so|*/ikernel) ;; "
        "    *) continue ;; "
        "  esac; "
        "  proc_root=''; "
        "  if [ -r \"$p/cmdline\" ]; then "
        "    raw_root=$(tr '\\0' '\\n' < \"$p/cmdline\" 2>/dev/null | "
        "      (prev=''; while IFS= read -r tok; do "
        "         if [ \"$prev\" = '--root' ]; then printf '%s\\n' \"$tok\"; break; fi; "
        "         prev=\"$tok\"; "
        "       done)); "
        "    if [ -n \"$raw_root\" ]; then "
        "      case \"$raw_root\" in "
        "        /*) ;; "
        "        *) cwd=$(readlink \"$p/cwd\" 2>/dev/null); [ -n \"$cwd\" ] && raw_root=\"$cwd/$raw_root\" ;; "
        "      esac; "
        "      proc_root=$( (cd \"$raw_root\" 2>/dev/null && pwd -P) || printf '%s' \"$raw_root\" ); "
        "    fi; "
        "  fi; "
        "  hit=0; "
        "  if [ \"$proc_root\" = \"$TARGET_ROOT\" ]; then "
        "    cm=$(cat \"$p/comm\" 2>/dev/null); "
        f"    case \"$cm\" in {comm_pattern}) hit=1 ;; esac; "
        "  fi; "
        "  if [ \"$hit\" -eq 0 ] && [ -d \"$p/fd\" ]; then "
        "    for fd in \"$p/fd\"/*; do "
        "      [ -L \"$fd\" ] || continue; "
        "      tgt=$(readlink \"$fd\" 2>/dev/null) || continue; "
        "      tgt=${tgt% (deleted)}; "
        "      case \"$tgt\" in "
        "        */MediaLibrary.sqlitedb|*/MediaLibrary.sqlitedb-wal|*/MediaLibrary.sqlitedb-shm) "
        "          tdir=$(dirname \"$tgt\"); tbase=$(basename \"$tgt\"); "
        "          ctdir=$( (cd \"$tdir\" 2>/dev/null && pwd -P) || printf '%s' \"$tdir\" ); "
        "          ctgt=\"$ctdir/$tbase\"; "
        "          if [ \"$ctgt\" = \"$TARGET_DB\" ] || [ \"$ctgt\" = \"$TARGET_DB-wal\" ] || [ \"$ctgt\" = \"$TARGET_DB-shm\" ]; then "
        "            hit=1; break; "
        "          fi ;; "
        "      esac; "
        "    done; "
        "  fi; "
        "  if [ \"$hit\" -eq 1 ]; then "
        "    pid=$(basename \"$p\"); "
        "    kill -9 \"$pid\" 2>/dev/null || true; "
        "    PIDS=\"$PIDS $pid\"; "
        "  fi; "
        "done; "
        "if [ -n \"$PIDS\" ]; then "
        "  i=0; "
        "  while [ \"$i\" -lt 25 ]; do "
        "    alive=0; "
        "    for pid in $PIDS; do [ -d \"/proc/$pid\" ] && alive=1; done; "
        "    [ \"$alive\" -eq 0 ] && break; "
        "    sleep 0.1 2>/dev/null || sleep 1; "
        "    i=$((i + 1)); "
        "  done; "
        "fi"
    )


def stop_remote_media_daemons(runner: AdbRunner) -> None:
    runner.shell(build_stop_daemons_script(runner.home_dir), check=False)


def remote_db_snapshot(runner: AdbRunner, itunes_dir: str) -> Tuple[str, str]:
    q_db = shlex.quote(f"{itunes_dir}/MediaLibrary.sqlitedb")
    q_wal = shlex.quote(f"{itunes_dir}/MediaLibrary.sqlitedb-wal")
    out = runner.shell(
        f"set -e; {_FP_FUNC_SH} fp_file {q_db}; fp_file {q_wal}"
    ).stdout.decode("utf-8", errors="replace")
    lines = [ln.strip() for ln in out.splitlines() if ln.strip()]
    if len(lines) != 2:
        raise RuntimeError(f"unexpected remote DB snapshot output: {out!r}")
    return lines[0], lines[1]


def pull_verified_remote_file(
    runner: AdbRunner, remote_path: str, local_path: str, expected_fp: Dict[str, object], label: str
) -> None:
    data = runner.exec_out(f"cat {shlex.quote(remote_path)}")
    with open(local_path, "wb") as f:
        f.write(data)
    size, sha256_hex, md5_hex = local_file_hashes(local_path)
    verify_fingerprint_matches_local(expected_fp, size, sha256_hex, md5_hex, label)


def push_and_verify_remote_file(
    runner: AdbRunner, local_path: str, remote_tmp_path: str, mode: int = 0o600
) -> Tuple[int, str, str]:
    """Stream a local file to a temporary remote path and verify exact size + hash before use."""
    local_size, local_sha256, local_md5 = local_file_hashes(local_path)
    q_remote = shlex.quote(remote_tmp_path)
    p_push = runner.open_exec_in(f"cat > {q_remote}")
    assert p_push.stdin is not None
    try:
        with open(local_path, "rb") as f:
            shutil.copyfileobj(f, p_push.stdin)
    finally:
        p_push.stdin.close()
    rc = p_push.wait()
    if rc != 0:
        runner.shell(f"rm -f {q_remote}", check=False)
        raise RuntimeError(f"failed to push {os.path.basename(local_path)} (exit {rc})")

    fp_out = runner.shell(
        f"set -e; {_FP_FUNC_SH} fp_file {q_remote}"
    ).stdout.decode("utf-8", errors="replace").strip()
    fp = parse_remote_fingerprint(fp_out)
    try:
        verify_fingerprint_matches_local(
            fp, local_size, local_sha256, local_md5, os.path.basename(remote_tmp_path)
        )
    except Exception:
        runner.shell(f"rm -f {q_remote}", check=False)
        raise

    chown_cmd = (
        f"OWNER=$(stat -c %u:%g {shlex.quote(runner.home_dir)}) && chown \"$OWNER\" {q_remote}"
        if runner.mode == "su"
        else "true"
    )
    runner.shell(f"set -e; chmod {mode:o} {q_remote}; {chown_cmd}")
    return local_size, local_sha256, local_md5


def _cli_lock_prefix() -> str:
    host = socket.gethostname().replace(":", "_")
    return f"cli:{host}:{os.getpid()}"


def acquire_remote_lock(runner: AdbRunner, itunes_dir: str, run_token: str) -> None:
    lock_dir = f"{itunes_dir}/{LOCK_DIR_NAME}"
    q_lock = shlex.quote(lock_dir)
    q_owner = shlex.quote(f"{lock_dir}/owner")
    q_owner_tmp = shlex.quote(f"{lock_dir}/owner.tmp.{run_token}")
    q_home = shlex.quote(runner.home_dir)
    q_prefix = shlex.quote(_cli_lock_prefix())
    q_token = shlex.quote(run_token)
    chown_cmd = (
        f"OWNER=$(stat -c %u:%g {q_home}) && chown -R \"$OWNER\" {q_lock}"
        if runner.mode == "su"
        else "true"
    )
    # Use the device clock (date +%s) for both stale checks and lease timestamps so
    # host/device clock skew can never expire an active lock prematurely.
    script = (
        f"APP_UID=$(stat -c %u {q_home} 2>/dev/null || id -u); "
        "now=$(date +%s 2>/dev/null || echo 0); "
        f"if ! mkdir {q_lock} 2>/dev/null; then "
        "  stale=0; "
        f"  cur=$(cat {q_owner} 2>/dev/null || true); "
        "  if [ -z \"$cur\" ]; then "
        f"    mt=$(stat -c %Y {q_lock} 2>/dev/null || echo 0); "
        "    [ \"$now\" -gt 0 ] && [ $((now - mt)) -gt 5 ] && stale=1; "
        "  else "
        "    case \"$cur\" in "
        "      android:*) "
        "        old_pid=$(printf '%s' \"$cur\" | cut -d: -f2); "
        "        if [ -n \"$old_pid\" ] && [ ! -d \"/proc/$old_pid\" ]; then stale=1; "
        "        elif [ -n \"$old_pid\" ] && [ \"$(stat -c %u \"/proc/$old_pid\" 2>/dev/null)\" != \"$APP_UID\" ]; then stale=1; fi ;; "
        "      cli:*) "
        "        old_ts=$(printf '%s' \"$cur\" | cut -d: -f4); "
        f"        mt=$(stat -c %Y {q_owner} 2>/dev/null || echo 0); "
        "        lease=${old_ts:-0}; [ \"$mt\" -gt \"$lease\" ] && lease=$mt; "
        f"        if [ \"$lease\" -gt 0 ] && [ \"$now\" -gt 0 ] && [ $((now - lease)) -gt {CLI_LOCK_STALE_SECONDS} ]; then stale=1; fi ;; "
        "    esac; "
        "  fi; "
        "  if [ \"$stale\" -eq 1 ]; then "
        f"    rm -rf {q_lock} && mkdir {q_lock} || exit 1; "
        "  else "
        "    exit 1; "
        "  fi; "
        "fi; "
        f"printf '%s:%s:%s\\n' {q_prefix} \"$now\" {q_token} > {q_owner_tmp} && "
        f"mv {q_owner_tmp} {q_owner} && {chown_cmd}"
    )
    res = runner.shell(script, check=False)
    if res.returncode != 0:
        raise RuntimeError(
            "another music import is already in progress for this library; "
            f"wait for it to finish (lock: {lock_dir})"
        )


def refresh_remote_lock(
    runner: AdbRunner,
    itunes_dir: str,
    run_token: str,
    lease_lock: Optional[threading.Lock] = None,
) -> bool:
    """Refresh the device-clock lease timestamp if and only if we still own the lock."""
    lock_dir = f"{itunes_dir}/{LOCK_DIR_NAME}"
    q_owner = shlex.quote(f"{lock_dir}/owner")
    q_home = shlex.quote(runner.home_dir)
    q_prefix = shlex.quote(_cli_lock_prefix())
    q_token = shlex.quote(run_token)
    chown_cmd = (
        f"OWNER=$(stat -c %u:%g {q_home}) && chown \"$OWNER\" {q_owner}"
        if runner.mode == "su"
        else "true"
    )

    def _do_refresh() -> bool:
        nonce = uuid.uuid4().hex[:8]
        q_owner_tmp = shlex.quote(f"{lock_dir}/owner.tmp.{run_token}.{nonce}")
        script = (
            f"cur=$(cat {q_owner} 2>/dev/null || true); "
            f"case \"$cur\" in *:{run_token}) ;; *) exit 1 ;; esac; "
            "now=$(date +%s 2>/dev/null || echo 0); "
            f"printf '%s:%s:%s\\n' {q_prefix} \"$now\" {q_token} > {q_owner_tmp} && "
            f"mv {q_owner_tmp} {q_owner} && {chown_cmd}"
        )
        return runner.shell(script, check=False).returncode == 0

    if lease_lock is not None:
        with lease_lock:
            return _do_refresh()
    return _do_refresh()


def release_remote_lock(runner: AdbRunner, itunes_dir: str, run_token: str) -> None:
    lock_dir = f"{itunes_dir}/{LOCK_DIR_NAME}"
    q_lock = shlex.quote(lock_dir)
    q_owner = shlex.quote(f"{lock_dir}/owner")
    runner.shell(
        f"cur=$(cat {q_owner} 2>/dev/null || true); "
        f"case \"$cur\" in *:{run_token}) rm -rf {q_lock} ;; esac",
        check=False,
    )


class _LockLeaseHeartbeat:
    """Periodically refreshes the device-clock CLI lock lease during long transfers."""

    def __init__(
        self,
        runner: AdbRunner,
        itunes_dir: str,
        run_token: str,
        lease_lock: threading.Lock,
        interval_seconds: float = LOCK_LEASE_REFRESH_SECONDS,
    ):
        self._runner = runner
        self._itunes_dir = itunes_dir
        self._run_token = run_token
        self._lease_lock = lease_lock
        self._interval = interval_seconds
        self._stop = threading.Event()
        self._thread = threading.Thread(target=self._run, name="idroid-lock-lease", daemon=True)

    def start(self) -> None:
        self._thread.start()

    def stop(self) -> None:
        self._stop.set()
        self._thread.join(timeout=5.0)

    def _run(self) -> None:
        while not self._stop.wait(self._interval):
            try:
                if not refresh_remote_lock(
                    self._runner, self._itunes_dir, self._run_token, self._lease_lock
                ):
                    return
            except Exception:
                # Transient transport hiccup; ownership is re-verified before DB commit.
                pass


def sync_database_with_runner(
    runner: AdbRunner,
    itunes_dir: str,
    tracks: Sequence[TrackRecord],
    playlist_name: Optional[str],
    run_token: str,
    commit_state: Dict[str, str],
    lease_lock: Optional[threading.Lock] = None,
) -> Dict[str, int]:
    """Snapshot, update, verify, and atomically commit MediaLibrary.sqlitedb with retry on concurrent edits."""
    live_db_remote = f"{itunes_dir}/MediaLibrary.sqlitedb"
    live_wal_remote = f"{itunes_dir}/MediaLibrary.sqlitedb-wal"
    live_shm_remote = f"{itunes_dir}/MediaLibrary.sqlitedb-shm"
    backup_remote = f"{itunes_dir}/MediaLibrary.sqlitedb.idroid-orig"
    lock_owner_remote = f"{itunes_dir}/{LOCK_DIR_NAME}/owner"

    for attempt in range(1, MAX_DB_COMMIT_ATTEMPTS + 1):
        if not refresh_remote_lock(runner, itunes_dir, run_token, lease_lock):
            raise RuntimeError("lost library import lock before database snapshot")
        staged_remote = f"{itunes_dir}/MediaLibrary.sqlitedb.import.{run_token}.{attempt}"
        backup_tmp_remote = f"{backup_remote}.tmp.{run_token}.{attempt}"
        try:
            with tempfile.TemporaryDirectory(prefix="idroid-music-") as tmp:
                local_db = os.path.join(tmp, "MediaLibrary.sqlitedb")
                local_wal = local_db + "-wal"

                stop_remote_media_daemons(runner)
                before_db_line, before_wal_line = remote_db_snapshot(runner, itunes_dir)
                before_db_fp = parse_remote_fingerprint(before_db_line)
                before_wal_fp = parse_remote_fingerprint(before_wal_line)

                pull_verified_remote_file(
                    runner, live_db_remote, local_db, before_db_fp, "MediaLibrary.sqlitedb"
                )
                if before_wal_fp["exists"] and int(before_wal_fp["size"]) > 0:
                    pull_verified_remote_file(
                        runner,
                        live_wal_remote,
                        local_wal,
                        before_wal_fp,
                        "MediaLibrary.sqlitedb-wal",
                    )

                after_db_line, after_wal_line = remote_db_snapshot(runner, itunes_dir)
                if (after_db_line, after_wal_line) != (before_db_line, before_wal_line):
                    print(
                        f"Live database changed during snapshot (attempt {attempt}/{MAX_DB_COMMIT_ATTEMPTS}), retrying..."
                    )
                    continue

                # Save a verified, checkpointed one-time backup through a temp filename.
                has_backup = (
                    runner.shell(f"[ -f {shlex.quote(backup_remote)} ]", check=False).returncode
                    == 0
                )
                if not has_backup:
                    backup_local = os.path.join(tmp, "backup.sqlitedb")
                    shutil.copyfile(local_db, backup_local)
                    if os.path.isfile(local_wal):
                        shutil.copyfile(local_wal, backup_local + "-wal")
                    bconn = sqlite3.connect(backup_local)
                    try:
                        bconn.execute("PRAGMA wal_checkpoint(TRUNCATE)").fetchall()
                        chk = bconn.execute("PRAGMA integrity_check").fetchone()[0]
                        if str(chk).lower() != "ok":
                            raise RuntimeError(f"backup integrity check failed: {chk}")
                    finally:
                        bconn.close()
                    push_and_verify_remote_file(runner, backup_local, backup_tmp_remote, mode=0o600)
                    runner.shell(
                        f"if [ -e {shlex.quote(backup_remote)} ]; then "
                        f"  rm -f {shlex.quote(backup_tmp_remote)}; "
                        f"else "
                        f"  mv {shlex.quote(backup_tmp_remote)} {shlex.quote(backup_remote)}; "
                        f"fi"
                    )

                summary = import_tracks_into_db(
                    local_db, tracks, playlist_name=playlist_name
                )

                new_size, new_sha256, new_md5 = push_and_verify_remote_file(
                    runner, local_db, staged_remote, mode=0o600
                )

                stop_remote_media_daemons(runner)
                chown_post = (
                    f"OWNER=$(stat -c %u:%g {shlex.quote(runner.home_dir)}) && "
                    f"chown \"$OWNER\" {shlex.quote(live_db_remote)} "
                    f"{shlex.quote(backup_remote)} 2>/dev/null || true"
                    if runner.mode == "su"
                    else "true"
                )
                commit_script = (
                    f"set -e; {_FP_FUNC_SH}"
                    f"cur_owner=$(cat {shlex.quote(lock_owner_remote)} 2>/dev/null || true); "
                    f"case \"$cur_owner\" in *:{run_token}) ;; *) "
                    f"  rm -f {shlex.quote(staged_remote)} || true; exit {RC_LOCK_LOST} ;; esac; "
                    f"cur_db=$(fp_file {shlex.quote(live_db_remote)}); "
                    f"cur_wal=$(fp_file {shlex.quote(live_wal_remote)}); "
                    f"if [ \"$cur_db\" != {shlex.quote(before_db_line)} ] || "
                    f"[ \"$cur_wal\" != {shlex.quote(before_wal_line)} ]; then "
                    f"  rm -f {shlex.quote(staged_remote)} || true; "
                    f"  exit {RC_CONCURRENT_MODIFICATION}; "
                    "fi; "
                    f"mv {shlex.quote(staged_remote)} {shlex.quote(live_db_remote)}; "
                    f"printf '{MOVE_MARKER}\\n'; "
                    f"rm -f {shlex.quote(live_wal_remote)} {shlex.quote(live_shm_remote)}; "
                    f"printf '{COMMIT_MARKER}\\n'; "
                    f"chmod 600 {shlex.quote(live_db_remote)} || true; "
                    f"{chown_post}"
                )

                commit_state["state"] = "uncertain"
                try:
                    res = runner.shell(commit_script, check=False)
                except Exception as exc:
                    # Transport failed during replacement: verify BOTH DB replacement AND WAL cleanup
                    # before reporting success.
                    if _confirm_remote_db_state(
                        runner,
                        itunes_dir,
                        staged_remote,
                        before_db_line,
                        before_wal_line,
                        new_size,
                        new_sha256,
                        new_md5,
                        commit_state,
                    ):
                        return summary
                    raise RuntimeError(f"database commit interrupted: {exc}") from exc

                stdout_text = res.stdout.decode("utf-8", errors="replace")
                if COMMIT_MARKER in stdout_text:
                    commit_state["state"] = "committed"
                    return summary
                if MOVE_MARKER in stdout_text:
                    commit_state["state"] = "committed"
                if res.returncode == RC_LOCK_LOST and MOVE_MARKER not in stdout_text:
                    commit_state["state"] = "not_started"
                    raise RuntimeError("lost library import lock before database commit")
                if res.returncode == RC_CONCURRENT_MODIFICATION and MOVE_MARKER not in stdout_text:
                    commit_state["state"] = "not_started"
                    print(
                        f"Live database changed during update (attempt {attempt}/{MAX_DB_COMMIT_ATTEMPTS}), retrying..."
                    )
                    continue

                if _confirm_remote_db_state(
                    runner,
                    itunes_dir,
                    staged_remote,
                    before_db_line,
                    before_wal_line,
                    new_size,
                    new_sha256,
                    new_md5,
                    commit_state,
                ):
                    return summary
                stderr_text = res.stderr.decode("utf-8", errors="replace").strip()
                raise RuntimeError(
                    f"failed to replace MediaLibrary.sqlitedb (exit {res.returncode}"
                    + (f": {stderr_text}" if stderr_text else "")
                    + ")"
                )
        finally:
            if commit_state["state"] == "not_started":
                try:
                    runner.shell(
                        f"rm -f {shlex.quote(staged_remote)} {shlex.quote(backup_tmp_remote)}",
                        check=False,
                    )
                except Exception:
                    pass

    commit_state["state"] = "not_started"
    raise RuntimeError(
        "Apple Music library kept changing during import; close Apple Music and retry"
    )


def _confirm_remote_db_state(
    runner: AdbRunner,
    itunes_dir: str,
    staged_remote: str,
    before_db_line: str,
    before_wal_line: str,
    new_size: int,
    new_sha256: str,
    new_md5: str,
    commit_state: Dict[str, str],
) -> bool:
    """Inspect device state after an ambiguous commit; returns True only when DB AND WAL are clean."""
    live_db_remote = f"{itunes_dir}/MediaLibrary.sqlitedb"
    live_wal_remote = f"{itunes_dir}/MediaLibrary.sqlitedb-wal"
    live_shm_remote = f"{itunes_dir}/MediaLibrary.sqlitedb-shm"
    try:
        cur_db_line, cur_wal_line = remote_db_snapshot(runner, itunes_dir)
        cur_db_fp = parse_remote_fingerprint(cur_db_line)
        cur_wal_fp = parse_remote_fingerprint(cur_wal_line)
        db_replaced = False
        try:
            verify_fingerprint_matches_local(
                cur_db_fp, new_size, new_sha256, new_md5, "MediaLibrary.sqlitedb"
            )
            db_replaced = True
        except Exception:
            db_replaced = False

        if db_replaced:
            # Replacement succeeded: uploaded audio must be retained regardless of WAL cleanup.
            commit_state["state"] = "committed"
            if not cur_wal_fp["exists"] or int(cur_wal_fp["size"]) == 0:
                return True
            # If the exact pre-replacement WAL was left behind because transport dropped between
            # mv and rm -f, quiesce the guest and remove it only if DB & WAL are still unchanged.
            if before_wal_line != "ABSENT" and cur_wal_line == before_wal_line:
                stop_remote_media_daemons(runner)
                cleanup_res = runner.shell(
                    f"set -e; {_FP_FUNC_SH}"
                    f"d=$(fp_file {shlex.quote(live_db_remote)}); "
                    f"w=$(fp_file {shlex.quote(live_wal_remote)}); "
                    f"if [ \"$d\" = {shlex.quote(cur_db_line)} ] && "
                    f"[ \"$w\" = {shlex.quote(before_wal_line)} ]; then "
                    f"  rm -f {shlex.quote(live_wal_remote)} {shlex.quote(live_shm_remote)}; "
                    f"  printf '{WAL_CLEANED_MARKER}\\n'; "
                    "fi",
                    check=False,
                )
                return WAL_CLEANED_MARKER in cleanup_res.stdout.decode("utf-8", errors="replace")
            return False

        staged_exists = (
            runner.shell(f"[ -f {shlex.quote(staged_remote)} ]", check=False).returncode == 0
        )
        if cur_db_line == before_db_line and staged_exists:
            commit_state["state"] = "not_started"
    except Exception:
        # Leave commit_state as "uncertain" so caller will not delete potentially referenced audio.
        pass
    return False


def import_with_runner(
    runner: AdbRunner,
    valid_probes: Sequence[dict],
    playlist_name: Optional[str] = None,
    lease_refresh_seconds: float = LOCK_LEASE_REFRESH_SECONDS,
) -> Dict[str, int]:
    """Stream probed tracks to device and atomically commit them to MediaLibrary.sqlitedb."""
    music_dir = f"{runner.home_dir}/root/private/var/mobile/Media/iTunes_Control/Music"
    itunes_dir = f"{runner.home_dir}/root/private/var/mobile/Media/iTunes_Control/iTunes"
    run_token = uuid.uuid4().hex[:12]

    acquire_remote_lock(runner, itunes_dir, run_token)
    lease_lock = threading.Lock()
    heartbeat = _LockLeaseHeartbeat(runner, itunes_dir, run_token, lease_lock, lease_refresh_seconds)
    heartbeat.start()
    commit_state = {"state": "not_started"}
    uploaded_relpaths: List[str] = []

    def rollback_uploaded() -> None:
        for i in range(0, len(uploaded_relpaths), 50):
            chunk = uploaded_relpaths[i : i + 50]
            quoted_list = " ".join(shlex.quote(f"{music_dir}/{rp}") for rp in chunk)
            runner.shell(f"rm -f {quoted_list}", check=False)

    try:
        runner.shell(f"mkdir -p {shlex.quote(music_dir)} && chmod 755 {shlex.quote(music_dir)}")
        existing_out = runner.shell(
            f"cd {shlex.quote(music_dir)} && find . -maxdepth 2 -type f 2>/dev/null || true",
            check=False,
        ).stdout.decode("utf-8", errors="ignore")
        existing_per_folder: Dict[int, Set[str]] = {}
        for line in existing_out.splitlines():
            rel = line.strip().lstrip("./")
            parts = rel.split("/")
            if len(parts) == 2 and parts[0].startswith("F") and parts[0][1:].isdigit():
                existing_per_folder.setdefault(int(parts[0][1:]), set()).add(parts[1])

        rng = random.SystemRandom()
        folder_cursor = rng.randrange(MUSIC_FOLDER_COUNT)
        tracks: List[TrackRecord] = []
        for p in valid_probes:
            fidx = folder_cursor % MUSIC_FOLDER_COUNT
            folder_cursor += 1
            existing_set = existing_per_folder.setdefault(fidx, set())
            dev_name = generate_device_filename(p["fmt"].extension, existing_set, rng)
            tracks.append(
                TrackRecord(
                    src_path=p["src_path"],
                    fmt=p["fmt"],
                    folder_index=fidx,
                    device_filename=dev_name,
                    file_size=p["file_size"],
                    title=p["title"],
                    artist=p["artist"],
                    album=p["album"],
                    album_artist=p["album_artist"],
                    composer=p["composer"],
                    genre=p["genre"],
                    year=p["year"],
                    track_number=p["track_number"],
                    track_count=p["track_count"],
                    disc_number=p["disc_number"],
                    disc_count=p["disc_count"],
                    duration_ms=p["duration_ms"],
                    duration_samples=p["duration_samples"],
                    sample_rate=p["sample_rate"],
                    bit_rate_kbps=p["bit_rate_kbps"],
                )
            )

        uploaded_relpaths = [
            f"{music_folder_name(t.folder_index)}/{t.device_filename}" for t in tracks
        ]
        total_bytes = sum(t.file_size for t in tracks)

        print(f"Streaming {len(tracks)} track(s) to {runner.serial}...")
        t0 = time.time()
        proc = runner.open_exec_in(f"tar -xf - -C {shlex.quote(music_dir)}")
        assert proc.stdin is not None
        with tarfile.open(fileobj=proc.stdin, mode="w|") as tar:
            created_dirs: Set[str] = set()
            for tr in tracks:
                folder = music_folder_name(tr.folder_index)
                if folder not in created_dirs:
                    di = tarfile.TarInfo(name=folder)
                    di.type = tarfile.DIRTYPE
                    di.mode = 0o755
                    di.mtime = int(time.time())
                    tar.addfile(di)
                    created_dirs.add(folder)
                st = os.stat(tr.src_path)
                ti = tarfile.TarInfo(name=f"{folder}/{tr.device_filename}")
                ti.size = st.st_size
                ti.mode = 0o644
                ti.mtime = int(st.st_mtime)
                with open(tr.src_path, "rb") as f:
                    tar.addfile(ti, f)
        proc.stdin.close()
        if proc.wait() != 0:
            raise RuntimeError("failed to stream audio tar archive to device")
        dt = max(0.01, time.time() - t0)
        print(f"Transferred {total_bytes / (1024 * 1024):.1f} MiB in {dt:.1f}s")

        if not refresh_remote_lock(runner, itunes_dir, run_token, lease_lock):
            raise RuntimeError("lost library import lock during audio transfer")

        if runner.mode == "su":
            runner.shell(
                f"OWNER=$(stat -c %u:%g {shlex.quote(runner.home_dir)}) && "
                f"chown -R \"$OWNER\" {shlex.quote(music_dir)}"
            )

        # Verify every uploaded file's exact byte size on device (in chunks to stay below ARG_MAX).
        remote_sizes: Dict[str, int] = {}
        for i in range(0, len(uploaded_relpaths), 50):
            chunk = uploaded_relpaths[i : i + 50]
            quoted_rels = " ".join(shlex.quote(rp) for rp in chunk)
            stat_out = runner.shell(
                f"cd {shlex.quote(music_dir)} && stat -c '%n %s' {quoted_rels}"
            ).stdout.decode("utf-8", errors="replace")
            for line in stat_out.splitlines():
                parts = line.strip().split()
                if len(parts) == 2:
                    remote_sizes[parts[0]] = int(parts[1])
        for tr, rp in zip(tracks, uploaded_relpaths):
            if remote_sizes.get(rp) != tr.file_size:
                raise RuntimeError(
                    f"size verification failed for {rp}: "
                    f"remote={remote_sizes.get(rp)}, expected={tr.file_size}"
                )

        return sync_database_with_runner(
            runner, itunes_dir, tracks, playlist_name, run_token, commit_state, lease_lock
        )
    except Exception:
        if commit_state["state"] == "not_started":
            rollback_uploaded()
        elif commit_state["state"] == "uncertain":
            sys.stderr.write(
                "warning: database commit outcome could not be confirmed; "
                "uploaded audio files were retained to avoid dangling library entries\n"
            )
        raise
    finally:
        heartbeat.stop()
        try:
            release_remote_lock(runner, itunes_dir, run_token)
        except Exception:
            if commit_state["state"] != "committed":
                raise


def main(argv: Optional[Sequence[str]] = None) -> int:
    parser = argparse.ArgumentParser(
        description="Import local audio files into iDroid's iOS Apple Music library."
    )
    parser.add_argument("-s", "--serial", default=os.environ.get("ANDROID_SERIAL", ""),
                        help="Target adb device serial (default: auto-detect USB device)")
    parser.add_argument("--device", choices=("auto", "phone", "pad"), default="auto",
                        help="Target iDroid iOS device root (default: auto)")
    parser.add_argument("--playlist", default="",
                        help="Optional Apple Music playlist name to create or append tracks to")
    parser.add_argument("--dry-run", action="store_true",
                        help="Probe and validate inputs without modifying the device")
    parser.add_argument("inputs", nargs="+", help="Audio files or directories to import")
    args = parser.parse_args(argv)

    ffprobe_bin = find_ffprobe()
    paths = collect_input_files(args.inputs)
    if not paths:
        sys.stderr.write("error: no supported audio files found\n")
        return 1

    print(f"Probing {len(paths)} file(s)...")
    with concurrent.futures.ThreadPoolExecutor(max_workers=min(8, max(1, len(paths)))) as ex:
        probed = list(ex.map(lambda p: probe_audio_file(p, ffprobe_bin), paths))

    valid_probes = [p for p in probed if p is not None]
    skipped = len(paths) - len(valid_probes)
    if not valid_probes:
        sys.stderr.write("error: none of the selected files are supported playable audio\n")
        return 1

    total_bytes = sum(p["file_size"] for p in valid_probes)
    print(
        f"Ready: {len(valid_probes)} supported track(s) "
        f"({total_bytes / (1024 * 1024):.1f} MiB), {skipped} skipped"
    )
    if args.dry_run:
        for p in valid_probes[:20]:
            print(
                f"  [{p['fmt'].name.upper()}] {p['artist']} - {p['title']} "
                f"({p['album']}, {p['sample_rate']}Hz, {p['bit_rate_kbps']}kbps)"
            )
        if len(valid_probes) > 20:
            print(f"  ... and {len(valid_probes) - 20} more")
        return 0

    serial = detect_serial(args.serial)
    runner = detect_adb_runner(serial, args.device)
    summary = import_with_runner(runner, valid_probes, playlist_name=args.playlist or None)

    print(
        f"Done! Imported {summary['imported']} track(s) "
        f"(library now has {summary['total_items']} track(s), {summary['total_albums']} album(s))."
    )
    print("Open Apple Music in iDroid to play them immediately.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
