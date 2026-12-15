// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import android.content.Context;
import android.content.ContextWrapper;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Files;

/** Run with app_process. Only the lengths of these sparse files matter; no IPSW or network. */
public final class FirmwareReadyTest {
    private static void length(File file, long size) throws IOException {
        try (RandomAccessFile f = new RandomAccessFile(file, "rw")) {
            f.setLength(size);
        }
    }

    private static void expect(Context c, String what, boolean ready, long have) {
        boolean actual = FirmwareDownload.downloaded(c);
        long bytes = FirmwareDownload.have(c);
        if (actual != ready || bytes != have)
            throw new AssertionError(what + ": ready=" + actual + ", have=" + bytes + ", expected " + ready + "/" + have);
    }

    private static void check(Context c, Device d, long... inflated) throws IOException {
        Device.select(c, d);
        if (Device.current(c) != d || !FirmwareDownload.dir(c).mkdir()) throw new AssertionError(d);
        File tree = FirmwareDownload.file(c, d.members[0]);
        if (FirmwareDownload.hasFiles(c)) throw new AssertionError("empty firmware directory");
        for (boolean directory : new boolean[] {false, true}) {
            if (!directory) length(tree, 1);
            else if (!tree.mkdir()) throw new AssertionError(tree);
            expect(c, "invalid file only", false, 0);
            if (!FirmwareDownload.hasFiles(c)) throw new AssertionError("no cleanup offered");
            FirmwareDownload.delete(c);
            if (FirmwareDownload.hasFiles(c)) throw new AssertionError("cleanup failed");
        }
        long total = d.downloadTotal();
        for (int i = 0; i < d.members.length; i++)
            length(FirmwareDownload.file(c, d.members[i]), i < inflated.length ? inflated[i] : d.sizes[i]);
        expect(c, d.model, true, total);
        for (int i = 0; i < d.members.length; i++) {
            File f = FirmwareDownload.file(c, d.members[i]);
            long size = f.length(), rest = total - d.sizes[i];
            length(f, size - 1);
            expect(c, "short " + f.getName(), false, rest);
            File part = new File(f + ".part");
            length(part, 17);
            expect(c, "resume " + f.getName(), false, rest + 17);
            if (!part.delete()) throw new AssertionError(part);
            length(f, size + 1);
            expect(c, "long " + f.getName(), false, rest);
            if (!f.delete() || !f.mkdir()) throw new AssertionError(f);
            expect(c, "directory " + f.getName(), false, rest);
            if (!f.delete()) throw new AssertionError(f);
            length(f, size);
            expect(c, "replaced " + f.getName(), true, total);
        }
    }

    public static void main(String[] args) throws IOException {
        File home = Files.createTempDirectory("ready").toFile();
        Context c = new ContextWrapper(null) {
            @Override public Context getApplicationContext() { return this; }
            @Override public File getFilesDir() { return home; }
        };
        try {
            // Unpacked sizes from tools/fwprep/install.go, not the ZIP transfer sizes.
            check(c, Device.PHONE, 51568);
            check(c, Device.WATCH, 39613);
            check(c, Device.PAD, 40079);
            check(c, Device.MAC, 43208, 54525952);
            System.out.println("FirmwareReadyTest passed");
        } finally {
            FirmwareInstall.deleteTree(home);
        }
    }
}
