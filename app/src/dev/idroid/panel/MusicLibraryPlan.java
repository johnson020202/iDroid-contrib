// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.function.UnaryOperator;

/**
 * Pure-Java planning and metadata helpers for importing local audio files into iOS's
 * {@code MediaLibrary.sqlitedb} ({@code /var/mobile/Media/iTunes_Control/}).
 *
 * <p>Kept free of Android framework imports so it runs directly on a host JVM in unit tests.
 * Constants document the iOS MediaLibrary SQLite interface values required by Apple Music on
 * iOS 26/27 (schema user_version >= 2350000).
 */
final class MusicLibraryPlan {
    /** {@code item.media_type} flag for music tracks ({@code 1 << 3}). */
    static final int MEDIA_TYPE_SONG = 8;
    /** {@code item_extra.media_kind} value for songs. */
    static final int MEDIA_KIND_SONG = 1;
    /** Lowest {@code MediaLibrary.sqlitedb} {@code PRAGMA user_version} supported (iOS 26+). */
    static final int MIN_USER_VERSION = 2_350_000;
    /**
     * {@code item.base_location_id} values below 250 are treated as purgeable cache locations
     * ({@code has_non_purgeable_asset = 0}); permanent synced tracks use IDs >= 250.
     */
    static final long MIN_NON_PURGEABLE_BASE_LOCATION_ID = 250L;
    /** Base ID for {@code iTunes_Control/Music/F00}..{@code F49} ({@code 0x0F00} = 3840). */
    static final long BASE_LOCATION_MUSIC_START = 3840L;
    /** Standard number of {@code F00}..{@code F49} subfolders under {@code iTunes_Control/Music}. */
    static final int MUSIC_FOLDER_COUNT = 50;
    /** Seconds between Unix epoch (1970-01-01) and Apple Core Foundation epoch (2001-01-01). */
    static final long APPLE_EPOCH_OFFSET_SECONDS = 978_307_200L;
    /** Minimum SQLite version required for {@code ON CONFLICT ... DO UPDATE} triggers (3.24.0). */
    static final int MIN_SQLITE_MAJOR = 3;
    static final int MIN_SQLITE_MINOR = 24;

    /** {@code entity_revision.class} codes used by MusicLibrary. */
    static final int REV_CLASS_ITEM = 0;
    static final int REV_CLASS_CONTAINER = 1;
    static final int REV_CLASS_ITEM_ARTIST = 2;
    static final int REV_CLASS_GENRE = 3;
    static final int REV_CLASS_ALBUM = 4;
    static final int REV_CLASS_COMPOSER = 5;
    static final int REV_CLASS_ALBUM_ARTIST = 7;

    /** Starting floor for freshly allocated persistent / sync IDs, well above built-in IDs. */
    static final long INITIAL_ALLOC_ID = 100_000_000L;
    /** Wide spacing step between newly assigned {@code sort_map.name_order} values (matching iOS). */
    static final long SORT_ORDER_STEP = 1L << 32;

    /** Tables required before attempting an incremental MediaLibrary update. */
    static final List<String> REQUIRED_TABLES = Collections.unmodifiableList(Arrays.asList(
            "item", "item_extra", "item_store", "item_stats", "item_state",
            "item_playback", "item_video", "chapter", "lyrics", "item_kvs",
            "item_search", "album", "album_artist", "item_artist", "composer",
            "genre", "base_location", "sort_map", "container", "container_item",
            "container_item_media_type", "db_info", "entity_revision",
            "_MLDatabaseProperties"));

    /** Guest daemon process names that hold MediaLibrary or playback state open. */
    static final Set<String> MEDIA_DAEMON_COMMS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "Music", "medialibraryd", "atc", "itunescloudd",
            "bookdatastored", "Books", "mediaplaybackd", "mediaparserd", "mediaremoted")));

    private static final int SECTION_SYMBOL = 27;

    private MusicLibraryPlan() { }

    /**
     * Audio container/codec formats natively playable by iOS Apple Music from local storage,
     * paired with their {@code item_playback.audio_format} and {@code item_extra.location_kind_id}.
     */
    enum Format {
        ALAC("m4a", 601, 26),
        AAC("m4a", 502, 12),
        MP3("mp3", 301, 42),
        WAV("wav", 701, 45),
        AIFF("aif", 701, 44),
        FLAC("flac", 602, 0);

        final String extension;
        final int audioFormat;
        final int locationKindId;

        Format(String extension, int audioFormat, int locationKindId) {
            this.extension = extension;
            this.audioFormat = audioFormat;
            this.locationKindId = locationKindId;
        }

        /**
         * Resolves a supported Apple Music format from extractor codec MIME, container MIME, and
         * file name. Returns {@code null} for DRM-protected or unsupported formats.
         */
        static Format detect(String fileName, String extractorMime, String containerMime) {
            String ext = lowerExtension(fileName);
            String codec = lower(extractorMime);
            String container = lower(containerMime);

            // FairPlay-protected files cannot be imported as unprotected local tracks.
            if ("m4p".equals(ext) || "aa".equals(ext) || "aax".equals(ext)
                    || codec.contains("drms") || codec.contains("drm")
                    || container.contains("m4p")) {
                return null;
            }
            // Reject known unsupported audio codecs even if wrapped in a generic container.
            if (codec.contains("opus") || codec.contains("vorbis") || codec.contains("wma")
                    || codec.contains("ac3") || codec.contains("eac3")) {
                return null;
            }

            if (codec.contains("alac")) return ALAC;
            if (codec.contains("flac")) return FLAC;
            if (codec.contains("mp4a") || codec.contains("aac")) {
                // Raw ADTS .aac streams are rejected by iOS Music; only MP4/M4A containers work.
                if ("aac".equals(ext) && !container.contains("mp4") && !container.contains("m4a")) {
                    return null;
                }
                return AAC;
            }
            if (codec.equals("audio/mpeg") || codec.contains("mp3")) return MP3;
            if (codec.contains("raw") || codec.contains("pcm")) {
                if ("aif".equals(ext) || "aiff".equals(ext) || container.contains("aiff")) return AIFF;
                return WAV;
            }

            // Fallback to file extension / container MIME when extractor codec info is absent.
            if ("mp3".equals(ext) || "audio/mpeg".equals(container)) return MP3;
            if ("flac".equals(ext) || "audio/flac".equals(container) || "audio/x-flac".equals(container)) {
                return FLAC;
            }
            if ("wav".equals(ext) || "audio/wav".equals(container) || "audio/x-wav".equals(container)) {
                return WAV;
            }
            if ("aif".equals(ext) || "aiff".equals(ext) || "audio/aiff".equals(container)
                    || "audio/x-aiff".equals(container)) {
                return AIFF;
            }
            if ("m4a".equals(ext) || "mp4".equals(ext) || "audio/mp4".equals(container)
                    || "audio/x-m4a".equals(container) || "audio/m4a".equals(container)) {
                return AAC;
            }
            return null;
        }
    }

    /** Normalized metadata for one track being imported. */
    static final class TrackInfo {
        final Format format;
        final String folderName;
        final int folderIndex;
        final String deviceFileName;
        final long fileSize;
        final String title;
        final String artist;
        final String album;
        final String albumArtist;
        final String composer;
        final String genre;
        final int year;
        final int trackNumber;
        final int trackCount;
        final int discNumber;
        final int discCount;
        final double durationMs;
        final long durationSamples;
        final int sampleRate;
        final int bitRateKbps;

        TrackInfo(Format format, int folderIndex, String deviceFileName, long fileSize,
                  String title, String artist, String album, String albumArtist,
                  String composer, String genre, int year,
                  int trackNumber, int trackCount, int discNumber, int discCount,
                  double durationMs, long durationSamples, int sampleRate, int bitRateKbps) {
            this.format = format;
            this.folderIndex = Math.floorMod(folderIndex, MUSIC_FOLDER_COUNT);
            this.folderName = musicFolderName(this.folderIndex);
            this.deviceFileName = deviceFileName;
            this.fileSize = Math.max(0L, fileSize);
            this.title = title;
            this.artist = artist;
            this.album = album;
            this.albumArtist = albumArtist;
            this.composer = composer;
            this.genre = genre;
            this.year = year;
            this.trackNumber = Math.max(0, trackNumber);
            this.trackCount = Math.max(0, trackCount);
            this.discNumber = Math.max(1, discNumber);
            this.discCount = Math.max(1, discCount);
            this.durationMs = Math.max(0.0, durationMs);
            this.durationSamples = Math.max(0L, durationSamples);
            this.sampleRate = sampleRate > 0 ? sampleRate : 44100;
            this.bitRateKbps = Math.max(0, bitRateKbps);
        }
    }

    /** Precomputed row for {@code sort_map}. */
    static final class SortEntry {
        final String name;
        final long nameOrder;
        final int nameSection;
        final byte[] sortKey;

        SortEntry(String name, long nameOrder, int nameSection, byte[] sortKey) {
            this.name = name;
            this.nameOrder = nameOrder;
            this.nameSection = nameSection;
            this.sortKey = sortKey != null ? sortKey : new byte[0];
        }
    }

    /** Result of planning {@code sort_map} insertions and any rebalance remaps. */
    static final class SortPlan {
        final Map<String, SortEntry> entries;
        final List<SortEntry> inserted;
        final List<SortEntry> updatedExisting;
        final Map<Long, Long> remappedOrders;

        SortPlan(Map<String, SortEntry> entries, List<SortEntry> inserted,
                 List<SortEntry> updatedExisting, Map<Long, Long> remappedOrders) {
            this.entries = entries;
            this.inserted = inserted;
            this.updatedExisting = updatedExisting;
            this.remappedOrders = remappedOrders;
        }
    }

    /** Monotonic collision-free positive 64-bit ID allocator. */
    static final class IdAllocator {
        private long nextId;
        private final Set<Long> used;

        IdAllocator(long maxExisting, Set<Long> usedIds) {
            this.used = new HashSet<>();
            if (usedIds != null) this.used.addAll(usedIds);
            this.nextId = Math.max(INITIAL_ALLOC_ID, maxExisting);
        }

        long next() {
            do {
                nextId++;
            } while (nextId <= 0 || used.contains(nextId));
            used.add(nextId);
            return nextId;
        }
    }

    /** Returns whether {@code sqliteVersion} (e.g. {@code "3.32.2"}) is >= 3.24.0. */
    static boolean isSqliteVersionSupported(String sqliteVersion) {
        if (sqliteVersion == null) return false;
        String[] parts = sqliteVersion.trim().split("\\.");
        if (parts.length < 2) return false;
        try {
            int major = Integer.parseInt(parts[0]);
            int minor = Integer.parseInt(parts[1]);
            return major > MIN_SQLITE_MAJOR
                    || (major == MIN_SQLITE_MAJOR && minor >= MIN_SQLITE_MINOR);
        } catch (NumberFormatException e) {
            return false;
        }
    }

    /** Converts Unix epoch seconds to Apple Core Foundation absolute time (seconds since 2001). */
    static long toAppleTime(long unixEpochSeconds) {
        return unixEpochSeconds - APPLE_EPOCH_OFFSET_SECONDS;
    }

    /** Returns {@code "F00"}..{@code "F49"} for {@code folderIndex}. */
    static String musicFolderName(int folderIndex) {
        return String.format(Locale.US, "F%02d", Math.floorMod(folderIndex, MUSIC_FOLDER_COUNT));
    }

    /** Returns {@code "iTunes_Control/Music/F00"}..{@code "F49"} for {@code folderIndex}. */
    static String musicBasePath(int folderIndex) {
        return "iTunes_Control/Music/" + musicFolderName(folderIndex);
    }

    /**
     * Reuses an existing non-purgeable {@code base_location_id} (>= 250) for {@code folderIndex}
     * if present, otherwise allocates a fresh unused ID starting at {@code 3840 + folderIndex}.
     */
    static long allocateBaseLocationId(int folderIndex, Map<String, Long> existingPathToId,
                                       Set<Long> usedIds) {
        int idx = Math.floorMod(folderIndex, MUSIC_FOLDER_COUNT);
        String path = musicBasePath(idx);
        Long existing = existingPathToId.get(path);
        if (existing != null && existing >= MIN_NON_PURGEABLE_BASE_LOCATION_ID) {
            return existing;
        }
        long candidate = BASE_LOCATION_MUSIC_START + idx;
        while (candidate < MIN_NON_PURGEABLE_BASE_LOCATION_ID || usedIds.contains(candidate)) {
            candidate++;
        }
        usedIds.add(candidate);
        existingPathToId.put(path, candidate);
        return candidate;
    }

    /**
     * Generates a pure-ASCII filename ({@code XXXX.ext}) matching iOS's synced music naming
     * convention and avoiding collisions with {@code existingNames}.
     */
    static String generateDeviceFileName(String extension, Set<String> existingNames, Random rng) {
        String ext = extension == null || extension.isEmpty() ? "m4a" : extension.toLowerCase(Locale.US);
        for (int attempt = 0; attempt < 128; attempt++) {
            int len = attempt < 64 ? 4 : 6;
            StringBuilder sb = new StringBuilder(len + 1 + ext.length());
            for (int i = 0; i < len; i++) {
                sb.append((char) ('A' + rng.nextInt(26)));
            }
            sb.append('.').append(ext);
            String candidate = sb.toString();
            if (!existingNames.contains(candidate)) {
                existingNames.add(candidate);
                return candidate;
            }
        }
        for (long n = 1; ; n++) {
            String candidate = "T" + n + "." + ext;
            if (!existingNames.contains(candidate)) {
                existingNames.add(candidate);
                return candidate;
            }
        }
    }

    /** Strips the last filename extension, if any. */
    static String stripExtension(String fileName) {
        if (fileName == null) return "";
        String trimmed = fileName.trim();
        int slash = Math.max(trimmed.lastIndexOf('/'), trimmed.lastIndexOf('\\'));
        if (slash >= 0) trimmed = trimmed.substring(slash + 1);
        int dot = trimmed.lastIndexOf('.');
        return dot > 0 ? trimmed.substring(0, dot) : trimmed;
    }

    /** Normalizes a tag string, falling back to {@code fallback} if blank. */
    static String normalizeTag(String raw, String fallback) {
        String cleaned = cleanText(raw);
        if (!cleaned.isEmpty()) return cleaned;
        String fb = cleanText(fallback);
        return fb.isEmpty() ? "" : fb;
    }

    /** Normalizes a track title, falling back to the filename stem or {@code "Unknown Track"}. */
    static String normalizeTitle(String rawTitle, String fallbackFileName) {
        String cleaned = cleanText(rawTitle);
        if (!cleaned.isEmpty()) return cleaned;
        String stem = cleanText(stripExtension(fallbackFileName));
        return stem.isEmpty() ? "Unknown Track" : stem;
    }

    /** Parses {@code "3/12"}, {@code "03"}, or {@code "3"} into {@code [number, total]}. */
    static int[] parseTrackOrDisc(String raw) {
        int[] out = new int[] {0, 0};
        if (raw == null) return out;
        String s = raw.trim();
        if (s.isEmpty()) return out;
        String[] parts = s.split("/", 2);
        out[0] = parseNonNegativeInt(parts[0]);
        if (parts.length == 2) out[1] = parseNonNegativeInt(parts[1]);
        return out;
    }

    /** Parses a 4-digit release year from strings like {@code "2000"} or {@code "2000-11-07"}. */
    static int parseYear(String raw) {
        if (raw == null) return 0;
        String s = raw.trim();
        if (s.length() < 4) return 0;
        try {
            int y = Integer.parseInt(s.substring(0, 4));
            return y >= 1000 && y <= 2999 ? y : 0;
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /** Computes coded sample count for {@code item_playback.duration}. */
    static long computeDurationSamples(double durationMs, int sampleRate) {
        if (durationMs <= 0.0 || sampleRate <= 0) return 0L;
        return Math.round(durationMs * (double) sampleRate / 1000.0);
    }

    /** Computes track bitrate in kbps, estimating from file size and duration if tag is absent. */
    static int computeBitrateKbps(long bitrateBps, long fileSizeBytes, double durationMs) {
        if (bitrateBps > 0) {
            return (int) Math.max(1L, Math.round(bitrateBps / 1000.0));
        }
        if (fileSizeBytes > 0 && durationMs > 0.0) {
            return (int) Math.max(1L, Math.round((fileSizeBytes * 8.0) / durationMs));
        }
        return 0;
    }

    /** Case-insensitive ASCII/trimmed lookup key for matching existing artist/album/genre rows. */
    static String groupLookupKey(String name) {
        return cleanText(name).toLowerCase(Locale.ROOT);
    }

    /**
     * Plans {@code sort_map} entries for {@code requestedNames} against {@code existingRows},
     * preserving exact full-key UTF-8 alphabetical ordering across incremental batches even when
     * titles share arbitrarily long prefixes.
     *
     * <p>In the common case new names are spaced strictly between their neighboring existing
     * {@code name_order} values without touching existing rows. When existing rows are out of
     * order or a gap has no integer room left, all non-empty entries are rebalanced at
     * {@link #SORT_ORDER_STEP} spacing and the old-to-new order remaps are returned so the caller
     * can update all order-referencing columns consistently.
     */
    static SortPlan planSortMap(Collection<SortEntry> existingRows,
                                Collection<String> requestedNames,
                                UnaryOperator<String> transliterator) {
        Map<String, SortEntry> existingByName = new HashMap<>();
        if (existingRows != null) {
            for (SortEntry row : existingRows) {
                existingByName.put(row.name, row);
            }
        }

        Map<String, SortEntry> entries = new HashMap<>();
        List<SortEntry> inserted = new ArrayList<>();
        List<SortEntry> updatedExisting = new ArrayList<>();
        Map<Long, Long> remappedOrders = new LinkedHashMap<>();

        boolean needEmpty = false;
        Set<String> newNonEmpty = new LinkedHashSet<>();
        if (requestedNames != null) {
            for (String rawName : requestedNames) {
                String name = rawName != null ? rawName : "";
                if (name.isEmpty()) {
                    needEmpty = true;
                } else if (!existingByName.containsKey(name)) {
                    newNonEmpty.add(name);
                }
            }
        }

        SortEntry existingEmpty = existingByName.get("");
        if (existingEmpty != null) {
            entries.put("", existingEmpty);
        } else if (needEmpty) {
            SortEntry empty = new SortEntry("", 0L, SECTION_SYMBOL, new byte[0]);
            entries.put("", empty);
            inserted.add(empty);
        }

        final class Candidate {
            final String name;
            final long existingOrder;
            final int section;
            final byte[] sortKey;
            final byte[] nameUtf8;
            final boolean isExisting;

            Candidate(String name, long existingOrder, int section, byte[] sortKey,
                      boolean isExisting) {
                this.name = name;
                this.existingOrder = existingOrder;
                this.section = section;
                this.sortKey = sortKey != null ? sortKey : new byte[0];
                this.nameUtf8 = name.getBytes(StandardCharsets.UTF_8);
                this.isExisting = isExisting;
            }
        }

        List<Candidate> all = new ArrayList<>();
        for (SortEntry row : existingByName.values()) {
            if (row.name.isEmpty()) continue;
            all.add(new Candidate(row.name, row.nameOrder, row.nameSection, row.sortKey, true));
        }
        for (String name : newNonEmpty) {
            String key = normalizeSortKey(name, transliterator);
            int sec = sectionForSortKey(key);
            byte[] keyBytes = (key + "\0").getBytes(StandardCharsets.UTF_8);
            all.add(new Candidate(name, -1L, sec, keyBytes, false));
        }

        all.sort(new Comparator<Candidate>() {
            @Override
            public int compare(Candidate a, Candidate b) {
                int c = Integer.compare(a.section, b.section);
                if (c != 0) return c;
                c = compareUnsignedBytes(a.sortKey, b.sortKey);
                if (c != 0) return c;
                return compareUnsignedBytes(a.nameUtf8, b.nameUtf8);
            }
        });

        boolean needsRebalance = false;
        long prevExistingOrder = 0L;
        for (Candidate c : all) {
            if (c.isExisting) {
                if (c.existingOrder <= 0L || c.existingOrder <= prevExistingOrder) {
                    needsRebalance = true;
                    break;
                }
                prevExistingOrder = c.existingOrder;
            }
        }

        if (!needsRebalance) {
            int i = 0;
            while (i < all.size()) {
                if (all.get(i).isExisting) {
                    i++;
                    continue;
                }
                int start = i;
                while (i < all.size() && !all.get(i).isExisting) i++;
                int count = i - start;
                long lo = start == 0 ? 0L : all.get(start - 1).existingOrder;
                if (i < all.size()) {
                    long hi = all.get(i).existingOrder;
                    if (hi - lo <= count) {
                        needsRebalance = true;
                        break;
                    }
                } else {
                    if (count > (Long.MAX_VALUE - lo) / SORT_ORDER_STEP) {
                        needsRebalance = true;
                        break;
                    }
                }
            }
        }

        if (needsRebalance) {
            for (int i = 0; i < all.size(); i++) {
                Candidate c = all.get(i);
                long newOrder = (i + 1L) * SORT_ORDER_STEP;
                SortEntry entry = new SortEntry(c.name, newOrder, c.section, c.sortKey);
                entries.put(c.name, entry);
                if (c.isExisting) {
                    if (c.existingOrder != newOrder) {
                        remappedOrders.put(c.existingOrder, newOrder);
                        updatedExisting.add(entry);
                    }
                } else {
                    inserted.add(entry);
                }
            }
        } else {
            int i = 0;
            while (i < all.size()) {
                Candidate cur = all.get(i);
                if (cur.isExisting) {
                    entries.put(cur.name, existingByName.get(cur.name));
                    i++;
                    continue;
                }
                int start = i;
                while (i < all.size() && !all.get(i).isExisting) i++;
                int count = i - start;
                long lo = start == 0 ? 0L : all.get(start - 1).existingOrder;
                if (i < all.size()) {
                    long hi = all.get(i).existingOrder;
                    BigInteger gap = BigInteger.valueOf(hi).subtract(BigInteger.valueOf(lo));
                    BigInteger denom = BigInteger.valueOf(count + 1L);
                    for (int k = 1; k <= count; k++) {
                        Candidate c = all.get(start + k - 1);
                        // gap > 0 and k < count + 1, so the quotient is strictly within (0, gap) and fits in long.
                        // Use longValue() (API 1+) rather than longValueExact() (API 31+) for Android 11 support.
                        long order = lo + gap.multiply(BigInteger.valueOf(k))
                                .divide(denom).longValue();
                        SortEntry entry = new SortEntry(c.name, order, c.section, c.sortKey);
                        entries.put(c.name, entry);
                        inserted.add(entry);
                    }
                } else {
                    for (int k = 1; k <= count; k++) {
                        Candidate c = all.get(start + k - 1);
                        long order = lo + k * SORT_ORDER_STEP;
                        SortEntry entry = new SortEntry(c.name, order, c.section, c.sortKey);
                        entries.put(c.name, entry);
                        inserted.add(entry);
                    }
                }
            }
        }

        return new SortPlan(entries, inserted, updatedExisting, remappedOrders);
    }

    /**
     * Extracts the guest {@code --root} path from a NUL-separated {@code /proc/<pid>/cmdline}
     * payload, resolving a relative argument against {@code cwd} when available.
     */
    static String extractRootFromCmdline(byte[] cmdline, String cwd) {
        if (cmdline == null || cmdline.length == 0) return null;
        List<String> tokens = new ArrayList<>();
        int start = 0;
        for (int i = 0; i <= cmdline.length; i++) {
            if (i == cmdline.length || cmdline[i] == 0) {
                if (i > start) {
                    tokens.add(new String(cmdline, start, i - start, StandardCharsets.UTF_8));
                }
                start = i + 1;
            }
        }
        for (int i = 0; i + 1 < tokens.size(); i++) {
            if ("--root".equals(tokens.get(i))) {
                String val = tokens.get(i + 1);
                if (val.isEmpty()) return null;
                if (val.startsWith("/")) return val;
                if (cwd != null && !cwd.isEmpty()) {
                    return cwd.endsWith("/") ? cwd + val : cwd + "/" + val;
                }
                return val;
            }
        }
        return null;
    }

    /** Returns whether a canonicalized FD target points to {@code canonicalDbPath} or its WAL/SHM. */
    static boolean matchesTargetDbPath(String canonicalFdTarget, String canonicalDbPath) {
        if (canonicalFdTarget == null || canonicalDbPath == null || canonicalDbPath.isEmpty()) {
            return false;
        }
        String clean = stripDeletedSuffix(canonicalFdTarget);
        return clean.equals(canonicalDbPath)
                || clean.equals(canonicalDbPath + "-wal")
                || clean.equals(canonicalDbPath + "-shm");
    }

    static String stripDeletedSuffix(String path) {
        if (path == null) return "";
        String suffix = " (deleted)";
        return path.endsWith(suffix) ? path.substring(0, path.length() - suffix.length()) : path;
    }

    private static int compareUnsignedBytes(byte[] a, byte[] b) {
        int len = Math.min(a.length, b.length);
        for (int i = 0; i < len; i++) {
            int diff = (a[i] & 0xFF) - (b[i] & 0xFF);
            if (diff != 0) return diff;
        }
        return Integer.compare(a.length, b.length);
    }

    /** Returns NUL-terminated UTF-8 grouping key bytes for artist/album/composer/genre rows. */
    static byte[] groupingKeyBytes(String name, UnaryOperator<String> transliterator) {
        String key = normalizeSortKey(name, transliterator);
        return (key + "\0").getBytes(StandardCharsets.UTF_8);
    }

    static String normalizeSortKey(String name, UnaryOperator<String> transliterator) {
        String cleaned = cleanText(name);
        if (cleaned.isEmpty()) return "";
        String t = cleaned;
        if (transliterator != null) {
            String converted = transliterator.apply(cleaned);
            if (converted != null && !converted.trim().isEmpty()) {
                t = converted;
            }
        }
        String nfd = Normalizer.normalize(t, Normalizer.Form.NFD);
        StringBuilder sb = new StringBuilder(nfd.length());
        boolean lastSpace = true;
        for (int i = 0; i < nfd.length(); i++) {
            char c = nfd.charAt(i);
            int type = Character.getType(c);
            if (type == Character.NON_SPACING_MARK || type == Character.COMBINING_SPACING_MARK) {
                continue;
            }
            if (Character.isWhitespace(c)) {
                if (!lastSpace) {
                    sb.append(' ');
                    lastSpace = true;
                }
            } else {
                sb.append(Character.toLowerCase(c));
                lastSpace = false;
            }
        }
        int end = sb.length();
        while (end > 0 && sb.charAt(end - 1) == ' ') end--;
        return sb.substring(0, end);
    }

    static int sectionForSortKey(String sortKey) {
        if (sortKey == null || sortKey.isEmpty()) return SECTION_SYMBOL;
        for (int i = 0; i < sortKey.length(); i++) {
            char c = sortKey.charAt(i);
            if (c >= 'a' && c <= 'z') return c - 'a';
            if (c >= '0' && c <= '9') return SECTION_SYMBOL;
        }
        return SECTION_SYMBOL;
    }

    private static String cleanText(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= 0x20 && c != 0x7F) sb.append(c);
        }
        return sb.toString().trim();
    }

    private static int parseNonNegativeInt(String s) {
        try {
            int v = Integer.parseInt(s.trim());
            return Math.max(0, v);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static String lowerExtension(String fileName) {
        if (fileName == null) return "";
        String s = fileName.trim();
        int slash = Math.max(s.lastIndexOf('/'), s.lastIndexOf('\\'));
        if (slash >= 0) s = s.substring(slash + 1);
        int dot = s.lastIndexOf('.');
        if (dot < 0 || dot == s.length() - 1) return "";
        return s.substring(dot + 1).toLowerCase(Locale.US);
    }

    private static String lower(String s) {
        return s == null ? "" : s.trim().toLowerCase(Locale.US);
    }
}
