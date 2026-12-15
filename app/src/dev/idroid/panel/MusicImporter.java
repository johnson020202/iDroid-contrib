// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.app.Activity;
import android.content.ClipData;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.icu.text.Transliterator;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.os.StatFs;
import android.os.SystemClock;
import android.provider.OpenableColumns;
import android.system.ErrnoException;
import android.system.Os;
import android.system.StructStat;
import android.util.Log;
import android.widget.Toast;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.UnaryOperator;

/**
 * Imports local audio files chosen through Android's document picker into iOS's Apple Music
 * library ({@code /var/mobile/Media/iTunes_Control/Music/Fnn/} and {@code MediaLibrary.sqlitedb}).
 *
 * <p>Audio files are copied and probed before touching any guest process. The database update
 * runs incrementally on a staged copy inside a single SQLite transaction, verified with
 * {@code PRAGMA integrity_check} and checkpointed cleanly before swapping atomically into place.
 */
final class MusicImporter {
    private static final String TAG = "iDroid";
    private static final int PICK_MUSIC = 0x4D55;
    private static final long MIN_FREE_HEADROOM_BYTES = 64L * 1024L * 1024L;
    private static final long DAEMON_EXIT_WAIT_MS = 2500L;
    private static final int MAX_DB_COMMIT_ATTEMPTS = 3;
    private static final long CLI_LOCK_STALE_SECONDS = 1800L;
    private static final long OWNERLESS_LOCK_STALE_MS = 5000L;
    private static final String LOCK_DIR_NAME = ".idroid-music-import.lock";

    private static final ExecutorService EXECUTOR = Executors.newSingleThreadExecutor();
    private static final AtomicBoolean BUSY = new AtomicBoolean(false);
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private MusicImporter() { }

    static void pick(Activity source) {
        if (Setup.needed(source)) {
            Toast.makeText(source, R.string.music_no_ios, Toast.LENGTH_LONG).show();
            return;
        }
        if (!Device.current(source).ios()) {
            Toast.makeText(source, R.string.music_ios_only, Toast.LENGTH_LONG).show();
            return;
        }
        if (BUSY.get()) {
            Toast.makeText(source, R.string.music_import_busy, Toast.LENGTH_SHORT).show();
            return;
        }
        if (!isSqliteSupported()) {
            Toast.makeText(source, R.string.music_android_unsupported, Toast.LENGTH_LONG).show();
            return;
        }
        if (!liveDbFile(Kernel.home(source)).isFile()) {
            Toast.makeText(source, R.string.music_open_app_first, Toast.LENGTH_LONG).show();
            return;
        }
        Intent pick = new Intent(Intent.ACTION_OPEN_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                .setType("audio/*");
        try {
            source.startActivityForResult(pick, PICK_MUSIC);
        } catch (android.content.ActivityNotFoundException e) {
            Toast.makeText(source, R.string.music_no_picker, Toast.LENGTH_LONG).show();
        }
    }

    static void picked(Activity source, int request, int result, Intent data) {
        if (request != PICK_MUSIC || result != Activity.RESULT_OK) return;
        ArrayList<Uri> selected = collectUris(data);
        if (selected.isEmpty()) {
            Toast.makeText(source, R.string.music_invalid_selection, Toast.LENGTH_LONG).show();
            return;
        }
        if (!BUSY.compareAndSet(false, true)) {
            Toast.makeText(source, R.string.music_import_busy, Toast.LENGTH_SHORT).show();
            return;
        }
        Context app = source.getApplicationContext();
        File home = Kernel.home(app);
        Toast.makeText(source,
                source.getString(R.string.music_importing, selected.size()),
                Toast.LENGTH_SHORT).show();
        EXECUTOR.execute(() -> {
            try {
                runImport(app, home, selected);
            } finally {
                BUSY.set(false);
            }
        });
    }

    private static ArrayList<Uri> collectUris(Intent data) {
        ArrayList<Uri> selected = new ArrayList<>();
        if (data == null) return selected;
        ClipData clip = data.getClipData();
        if (clip != null) {
            for (int i = 0; i < clip.getItemCount(); i++) {
                Uri u = clip.getItemAt(i).getUri();
                if (u != null && "content".equals(u.getScheme()) && !selected.contains(u)) {
                    selected.add(u);
                }
            }
        } else if (data.getData() != null && "content".equals(data.getData().getScheme())) {
            selected.add(data.getData());
        }
        return selected;
    }

    private static File itunesControlDir(File home) {
        return new File(home, "root/private/var/mobile/Media/iTunes_Control");
    }

    private static File musicRootDir(File home) {
        return new File(itunesControlDir(home), "Music");
    }

    private static File liveDbFile(File home) {
        return new File(itunesControlDir(home), "iTunes/MediaLibrary.sqlitedb");
    }

    private static boolean isSqliteSupported() {
        SQLiteDatabase mem = null;
        Cursor c = null;
        try {
            mem = SQLiteDatabase.create(null);
            c = mem.rawQuery("SELECT sqlite_version()", null);
            if (c.moveToFirst()) {
                return MusicLibraryPlan.isSqliteVersionSupported(c.getString(0));
            }
            return Build.VERSION.SDK_INT >= 30;
        } catch (RuntimeException e) {
            Log.w(TAG, "music import: failed to query SQLite version", e);
            return Build.VERSION.SDK_INT >= 30;
        } finally {
            if (c != null) c.close();
            if (mem != null) mem.close();
        }
    }

    private static void toast(Context app, String message) {
        MAIN.post(() -> Toast.makeText(app, message, Toast.LENGTH_LONG).show());
    }

    private static void runImport(Context app, File home, List<Uri> uris) {
        File liveDb = liveDbFile(home);
        if (!liveDb.isFile()) {
            toast(app, app.getString(R.string.music_open_app_first));
            return;
        }
        File dbDir = liveDb.getParentFile();
        File lockDir = new File(dbDir, LOCK_DIR_NAME);
        File musicRoot = musicRootDir(home);
        String runToken = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        File tmpDir = new File(musicRoot, ".import-tmp-" + runToken);
        List<File> createdAudioFiles = new ArrayList<>();
        List<MusicLibraryPlan.TrackInfo> stagedTracks = new ArrayList<>();
        AtomicBoolean dbCommitted = new AtomicBoolean(false);
        boolean lockHeld = false;
        int skipped = 0;

        try {
            acquireLibraryLock(lockDir, runToken);
            lockHeld = true;
            ensureDir(musicRoot, 0755);
            Files.createDirectory(tmpDir.toPath());
            chmodSafe(tmpDir, 0700);

            // Track existing filenames per F00..F49 folder to prevent collisions.
            Map<Integer, Set<String>> folderNames = new HashMap<>();
            Random rng = new SecureRandom();
            int folderCursor = rng.nextInt(MusicLibraryPlan.MUSIC_FOLDER_COUNT);

            for (int i = 0; i < uris.size(); i++) {
                Uri uri = uris.get(i);
                String displayName = queryDisplayName(app, uri);
                String containerMime = app.getContentResolver().getType(uri);
                File tempFile = new File(tmpDir, "track_" + i + ".part");
                try {
                    long bytes = copyUriToFile(app, uri, tempFile, home);
                    if (bytes <= 0) {
                        tempFile.delete();
                        skipped++;
                        continue;
                    }
                    ProbeResult probe = probeAudioFile(tempFile, displayName, containerMime);
                    if (probe == null || probe.format == null) {
                        tempFile.delete();
                        skipped++;
                        continue;
                    }
                    int folderIdx = Math.floorMod(folderCursor++, MusicLibraryPlan.MUSIC_FOLDER_COUNT);
                    File folderDir = new File(musicRoot, MusicLibraryPlan.musicFolderName(folderIdx));
                    ensureDir(folderDir, 0755);
                    Set<String> existing = folderNames.computeIfAbsent(folderIdx, k -> listFileNames(folderDir));
                    String deviceName = MusicLibraryPlan.generateDeviceFileName(
                            probe.format.extension, existing, rng);
                    File dest = new File(folderDir, deviceName);
                    if (!tempFile.renameTo(dest)) {
                        tempFile.delete();
                        throw new IOException("failed to move audio file to " + dest);
                    }
                    chmodSafe(dest, 0644);
                    createdAudioFiles.add(dest);

                    stagedTracks.add(new MusicLibraryPlan.TrackInfo(
                            probe.format, folderIdx, deviceName, bytes,
                            probe.title, probe.artist, probe.album, probe.albumArtist,
                            probe.composer, probe.genre, probe.year,
                            probe.trackNumber, probe.trackCount, probe.discNumber, probe.discCount,
                            probe.durationMs,
                            MusicLibraryPlan.computeDurationSamples(probe.durationMs, probe.sampleRate),
                            probe.sampleRate,
                            MusicLibraryPlan.computeBitrateKbps(probe.bitRateBps, bytes, probe.durationMs)));
                } catch (IOException | RuntimeException e) {
                    Log.w(TAG, "music import: skipping " + displayName + ": " + e.getMessage());
                    tempFile.delete();
                    skipped++;
                }
            }

            if (stagedTracks.isEmpty()) {
                toast(app, app.getString(R.string.music_import_none_supported));
                return;
            }

            applyToDatabase(home, liveDb, stagedTracks, runToken, dbCommitted);

            String summary = skipped > 0
                    ? app.getString(R.string.music_import_done_skipped, stagedTracks.size(), skipped)
                    : app.getString(R.string.music_import_done, stagedTracks.size());
            toast(app, summary);
            Log.i(TAG, "music import: imported " + stagedTracks.size()
                    + " track(s), skipped " + skipped);
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, "music import failed", e);
            if (!dbCommitted.get()) {
                for (File f : createdAudioFiles) {
                    if (!f.delete() && f.exists()) {
                        Log.w(TAG, "music import: failed to roll back " + f);
                    }
                }
            }
            toast(app, app.getString(R.string.music_import_failed,
                    e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName()));
        } finally {
            if (tmpDir.exists() && !FirmwareInstall.deleteTree(tmpDir)) {
                Log.w(TAG, "music import: failed to clean up " + tmpDir);
            }
            if (lockHeld) {
                releaseLibraryLock(lockDir, runToken);
            }
        }
    }

    private static void applyToDatabase(File home, File liveDb,
                                        List<MusicLibraryPlan.TrackInfo> tracks,
                                        String runToken, AtomicBoolean dbCommitted)
            throws IOException {
        File dbDir = liveDb.getParentFile();
        File liveWal = new File(dbDir, "MediaLibrary.sqlitedb-wal");
        File liveShm = new File(dbDir, "MediaLibrary.sqlitedb-shm");
        File backupDb = new File(dbDir, "MediaLibrary.sqlitedb.idroid-orig");

        for (int attempt = 1; attempt <= MAX_DB_COMMIT_ATTEMPTS; attempt++) {
            String stageSuffix = runToken + "." + attempt;
            File stagedDb = new File(dbDir, "MediaLibrary.sqlitedb.import." + stageSuffix);
            File stagedWal = new File(stagedDb.getPath() + "-wal");
            File stagedShm = new File(stagedDb.getPath() + "-shm");
            cleanupStagedDb(stagedDb, stagedWal, stagedShm);
            try {
                // Quiesce only this guest's media daemons before snapshotting.
                stopMediaDaemons(home, liveDb);
                DbSnapshot before = DbSnapshot.capture(liveDb, liveWal);

                copyFile(liveDb, stagedDb);
                if (liveWal.isFile() && liveWal.length() > 0) {
                    copyFile(liveWal, stagedWal);
                }

                // Ensure the live DB/WAL did not change while copying the snapshot.
                DbSnapshot afterCopy = DbSnapshot.capture(liveDb, liveWal);
                if (!before.equals(afterCopy)) {
                    Log.i(TAG, "music import: live DB changed during snapshot (attempt "
                            + attempt + "/" + MAX_DB_COMMIT_ATTEMPTS + "), retrying");
                    continue;
                }

                if (!backupDb.exists()) {
                    saveCheckpointedBackup(stagedDb, stagedWal, backupDb, stageSuffix);
                }

                updateStagedDatabase(stagedDb, tracks);

                // Re-quiesce this guest's daemons and verify both lock ownership and
                // snapshot integrity before swapping the staged DB into place.
                stopMediaDaemons(home, liveDb);
                if (!ownsLibraryLock(new File(dbDir, LOCK_DIR_NAME), runToken)) {
                    throw new IOException("lost library import lock before database commit");
                }
                DbSnapshot preSwap = DbSnapshot.capture(liveDb, liveWal);
                if (!before.equals(preSwap)) {
                    Log.i(TAG, "music import: live DB changed during update (attempt "
                            + attempt + "/" + MAX_DB_COMMIT_ATTEMPTS + "), retrying");
                    continue;
                }

                // Rename atomically before unlinking stale WAL/SHM so a rename failure cannot
                // leave the previous live DB paired with a deleted WAL.
                if (!stagedDb.renameTo(liveDb)) {
                    throw new IOException("failed to replace MediaLibrary.sqlitedb");
                }
                dbCommitted.set(true);
                try {
                    liveWal.delete();
                    liveShm.delete();
                    chmodSafe(liveDb, 0600);
                } catch (RuntimeException postErr) {
                    Log.w(TAG, "music import: post-commit cleanup warning", postErr);
                }
                return;
            } finally {
                cleanupStagedDb(stagedDb, stagedWal, stagedShm);
            }
        }
        throw new IOException(
                "Apple Music library changed during import; close Apple Music and retry");
    }

    private static void saveCheckpointedBackup(File stagedDb, File stagedWal,
                                               File backupDb, String suffix) {
        File tmp = new File(backupDb.getPath() + ".tmp." + suffix);
        File tmpWal = new File(tmp.getPath() + "-wal");
        File tmpShm = new File(tmp.getPath() + "-shm");
        cleanupStagedDb(tmp, tmpWal, tmpShm);
        SQLiteDatabase db = null;
        try {
            copyFile(stagedDb, tmp);
            if (stagedWal.isFile() && stagedWal.length() > 0) {
                copyFile(stagedWal, tmpWal);
            }
            db = SQLiteDatabase.openDatabase(tmp.getPath(), null,
                    SQLiteDatabase.OPEN_READWRITE | SQLiteDatabase.NO_LOCALIZED_COLLATORS);
            try (Cursor cp = db.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null)) {
                cp.moveToFirst();
            }
            String integrity = queryString(db, "PRAGMA integrity_check", "error");
            db.close();
            db = null;
            if (!"ok".equalsIgnoreCase(integrity)) {
                Log.w(TAG, "music import: original backup integrity check failed: " + integrity);
                return;
            }
            if (!backupDb.exists() && tmp.renameTo(backupDb)) {
                chmodSafe(backupDb, 0600);
            }
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, "music import: failed to save original MediaLibrary backup", e);
        } finally {
            if (db != null) db.close();
            cleanupStagedDb(tmp, tmpWal, tmpShm);
        }
    }

    private static void updateStagedDatabase(File stagedDb, List<MusicLibraryPlan.TrackInfo> tracks)
            throws IOException {
        SQLiteDatabase db = SQLiteDatabase.openDatabase(
                stagedDb.getPath(), null,
                SQLiteDatabase.OPEN_READWRITE | SQLiteDatabase.NO_LOCALIZED_COLLATORS);
        try {
            int userVersion = (int) queryLong(db, "PRAGMA user_version", 0L);
            if (userVersion < MusicLibraryPlan.MIN_USER_VERSION) {
                throw new IOException("unsupported MediaLibrary schema version " + userVersion);
            }
            Set<String> tables = queryStringSet(db,
                    "SELECT name FROM sqlite_master WHERE type='table'");
            for (String required : MusicLibraryPlan.REQUIRED_TABLES) {
                if (!tables.contains(required)) {
                    throw new IOException("missing MediaLibrary table: " + required);
                }
            }
            boolean hasSupportedTypeCol = hasColumn(db, "item_state", "is_supported_type");

            String dbUuid = queryString(db,
                    "SELECT value FROM _MLDatabaseProperties WHERE key='_UUID'", "");
            long anchor = parseLongOrZero(queryString(db,
                    "SELECT value FROM _MLDatabaseProperties WHERE key='MLSyncClientSyncAnchor'", "0"));

            Map<String, Long> basePathToId = new HashMap<>();
            Set<Long> usedBaseIds = new HashSet<>();
            try (Cursor c = db.rawQuery("SELECT base_location_id, path FROM base_location", null)) {
                while (c.moveToNext()) {
                    long id = c.getLong(0);
                    String path = c.getString(1);
                    usedBaseIds.add(id);
                    if (path != null) basePathToId.put(path, id);
                }
            }

            List<MusicLibraryPlan.SortEntry> existingSortRows = new ArrayList<>();
            try (Cursor c = db.rawQuery(
                    "SELECT name, name_order, name_section, sort_key FROM sort_map", null)) {
                while (c.moveToNext()) {
                    String name = c.getString(0);
                    long order = c.getLong(1);
                    int section = c.getInt(2);
                    byte[] keyBytes;
                    int colType = c.getType(3);
                    if (colType == Cursor.FIELD_TYPE_BLOB) {
                        keyBytes = c.getBlob(3);
                    } else if (colType == Cursor.FIELD_TYPE_STRING) {
                        String raw = c.getString(3);
                        keyBytes = raw != null ? raw.getBytes(StandardCharsets.UTF_8) : new byte[0];
                    } else {
                        keyBytes = new byte[0];
                    }
                    if (name != null) {
                        existingSortRows.add(new MusicLibraryPlan.SortEntry(
                                name, order, section, keyBytes));
                    }
                }
            }

            Map<String, Long> existingItemArtists = loadGroupMap(db,
                    "SELECT item_artist_pid, item_artist FROM item_artist");
            Map<String, Long> existingAlbumArtists = loadGroupMap(db,
                    "SELECT album_artist_pid, album_artist FROM album_artist WHERE sync_id != 0");
            Map<String, Long> existingComposers = loadGroupMap(db,
                    "SELECT composer_pid, composer FROM composer");
            Map<String, Long> existingGenres = loadGroupMap(db,
                    "SELECT genre_id, genre FROM genre");
            Map<String, Long> existingAlbums = new HashMap<>();
            try (Cursor c = db.rawQuery(
                    "SELECT album_pid, album, album_artist_pid FROM album WHERE sync_id != 0", null)) {
                while (c.moveToNext()) {
                    long pid = c.getLong(0);
                    String name = c.getString(1);
                    long artistPid = c.getLong(2);
                    if (name != null) {
                        existingAlbums.put(albumKey(name, artistPid), pid);
                    }
                }
            }

            Set<Long> usedIds = new HashSet<>();
            long maxPid = collectMaxUsedId(db, usedIds);
            MusicLibraryPlan.IdAllocator ids = new MusicLibraryPlan.IdAllocator(maxPid, usedIds);

            long revision = queryLong(db, "SELECT COALESCE(MAX(revision), 0) FROM entity_revision", 0L);
            boolean hasDbInfo = queryLong(db, "SELECT count(*) FROM db_info", 0L) > 0;
            long nowCf = MusicLibraryPlan.toAppleTime(System.currentTimeMillis() / 1000L);
            UnaryOperator<String> transliterator = createTransliterator();

            Set<String> neededSortNames = new LinkedHashSet<>();
            if (!hasDbInfo) neededSortNames.add("Library");
            for (MusicLibraryPlan.TrackInfo tr : tracks) {
                neededSortNames.add(tr.title);
                neededSortNames.add(tr.artist);
                neededSortNames.add(tr.albumArtist);
                neededSortNames.add(tr.album);
                neededSortNames.add(tr.genre);
                if (!tr.composer.isEmpty()) neededSortNames.add(tr.composer);
            }
            MusicLibraryPlan.SortPlan sortPlan = MusicLibraryPlan.planSortMap(
                    existingSortRows, neededSortNames, transliterator);

            db.beginTransaction();
            try {
                applySortPlan(db, sortPlan);

                if (!hasDbInfo) {
                    long dbPid = ids.next();
                    long primaryContPid = ids.next();
                    long[] libSort = sortOrderOf(sortPlan, "Library");
                    ContentValues dbInfo = new ContentValues();
                    dbInfo.put("db_pid", dbPid);
                    dbInfo.put("primary_container_pid", primaryContPid);
                    dbInfo.put("media_folder_url", "file:///var/mobile/Media/");
                    db.insertOrThrow("db_info", null, dbInfo);

                    ContentValues cont = new ContentValues();
                    cont.put("container_pid", primaryContPid);
                    cont.put("distinguished_kind", 0);
                    cont.put("date_created", nowCf);
                    cont.put("date_modified", nowCf);
                    cont.put("orig_date_modified", nowCf);
                    cont.put("name", "Library");
                    cont.put("name_order", libSort[0]);
                    cont.put("is_owner", 1);
                    cont.put("is_editable", 0);
                    cont.put("contained_media_type", MusicLibraryPlan.MEDIA_TYPE_SONG);
                    cont.put("is_hidden", 1);
                    cont.put("keep_local_status", 2);
                    cont.put("sync_id", primaryContPid);
                    cont.put("date_downloaded", nowCf);
                    db.insertOrThrow("container", null, cont);
                    revision = insertRevision(db, revision, primaryContPid,
                            MusicLibraryPlan.REV_CLASS_CONTAINER);
                }

                for (int i = 0; i < tracks.size(); i++) {
                    MusicLibraryPlan.TrackInfo tr = tracks.get(i);
                    long itemPid = ids.next();
                    long ts = nowCf - (tracks.size() - 1 - i);

                    String basePath = MusicLibraryPlan.musicBasePath(tr.folderIndex);
                    boolean hadBase = basePathToId.containsKey(basePath)
                            && basePathToId.get(basePath) >= MusicLibraryPlan.MIN_NON_PURGEABLE_BASE_LOCATION_ID;
                    long baseLocationId = MusicLibraryPlan.allocateBaseLocationId(
                            tr.folderIndex, basePathToId, usedBaseIds);
                    if (!hadBase) {
                        ContentValues bl = new ContentValues();
                        bl.put("base_location_id", baseLocationId);
                        bl.put("path", basePath);
                        db.insertWithOnConflict("base_location", null, bl, SQLiteDatabase.CONFLICT_REPLACE);
                    }

                    long[] titleSort = sortOrderOf(sortPlan, tr.title);
                    long[] artistSort = sortOrderOf(sortPlan, tr.artist);
                    long[] albumArtistSort = sortOrderOf(sortPlan, tr.albumArtist);
                    long[] albumSort = sortOrderOf(sortPlan, tr.album);
                    long[] genreSort = sortOrderOf(sortPlan, tr.genre);
                    long[] composerSort = tr.composer.isEmpty()
                            ? new long[] {0L, 27L}
                            : sortOrderOf(sortPlan, tr.composer);

                    long itemArtistPid = ensureItemArtist(db, tr.artist, itemPid,
                            existingItemArtists, ids, transliterator);
                    if (itemArtistPid < 0) {
                        itemArtistPid = -itemArtistPid;
                        revision = insertRevision(db, revision, itemArtistPid,
                                MusicLibraryPlan.REV_CLASS_ITEM_ARTIST);
                    }

                    long albumArtistPid = ensureAlbumArtist(db, tr.albumArtist, itemPid,
                            albumArtistSort, existingAlbumArtists, ids, transliterator);
                    if (albumArtistPid < 0) {
                        albumArtistPid = -albumArtistPid;
                        revision = insertRevision(db, revision, albumArtistPid,
                                MusicLibraryPlan.REV_CLASS_ALBUM_ARTIST);
                    }

                    long albumPid = ensureAlbum(db, tr.album, albumArtistPid, itemPid, tr.year,
                            existingAlbums, ids, transliterator);
                    if (albumPid < 0) {
                        albumPid = -albumPid;
                        revision = insertRevision(db, revision, albumPid,
                                MusicLibraryPlan.REV_CLASS_ALBUM);
                    }

                    long genreId = ensureGenre(db, tr.genre, itemPid,
                            existingGenres, ids, transliterator);
                    if (genreId < 0) {
                        genreId = -genreId;
                        revision = insertRevision(db, revision, genreId,
                                MusicLibraryPlan.REV_CLASS_GENRE);
                    }

                    long composerPid = 0L;
                    if (!tr.composer.isEmpty()) {
                        composerPid = ensureComposer(db, tr.composer, itemPid,
                                existingComposers, ids, transliterator);
                        if (composerPid < 0) {
                            composerPid = -composerPid;
                            revision = insertRevision(db, revision, composerPid,
                                    MusicLibraryPlan.REV_CLASS_COMPOSER);
                        }
                    }

                    ContentValues item = new ContentValues();
                    item.put("item_pid", itemPid);
                    item.put("media_type", MusicLibraryPlan.MEDIA_TYPE_SONG);
                    item.put("title_order", titleSort[0]);
                    item.put("title_order_section", titleSort[1]);
                    item.put("item_artist_pid", itemArtistPid);
                    item.put("item_artist_order", artistSort[0]);
                    item.put("item_artist_order_section", artistSort[1]);
                    item.put("album_pid", albumPid);
                    item.put("album_order", albumSort[0]);
                    item.put("album_order_section", albumSort[1]);
                    item.put("album_artist_pid", albumArtistPid);
                    item.put("album_artist_order", albumArtistSort[0]);
                    item.put("album_artist_order_section", albumArtistSort[1]);
                    item.put("composer_pid", composerPid);
                    item.put("composer_order", composerSort[0]);
                    item.put("composer_order_section", composerSort[1]);
                    item.put("genre_id", genreId);
                    item.put("genre_order", genreSort[0]);
                    item.put("genre_order_section", genreSort[1]);
                    item.put("disc_number", tr.discNumber);
                    item.put("track_number", tr.trackNumber);
                    item.put("episode_sort_id", tr.trackNumber);
                    item.put("base_location_id", baseLocationId);
                    item.put("remote_location_id", 0);
                    item.put("in_my_library", 1);
                    item.put("date_added", ts);
                    item.put("date_downloaded", ts);
                    db.insertOrThrow("item", null, item);

                    ContentValues extra = new ContentValues();
                    extra.put("item_pid", itemPid);
                    extra.put("title", tr.title);
                    extra.put("sort_title", tr.title);
                    extra.put("disc_count", tr.discCount);
                    extra.put("track_count", tr.trackCount);
                    extra.put("total_time_ms", tr.durationMs);
                    extra.put("year", tr.year);
                    extra.put("location", tr.deviceFileName);
                    extra.put("location_kind_id", tr.format.locationKindId);
                    extra.put("file_size", tr.fileSize);
                    extra.put("date_modified", ts);
                    extra.put("media_kind", MusicLibraryPlan.MEDIA_KIND_SONG);
                    db.insertOrThrow("item_extra", null, extra);

                    ContentValues store = new ContentValues();
                    store.put("item_pid", itemPid);
                    store.put("sync_id", itemPid);
                    store.put("sync_in_my_library", 1);
                    store.put("playback_endpoint_type", 0);
                    store.put("is_protected", 0);
                    store.put("store_kind", 0);
                    db.insertOrThrow("item_store", null, store);

                    ContentValues stats = new ContentValues();
                    stats.put("item_pid", itemPid);
                    stats.put("date_accessed", ts);
                    db.insertOrThrow("item_stats", null, stats);

                    insertItemPidOnly(db, "item_video", itemPid);
                    insertItemPidOnly(db, "chapter", itemPid);
                    insertItemPidOnly(db, "lyrics", itemPid);
                    insertItemPidOnly(db, "item_kvs", itemPid);

                    ContentValues playback = new ContentValues();
                    playback.put("item_pid", itemPid);
                    playback.put("audio_format", tr.format.audioFormat);
                    playback.put("bit_rate", tr.bitRateKbps);
                    playback.put("codec_type", 0);
                    playback.put("codec_subtype", 0);
                    playback.put("data_kind", 0);
                    playback.put("duration", tr.durationSamples);
                    playback.putNull("format");
                    playback.put("sample_rate", (double) tr.sampleRate);
                    db.insertOrThrow("item_playback", null, playback);

                    ContentValues search = new ContentValues();
                    search.put("item_pid", itemPid);
                    search.put("search_title", titleSort[0]);
                    search.put("search_album", albumSort[0]);
                    search.put("search_artist", artistSort[0]);
                    search.put("search_composer", composerSort[0]);
                    search.put("search_album_artist", albumArtistSort[0]);
                    db.insertOrThrow("item_search", null, search);

                    ContentValues state = new ContentValues();
                    state.put("database_id", dbUuid);
                    state.put("persistent_id", itemPid);
                    state.putNull("contained_persistent_id");
                    state.put("sync_id", itemPid);
                    state.putNull("lyrics_adam_id");
                    state.put("exclude_from_shuffle", 0);
                    state.put("is_placeholder", 0);
                    state.put("is_valid_content_type", 1);
                    state.put("is_library_added", 1);
                    state.put("keep_local_enable_state", 0);
                    state.put("keep_local_managed_status", 0);
                    state.put("keep_local_managed_status_reason", 0);
                    state.put("keep_local_constraints", 0);
                    state.put("has_non_purgeable_asset", 1);
                    state.put("media_type", MusicLibraryPlan.MEDIA_TYPE_SONG);
                    if (hasSupportedTypeCol) state.put("is_supported_type", 1);
                    int updated = db.update("item_state", state, "item_pid = ?",
                            new String[] {Long.toString(itemPid)});
                    if (updated == 0) {
                        state.put("item_pid", itemPid);
                        state.put("title", tr.title);
                        state.put("location", tr.deviceFileName);
                        state.put("has_explicit_content", 0);
                        state.put("hls_asset_traits", 0);
                        state.put("playback_endpoint_type", 0);
                        state.put("is_protected", 0);
                        state.put("liked_state", 0);
                        db.insertOrThrow("item_state", null, state);
                    }

                    revision = insertRevision(db, revision, itemPid, MusicLibraryPlan.REV_CLASS_ITEM);
                }

                setDbProperty(db, "MLSyncClientSyncAnchor", Long.toString(anchor + 1L));
                setDbProperty(db, "MLSyncClientLastSyncedRevision", Long.toString(revision));
                setDbProperty(db, "MLSyncClientGenerationID", Long.toString(System.currentTimeMillis()));
                setDbProperty(db, "createdBuiltInSmartPlaylists", "1");
                setDbProperty(db, "autoCreatedSmartPlaylistsDeleted", "1");

                db.setTransactionSuccessful();
            } finally {
                db.endTransaction();
            }

            String integrity = queryString(db, "PRAGMA integrity_check", "error");
            if (!"ok".equalsIgnoreCase(integrity)) {
                throw new IOException("MediaLibrary integrity check failed: " + integrity);
            }
            // Use rawQuery (not execSQL) because PRAGMA wal_checkpoint returns a result row on Android.
            try (Cursor cp = db.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null)) {
                cp.moveToFirst();
            }
        } finally {
            db.close();
        }
    }

    private static long[] sortOrderOf(MusicLibraryPlan.SortPlan plan, String name) {
        MusicLibraryPlan.SortEntry entry = plan.entries.get(name);
        if (entry == null) {
            throw new IllegalStateException("missing planned sort_map entry for " + name);
        }
        return new long[] {entry.nameOrder, entry.nameSection};
    }

    private static void applySortPlan(SQLiteDatabase db, MusicLibraryPlan.SortPlan plan) {
        if (!plan.remappedOrders.isEmpty()) {
            // Two-phase sort_map update avoids UNIQUE(name_order) collisions during rebalance.
            for (int i = 0; i < plan.updatedExisting.size(); i++) {
                ContentValues tmp = new ContentValues();
                tmp.put("name_order", -(i + 1L));
                db.update("sort_map", tmp, "name = ?",
                        new String[] {plan.updatedExisting.get(i).name});
            }
            for (MusicLibraryPlan.SortEntry entry : plan.updatedExisting) {
                ContentValues fin = new ContentValues();
                fin.put("name_order", entry.nameOrder);
                db.update("sort_map", fin, "name = ?", new String[] {entry.name});
            }

            db.execSQL("CREATE TEMP TABLE _idroid_sort_remap("
                    + "old_order INTEGER PRIMARY KEY, new_order INTEGER NOT NULL)");
            try {
                for (Map.Entry<Long, Long> e : plan.remappedOrders.entrySet()) {
                    ContentValues m = new ContentValues();
                    m.put("old_order", e.getKey());
                    m.put("new_order", e.getValue());
                    db.insertOrThrow("_idroid_sort_remap", null, m);
                }
                String[][] refs = {
                        {"item", "title_order"},
                        {"item", "item_artist_order"},
                        {"item", "series_name_order"},
                        {"item", "album_order"},
                        {"item", "album_artist_order"},
                        {"item", "composer_order"},
                        {"item", "genre_order"},
                        {"item_search", "search_title"},
                        {"item_search", "search_album"},
                        {"item_search", "search_artist"},
                        {"item_search", "search_composer"},
                        {"item_search", "search_album_artist"},
                        {"container", "name_order"},
                        {"album_artist", "sort_order"},
                        {"album_artist", "name_order"},
                };
                for (String[] ref : refs) {
                    if (hasColumn(db, ref[0], ref[1])) {
                        db.execSQL("UPDATE " + ref[0] + " SET " + ref[1]
                                + " = (SELECT new_order FROM _idroid_sort_remap"
                                + " WHERE old_order = " + ref[1] + ")"
                                + " WHERE " + ref[1]
                                + " IN (SELECT old_order FROM _idroid_sort_remap)");
                    }
                }
            } finally {
                db.execSQL("DROP TABLE IF EXISTS _idroid_sort_remap");
            }
        }

        for (MusicLibraryPlan.SortEntry entry : plan.inserted) {
            ContentValues v = new ContentValues();
            v.put("name", entry.name);
            v.put("name_order", entry.nameOrder);
            v.put("name_section", entry.nameSection);
            v.put("sort_key", entry.sortKey);
            db.insertOrThrow("sort_map", null, v);
        }
    }

    /** Returns positive existing PID, or negated newly inserted PID so caller logs revision. */
    private static long ensureItemArtist(SQLiteDatabase db, String name, long repItemPid,
                                         Map<String, Long> existing, MusicLibraryPlan.IdAllocator ids,
                                         UnaryOperator<String> transliterator) {
        String key = MusicLibraryPlan.groupLookupKey(name);
        Long pid = existing.get(key);
        if (pid != null) return pid;
        long created = ids.next();
        ContentValues v = new ContentValues();
        v.put("item_artist_pid", created);
        v.put("item_artist", name);
        v.put("sort_item_artist", name);
        v.put("grouping_key", MusicLibraryPlan.groupingKeyBytes(name, transliterator));
        v.put("representative_item_pid", repItemPid);
        v.put("sync_id", 0);
        db.insertOrThrow("item_artist", null, v);
        existing.put(key, created);
        return -created;
    }

    private static long ensureAlbumArtist(SQLiteDatabase db, String name, long repItemPid,
                                          long[] sort, Map<String, Long> existing,
                                          MusicLibraryPlan.IdAllocator ids,
                                          UnaryOperator<String> transliterator) {
        String key = MusicLibraryPlan.groupLookupKey(name);
        Long pid = existing.get(key);
        if (pid != null) return pid;
        long created = ids.next();
        ContentValues v = new ContentValues();
        v.put("album_artist_pid", created);
        v.put("album_artist", name);
        v.put("sort_album_artist", name);
        v.put("grouping_key", MusicLibraryPlan.groupingKeyBytes(name, transliterator));
        v.put("representative_item_pid", repItemPid);
        v.put("sync_id", created);
        v.put("sort_order", sort[0]);
        v.put("sort_order_section", sort[1]);
        v.put("name_order", sort[0]);
        db.insertOrThrow("album_artist", null, v);
        existing.put(key, created);
        return -created;
    }

    private static long ensureAlbum(SQLiteDatabase db, String name, long albumArtistPid,
                                    long repItemPid, int year, Map<String, Long> existing,
                                    MusicLibraryPlan.IdAllocator ids,
                                    UnaryOperator<String> transliterator) {
        String key = albumKey(name, albumArtistPid);
        Long pid = existing.get(key);
        if (pid != null) return pid;
        long created = ids.next();
        ContentValues v = new ContentValues();
        v.put("album_pid", created);
        v.put("album", name);
        v.put("sort_album", name);
        v.put("album_artist_pid", albumArtistPid);
        v.put("representative_item_pid", repItemPid);
        v.put("grouping_key", MusicLibraryPlan.groupingKeyBytes(name, transliterator));
        v.put("album_year", year);
        v.put("keep_local_status", 2);
        v.put("sync_id", created);
        db.insertOrThrow("album", null, v);
        existing.put(key, created);
        return -created;
    }

    private static long ensureGenre(SQLiteDatabase db, String name, long repItemPid,
                                    Map<String, Long> existing, MusicLibraryPlan.IdAllocator ids,
                                    UnaryOperator<String> transliterator) {
        String key = MusicLibraryPlan.groupLookupKey(name);
        Long id = existing.get(key);
        if (id != null) return id;
        long created = ids.next();
        ContentValues v = new ContentValues();
        v.put("genre_id", created);
        v.put("genre", name);
        v.put("grouping_key", MusicLibraryPlan.groupingKeyBytes(name, transliterator));
        v.put("representative_item_pid", repItemPid);
        v.put("sync_id", 0);
        db.insertOrThrow("genre", null, v);
        existing.put(key, created);
        return -created;
    }

    private static long ensureComposer(SQLiteDatabase db, String name, long repItemPid,
                                       Map<String, Long> existing, MusicLibraryPlan.IdAllocator ids,
                                       UnaryOperator<String> transliterator) {
        String key = MusicLibraryPlan.groupLookupKey(name);
        Long pid = existing.get(key);
        if (pid != null) return pid;
        long created = ids.next();
        ContentValues v = new ContentValues();
        v.put("composer_pid", created);
        v.put("composer", name);
        v.put("sort_composer", name);
        v.put("grouping_key", MusicLibraryPlan.groupingKeyBytes(name, transliterator));
        v.put("representative_item_pid", repItemPid);
        v.put("sync_id", 0);
        db.insertOrThrow("composer", null, v);
        existing.put(key, created);
        return -created;
    }

    private static String albumKey(String albumName, long albumArtistPid) {
        return albumArtistPid + "\0" + MusicLibraryPlan.groupLookupKey(albumName);
    }

    private static void insertItemPidOnly(SQLiteDatabase db, String table, long itemPid) {
        ContentValues v = new ContentValues();
        v.put("item_pid", itemPid);
        db.insertOrThrow(table, null, v);
    }

    private static long insertRevision(SQLiteDatabase db, long currentRev, long entityPid,
                                       int entityClass) {
        long next = currentRev + 1L;
        ContentValues v = new ContentValues();
        v.put("revision", next);
        v.put("entity_pid", entityPid);
        v.put("deleted", 0);
        v.put("class", entityClass);
        v.put("revision_type", 0);
        db.insertWithOnConflict("entity_revision", null, v, SQLiteDatabase.CONFLICT_REPLACE);
        return next;
    }

    private static void setDbProperty(SQLiteDatabase db, String key, String value) {
        ContentValues v = new ContentValues();
        v.put("key", key);
        v.put("value", value);
        db.insertWithOnConflict("_MLDatabaseProperties", null, v, SQLiteDatabase.CONFLICT_REPLACE);
    }

    private static UnaryOperator<String> createTransliterator() {
        if (Build.VERSION.SDK_INT >= 29) {
            try {
                Transliterator tr = Transliterator.getInstance("Any-Latin; Latin-ASCII; Lower()");
                return tr::transliterate;
            } catch (RuntimeException e) {
                Log.w(TAG, "music import: ICU transliterator unavailable", e);
            }
        }
        return null;
    }

    /**
     * Stops iOS media/playback daemons belonging ONLY to the selected guest root ({@code home/root})
     * or holding open descriptors to {@code liveDb} (or its WAL/SHM).
     */
    private static void stopMediaDaemons(File home, File liveDb) {
        File[] entries = new File("/proc").listFiles();
        if (entries == null) return;
        int self = Process.myPid();
        int uid = Process.myUid();
        String targetRoot = canonicalPathSafe(new File(home, "root"));
        String targetDb = canonicalPathSafe(liveDb);
        List<Integer> killed = new ArrayList<>();

        for (File entry : entries) {
            int pid;
            try {
                pid = Integer.parseInt(entry.getName());
            } catch (NumberFormatException e) {
                continue;
            }
            if (pid == self) continue;
            // Same UID pre-filter as Kernel.killAll() to avoid EACCES cost on other apps' /proc entries.
            try {
                if (Os.stat(entry.getPath()).st_uid != uid) continue;
            } catch (ErrnoException e) {
                continue;
            }
            try {
                String exe = Os.readlink("/proc/" + pid + "/exe");
                if (!exe.endsWith("/libikernel.so") && !exe.endsWith("/ikernel")) continue;
            } catch (ErrnoException e) {
                continue;
            }
            String procRoot = readProcessGuestRoot(entry);
            boolean sameGuest = targetRoot.equals(procRoot);
            String comm = readFirstLine(new File(entry, "comm"));
            boolean match = (sameGuest && MusicLibraryPlan.MEDIA_DAEMON_COMMS.contains(comm))
                    || processHoldsTargetDb(entry, targetDb);
            if (match) {
                Process.killProcess(pid);
                killed.add(pid);
            }
        }

        if (killed.isEmpty()) return;
        long deadline = SystemClock.uptimeMillis() + DAEMON_EXIT_WAIT_MS;
        for (int pid : killed) {
            while (new File("/proc/" + pid).exists() && SystemClock.uptimeMillis() < deadline) {
                SystemClock.sleep(50);
            }
        }
    }

    private static String readProcessGuestRoot(File procDir) {
        byte[] cmdline = readBytesSafe(new File(procDir, "cmdline"));
        if (cmdline == null || cmdline.length == 0) return "";
        String cwd = null;
        try {
            cwd = Os.readlink(new File(procDir, "cwd").getPath());
        } catch (ErrnoException e) {
            // ignore; absolute --root does not need cwd
        }
        String rawRoot = MusicLibraryPlan.extractRootFromCmdline(cmdline, cwd);
        return rawRoot != null ? canonicalPathSafe(new File(rawRoot)) : "";
    }

    private static boolean processHoldsTargetDb(File procDir, String targetDbCanonical) {
        File[] fds = new File(procDir, "fd").listFiles();
        if (fds == null) return false;
        for (File fd : fds) {
            try {
                String target = Os.readlink(fd.getPath());
                String clean = MusicLibraryPlan.stripDeletedSuffix(target);
                String canon = canonicalPathSafe(new File(clean));
                if (MusicLibraryPlan.matchesTargetDbPath(canon, targetDbCanonical)) {
                    return true;
                }
            } catch (ErrnoException e) {
                // fd closed meanwhile
            }
        }
        return false;
    }

    private static final class FileFingerprint {
        static final FileFingerprint ABSENT = new FileFingerprint(false, 0L, 0L, 0L, 0L, "");
        final boolean exists;
        final long dev, ino, size, mtimeSec;
        final String sha256;

        FileFingerprint(boolean exists, long dev, long ino, long size, long mtimeSec, String sha256) {
            this.exists = exists;
            this.dev = dev;
            this.ino = ino;
            this.size = size;
            this.mtimeSec = mtimeSec;
            this.sha256 = sha256;
        }

        static FileFingerprint capture(File f) throws IOException {
            if (!f.exists()) return ABSENT;
            StructStat st;
            try {
                st = Os.stat(f.getPath());
            } catch (ErrnoException e) {
                if (!f.exists()) return ABSENT;
                throw new IOException("stat failed for " + f.getName(), e);
            }
            String hash = sha256File(f);
            return new FileFingerprint(true, st.st_dev, st.st_ino, st.st_size, st.st_mtime, hash);
        }

        @Override
        public boolean equals(Object o) {
            if (!(o instanceof FileFingerprint)) return false;
            FileFingerprint other = (FileFingerprint) o;
            return exists == other.exists
                    && dev == other.dev
                    && ino == other.ino
                    && size == other.size
                    && mtimeSec == other.mtimeSec
                    && Objects.equals(sha256, other.sha256);
        }

        @Override
        public int hashCode() {
            return Objects.hash(exists, dev, ino, size, mtimeSec, sha256);
        }
    }

    private static final class DbSnapshot {
        final FileFingerprint db;
        final FileFingerprint wal;

        DbSnapshot(FileFingerprint db, FileFingerprint wal) {
            this.db = db;
            this.wal = wal;
        }

        static DbSnapshot capture(File liveDb, File liveWal) throws IOException {
            return new DbSnapshot(FileFingerprint.capture(liveDb), FileFingerprint.capture(liveWal));
        }

        @Override
        public boolean equals(Object o) {
            if (!(o instanceof DbSnapshot)) return false;
            DbSnapshot other = (DbSnapshot) o;
            return db.equals(other.db) && wal.equals(other.wal);
        }

        @Override
        public int hashCode() {
            return Objects.hash(db, wal);
        }
    }

    private static void acquireLibraryLock(File lockDir, String token) throws IOException {
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                Files.createDirectory(lockDir.toPath());
                File owner = new File(lockDir, "owner");
                String line = "android:" + Process.myPid() + ":"
                        + (System.currentTimeMillis() / 1000L) + ":" + token + "\n";
                try (FileOutputStream out = new FileOutputStream(owner)) {
                    out.write(line.getBytes(StandardCharsets.UTF_8));
                }
                return;
            } catch (FileAlreadyExistsException e) {
                if (attempt == 0 && isStaleLock(lockDir)) {
                    FirmwareInstall.deleteTree(lockDir);
                    continue;
                }
                throw new IOException("another music import is already in progress");
            }
        }
        throw new IOException("another music import is already in progress");
    }

    private static boolean isStaleLock(File lockDir) {
        File ownerFile = new File(lockDir, "owner");
        String owner = readFirstLine(ownerFile);
        if (owner.isEmpty()) {
            long ageMs = System.currentTimeMillis() - lockDir.lastModified();
            return ageMs > OWNERLESS_LOCK_STALE_MS;
        }
        String[] parts = owner.split(":");
        if (parts.length >= 4 && "android".equals(parts[0])) {
            try {
                int pid = Integer.parseInt(parts[1]);
                File proc = new File("/proc/" + pid);
                if (!proc.exists()) return true;
                return Os.stat(proc.getPath()).st_uid != Process.myUid();
            } catch (NumberFormatException | ErrnoException e) {
                return true;
            }
        }
        if (parts.length >= 5 && "cli".equals(parts[0])) {
            try {
                long ts = Long.parseLong(parts[3]);
                long leaseSec = Math.max(ts, ownerFile.lastModified() / 1000L);
                return (System.currentTimeMillis() / 1000L) - leaseSec > CLI_LOCK_STALE_SECONDS;
            } catch (NumberFormatException e) {
                return false;
            }
        }
        return false;
    }

    private static boolean ownsLibraryLock(File lockDir, String token) {
        return readFirstLine(new File(lockDir, "owner")).endsWith(":" + token);
    }

    private static void releaseLibraryLock(File lockDir, String token) {
        if (ownsLibraryLock(lockDir, token)) {
            FirmwareInstall.deleteTree(lockDir);
        }
    }

    private static final class ProbeResult {
        final MusicLibraryPlan.Format format;
        final String title, artist, album, albumArtist, composer, genre;
        final int year, trackNumber, trackCount, discNumber, discCount, sampleRate;
        final double durationMs;
        final long bitRateBps;

        ProbeResult(MusicLibraryPlan.Format format, String title, String artist, String album,
                    String albumArtist, String composer, String genre, int year,
                    int trackNumber, int trackCount, int discNumber, int discCount,
                    double durationMs, int sampleRate, long bitRateBps) {
            this.format = format;
            this.title = title;
            this.artist = artist;
            this.album = album;
            this.albumArtist = albumArtist;
            this.composer = composer;
            this.genre = genre;
            this.year = year;
            this.trackNumber = trackNumber;
            this.trackCount = trackCount;
            this.discNumber = discNumber;
            this.discCount = discCount;
            this.durationMs = durationMs;
            this.sampleRate = sampleRate;
            this.bitRateBps = bitRateBps;
        }
    }

    private static ProbeResult probeAudioFile(File file, String displayName, String containerMime) {
        String extractorMime = null;
        int sampleRate = 0;
        long extractorBitrate = 0L;
        double extractorDurationMs = 0.0;

        MediaExtractor extractor = new MediaExtractor();
        try {
            extractor.setDataSource(file.getPath());
            if (extractor.getPsshInfo() != null && !extractor.getPsshInfo().isEmpty()) {
                return null;  // DRM-protected
            }
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat fmt = extractor.getTrackFormat(i);
                String mime = fmt.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) {
                    extractorMime = mime;
                    if (fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                        sampleRate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE);
                    }
                    if (fmt.containsKey(MediaFormat.KEY_BIT_RATE)) {
                        extractorBitrate = fmt.getInteger(MediaFormat.KEY_BIT_RATE);
                    }
                    if (fmt.containsKey(MediaFormat.KEY_DURATION)) {
                        extractorDurationMs = fmt.getLong(MediaFormat.KEY_DURATION) / 1000.0;
                    }
                    break;
                }
            }
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, "music import: MediaExtractor failed for " + displayName + ": " + e.getMessage());
        } finally {
            extractor.release();
        }

        MusicLibraryPlan.Format format = MusicLibraryPlan.Format.detect(
                displayName, extractorMime, containerMime);
        if (format == null) return null;

        String rawTitle = null, rawArtist = null, rawAlbum = null, rawAlbumArtist = null;
        String rawComposer = null, rawGenre = null, rawYear = null, rawDate = null;
        String rawTrack = null, rawDisc = null;
        double retrieverDurationMs = 0.0;
        long retrieverBitrate = 0L;

        MediaMetadataRetriever mmr = new MediaMetadataRetriever();
        try {
            mmr.setDataSource(file.getPath());
            rawTitle = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE);
            rawArtist = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST);
            rawAlbum = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM);
            rawAlbumArtist = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST);
            rawComposer = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_COMPOSER);
            rawGenre = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_GENRE);
            rawYear = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_YEAR);
            rawDate = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DATE);
            rawTrack = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_CD_TRACK_NUMBER);
            rawDisc = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DISC_NUMBER);
            retrieverDurationMs = parseLongOrZero(
                    mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION));
            retrieverBitrate = parseLongOrZero(
                    mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE));
        } catch (RuntimeException e) {
            Log.w(TAG, "music import: MediaMetadataRetriever failed for " + displayName, e);
        } finally {
            try {
                mmr.release();
            } catch (IOException | RuntimeException e) {
                // ignore
            }
        }

        if (extractorMime == null && retrieverDurationMs <= 0.0) {
            return null;  // unreadable or non-audio file with a spoofed extension
        }

        String title = MusicLibraryPlan.normalizeTitle(rawTitle, displayName);
        String artist = MusicLibraryPlan.normalizeTag(rawArtist, "Unknown Artist");
        String albumArtist = MusicLibraryPlan.normalizeTag(rawAlbumArtist, artist);
        String album = MusicLibraryPlan.normalizeTag(rawAlbum, "Unknown Album");
        String composer = MusicLibraryPlan.normalizeTag(rawComposer, "");
        String genre = MusicLibraryPlan.normalizeTag(rawGenre, "Music");
        int year = MusicLibraryPlan.parseYear(rawYear);
        if (year == 0) year = MusicLibraryPlan.parseYear(rawDate);
        int[] trackPair = MusicLibraryPlan.parseTrackOrDisc(rawTrack);
        int[] discPair = MusicLibraryPlan.parseTrackOrDisc(rawDisc);
        double durationMs = extractorDurationMs > 0.0 ? extractorDurationMs : retrieverDurationMs;
        long bitrateBps = extractorBitrate > 0 ? extractorBitrate : retrieverBitrate;

        return new ProbeResult(format, title, artist, album, albumArtist, composer, genre,
                year, trackPair[0], trackPair[1],
                discPair[0] > 0 ? discPair[0] : 1, discPair[1] > 0 ? discPair[1] : 1,
                durationMs, sampleRate > 0 ? sampleRate : 44100, bitrateBps);
    }

    private static long copyUriToFile(Context app, Uri uri, File dest, File spaceAnchor)
            throws IOException {
        long declaredSize = queryFileSize(app, uri);
        StatFs fs = new StatFs(spaceAnchor.getPath());
        long avail = fs.getAvailableBytes();
        if (declaredSize > 0 && avail < declaredSize + MIN_FREE_HEADROOM_BYTES) {
            throw new IOException("not enough storage space");
        }
        if (avail < MIN_FREE_HEADROOM_BYTES) {
            throw new IOException("not enough storage space");
        }
        long total = 0L;
        try (InputStream in = app.getContentResolver().openInputStream(uri)) {
            if (in == null) throw new IOException("cannot open selected file");
            try (OutputStream out = new FileOutputStream(dest)) {
                byte[] buf = new byte[65536];
                for (int n; (n = in.read(buf)) > 0; ) {
                    out.write(buf, 0, n);
                    total += n;
                }
            }
        }
        return total;
    }

    private static String queryDisplayName(Context app, Uri uri) {
        try (Cursor c = app.getContentResolver().query(
                uri, new String[] {OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                String name = c.getString(0);
                if (name != null && !name.trim().isEmpty()) return name.trim();
            }
        } catch (RuntimeException e) {
            // fallback below
        }
        String last = uri.getLastPathSegment();
        return last != null ? last : "track";
    }

    private static long queryFileSize(Context app, Uri uri) {
        try (Cursor c = app.getContentResolver().query(
                uri, new String[] {OpenableColumns.SIZE}, null, null, null)) {
            if (c != null && c.moveToFirst() && !c.isNull(0)) {
                return c.getLong(0);
            }
        } catch (RuntimeException e) {
            // unknown
        }
        return -1L;
    }

    private static Map<String, Long> loadGroupMap(SQLiteDatabase db, String sql) {
        Map<String, Long> map = new HashMap<>();
        try (Cursor c = db.rawQuery(sql, null)) {
            while (c.moveToNext()) {
                long pid = c.getLong(0);
                String name = c.getString(1);
                if (name != null) {
                    map.putIfAbsent(MusicLibraryPlan.groupLookupKey(name), pid);
                }
            }
        }
        return map;
    }

    private static long collectMaxUsedId(SQLiteDatabase db, Set<Long> usedIds) {
        long max = 0L;
        String[] queries = new String[] {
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
                "SELECT db_pid FROM db_info",
                "SELECT primary_container_pid FROM db_info WHERE primary_container_pid IS NOT NULL",
        };
        for (String sql : queries) {
            try (Cursor c = db.rawQuery(sql, null)) {
                while (c.moveToNext()) {
                    long id = c.getLong(0);
                    usedIds.add(id);
                    if (id > max) max = id;
                }
            }
        }
        return max;
    }

    private static boolean hasColumn(SQLiteDatabase db, String table, String column) {
        try (Cursor c = db.rawQuery("PRAGMA table_info(" + table + ")", null)) {
            while (c.moveToNext()) {
                if (column.equals(c.getString(1))) return true;
            }
        }
        return false;
    }

    private static Set<String> queryStringSet(SQLiteDatabase db, String sql) {
        Set<String> out = new HashSet<>();
        try (Cursor c = db.rawQuery(sql, null)) {
            while (c.moveToNext()) {
                String v = c.getString(0);
                if (v != null) out.add(v);
            }
        }
        return out;
    }

    private static long queryLong(SQLiteDatabase db, String sql, long fallback) {
        try (Cursor c = db.rawQuery(sql, null)) {
            return c.moveToFirst() && !c.isNull(0) ? c.getLong(0) : fallback;
        }
    }

    private static String queryString(SQLiteDatabase db, String sql, String fallback) {
        try (Cursor c = db.rawQuery(sql, null)) {
            if (c.moveToFirst() && !c.isNull(0)) {
                String v = c.getString(0);
                return v != null ? v : fallback;
            }
            return fallback;
        }
    }

    private static long parseLongOrZero(String s) {
        if (s == null) return 0L;
        try {
            return Long.parseLong(s.trim());
        } catch (NumberFormatException e) {
            return 0L;
        }
    }

    private static Set<String> listFileNames(File dir) {
        Set<String> out = new HashSet<>();
        String[] names = dir.list();
        if (names != null) {
            for (String n : names) out.add(n);
        }
        return out;
    }

    private static void ensureDir(File dir, int mode) throws IOException {
        if (!dir.isDirectory() && !dir.mkdirs()) {
            throw new IOException("cannot create directory " + dir);
        }
        chmodSafe(dir, mode);
    }

    private static void chmodSafe(File f, int mode) {
        try {
            Os.chmod(f.getPath(), mode);
        } catch (ErrnoException e) {
            Log.w(TAG, "music import: chmod failed on " + f, e);
        }
    }

    private static void copyFile(File src, File dst) throws IOException {
        try (InputStream in = new FileInputStream(src);
             OutputStream out = new FileOutputStream(dst)) {
            byte[] buf = new byte[65536];
            for (int n; (n = in.read(buf)) > 0; ) {
                out.write(buf, 0, n);
            }
        }
    }

    private static void cleanupStagedDb(File... files) {
        for (File f : files) {
            if (f != null && f.exists()) f.delete();
        }
    }

    private static String canonicalPathSafe(File f) {
        try {
            return f.getCanonicalPath();
        } catch (IOException e) {
            File parent = f.getParentFile();
            if (parent != null) {
                try {
                    return new File(parent.getCanonicalFile(), f.getName()).getPath();
                } catch (IOException ignored) {
                    // fall through
                }
            }
            return f.getAbsolutePath();
        }
    }

    private static byte[] readBytesSafe(File f) {
        try (InputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[4096];
            int total = 0;
            byte[] out = new byte[0];
            for (int n; (n = in.read(buf)) > 0; ) {
                out = Arrays.copyOf(out, total + n);
                System.arraycopy(buf, 0, out, total, n);
                total += n;
            }
            return out;
        } catch (IOException e) {
            return null;
        }
    }

    private static String sha256File(File f) throws IOException {
        MessageDigest md;
        try {
            md = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IOException("SHA-256 unavailable", e);
        }
        try (InputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[65536];
            for (int n; (n = in.read(buf)) > 0; ) {
                md.update(buf, 0, n);
            }
        }
        byte[] digest = md.digest();
        StringBuilder hex = new StringBuilder(digest.length * 2);
        for (byte b : digest) {
            hex.append(Character.forDigit((b >>> 4) & 0xF, 16));
            hex.append(Character.forDigit(b & 0xF, 16));
        }
        return hex.toString();
    }

    private static String readFirstLine(File f) {
        try (BufferedReader r = new BufferedReader(new FileReader(f))) {
            String line = r.readLine();
            return line != null ? line.trim() : "";
        } catch (IOException e) {
            return "";
        }
    }
}
