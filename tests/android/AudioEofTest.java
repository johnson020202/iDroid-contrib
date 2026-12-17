// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructPollfd;

import java.io.File;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** Run with a writable java.io.tmpdir and working audio output. All PCM is silent. */
public final class AudioEofTest {
    private static void burst(boolean eof) throws Exception {
        java.util.concurrent.atomic.AtomicInteger transitions = new java.util.concurrent.atomic.AtomicInteger();
        AudioLink link = new AudioLink(transitions::incrementAndGet);
        File path = File.createTempFile("audio", ".sock");
        if (!path.delete()) throw new AssertionError("cannot prepare socket path");
        try (LocalSocket listener = new LocalSocket(LocalSocket.SOCKET_STREAM)) {
            listener.bind(new LocalSocketAddress(path.getPath(), LocalSocketAddress.Namespace.FILESYSTEM));
            LocalServerSocket server = new LocalServerSocket(listener.getFileDescriptor());
            link.start(null, path);
            StructPollfd poll = new StructPollfd();
            poll.fd = listener.getFileDescriptor();
            poll.events = (short) OsConstants.POLLIN;
            if (Os.poll(new StructPollfd[]{poll}, 3000) == 0) throw new AssertionError("no connection");
            try (LocalSocket peer = server.accept()) {
                OutputStream out = peer.getOutputStream();
                out.write(ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
                        .putInt(0x55414449).putInt(48000).putInt(2).putInt(16).array());
                out.write(new byte[1920]); // 10 ms
                long deadline = System.nanoTime() + 2_000_000_000L;
                while (link.outputLatencyMs() == 0 && System.nanoTime() < deadline) Thread.sleep(1);
                if (link.outputLatencyMs() == 0) throw new AssertionError("track did not start");
                long start = System.nanoTime();
                out.write(new byte[3840]); // another 20 ms, then either EOF or idle
                if (eof) peer.shutdownOutput();
                while (link.outputLatencyMs() != 0 && System.nanoTime() - start < 1_000_000_000L)
                    Thread.sleep(1);
                long ms = (System.nanoTime() - start) / 1_000_000L;
                if (ms < 20 || link.outputLatencyMs() != 0)
                    throw new AssertionError("drain took " + ms + " ms, eof=" + eof);
                if (link.playing() || transitions.get() != 2)
                    throw new AssertionError("expected one play and one idle transition");
                if (!eof) {
                    // A new track after a gap must use the same socket, without another header.
                    out.write(new byte[5760]);
                    deadline = System.nanoTime() + 2_000_000_000L;
                    while (transitions.get() < 4 && System.nanoTime() < deadline) Thread.sleep(1);
                    if (transitions.get() != 4 || link.playing())
                        throw new AssertionError("missing playback or idle after a gap");
                }
            }
        } finally {
            link.stop();
            path.delete();
        }
    }

    /** Repeated starts must not add a reader, and stop must prevent retries. */
    private static void reattach() throws Exception {
        File path = File.createTempFile("speaker", ".sock");
        if (!path.delete()) throw new AssertionError("cannot prepare socket path");
        AudioLink link = new AudioLink();
        try (LocalSocket listener = new LocalSocket(LocalSocket.SOCKET_STREAM)) {
            listener.bind(new LocalSocketAddress(path.getPath(), LocalSocketAddress.Namespace.FILESYSTEM));
            LocalServerSocket server = new LocalServerSocket(listener.getFileDescriptor());
            link.start(null, path);
            StructPollfd poll = new StructPollfd();
            poll.fd = listener.getFileDescriptor();
            poll.events = (short) OsConstants.POLLIN;
            StructPollfd[] fds = {poll};
            if (Os.poll(fds, 3000) == 0) throw new AssertionError("no connection");
            try (LocalSocket peer = server.accept()) {
                link.start(null, path);
                if (Os.poll(fds, 600) != 0) throw new AssertionError("duplicate reader");
                link.stop();
            }
            link.start(null, path);
            if (Os.poll(fds, 1000) != 0) throw new AssertionError("reconnect after exit");
        } finally {
            link.stop();
            path.delete();
        }
    }

    private static void checkReadersStopped() throws InterruptedException {
        for (Thread t : Thread.getAllStackTraces().keySet()) {
            if (!t.getName().equals("audio-link")) continue;
            t.join(2000);
            if (t.isAlive()) throw new AssertionError("audio reader survived stop");
        }
    }

    public static void main(String[] args) {
        // In standalone app_process, AudioTrack can leave framework handler threads
        // running. Check our own readers before explicitly ending the test process.
        try {
            burst(true);
            burst(false);
            reattach();
            checkReadersStopped();
            System.out.println("AudioEofTest passed");
        } catch (Throwable failure) {
            failure.printStackTrace();
            System.exit(1);
        }
        System.exit(0);
    }
}
