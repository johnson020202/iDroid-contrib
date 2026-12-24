// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.io.File;
import java.io.FileNotFoundException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

public final class LogProviderTest {
    private static void expectRejected(File dir, List<String> segments, String label) {
        try {
            File got = LogPath.resolve(dir, segments);
            throw new AssertionError(label + " unexpectedly resolved to " + got);
        } catch (FileNotFoundException expected) {
            // expected
        }
    }

    private static void deleteTree(Path root) throws Exception {
        try (Stream<Path> walk = Files.walk(root)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (Exception ignored) {
                }
            });
        }
    }

    public static void main(String[] args) throws Exception {
        Path tmp = Files.createTempDirectory("log-provider-test").toRealPath();
        try {
            Path logs = Files.createDirectory(tmp.resolve("logs"));
            Path outside = Files.createDirectory(tmp.resolve("outside"));
            Path secret = Files.write(outside.resolve("secret.zip"), "secret".getBytes(StandardCharsets.UTF_8));
            Path valid = Files.write(logs.resolve("report.zip"), "ok".getBytes(StandardCharsets.UTF_8));
            Files.createDirectories(logs.resolve("sub"));
            Files.write(logs.resolve("sub/nested.zip"), "nested".getBytes(StandardCharsets.UTF_8));
            Files.write(logs.resolve(".hidden.zip"), "hidden".getBytes(StandardCharsets.UTF_8));
            Files.createSymbolicLink(logs.resolve("ext-link.zip"), secret);
            Files.createSymbolicLink(logs.resolve("in-link.zip"), valid.getFileName());
            Path linkedDir = Files.createSymbolicLink(tmp.resolve("linked-logs"), logs);

            File logsDir = logs.toFile();
            File resolved = LogPath.resolve(logsDir, Collections.singletonList("report.zip"));
            if (!resolved.toPath().toRealPath().equals(valid)) {
                throw new AssertionError("expected " + valid + ", got " + resolved);
            }

            expectRejected(null, Collections.singletonList("report.zip"), "null dir");
            expectRejected(logsDir, null, "null segments");
            expectRejected(logsDir, Collections.emptyList(), "empty segments");
            expectRejected(logsDir, Collections.singletonList(null), "null segment");
            expectRejected(logsDir, Collections.singletonList(""), "empty name");
            expectRejected(logsDir, Collections.singletonList("."), "dot");
            expectRejected(logsDir, Collections.singletonList(".."), "dotdot");
            expectRejected(logsDir, Collections.singletonList(".hidden.zip"), "hidden file");
            expectRejected(logsDir, Collections.singletonList("missing.zip"), "missing file");
            expectRejected(logsDir, Collections.singletonList("sub"), "directory");
            expectRejected(logsDir, Collections.singletonList("a/report.zip"), "slash in segment");
            expectRejected(logsDir, Collections.singletonList("..\\outside\\secret.zip"), "backslash in segment");
            expectRejected(logsDir, Collections.singletonList("report.zip\0extra"), "NUL in segment");
            expectRejected(logsDir, Arrays.asList("sub", "nested.zip"), "multi-segment nested");
            expectRejected(logsDir, Arrays.asList("ignored", "report.zip"), "multi-segment trailing valid name");
            expectRejected(logsDir, Collections.singletonList("ext-link.zip"), "external symlink");
            expectRejected(logsDir, Collections.singletonList("in-link.zip"), "relative in-dir symlink");
            expectRejected(linkedDir.toFile(), Collections.singletonList("report.zip"), "symlinked logs dir");

            System.out.println("LogProviderTest OK");
        } finally {
            deleteTree(tmp);
        }
    }
}
