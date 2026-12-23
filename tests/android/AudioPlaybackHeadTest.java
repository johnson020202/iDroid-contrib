// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

/** Unit tests for {@link AudioPlaybackHead}. */
public final class AudioPlaybackHeadTest {
    private static void check(boolean ok, String msg) {
        if (!ok) throw new AssertionError(msg);
    }

    public static void main(String[] args) {
        AudioPlaybackHead t = new AudioPlaybackHead();

        // Normal monotonic advance and duplicate poll.
        t.reset(0);
        check(t.advance(480) == 480, "advance 0->480");
        check(t.advance(960) == 480, "advance 480->960");
        check(t.advance(960) == 0, "duplicate head returns 0");

        // 32-bit signed boundary and unsigned wraparound.
        t.reset(0x7FFFFFF0);
        check(t.advance(0x80000010) == 32, "signed boundary wrap +32");
        t.reset(0xFFFFFFF0);
        check(t.advance(0x00000010) == 32, "unsigned 32-bit wrap +32");
        t.reset(0xFFFFFF00);
        check(t.advance(0) == 0x100, "unsigned 32-bit wrap to 0");
        check(t.advance(0x100) == 0x100, "unsigned 32-bit wrap past 0");

        // Reset to exact zero after stop/play.
        t.reset(240000);
        check(t.advance(0) == 0, "reset to 0 records candidate");
        check(t.advance(480) == 480, "resume after reset to 0");
        check(t.advance(960) == 480, "continue after reset to 0");

        // Repeated zero before confirmed restart.
        t.reset(240000);
        check(t.advance(0) == 0, "first 0 records candidate");
        check(t.advance(0) == 0, "repeated 0 holds candidate");
        check(t.advance(240) == 240, "confirmed restart from 0 reports 240");
        check(t.advance(480) == 240, "continue after confirmed restart from 0");

        // Transient single zero glitch during continuous playback does not overcount.
        t.reset(240000);
        check(t.advance(0) == 0, "transient 0 returns 0");
        check(t.advance(240480) == 480, "recovery after transient 0 reports 480");

        // Transient zero followed by backward jitter near lastHead.
        t.reset(240000);
        check(t.advance(0) == 0, "transient 0 before jitter");
        check(t.advance(239900) == 0, "backward jitter near lastHead does not commit reset");
        check(t.advance(240480) == 480, "recovery after jitter reports 480");

        // Async mid-flight reset to nonzero lower origin.
        t.reset(240000);
        check(t.advance(240) == 0, "first lower head records candidate");
        check(t.advance(720) == 480, "next advancing head resyncs and reports delta");
        check(t.advance(1200) == 480, "continue after nonzero reset");

        // Further backward step before recovery.
        t.reset(240000);
        check(t.advance(500) == 0, "candidate 500");
        check(t.advance(100) == 0, "lower candidate 100");
        check(t.advance(580) == 480, "resync from 100->580");

        // Single-sample backward HAL jitter does not overcount.
        t.reset(1000);
        check(t.advance(998) == 0, "jitter 998 sets candidate");
        check(t.advance(1050) == 50, "jitter recovery returns 50, not overcounted");

        // Explicit reset() clears any pending reset candidate.
        t.reset(2000);
        check(t.advance(100) == 0, "pending candidate 100");
        t.reset(500);
        check(t.advance(550) == 50, "explicit reset clears candidate");

        // Startup consumption preservation across track.play().
        t.reset(0);
        check(t.onPlayStarted(240, 960) == 240, "normal start preserves 240 consumed frames");
        check(t.advance(720, 1440) == 480, "normal start continues from 240");

        // Transient zero right after play() must not commit a false reset.
        t.reset(240000);
        check(t.onPlayStarted(0, 960) == 0, "play(0) keeps lastHead pending");
        check(t.advance(240480, 1440) == 480, "play(0) followed by 240480 reports 480, not 240480");

        // Confirmed reset right after play() credits frames from 0.
        t.reset(240000);
        check(t.onPlayStarted(0, 960) == 0, "sync reset in play() to 0 waits for confirmation");
        check(t.advance(480, 1440) == 480, "sync reset to 0 confirms and reports 480");

        // Sync reset in play() with early mixer consumption credits sinceZero once confirmed.
        t.reset(240000);
        check(t.onPlayStarted(240, 960) == 0, "sync reset in play() to 240 waits for confirmation");
        check(t.advance(720, 1440) == 720, "sync reset confirms and preserves early 240 frames");

        // Confirmed startup reset where current position >= lastHead / 2 still credits full sinceZero.
        t.reset(3840);
        check(t.onPlayStarted(1200, 1200) == 0, "3840->play(1200) waits for confirmation");
        check(t.advance(2224, 2224) == 2224, "3840->play(1200)->2224 credits full 2224 frames");

        // Continuing counter across play().
        t.reset(240000);
        check(t.onPlayStarted(240240, 960) == 240, "continuing counter across play() preserves 240 frames");

        // Delayed reset after stale play() with nonzero first post-reset sample reaches written.
        t.reset(240000);
        long played = t.onPlayStarted(240000, 960);
        check(played == 0, "stale counter at play() returns 0");
        played += t.advance(240, 1440);
        check(played == 0, "first nonzero reset sample records candidate");
        played += t.advance(720, 1440);
        check(played == 720, "delayed reset credits full 720 frames since zero");
        played += t.advance(1440, 1440);
        check(played == 1440, "played reaches written (1440)");

        // Stale play() followed by duplicate stale poll then delayed nonzero reset.
        t.reset(240000);
        check(t.onPlayStarted(240000, 960) == 0, "stale start before duplicate poll");
        check(t.advance(240000, 1440) == 0, "duplicate stale poll stays pending");
        check(t.advance(240, 1440) == 0, "delayed reset candidate 240");
        check(t.advance(720, 1440) == 720, "delayed reset after duplicate stale poll credits 720");

        // Unchanged stale counter at play() followed by exact zero async reset.
        t.reset(240000);
        check(t.onPlayStarted(240000, 960) == 0, "unchanged stale counter at play() returns 0");
        check(t.advance(0, 1440) == 0, "async reset 0 after stale start");
        check(t.advance(240, 1440) == 240, "async reset advances after stale start");

        // Only flush after stop() when real audio tail finished draining.
        check(AudioPlaybackHead.shouldFlushAfterStop(false), "flush when drained");
        check(!AudioPlaybackHead.shouldFlushAfterStop(true), "do not flush on drain timeout");

        System.out.println("AudioPlaybackHeadTest: ok");
    }
}
