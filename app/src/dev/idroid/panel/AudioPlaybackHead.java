// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

/**
 * Tracks monotonic played-frame deltas from {@link android.media.AudioTrack#getPlaybackHeadPosition()}.
 *
 * <p>AudioTrack reports a wrapping 32-bit unsigned frame counter, and AudioFlinger may reset it to
 * zero asynchronously across {@code stop()}/{@code play()} transitions. Plain {@code delta > 0}
 * subtraction stalls {@code played} until the new counter overtakes the stale pre-stop value,
 * inflating queued-lag estimates and causing repeated catch-up drops. This tracker preserves
 * normal 32-bit wraparound, ignores single-sample backward glitches (including transient zeros
 * right after {@code play()}), and resynchronizes cleanly—preserving early startup frames—once a
 * new advancing counter is confirmed.
 */
final class AudioPlaybackHead {
    static final long MAX_FORWARD_STEP = 1L << 30;

    private int lastHead;
    private int resetHead;
    private boolean initialized;
    private boolean hasResetCandidate;
    private boolean startupPending;
    private long startupLimit;

    void reset(int head) {
        lastHead = head;
        resetHead = 0;
        initialized = true;
        hasResetCandidate = false;
        startupPending = false;
        startupLimit = 0;
    }

    long advance(int head) {
        return advance(head, startupPending ? startupLimit : 0);
    }

    long advance(int head, long maxBurstFrames) {
        if (!initialized) {
            reset(head);
            return 0;
        }
        long forward = (head - lastHead) & 0xffffffffL;
        if (forward == 0) {
            hasResetCandidate = false;
            return 0;
        }
        if (forward <= MAX_FORWARD_STEP) {
            lastHead = head;
            hasResetCandidate = false;
            startupPending = false;
            startupLimit = 0;
            return forward;
        }
        if (!hasResetCandidate) {
            resetHead = head;
            hasResetCandidate = true;
            return 0;
        }
        long resetDelta = (head - resetHead) & 0xffffffffL;
        if (resetDelta == 0) {
            return 0;
        }
        long backward = (lastHead - head) & 0xffffffffL;
        if (resetDelta <= MAX_FORWARD_STEP && resetDelta < backward) {
            long delta = resetDelta;
            if (startupPending) {
                long sinceZero = head & 0xffffffffL;
                long cap = Math.max(startupLimit, Math.max(0L, Math.min(maxBurstFrames, MAX_FORWARD_STEP)));
                if (sinceZero <= cap) {
                    delta = sinceZero;
                }
            }
            lastHead = head;
            hasResetCandidate = false;
            startupPending = false;
            startupLimit = 0;
            return delta;
        }
        resetHead = head;
        return 0;
    }

    long onPlayStarted(int postPlayHead, long maxStartupFrames) {
        if (!initialized) {
            reset(postPlayHead);
            return 0;
        }
        long limit = Math.max(0L, Math.min(maxStartupFrames, MAX_FORWARD_STEP));
        long forward = (postPlayHead - lastHead) & 0xffffffffL;
        if (forward > 0 && forward <= limit) {
            lastHead = postPlayHead;
            hasResetCandidate = false;
            startupPending = false;
            startupLimit = 0;
            return forward;
        }
        if (forward == 0) {
            hasResetCandidate = false;
            startupPending = (lastHead != 0);
            startupLimit = startupPending ? limit : 0;
            return 0;
        }
        // Counter jumped backward at play() (e.g. synchronous reset or transient zero): keep
        // lastHead until a subsequent reading confirms the restart, and retain startup state so
        // early consumed frames are credited once confirmed.
        resetHead = postPlayHead;
        hasResetCandidate = true;
        startupPending = (lastHead != 0);
        startupLimit = startupPending ? limit : 0;
        return 0;
    }

    static boolean shouldFlushAfterStop(boolean realAudioTimedOut) {
        return !realAudioTimedOut;
    }
}
