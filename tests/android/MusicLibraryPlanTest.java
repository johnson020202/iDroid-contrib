// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

public final class MusicLibraryPlanTest {
    public static void main(String[] args) throws Exception {
        testSharedFixtures();
        testFormatDetection();
        testSqliteVersionCheck();
        testBaseLocationAllocation();
        testDeviceFileNameGeneration();
        testMetadataParsing();
        testSortPlanIncrementalAndPrefixCollision();
        testSortPlanRebalanceWhenGapFull();
        testCmdlineRootAndDbPathMatching();
        testIdAllocator();
        testAppleEpoch();
        System.out.println("MusicLibraryPlanTest: OK");
    }

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
    }

    private static String codecToExtractorMime(String codec) {
        if ("alac".equals(codec)) return "audio/alac";
        if ("aac".equals(codec)) return "audio/mp4a-latm";
        if ("mp3".equals(codec)) return "audio/mpeg";
        if ("flac".equals(codec)) return "audio/flac";
        if ("opus".equals(codec)) return "audio/opus";
        if (codec.startsWith("pcm_")) return "audio/raw";
        return "audio/" + codec;
    }

    private static String containerToMime(String container) {
        if (container.contains("m4a") || container.contains("mp4")) return "audio/mp4";
        if ("mp3".equals(container)) return "audio/mpeg";
        if ("wav".equals(container)) return "audio/wav";
        if ("aiff".equals(container)) return "audio/aiff";
        if ("flac".equals(container)) return "audio/flac";
        if ("aac".equals(container)) return "audio/aac";
        if ("ogg".equals(container)) return "audio/ogg";
        return null;
    }

    private static void testSharedFixtures() throws IOException {
        File fixture = new File("tests/fixtures/music_import_cases.tsv");
        check(fixture.isFile(), "shared fixture missing: " + fixture.getAbsolutePath());
        int count = 0;
        try (BufferedReader r = new BufferedReader(
                new InputStreamReader(new FileInputStream(fixture), StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) {
                if (line.isEmpty() || line.startsWith("#")) continue;
                String[] parts = line.split("\t", -1);
                String kind = parts[0];
                count++;
                if ("format".equals(kind)) {
                    MusicLibraryPlan.Format got = MusicLibraryPlan.Format.detect(
                            parts[1], codecToExtractorMime(parts[2]), containerToMime(parts[3]));
                    if ("REJECT".equals(parts[4])) {
                        check(got == null, "fixture expected REJECT for " + parts[1] + ", got " + got);
                    } else {
                        check(got != null && parts[4].equals(got.name()),
                                "fixture format " + parts[1] + ": expected " + parts[4] + ", got " + got);
                    }
                } else if ("track".equals(kind)) {
                    int[] got = MusicLibraryPlan.parseTrackOrDisc(parts[1]);
                    int expNum = Integer.parseInt(parts[2]);
                    int expTot = Integer.parseInt(parts[3]);
                    check(got[0] == expNum && got[1] == expTot,
                            "fixture track " + parts[1] + ": got " + Arrays.toString(got));
                } else if ("year".equals(kind)) {
                    int got = MusicLibraryPlan.parseYear(parts[1]);
                    int exp = Integer.parseInt(parts[2]);
                    check(got == exp, "fixture year " + parts[1] + ": expected " + exp + ", got " + got);
                } else if ("sortkey".equals(kind)) {
                    String key = MusicLibraryPlan.normalizeSortKey(parts[1], null);
                    int sec = MusicLibraryPlan.sectionForSortKey(key);
                    check(parts[2].equals(key),
                            "fixture sortkey " + parts[1] + ": expected '" + parts[2] + "', got '" + key + "'");
                    check(sec == Integer.parseInt(parts[3]),
                            "fixture section " + parts[1] + ": expected " + parts[3] + ", got " + sec);
                } else if ("cmdline_root".equals(kind)) {
                    byte[] raw = parts[1].replace('|', '\0').getBytes(StandardCharsets.UTF_8);
                    String got = MusicLibraryPlan.extractRootFromCmdline(raw, parts[2]);
                    String exp = parts[3].isEmpty() ? null : parts[3];
                    check(exp == null ? got == null : exp.equals(got),
                            "fixture cmdline_root: expected " + exp + ", got " + got);
                } else {
                    throw new AssertionError("unknown fixture row kind: " + kind);
                }
            }
        }
        check(count >= 20, "expected >= 20 shared fixture vectors, ran " + count);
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

        check(MusicLibraryPlan.computeDurationSamples(257973.696, 44100) == 11376640L,
                "ALAC sample count");
        check(MusicLibraryPlan.computeBitrateKbps(1358807L, 0L, 0.0) == 1359, "kbps from bps");
        check(MusicLibraryPlan.computeBitrateKbps(0L, 43829696L, 257973.696) == 1359,
                "kbps from size/duration");
    }

    private static void testSortPlanIncrementalAndPrefixCollision() {
        // Seed with existing built-in Playback History sort_map entries.
        List<MusicLibraryPlan.SortEntry> existing = new ArrayList<>();
        existing.add(new MusicLibraryPlan.SortEntry("", 0L, 27, new byte[0]));
        existing.add(new MusicLibraryPlan.SortEntry(
                "Playback History", 4294967296L, 15, "play\0".getBytes(StandardCharsets.UTF_8)));

        // Batch 1: import "Summer Z" first (shares >6-byte prefix "summer " with batch 2).
        MusicLibraryPlan.SortPlan p1 = MusicLibraryPlan.planSortMap(
                existing, Arrays.asList("Summer Z", "Café", "12新作"), null);
        check(p1.remappedOrders.isEmpty(), "batch 1 should not require rebalance");
        check(p1.entries.get("Café").nameSection == 2, "Cafe section C=2");
        check(p1.entries.get("12新作").nameSection == 27, "digits section #=27");
        check("cafe\0".equals(new String(p1.entries.get("Café").sortKey, StandardCharsets.UTF_8)),
                "diacritics stripped in sort_key");
        existing.addAll(p1.inserted);

        // Batch 2 (reverse order, shared 6-byte prefix): "Summer A" imported AFTER "Summer Z".
        MusicLibraryPlan.SortPlan p2 = MusicLibraryPlan.planSortMap(
                existing, Arrays.asList("Summer A", "Alpha", "ALPHA"), null);
        check(p2.remappedOrders.isEmpty(), "batch 2 fits cleanly between neighbors without rebalance");
        long summerA = p2.entries.get("Summer A").nameOrder;
        long summerZ = p2.entries.get("Summer Z").nameOrder;
        check(summerA < summerZ,
                "Summer A (" + summerA + ") must sort strictly before Summer Z (" + summerZ + ")");
        check(p2.entries.get("Alpha").nameOrder != p2.entries.get("ALPHA").nameOrder,
                "distinct name_order for same normalized key");
        existing.addAll(p2.inserted);

        // Batch 3: insert additional shared-prefix titles between Summer A and Summer Z.
        MusicLibraryPlan.SortPlan p3 = MusicLibraryPlan.planSortMap(
                existing, Arrays.asList("Summer M", "Summer A1", "Summer A0"), null);
        check(p3.remappedOrders.isEmpty(), "batch 3 fits cleanly without rebalance");
        long a = p3.entries.get("Summer A").nameOrder;
        long a0 = p3.entries.get("Summer A0").nameOrder;
        long a1 = p3.entries.get("Summer A1").nameOrder;
        long m = p3.entries.get("Summer M").nameOrder;
        long z = p3.entries.get("Summer Z").nameOrder;
        check(a < a0 && a0 < a1 && a1 < m && m < z,
                "exact alphabetical order preserved for shared 6+ byte prefix");

        // Transliterator hook maps CJK titles into A-Z sections.
        MusicLibraryPlan.SortPlan p4 = MusicLibraryPlan.planSortMap(
                Collections.<MusicLibraryPlan.SortEntry>emptyList(),
                Collections.singletonList("星晴"),
                s -> "xing qing");
        check(p4.entries.get("星晴").nameSection == 23, "xing qing section X=23");
    }

    private static void testSortPlanRebalanceWhenGapFull() {
        // Two existing entries with zero integer gap (100 and 101) force a clean rebalance.
        List<MusicLibraryPlan.SortEntry> dense = Arrays.asList(
                new MusicLibraryPlan.SortEntry("", 0L, 27, new byte[0]),
                new MusicLibraryPlan.SortEntry("Summer A", 100L, 18, "summer a\0".getBytes(StandardCharsets.UTF_8)),
                new MusicLibraryPlan.SortEntry("Summer Z", 101L, 18, "summer z\0".getBytes(StandardCharsets.UTF_8)));
        MusicLibraryPlan.SortPlan plan = MusicLibraryPlan.planSortMap(
                dense, Collections.singletonList("Summer M"), null);
        check(!plan.remappedOrders.isEmpty(), "dense gap must trigger rebalance");
        check(plan.remappedOrders.containsKey(100L) && plan.remappedOrders.containsKey(101L),
                "existing orders remapped");
        long a = plan.entries.get("Summer A").nameOrder;
        long m = plan.entries.get("Summer M").nameOrder;
        long z = plan.entries.get("Summer Z").nameOrder;
        check(a == MusicLibraryPlan.SORT_ORDER_STEP, "rebalanced first entry at 1*STEP");
        check(m == 2L * MusicLibraryPlan.SORT_ORDER_STEP, "rebalanced middle entry at 2*STEP");
        check(z == 3L * MusicLibraryPlan.SORT_ORDER_STEP, "rebalanced last entry at 3*STEP");
        check(plan.entries.get("").nameOrder == 0L, "empty sort_map entry stays pinned at 0");
    }

    private static void testCmdlineRootAndDbPathMatching() {
        String phoneDb = "/data/user/0/dev.idroid.panel/files/root/private/var/mobile/Media/iTunes_Control/iTunes/MediaLibrary.sqlitedb";
        String padDb = "/data/user/0/dev.idroid.panel/files/pad/root/private/var/mobile/Media/iTunes_Control/iTunes/MediaLibrary.sqlitedb";

        check(MusicLibraryPlan.matchesTargetDbPath(phoneDb, phoneDb), "exact DB match");
        check(MusicLibraryPlan.matchesTargetDbPath(phoneDb + "-wal", phoneDb), "WAL match");
        check(MusicLibraryPlan.matchesTargetDbPath(phoneDb + "-shm (deleted)", phoneDb), "deleted SHM match");
        check(!MusicLibraryPlan.matchesTargetDbPath(padDb, phoneDb), "pad DB must not match phone DB");
        check(!MusicLibraryPlan.matchesTargetDbPath(phoneDb + ".bak", phoneDb), "backup must not match live DB");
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
