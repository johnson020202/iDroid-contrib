// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Random;
import java.util.Set;

public final class MusicLibraryPlanTest {
    public static void main(String[] args) {
        testFormatDetection();
        testSqliteVersionCheck();
        testBaseLocationAllocation();
        testDeviceFileNameGeneration();
        testMetadataParsing();
        testSortEntriesAndCollisionAvoidance();
        testIdAllocator();
        testAppleEpoch();
        System.out.println("MusicLibraryPlanTest: OK");
    }

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
    }

    private static void testFormatDetection() {
        check(MusicLibraryPlan.Format.detect("song.m4a", "audio/alac", "audio/mp4")
                == MusicLibraryPlan.Format.ALAC, "ALAC by extractor MIME");
        check(MusicLibraryPlan.Format.ALAC.audioFormat == 601, "ALAC audio_format");
        check(MusicLibraryPlan.Format.ALAC.locationKindId == 26, "ALAC location_kind_id");

        check(MusicLibraryPlan.Format.detect("song.m4a", "audio/mp4a-latm", "audio/mp4")
                == MusicLibraryPlan.Format.AAC, "AAC by extractor MIME");
        check(MusicLibraryPlan.Format.AAC.audioFormat == 502, "AAC audio_format");
        check(MusicLibraryPlan.Format.AAC.locationKindId == 12, "AAC location_kind_id");

        check(MusicLibraryPlan.Format.detect("track.mp3", "audio/mpeg", "audio/mpeg")
                == MusicLibraryPlan.Format.MP3, "MP3 detection");
        check(MusicLibraryPlan.Format.detect("lossless.flac", "audio/flac", "audio/flac")
                == MusicLibraryPlan.Format.FLAC, "FLAC detection");
        check(MusicLibraryPlan.Format.detect("pcm.wav", "audio/raw", "audio/wav")
                == MusicLibraryPlan.Format.WAV, "WAV detection");
        check(MusicLibraryPlan.Format.detect("pcm.aiff", "audio/raw", "audio/aiff")
                == MusicLibraryPlan.Format.AIFF, "AIFF detection");

        // Reject FairPlay DRM, raw ADTS .aac, and unsupported formats.
        check(MusicLibraryPlan.Format.detect("drm.m4p", "audio/mp4a-latm", "audio/mp4") == null,
                "reject .m4p DRM");
        check(MusicLibraryPlan.Format.detect("drm.m4a", "audio/drms", "audio/mp4") == null,
                "reject drms codec");
        check(MusicLibraryPlan.Format.detect("raw.aac", "audio/mp4a-latm", "audio/aac") == null,
                "reject raw ADTS .aac");
        check(MusicLibraryPlan.Format.detect("voice.opus", "audio/opus", "audio/ogg") == null,
                "reject opus");
        check(MusicLibraryPlan.Format.detect("notes.txt", null, "text/plain") == null,
                "reject non-audio");
    }

    private static void testSqliteVersionCheck() {
        check(!MusicLibraryPlan.isSqliteVersionSupported(null), "null version");
        check(!MusicLibraryPlan.isSqliteVersionSupported(""), "empty version");
        check(!MusicLibraryPlan.isSqliteVersionSupported("3.19.4"), "Android 8 SQLite 3.19");
        check(!MusicLibraryPlan.isSqliteVersionSupported("3.22.0"), "Android 9/10 SQLite 3.22");
        check(MusicLibraryPlan.isSqliteVersionSupported("3.24.0"), "minimum 3.24.0");
        check(MusicLibraryPlan.isSqliteVersionSupported("3.32.2"), "Android 12 SQLite");
        check(MusicLibraryPlan.isSqliteVersionSupported("4.0.0"), "SQLite 4");
    }

    private static void testBaseLocationAllocation() {
        Map<String, Long> pathToId = new HashMap<>();
        Set<Long> usedIds = new HashSet<>(Arrays.asList(0L, 100L, 3840L));
        pathToId.put("", 0L);
        // A cache/purgeable base_location (< 250) must NOT be reused for synced music.
        pathToId.put("iTunes_Control/Music/F00", 100L);
        long f00 = MusicLibraryPlan.allocateBaseLocationId(0, pathToId, usedIds);
        check(f00 >= MusicLibraryPlan.MIN_NON_PURGEABLE_BASE_LOCATION_ID, "non-purgeable ID");
        check(f00 == 3841L, "skips already used 3840 -> 3841, got " + f00);

        // Subsequent lookup for F00 reuses the newly allocated non-purgeable ID.
        long f00Again = MusicLibraryPlan.allocateBaseLocationId(0, pathToId, usedIds);
        check(f00Again == f00, "reuses existing non-purgeable F00 ID");

        long f10 = MusicLibraryPlan.allocateBaseLocationId(10, pathToId, usedIds);
        check(f10 == 3850L, "F10 prefers 3850, got " + f10);
        check("iTunes_Control/Music/F10".equals(MusicLibraryPlan.musicBasePath(10)), "F10 path");
        check("F49".equals(MusicLibraryPlan.musicFolderName(-1)), "negative wrap F49");
    }

    private static void testDeviceFileNameGeneration() {
        Set<String> existing = new HashSet<>();
        Random rng = new Random(42L);
        for (int i = 0; i < 200; i++) {
            String name = MusicLibraryPlan.generateDeviceFileName("m4a", existing, rng);
            check(name.endsWith(".m4a"), "extension preserved: " + name);
            check(name.length() == 8 || name.length() == 10, "4- or 6-letter stem: " + name);
            for (int j = 0; j < name.indexOf('.'); j++) {
                char c = name.charAt(j);
                check(c >= 'A' && c <= 'Z', "pure ASCII uppercase stem: " + name);
            }
        }
        check(existing.size() == 200, "200 unique names generated");
    }

    private static void testMetadataParsing() {
        check("星晴".equals(MusicLibraryPlan.normalizeTitle("  星晴\n", "001.m4a")), "title trim");
        check("001_星晴".equals(MusicLibraryPlan.normalizeTitle("  ", "/tmp/001_星晴.m4a")),
                "title fallback to stem");
        check("Unknown Track".equals(MusicLibraryPlan.normalizeTitle(null, "")), "empty fallback");

        int[] tr = MusicLibraryPlan.parseTrackOrDisc("03/12");
        check(tr[0] == 3 && tr[1] == 12, "track 3/12");
        int[] single = MusicLibraryPlan.parseTrackOrDisc("7");
        check(single[0] == 7 && single[1] == 0, "track 7");
        int[] bad = MusicLibraryPlan.parseTrackOrDisc("abc");
        check(bad[0] == 0 && bad[1] == 0, "invalid track");

        check(MusicLibraryPlan.parseYear("2000") == 2000, "year 2000");
        check(MusicLibraryPlan.parseYear("2004-08-03") == 2004, "ISO date year");
        check(MusicLibraryPlan.parseYear("99") == 0, "short year");
        check(MusicLibraryPlan.parseYear("not-a-year") == 0, "non-numeric year");

        check(MusicLibraryPlan.computeDurationSamples(257973.696, 44100) == 11376640L,
                "ALAC sample count");
        check(MusicLibraryPlan.computeBitrateKbps(1358807L, 0L, 0.0) == 1359, "kbps from bps");
        check(MusicLibraryPlan.computeBitrateKbps(0L, 43829696L, 257973.696) == 1359,
                "kbps from size/duration");
    }

    private static void testSortEntriesAndCollisionAvoidance() {
        // Seed with existing built-in Playback History sort_map entries.
        Set<Long> usedOrders = new HashSet<>(Arrays.asList(0L, 4294967296L));
        MusicLibraryPlan.SortEntry alpha = MusicLibraryPlan.sortEntryFor("Alpha", null, usedOrders);
        MusicLibraryPlan.SortEntry cafe = MusicLibraryPlan.sortEntryFor("Café", null, usedOrders);
        MusicLibraryPlan.SortEntry jay = MusicLibraryPlan.sortEntryFor("Jay", null, usedOrders);
        MusicLibraryPlan.SortEntry num = MusicLibraryPlan.sortEntryFor("12新作", null, usedOrders);

        check(alpha.nameSection == 0, "Alpha section A=0");
        check(cafe.nameSection == 2, "Cafe section C=2");
        check(jay.nameSection == 9, "Jay section J=9");
        check(num.nameSection == 27, "digits section #=27");
        check(alpha.nameOrder < cafe.nameOrder && cafe.nameOrder < jay.nameOrder
                && jay.nameOrder < num.nameOrder, "monotonic cross-batch sort orders");
        check(cafe.sortKey[cafe.sortKey.length - 1] == 0, "NUL-terminated sort_key");
        check("cafe\0".equals(new String(cafe.sortKey, StandardCharsets.UTF_8)),
                "diacritics stripped in sort_key");

        // Duplicate normalized keys must still receive distinct name_order values.
        MusicLibraryPlan.SortEntry alphaDup = MusicLibraryPlan.sortEntryFor("ALPHA", null, usedOrders);
        check(alphaDup.nameOrder != alpha.nameOrder && alphaDup.nameOrder > 0,
                "distinct name_order on collision");

        // Transliterator hook maps CJK titles into A-Z sections.
        MusicLibraryPlan.SortEntry xingqing = MusicLibraryPlan.sortEntryFor(
                "星晴", s -> "xing qing", usedOrders);
        check(xingqing.nameSection == 23, "xing qing section X=23");
    }

    private static void testIdAllocator() {
        Set<Long> used = new HashSet<>(Arrays.asList(16777217L, 100000001L, 100000002L));
        MusicLibraryPlan.IdAllocator alloc = new MusicLibraryPlan.IdAllocator(16777217L, used);
        long first = alloc.next();
        long second = alloc.next();
        check(first == 100000003L, "skips used 100000001/100000002, got " + first);
        check(second == 100000004L, "monotonic next ID");
    }

    private static void testAppleEpoch() {
        check(MusicLibraryPlan.toAppleTime(978_307_200L) == 0L, "2001-01-01 epoch");
        check(MusicLibraryPlan.toAppleTime(1_797_292_800L) == 818_985_600L, "2026 epoch offset");
    }
}
