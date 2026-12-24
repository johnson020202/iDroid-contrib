// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.List;

/**
 * Single-segment, symlink-free resolution inside {@link LogProvider}'s archive directory.
 * Kept free of Android framework imports so host JVM tests can verify confinement directly.
 */
final class LogPath {
    private LogPath() { }

    static File resolve(File dir, List<String> segments) throws FileNotFoundException {
        if (dir == null || segments == null || segments.size() != 1) {
            throw new FileNotFoundException("invalid log archive path");
        }
        String name = segments.get(0);
        if (name == null || name.isEmpty() || name.startsWith(".")
                || name.indexOf('/') >= 0 || name.indexOf('\\') >= 0 || name.indexOf('\0') >= 0) {
            throw new FileNotFoundException("invalid log archive name");
        }
        Path basePath = dir.toPath();
        if (!Files.isDirectory(basePath, LinkOption.NOFOLLOW_LINKS)) {
            throw new FileNotFoundException(name);
        }
        File file = new File(dir, name);
        Path filePath = file.toPath();
        if (!Files.isRegularFile(filePath, LinkOption.NOFOLLOW_LINKS)) {
            throw new FileNotFoundException(name);
        }
        try {
            String baseCanon = RealPath.canonical(dir);
            String fileCanon = RealPath.canonical(file);
            String prefix = baseCanon.endsWith(File.separator) ? baseCanon : baseCanon + File.separator;
            if (!fileCanon.startsWith(prefix)) {
                throw new FileNotFoundException(name);
            }
        } catch (IOException e) {
            throw new FileNotFoundException(name);
        }
        return file;
    }
}
