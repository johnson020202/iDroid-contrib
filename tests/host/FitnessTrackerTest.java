// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

public final class FitnessTrackerTest {
    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
    }

    public static void main(String[] args) {
        // 1. Standard ISA barometric altitude formula & bounds validation.
        float seaLevel = FitnessTracker.altitudeMeters(1013.25f);
        check(Math.abs(seaLevel) < 0.05f, "sea level altitude: " + seaLevel);
        float higher = FitnessTracker.altitudeMeters(1000.0f);
        check(higher > 105.0f && higher < 118.0f, "1000 hPa altitude: " + higher);
        check(Float.isNaN(FitnessTracker.altitudeMeters(0.0f)), "0 hPa should be NaN");
        check(Float.isNaN(FitnessTracker.altitudeMeters(Float.NaN)), "NaN should be NaN");

        FitnessTracker t = new FitnessTracker();
        long ns = 1_000_000_000L;

        // 2. Initial baseline snapshot emits static 0 steps; second idle poll is null.
        FitnessTracker.Snapshot init = t.pollSnapshot(ns);
        check(init != null && init.steps == 0 && init.motionState == FitnessTracker.STATE_STATIC,
                "initial snapshot mismatch");
        check(t.pollSnapshot(ns + 1_000_000_000L) == null, "idle poll should return null");

        // 3. Hardware TYPE_STEP_COUNTER establishes baseline (no jump from pre-boot steps)
        //    and deduplicates overlapping TYPE_STEP_DETECTOR events.
        t.onStepCounter(12_345L, ns);
        ns += 600_000_000L;
        t.onStepDetector(ns);
        ns += 600_000_000L;
        t.onStepDetector(ns);
        // Hardware counter catches up 1.8s later with those 2 steps plus 3 more (5 steps in 3.0s = 1.67 Hz).
        ns += 1_800_000_000L;
        t.onStepCounter(12_350L, ns);
        FitnessTracker.Snapshot walk = t.pollSnapshot(ns);
        check(walk != null, "expected walk snapshot");
        check(walk.steps == 5 && walk.deltaSteps == 5, "expected 5 deduplicated steps, got " + walk.steps);
        check(walk.motionState == FitnessTracker.STATE_WALKING, "expected walking state: " + walk.motionState);
        check(walk.cadence > 1.0f && walk.cadence < 2.5f && walk.strideM > 0.5f,
                "expected walking cadence/stride, got " + walk.cadence + "/" + walk.strideM);
        check(walk.activeTimeS > 0.0f, "expected positive active time");

        // 4. Climbing 2 floors (~6.3 m = ~0.76 hPa pressure drop) while stepping.
        //    First seed sea-level pressure.
        FitnessTracker.BarometerSample b0 = t.onPressure(1013.25f, ns);
        check(b0 != null && Math.abs(b0.pressurePa - 101325.0f) < 1.0f, "initial pressure Pa");
        long counter = 12_350L;
        for (int i = 1; i <= 24; i++) {
            ns += 500_000_000L;
            counter++;
            t.onStepCounter(counter, ns);
            // Pressure drops gradually by ~0.80 hPa (~6.7 m climb) so EMA settles past 6.0 m.
            float hpa = 1013.25f - (0.85f * i / 24.0f);
            t.onPressure(hpa, ns);
        }
        // Let EMA converge at top of stairs while finishing steps.
        for (int i = 0; i < 12; i++) {
            ns += 400_000_000L;
            counter++;
            t.onStepCounter(counter, ns);
            t.onPressure(1012.40f, ns);
        }
        FitnessTracker.Snapshot climb = t.pollSnapshot(ns);
        check(climb != null, "expected climb snapshot");
        check(climb.floorsAscended == 2, "expected 2 floors ascended, got " + climb.floorsAscended);
        check(climb.elevAscendedCm >= 600, "expected >= 600 cm elevation ascended, got " + climb.elevAscendedCm);
        check(climb.pressurePa > 101000.0f && climb.pressurePa < 101300.0f, "filtered pressure Pa");

        // 5. Elevator check: pressure change without recent steps must NOT count floors!
        ns += 20_000_000_000L;  // 20s idle -> static, outside step window
        FitnessTracker.Snapshot stopped = t.pollSnapshot(ns);
        check(stopped != null && stopped.motionState == FitnessTracker.STATE_STATIC, "expected static decay");
        for (int i = 0; i < 20; i++) {
            ns += 300_000_000L;
            t.onPressure(1011.50f, ns);  // ~7.5m further climb with zero steps
        }
        FitnessTracker.Snapshot elevator = t.pollSnapshot(ns);
        check(elevator == null || elevator.floorsAscended == 2,
                "elevator climb without steps should not add floors");

        // 6. Sensor hub counter reset must not rewind cumulative steps.
        t.onStepCounter(3L, ns + 500_000_000L);
        t.onStepCounter(8L, ns + 1_000_000_000L);
        FitnessTracker.Snapshot afterReset = t.pollSnapshot(ns + 1_000_000_000L);
        check(afterReset != null && afterReset.steps == climb.steps + 5,
                "expected +5 steps after sensor hub reset, got " + (afterReset == null ? -1 : afterReset.steps));

        // 7. Accelerometer fallback detects walking steps when hardware pedometer is unavailable.
        FitnessTracker fb = new FitnessTracker();
        long fns = 1_000_000_000L;
        for (int i = 0; i < 200; i++) {
            fns += 40_000_000L;  // 25 Hz
            double phase = i * 2.0 * Math.PI / 14.0;  // ~1.8 Hz walking cadence
            float az = (float) (9.81 + 3.2 * Math.sin(phase));
            fb.onAccelerometer(0.2f, 0.1f, az, fns);
        }
        FitnessTracker.Snapshot fbSnap = fb.pollSnapshot(fns);
        check(fbSnap != null && fbSnap.steps >= 10 && fbSnap.steps <= 18,
                "fallback accel steps out of range: " + (fbSnap == null ? 0 : fbSnap.steps));
        check(fbSnap.motionState == FitnessTracker.STATE_WALKING, "fallback should classify walking");

        System.out.println("FitnessTrackerTest passed");
    }
}
