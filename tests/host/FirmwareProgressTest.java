// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

/**
 * Host JVM tests for {@link FirmwareProgress} protocol parsing.
 * Run with compiled classes on the classpath; no Android runtime is required.
 */
public final class FirmwareProgressTest {
    private static void eq(long actual, long expected, String what) {
        if (actual != expected) {
            throw new AssertionError(what + ": expected " + expected + ", got " + actual);
        }
    }

    private static void eq(int actual, int expected, String what) {
        if (actual != expected) {
            throw new AssertionError(what + ": expected " + expected + ", got " + actual);
        }
    }

    private static void eq(Object actual, Object expected, String what) {
        if (actual == null ? expected != null : !actual.equals(expected)) {
            throw new AssertionError(what + ": expected " + expected + ", got " + actual);
        }
    }

    public static void main(String[] args) {
        // Normal phone-shaped progress sequence (including trailing text after denominator).
        long[] phoneWeights = {1000L, 500L, 200L, 100L, 300L};
        FirmwareProgress p = new FirmwareProgress(phoneWeights);
        p.accept("step system");
        eq(p.step, 0, "step system");
        eq(p.done, 0L, "done at system start");
        p.accept("progress 400 12 files");
        eq(p.done, 400L, "unpack bytes with suffix");
        p.accept("progress 2000 50");
        eq(p.done, 1000L, "unpack clamped to step weight");
        p.accept("progress 100 5");
        eq(p.done, 1000L, "monotonic progress within step");

        p.accept("step cryptex");
        eq(p.step, 1, "step cryptex");
        eq(p.done, 1000L, "base after system");
        p.accept("progress 250 8");
        eq(p.done, 1250L, "cryptex bytes");

        p.accept("step cache");
        eq(p.step, 2, "step cache");
        eq(p.done, 1500L, "base after cryptex");
        p.accept("progress 1 2");
        eq(p.done, 1600L, "cache half");
        p.accept("progress 5 2");
        eq(p.done, 1700L, "cache overflow clamped");

        p.accept("step registry");
        p.accept("progress -3 10");
        eq(p.done, 1700L, "negative numerator clamped");
        p.accept("progress 3 0");
        eq(p.done, 1700L, "zero denominator ignored");
        p.accept("progress 3 -5");
        eq(p.done, 1700L, "negative denominator ignored");
        p.accept("progress 10 10");
        eq(p.done, 1800L, "registry full");

        p.accept("step data");
        p.accept("progress 1 3");
        eq(p.done, 1900L, "data one third");
        p.accept("step done");
        eq(p.finished, true, "finished flag set");
        eq(p.done, 2100L, "total at done");

        // Watch-shaped sequence with zero cryptex weight.
        FirmwareProgress w = new FirmwareProgress(new long[] {100L, 0L, 50L, 50L, 100L});
        w.accept("step system");
        w.accept("progress 100 1");
        w.accept("step cryptex");
        w.accept("progress 999 1");
        eq(w.done, 100L, "zero-weight step stays flat");
        w.accept("step cache");
        w.accept("progress 1 2");
        eq(w.done, 125L, "cache after zero-weight cryptex");

        // Truncated/blank error lines must not throw or erase an earlier message.
        FirmwareProgress e = new FirmwareProgress(phoneWeights);
        e.accept("error");
        eq(e.lastError, null, "bare error ignored");
        e.accept("error ");
        eq(e.lastError, null, "empty error ignored");
        e.accept("error   ");
        eq(e.lastError, null, "whitespace error ignored");
        e.accept("error bad archive");
        eq(e.lastError, "bad archive", "valid error recorded");
        e.accept("error");
        eq(e.lastError, "bad archive", "bare error preserves prior message");

        // Malformed progress lines, duplicate/unknown steps, and shorter weights array.
        FirmwareProgress m = new FirmwareProgress(new long[] {100L, 50L});
        m.accept(null);
        m.accept("");
        m.accept("step system");
        m.accept("progress");
        m.accept("progress 10");
        m.accept("progress abc 10");
        m.accept("progress 10 xyz");
        m.accept("progress -999 10");
        eq(m.done, 0L, "malformed and negative progress ignored");
        m.accept("progress 40 1");
        eq(m.done, 40L, "valid progress still accepted after malformed lines");
        m.accept("step unknown");
        eq(m.step, -1, "unknown step resets index");
        eq(m.done, 100L, "advancing from system adds weight once");
        m.accept("progress 50 100");
        eq(m.done, 100L, "progress ignored during unknown step");
        m.accept("step system");
        m.accept("progress 50 1");
        eq(m.done, 100L, "duplicate completed step does not add progress twice");
        m.accept("step data");
        m.accept("progress 1 2");
        eq(m.done, 100L, "step beyond weights length guarded");
        m.accept("step done");
        eq(m.finished, true, "done accepted after guarded steps");
        eq(m.done, 100L, "done never exceeds total");

        System.out.println("FirmwareProgressTest: ok");
    }
}
