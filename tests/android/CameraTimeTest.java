// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

public final class CameraTimeTest {
    private static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
    }

    public static void main(String[] args) {
        long mono = 418_970_660_000_000L;
        long sleepGap = 3_600_000_000_000L;
        long elapsed = mono + sleepGap;

        long realtimeFrame = elapsed - 45_000_000L;
        check(CameraTime.toMonotonicNanos(realtimeFrame, true, elapsed, mono) == mono - 45_000_000L,
                "REALTIME timestamp shifts by elapsed-monotonic offset");

        check(CameraTime.toMonotonicNanos(mono - 33_000_000L, true, mono, mono) == mono - 33_000_000L,
                "REALTIME timestamp with zero offset stays unchanged");

        long unknownFrame = 123_456_789L;
        check(CameraTime.toMonotonicNanos(unknownFrame, false, elapsed, mono) == unknownFrame,
                "UNKNOWN timestamp source stays unchanged");

        check(CameraTime.toMonotonicNanos(0L, true, elapsed, mono) == 0L,
                "zero timestamp stays zero");
        check(CameraTime.toMonotonicNanos(-5L, true, elapsed, mono) == -5L,
                "negative timestamp stays unchanged");

        long underflowFrame = sleepGap - 1_000L;
        check(CameraTime.toMonotonicNanos(underflowFrame, true, elapsed, mono) == underflowFrame,
                "underflow preserves original timestamp");

        System.out.println("CameraTimeTest: ok");
    }
}
