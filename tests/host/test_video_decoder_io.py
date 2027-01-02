# SPDX-License-Identifier: GPL-3.0-or-later

import os
import subprocess
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
VIDEO_DECODER = ROOT / "app/src/dev/idroid/panel/VideoDecoderLink.java"
VIDEO_FRAMES = ROOT / "app/src/dev/idroid/panel/VideoFrames.java"

STUBS = {
    "android/graphics/ImageFormat.java": """
package android.graphics;
public final class ImageFormat {
    public static final int YUV_420_888 = 35;
    public static final int YCBCR_P010 = 54;
}
""",
    "android/graphics/Rect.java": """
package android.graphics;
public final class Rect {
    public int left, top, right, bottom;
    public int width() { return right - left; }
    public int height() { return bottom - top; }
}
""",
    "android/media/Image.java": """
package android.media;
import android.graphics.Rect;
import java.nio.ByteBuffer;
public abstract class Image implements AutoCloseable {
    public abstract int getFormat();
    public abstract Rect getCropRect();
    public abstract Plane[] getPlanes();
    @Override public abstract void close();
    public abstract static class Plane {
        public abstract ByteBuffer getBuffer();
        public abstract int getRowStride();
        public abstract int getPixelStride();
    }
}
""",
    "android/media/MediaCodec.java": """
package android.media;
import java.nio.ByteBuffer;
import java.util.Collections;
import java.util.List;
public final class MediaCodec {
    public static final int BUFFER_FLAG_CODEC_CONFIG = 2;
    public static final int BUFFER_FLAG_END_OF_STREAM = 4;
    public static final int INFO_OUTPUT_FORMAT_CHANGED = -2;
    public static final int INFO_TRY_AGAIN_LATER = -1;
    public static final class CodecException extends IllegalStateException {
        private static final long serialVersionUID = 1L;
        public static final int ERROR_RECLAIMED = 1100;
        public boolean isRecoverable() { return false; }
        public boolean isTransient() { return false; }
        public int getErrorCode() { return 0; }
    }
    public static final class BufferInfo {
        public int flags, size;
        public long presentationTimeUs;
    }
    public static MediaCodec createByCodecName(String name) { return new MediaCodec(); }
    public String getName() { return "stub"; }
    public List<String> getSupportedVendorParameters() { return Collections.emptyList(); }
    public void configure(MediaFormat f, Object s, Object c, int flags) {}
    public void start() {}
    public void reset() {}
    public void release() {}
    public int dequeueInputBuffer(long t) { return -1; }
    public ByteBuffer getInputBuffer(int i) { return null; }
    public void queueInputBuffer(int i, int o, int s, long pts, int flags) {}
    public int dequeueOutputBuffer(BufferInfo info, long t) { return INFO_TRY_AGAIN_LATER; }
    public MediaFormat getOutputFormat() { return new MediaFormat(); }
    public Image getOutputImage(int i) { return null; }
    public void releaseOutputBuffer(int i, boolean render) {}
}
""",
    "android/media/MediaCodecInfo.java": """
package android.media;
public final class MediaCodecInfo {
    public String getName() { return "stub"; }
    public boolean isEncoder() { return false; }
    public boolean isAlias() { return false; }
    public boolean isHardwareAccelerated() { return true; }
    public boolean isSoftwareOnly() { return false; }
    public String[] getSupportedTypes() { return new String[0]; }
    public CodecCapabilities getCapabilitiesForType(String t) { return new CodecCapabilities(); }
    public static final class CodecCapabilities {
        public static final String FEATURE_LowLatency = "low-latency";
        public static final int COLOR_FormatYUV420Flexible = 0x7f420888;
        public static final int COLOR_FormatYUV420SemiPlanar = 21;
        public static final int COLOR_FormatYUVP010 = 54;
        public int[] colorFormats = new int[0];
        public CodecProfileLevel[] profileLevels = new CodecProfileLevel[0];
        public boolean isFormatSupported(MediaFormat f) { return false; }
        public boolean isFeatureSupported(String f) { return false; }
    }
    public static final class CodecProfileLevel {
        public static final int AVCProfileBaseline = 1;
        public static final int AVCProfileMain = 2;
        public static final int AVCProfileHigh = 8;
        public static final int HEVCProfileMain = 1;
        public static final int HEVCProfileMain10 = 2;
        public static final int VP9Profile0 = 1;
        public static final int VP9Profile2 = 4;
        public static final int AV1ProfileMain8 = 1;
        public static final int AV1ProfileMain10 = 2;
        public int profile;
    }
}
""",
    "android/media/MediaCodecList.java": """
package android.media;
public final class MediaCodecList {
    public static final int REGULAR_CODECS = 0;
    public MediaCodecList(int kind) {}
    public MediaCodecInfo[] getCodecInfos() { return new MediaCodecInfo[0]; }
}
""",
    "android/media/MediaFormat.java": """
package android.media;
import java.nio.ByteBuffer;
public final class MediaFormat {
    public static final String MIMETYPE_VIDEO_AVC = "video/avc";
    public static final String MIMETYPE_VIDEO_HEVC = "video/hevc";
    public static final String MIMETYPE_VIDEO_VP9 = "video/x-vnd.on2.vp9";
    public static final String MIMETYPE_VIDEO_AV1 = "video/av01";
    public static final String KEY_MIME = "mime";
    public static final String KEY_COLOR_FORMAT = "color-format";
    public static final String KEY_COLOR_RANGE = "color-range";
    public static final String KEY_WIDTH = "width";
    public static final String KEY_HEIGHT = "height";
    public static final String KEY_LOW_LATENCY = "low-latency";
    public static final String KEY_PROFILE = "profile";
    public static final int COLOR_RANGE_FULL = 1;
    public MediaFormat() {}
    public MediaFormat(MediaFormat o) {}
    public static MediaFormat createVideoFormat(String m, int w, int h) { return new MediaFormat(); }
    public String getString(String k) { return MIMETYPE_VIDEO_AVC; }
    public void setString(String k, String v) {}
    public boolean containsKey(String k) { return false; }
    public int getInteger(String k) { return 0; }
    public void setInteger(String k, int v) {}
    public void setByteBuffer(String k, ByteBuffer b) {}
}
""",
    "android/net/LocalServerSocket.java": """
package android.net;
import java.io.Closeable;
import java.io.FileDescriptor;
import java.io.IOException;
public final class LocalServerSocket implements Closeable {
    public LocalServerSocket(FileDescriptor fd) throws IOException {}
    public LocalSocket accept() throws IOException { throw new IOException("stub"); }
    @Override public void close() throws IOException {}
}
""",
    "android/net/LocalSocket.java": """
package android.net;
import java.io.Closeable;
import java.io.FileDescriptor;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
public final class LocalSocket implements Closeable {
    public static final int SOCKET_STREAM = 1;
    public LocalSocket(int type) {}
    public void bind(LocalSocketAddress a) throws IOException {}
    public void setSoTimeout(int ms) throws IOException {}
    public void setSendBufferSize(int n) throws IOException {}
    public void setReceiveBufferSize(int n) throws IOException {}
    public FileDescriptor getFileDescriptor() { return new FileDescriptor(); }
    public InputStream getInputStream() throws IOException { return null; }
    public OutputStream getOutputStream() throws IOException { return null; }
    public FileDescriptor[] getAncillaryFileDescriptors() { return null; }
    public Credentials getPeerCredentials() throws IOException { return null; }
    @Override public void close() throws IOException {}
}
""",
    "android/net/Credentials.java": """
package android.net;
public final class Credentials {
    public int getUid() { return 0; }
    public int getPid() { return 0; }
}
""",
    "android/net/LocalSocketAddress.java": """
package android.net;
public final class LocalSocketAddress {
    public enum Namespace { FILESYSTEM }
    public LocalSocketAddress(String name, Namespace ns) {}
}
""",
    "android/os/Build.java": """
package android.os;
public final class Build {
    public static final class VERSION {
        public static final int SDK_INT = 35;
    }
}
""",
    "android/os/ParcelFileDescriptor.java": """
package android.os;
import java.io.Closeable;
import java.io.FileDescriptor;
import java.io.IOException;
public final class ParcelFileDescriptor implements Closeable {
    public static ParcelFileDescriptor dup(FileDescriptor fd) throws IOException { return new ParcelFileDescriptor(); }
    public int getFd() { return 0; }
    @Override public void close() {}
}
""",
    "android/os/Process.java": """
package android.os;
public final class Process {
    public static int myUid() { return 1000; }
}
""",
    "android/os/SystemClock.java": """
package android.os;
public final class SystemClock {
    public static long elapsedMs;
    public static long elapsedRealtime() { return elapsedMs; }
    public static void sleep(long ms) { elapsedMs += ms; }
}
""",
    "android/system/ErrnoException.java": """
package android.system;
public final class ErrnoException extends Exception {
    private static final long serialVersionUID = 1L;
    public final int errno;
    public ErrnoException(String fn, int errno) {
        super(fn + " failed: errno " + errno);
        this.errno = errno;
    }
}
""",
    "android/system/OsConstants.java": """
package android.system;
public final class OsConstants {
    public static final int EINTR = 4;
    public static final int EIO = 5;
    public static final int EBADF = 9;
    public static final int ENOENT = 2;
    public static final int POLLIN = 1;
    public static final int SHUT_RDWR = 2;
    public static boolean S_ISREG(int m) { return true; }
    public static boolean S_ISFIFO(int m) { return true; }
    public static boolean S_ISSOCK(int m) { return true; }
}
""",
    "android/system/StructPollfd.java": """
package android.system;
import java.io.FileDescriptor;
public final class StructPollfd {
    public FileDescriptor fd;
    public short events;
    public short revents;
}
""",
    "android/system/StructStat.java": """
package android.system;
public final class StructStat {
    public int st_mode;
    public int st_uid;
    public long st_size;
    public long st_dev;
    public long st_ino;
}
""",
    "android/system/Os.java": """
package android.system;
import java.io.FileDescriptor;
import java.io.InterruptedIOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
public final class Os {
    public interface PollHook { int call(StructPollfd[] fds, int timeoutMs) throws ErrnoException; }
    public interface WriteHook { int call(FileDescriptor fd, ByteBuffer buf) throws ErrnoException; }
    public interface PwriteHook { int call(FileDescriptor fd, ByteBuffer buf, long off) throws ErrnoException; }
    public interface ReadHook { int call(FileDescriptor fd, byte[] buf, int off, int count) throws ErrnoException; }
    public interface CloseHook { void call(FileDescriptor fd) throws ErrnoException; }
    public static PollHook pollHook;
    public static WriteHook writeHook;
    public static PwriteHook pwriteHook;
    public static ReadHook readHook;
    public static CloseHook closeHook;
    public static final List<Integer> pollTimeouts = new ArrayList<>();
    public static int poll(StructPollfd[] fds, int timeoutMs) throws ErrnoException {
        pollTimeouts.add(timeoutMs);
        return pollHook.call(fds, timeoutMs);
    }
    public static int write(FileDescriptor fd, ByteBuffer buf) throws ErrnoException {
        return writeHook.call(fd, buf);
    }
    public static int pwrite(FileDescriptor fd, ByteBuffer buf, long off) throws ErrnoException {
        return pwriteHook.call(fd, buf, off);
    }
    public static int read(FileDescriptor fd, byte[] buf, int off, int count) throws ErrnoException, InterruptedIOException {
        return readHook.call(fd, buf, off, count);
    }
    public static void close(FileDescriptor fd) throws ErrnoException {
        closeHook.call(fd);
    }
    public static StructStat lstat(String path) throws ErrnoException { throw new ErrnoException("lstat", OsConstants.ENOENT); }
    public static StructStat fstat(FileDescriptor fd) throws ErrnoException { return new StructStat(); }
    public static void shutdown(FileDescriptor fd, int how) throws ErrnoException {}
    public static String readlink(String path) throws ErrnoException { return ""; }
}
""",
    "android/util/Log.java": """
package android.util;
public final class Log {
    public static int i(String t, String m) { return 0; }
    public static int w(String t, String m) { return 0; }
    public static int w(String t, String m, Throwable tr) { return 0; }
}
""",
    "dev/idroid/panel/DisplayLink.java": """
package dev.idroid.panel;
final class DisplayLink { static final boolean LOADED = false; }
""",
    "dev/idroid/panel/CameraYuv.java": """
package dev.idroid.panel;
import java.nio.ByteBuffer;
final class CameraYuv {
    CameraYuv(int w, int h, int rot) {}
    static boolean isInterleavedNv12(ByteBuffer u, int ur, int up, ByteBuffer v, int vr, int vp, int w, int h, boolean n) { return false; }
    void copyNv12Direct(byte[] dst, int off, ByteBuffer y, int yr, ByteBuffer u, int ur, ByteBuffer v, int vr) {}
    void copy(byte[] dst, int off, ByteBuffer y, int yr, int yp, ByteBuffer u, int ur, int up, ByteBuffer v, int vr, int vp) {}
}
""",
    "dev/idroid/panel/LocalSocketInput.java": """
package dev.idroid.panel;
import java.io.FilterInputStream;
import java.io.InputStream;
final class LocalSocketInput extends FilterInputStream {
    LocalSocketInput(InputStream in) { super(in); }
}
""",
    "dev/idroid/panel/AvcProtocol.java": """
package dev.idroid.panel;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
final class AvcProtocol {
    static final int AVC = 1, HEVC = 2, AERIAL = 4, VP9 = 8, AV1 = 16, SURFACES = 64;
    static final int AERIAL_REQUEST = 0x49484130;
    static int admission(boolean avc, boolean hevcMain, boolean hevcMain10P010) { return 0x80; }
    int width, height, panelWidth, panelHeight;
    boolean hevc, tenBit, aerial, surfaces, vp9, av1;
    ByteBuffer csd0, pps;
    AvcProtocol(DataInputStream in, int magic, boolean aerial) throws IOException {}
    int readSample() throws IOException { return 0; }
    boolean awaitingLatest() { return false; }
    void checkReply(boolean eos, boolean ordered) throws IOException {}
    long submitted() { return 0; }
    long putSample(ByteBuffer dst) { return 0; }
    long hevcWaitUs(long elapsed, boolean tryAgain) { return -1; }
    int takeTag(long pts) { return 0; }
    void toVideoRange(byte[] px, boolean full) {}
    void packP010(byte[] px, ByteBuffer y, int yr, ByteBuffer u, int ur, ByteBuffer v, int vr) {}
    static boolean packNative(ByteBuffer dst, int off, ByteBuffer y, int yr, ByteBuffer u, int ur, ByteBuffer v, int vr, int w, int h, boolean t, boolean f) { return false; }
}
""",
    "dev/idroid/panel/AerialDecoder.java": """
package dev.idroid.panel;
import android.media.MediaCodec;
import java.io.Closeable;
import java.io.File;
final class AerialDecoder implements Closeable {
    MediaCodec codec;
    boolean semiPlanar;
    static AerialDecoder open(File home, int pid) { return new AerialDecoder(); }
    int configure(AvcProtocol s) { return 0; }
    boolean trySubmit(AvcProtocol s) { return false; }
    void readAhead(AvcProtocol s) {}
    @Override public void close() {}
}
""",
    "dev/idroid/panel/VideoDecoderIoTest.java": """
package dev.idroid.panel;

import android.os.SystemClock;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructPollfd;
import java.io.FileDescriptor;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

public final class VideoDecoderIoTest {
    private static void check(boolean ok, String msg) {
        if (!ok) throw new AssertionError(msg);
    }

    public static void main(String[] args) throws Exception {
        // 1. pollInput retries EINTR with remaining monotonic deadline and clears stale revents.
        SystemClock.elapsedMs = 1000;
        Os.pollTimeouts.clear();
        StructPollfd p = new StructPollfd();
        p.fd = new FileDescriptor();
        p.events = (short) OsConstants.POLLIN;
        p.revents = (short) OsConstants.POLLIN;
        StructPollfd[] pfds = new StructPollfd[]{p};
        AtomicInteger pollCalls = new AtomicInteger();
        Os.pollHook = (fds, ms) -> {
            check(fds[0].revents == 0, "pollInput must clear revents before Os.poll");
            int c = pollCalls.incrementAndGet();
            if (c == 1) {
                SystemClock.elapsedMs += 100;
                fds[0].revents = (short) OsConstants.POLLIN;
                throw new ErrnoException("poll", OsConstants.EINTR);
            }
            if (c == 2) {
                SystemClock.elapsedMs += 250;
                throw new ErrnoException("poll", OsConstants.EINTR);
            }
            fds[0].revents = (short) OsConstants.POLLIN;
            return 1;
        };
        check(VideoDecoderLink.pollInput(pfds, 1000, () -> false) == 1, "pollInput should succeed after EINTR");
        check(Os.pollTimeouts.equals(Arrays.asList(1000, 900, 650)),
                "unexpected remaining timeouts: " + Os.pollTimeouts);

        // 2. pollInput returns 0 when deadline expires during EINTR instead of resetting timeout.
        SystemClock.elapsedMs = 5000;
        Os.pollTimeouts.clear();
        pollCalls.set(0);
        Os.pollHook = (fds, ms) -> {
            pollCalls.incrementAndGet();
            SystemClock.elapsedMs += 1000;
            throw new ErrnoException("poll", OsConstants.EINTR);
        };
        check(VideoDecoderLink.pollInput(pfds, 1000, () -> false) == 0, "expired EINTR must return 0");
        check(pollCalls.get() == 1 && Os.pollTimeouts.equals(Arrays.asList(1000)),
                "expired EINTR must not loop again: " + Os.pollTimeouts);

        // 3. pollInput stops immediately when closed turns true during EINTR.
        SystemClock.elapsedMs = 8000;
        Os.pollTimeouts.clear();
        AtomicBoolean closed = new AtomicBoolean(false);
        pollCalls.set(0);
        Os.pollHook = (fds, ms) -> {
            pollCalls.incrementAndGet();
            closed.set(true);
            throw new ErrnoException("poll", OsConstants.EINTR);
        };
        check(VideoDecoderLink.pollInput(pfds, 1000, closed::get) == 0, "closed during EINTR must return 0");
        check(pollCalls.get() == 1, "closed during EINTR must not re-enter Os.poll");

        // 4. pollInput propagates non-EINTR ErrnoException unchanged.
        SystemClock.elapsedMs = 9000;
        Os.pollHook = (fds, ms) -> { throw new ErrnoException("poll", OsConstants.EIO); };
        try {
            VideoDecoderLink.pollInput(pfds, 1000, () -> false);
            throw new AssertionError("expected EIO from pollInput");
        } catch (ErrnoException e) {
            check(e.errno == OsConstants.EIO, "expected EIO, got " + e.errno);
        }

        // 5. writePlane retries EINTR and partial writes on socket path.
        FileDescriptor peer = new FileDescriptor();
        ByteBuffer data = ByteBuffer.wrap(new byte[]{1, 2, 3, 4, 5});
        AtomicInteger writeCalls = new AtomicInteger();
        Os.writeHook = (fd, buf) -> {
            int c = writeCalls.incrementAndGet();
            if (c == 1) throw new ErrnoException("write", OsConstants.EINTR);
            if (c == 2) { buf.position(buf.position() + 2); return 2; }
            if (c == 3) throw new ErrnoException("write", OsConstants.EINTR);
            int rem = buf.remaining();
            buf.position(buf.limit());
            return rem;
        };
        VideoFrames.writePlane(peer, null, data, 0);
        check(!data.hasRemaining() && writeCalls.get() == 4, "writePlane socket retry failed");

        // 6. writePlane retries EINTR and advances offset on pwrite path; non-EINTR propagates.
        FileDescriptor mem = new FileDescriptor();
        ByteBuffer memData = ByteBuffer.wrap(new byte[]{10, 20, 30, 40});
        List<Long> offsets = new ArrayList<>();
        AtomicInteger pwriteCalls = new AtomicInteger();
        Os.pwriteHook = (fd, buf, off) -> {
            offsets.add(off);
            int c = pwriteCalls.incrementAndGet();
            if (c == 1) throw new ErrnoException("pwrite", OsConstants.EINTR);
            if (c == 2) { buf.position(buf.position() + 1); return 1; }
            int rem = buf.remaining();
            buf.position(buf.limit());
            return rem;
        };
        VideoFrames.writePlane(peer, mem, memData, 100);
        check(offsets.equals(Arrays.asList(100L, 100L, 101L)), "unexpected pwrite offsets: " + offsets);
        Os.pwriteHook = (fd, buf, off) -> { throw new ErrnoException("pwrite", OsConstants.EIO); };
        try {
            VideoFrames.writePlane(peer, mem, ByteBuffer.wrap(new byte[]{1}), 0);
            throw new AssertionError("expected EIO from writePlane");
        } catch (ErrnoException e) {
            check(e.errno == OsConstants.EIO, "expected EIO, got " + e.errno);
        }

        // 7. writePlane throws IOException on short <= 0 write.
        Os.writeHook = (fd, buf) -> 0;
        try {
            VideoFrames.writePlane(peer, null, ByteBuffer.wrap(new byte[]{1}), 0);
            throw new AssertionError("expected IOException on short write");
        } catch (IOException expected) {
            check(expected.getMessage().contains("Short"), "unexpected message: " + expected);
        }

        // 8. readClaim retries EINTR and preserves EOF / non-EINTR errors.
        byte[] claim = new byte[1];
        AtomicInteger readCalls = new AtomicInteger();
        Os.readHook = (fd, buf, off, count) -> {
            int c = readCalls.incrementAndGet();
            if (c <= 2) throw new ErrnoException("read", OsConstants.EINTR);
            buf[off] = 1;
            return 1;
        };
        check(VideoFrames.readClaim(peer, claim) == 1 && claim[0] == 1 && readCalls.get() == 3,
                "readClaim should retry EINTR");
        Os.readHook = (fd, buf, off, count) -> 0;
        check(VideoFrames.readClaim(peer, claim) == 0, "readClaim should return EOF");
        Os.readHook = (fd, buf, off, count) -> { throw new ErrnoException("read", OsConstants.EIO); };
        try {
            VideoFrames.readClaim(peer, claim);
            throw new AssertionError("expected EIO from readClaim");
        } catch (ErrnoException e) {
            check(e.errno == OsConstants.EIO, "expected EIO, got " + e.errno);
        }

        // 9. closeFds closes every descriptor even when an earlier close throws.
        FileDescriptor f0 = new FileDescriptor();
        FileDescriptor f1 = new FileDescriptor();
        List<FileDescriptor> closedFds = new ArrayList<>();
        Os.closeHook = fd -> {
            closedFds.add(fd);
            if (fd == f0) throw new ErrnoException("close", OsConstants.EBADF);
            throw new ErrnoException("close", OsConstants.EIO);
        };
        try {
            VideoFrames.closeFds(new FileDescriptor[]{f0, null, f1});
            throw new AssertionError("expected EBADF from closeFds");
        } catch (ErrnoException e) {
            check(closedFds.size() == 2 && closedFds.get(0) == f0 && closedFds.get(1) == f1,
                    "closeFds leaked f1");
            check(e.errno == OsConstants.EBADF, "expected first errno EBADF, got " + e.errno);
            check(e.getSuppressed().length == 1
                    && ((ErrnoException) e.getSuppressed()[0]).errno == OsConstants.EIO,
                    "expected second errno suppressed");
        }
        System.out.println("VideoDecoderIoTest: all ok");
    }
}
""",
}


class VideoDecoderIoHostTest(unittest.TestCase):
    def test_eintr_and_close_all_fds(self):
        with tempfile.TemporaryDirectory(prefix="idroid-video-io-") as tmp:
            root = Path(tmp)
            sources = [str(VIDEO_DECODER), str(VIDEO_FRAMES)]
            for rel, code in STUBS.items():
                dst = root / rel
                dst.parent.mkdir(parents=True, exist_ok=True)
                dst.write_text(code, encoding="utf-8")
                sources.append(str(dst))
            classes = root / "classes"
            classes.mkdir()
            compile_cmd = [
                "javac",
                "--release", "8",
                "-Xlint:all",
                "-Xlint:-options",
                "-d", str(classes),
            ] + sources
            proc = subprocess.run(compile_cmd, capture_output=True, text=True)
            self.assertEqual(proc.returncode, 0, proc.stdout + proc.stderr)
            run_proc = subprocess.run(
                ["java", "-cp", str(classes), "dev.idroid.panel.VideoDecoderIoTest"],
                capture_output=True,
                text=True,
            )
            self.assertEqual(run_proc.returncode, 0, run_proc.stdout + run_proc.stderr)
            self.assertIn("VideoDecoderIoTest: all ok", run_proc.stdout)


if __name__ == "__main__":
    unittest.main()
