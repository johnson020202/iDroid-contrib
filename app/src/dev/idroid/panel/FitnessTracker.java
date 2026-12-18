// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

/**
 * Turns host Android barometer, step counter, step detector, and optional fallback
 * accelerometer samples into cumulative pedometer, elevation, floor-count, stride,
 * cadence, and motion-activity snapshots for iOS's motion coprocessor (CMA).
 *
 * Kept pure Java with no Android framework dependencies so the sensor math and
 * state transitions can be tested directly on the JVM.
 */
final class FitnessTracker {
    static final int STATE_UNKNOWN = 0;
    static final int STATE_STATIC = 1;
    static final int STATE_WALKING = 2;
    static final int STATE_RUNNING = 3;

    static final float STANDARD_PRESSURE_HPA = 1013.25f;
    private static final float MIN_PRESSURE_HPA = 300.0f;
    private static final float MAX_PRESSURE_HPA = 1100.0f;
    private static final double PRESSURE_EMA_ALPHA = 0.25;
    private static final double ELEV_DEADBAND_M = 0.25;
    private static final double STANDALONE_ELEV_M = 0.50;
    private static final double METERS_PER_FLOOR = 3.0;
    private static final int MIN_STEPS_PER_FLOOR = 4;
    private static final long FLOOR_STEP_WINDOW_NS = 10_000_000_000L;
    private static final long CADENCE_WINDOW_NS = 4_000_000_000L;
    private static final long IDLE_HEARTBEAT_NS = 15_000_000_000L;
    private static final long ACCEL_STEP_MIN_GAP_NS = 280_000_000L;
    private static final float ACCEL_STEP_MIN_PEAK = 1.6f;
    private static final float ACCEL_STEP_MAX_PEAK = 25.0f;
    private static final int STEP_HISTORY_CAP = 32;

    static final class Snapshot {
        final int steps;
        final int deltaSteps;
        final int floorsAscended;
        final int floorsDescended;
        final int elevAscendedCm;
        final int elevDescendedCm;
        final float strideM;
        final float cadence;
        final float activeTimeS;
        final float pressurePa;
        final int motionState;
        final int confidence;
        final int intervalMs;

        Snapshot(int steps, int deltaSteps, int floorsAscended, int floorsDescended,
                 int elevAscendedCm, int elevDescendedCm, float strideM, float cadence,
                 float activeTimeS, float pressurePa, int motionState, int confidence,
                 int intervalMs) {
            this.steps = steps;
            this.deltaSteps = deltaSteps;
            this.floorsAscended = floorsAscended;
            this.floorsDescended = floorsDescended;
            this.elevAscendedCm = elevAscendedCm;
            this.elevDescendedCm = elevDescendedCm;
            this.strideM = strideM;
            this.cadence = cadence;
            this.activeTimeS = activeTimeS;
            this.pressurePa = pressurePa;
            this.motionState = motionState;
            this.confidence = confidence;
            this.intervalMs = intervalMs;
        }

        int flags() {
            int ms = Math.max(100, Math.min(intervalMs, 60_000));
            return (motionState & 0xff) | ((confidence & 0xff) << 8) | ((ms & 0xffff) << 16);
        }
    }

    static final class BarometerSample {
        final float pressurePa;
        final float altitudeM;

        BarometerSample(float pressurePa, float altitudeM) {
            this.pressurePa = pressurePa;
            this.altitudeM = altitudeM;
        }
    }

    // Barometer & elevation state.
    private boolean hasPressure;
    private double smoothedPressureHpa;
    private double elevAnchorM;
    private double climbAccumM;
    private double descentAccumM;
    private int floorsAscended;
    private int floorsDescended;
    private int elevAscendedCm;
    private int elevDescendedCm;
    private int stepsAtLastAscentFloor;
    private int stepsAtLastDescentFloor;

    // Step counter & detector reconciliation state.
    private boolean hasCounterBaseline;
    private long counterBaseline;
    private long hwCounterSteps;
    private long lastCounterNanos;
    private int pendingDetectorSteps;
    private int totalSteps;
    private int lastEmittedSteps;
    private int lastEmittedFloorsUp;
    private int lastEmittedFloorsDown;
    private int lastEmittedElevUp;
    private int lastEmittedElevDown;
    private int lastEmittedState;
    private boolean emittedInitial;
    private long lastPollNanos;
    private float activeTimeS;

    // Recent step timestamps for cadence estimation.
    private final long[] stepTimes = new long[STEP_HISTORY_CAP];
    private int stepHead;
    private int stepCountHist;
    private long lastStepNanos;

    // Lightweight accelerometer fallback state (used only when hardware pedometer is unavailable).
    private boolean accelInit;
    private float accelGravity;
    private float prevHp;
    private float prevPrevHp;
    private long lastAccelStepNanos;

    /** Standard ISA barometric altitude in meters from ambient pressure in hPa. */
    static float altitudeMeters(float pressureHpa) {
        if (!Float.isFinite(pressureHpa) || pressureHpa < MIN_PRESSURE_HPA || pressureHpa > MAX_PRESSURE_HPA)
            return Float.NaN;
        return (float) (44330.0 * (1.0 - Math.pow(pressureHpa / (double) STANDARD_PRESSURE_HPA, 1.0 / 5.255)));
    }

    /** Cadence-adaptive stride length in meters. */
    static float strideForCadence(float cadence) {
        if (cadence <= 0.0f) return 0.72f;
        if (cadence < 1.3f) return 0.62f;
        if (cadence < 2.0f) return 0.74f;
        if (cadence < 2.5f) return 0.84f;
        return 1.12f;
    }

    synchronized void reset() {
        hasPressure = false;
        smoothedPressureHpa = 0.0;
        elevAnchorM = 0.0;
        climbAccumM = 0.0;
        descentAccumM = 0.0;
        floorsAscended = 0;
        floorsDescended = 0;
        elevAscendedCm = 0;
        elevDescendedCm = 0;
        stepsAtLastAscentFloor = 0;
        stepsAtLastDescentFloor = 0;
        hasCounterBaseline = false;
        counterBaseline = 0;
        hwCounterSteps = 0;
        lastCounterNanos = 0;
        pendingDetectorSteps = 0;
        totalSteps = 0;
        lastEmittedSteps = 0;
        lastEmittedFloorsUp = 0;
        lastEmittedFloorsDown = 0;
        lastEmittedElevUp = 0;
        lastEmittedElevDown = 0;
        lastEmittedState = STATE_UNKNOWN;
        emittedInitial = false;
        lastPollNanos = 0;
        activeTimeS = 0.0f;
        stepHead = 0;
        stepCountHist = 0;
        lastStepNanos = 0;
        accelInit = false;
        accelGravity = 9.81f;
        prevHp = 0.0f;
        prevPrevHp = 0.0f;
        lastAccelStepNanos = 0;
    }

    /** Processes an Android TYPE_PRESSURE sample (hPa). Returns null if invalid. */
    synchronized BarometerSample onPressure(float pressureHpa, long nanos) {
        if (!Float.isFinite(pressureHpa) || pressureHpa < MIN_PRESSURE_HPA || pressureHpa > MAX_PRESSURE_HPA)
            return null;
        if (!hasPressure) {
            hasPressure = true;
            smoothedPressureHpa = pressureHpa;
            elevAnchorM = altitudeMeters((float) smoothedPressureHpa);
        } else {
            smoothedPressureHpa += PRESSURE_EMA_ALPHA * (pressureHpa - smoothedPressureHpa);
        }
        float altM = altitudeMeters((float) smoothedPressureHpa);
        double diff = altM - elevAnchorM;
        boolean recentlyStepped = lastStepNanos != 0 && nanos >= lastStepNanos
                && (nanos - lastStepNanos) <= FLOOR_STEP_WINDOW_NS;

        if (diff >= ELEV_DEADBAND_M) {
            elevAnchorM = altM;
            descentAccumM = 0.0;
            if (recentlyStepped || diff >= STANDALONE_ELEV_M) {
                elevAscendedCm += (int) Math.round(diff * 100.0);
            }
            if (recentlyStepped) {
                climbAccumM += diff;
                while (climbAccumM >= METERS_PER_FLOOR
                        && (totalSteps - stepsAtLastAscentFloor) >= MIN_STEPS_PER_FLOOR) {
                    floorsAscended++;
                    climbAccumM -= METERS_PER_FLOOR;
                    stepsAtLastAscentFloor = totalSteps;
                    if (elevAscendedCm < floorsAscended * 300) {
                        elevAscendedCm = floorsAscended * 300;
                    }
                }
            }
        } else if (-diff >= ELEV_DEADBAND_M) {
            double loss = -diff;
            elevAnchorM = altM;
            climbAccumM = 0.0;
            if (recentlyStepped || loss >= STANDALONE_ELEV_M) {
                elevDescendedCm += (int) Math.round(loss * 100.0);
            }
            if (recentlyStepped) {
                descentAccumM += loss;
                while (descentAccumM >= METERS_PER_FLOOR
                        && (totalSteps - stepsAtLastDescentFloor) >= MIN_STEPS_PER_FLOOR) {
                    floorsDescended++;
                    descentAccumM -= METERS_PER_FLOOR;
                    stepsAtLastDescentFloor = totalSteps;
                    if (elevDescendedCm < floorsDescended * 300) {
                        elevDescendedCm = floorsDescended * 300;
                    }
                }
            }
        }
        return new BarometerSample((float) (smoothedPressureHpa * 100.0), altM);
    }

    /** Processes an Android TYPE_STEP_COUNTER cumulative step reading. */
    synchronized void onStepCounter(long rawCumulativeSteps, long nanos) {
        if (rawCumulativeSteps < 0) return;
        if (!hasCounterBaseline) {
            hasCounterBaseline = true;
            counterBaseline = rawCumulativeSteps;
            hwCounterSteps = 0;
            lastCounterNanos = nanos;
            return;
        }
        if (rawCumulativeSteps < counterBaseline + hwCounterSteps) {
            // Sensor hub reset: re-anchor baseline without rewinding totalSteps.
            counterBaseline = rawCumulativeSteps - hwCounterSteps;
            lastCounterNanos = nanos;
            return;
        }
        long newHw = rawCumulativeSteps - counterBaseline;
        long delta = newHw - hwCounterSteps;
        hwCounterSteps = newHw;
        long prevNanos = lastCounterNanos;
        lastCounterNanos = nanos;
        if (delta <= 0) return;
        int d = (int) Math.min(delta, 5000L);
        if (pendingDetectorSteps > 0) {
            int overlap = Math.min(d, pendingDetectorSteps);
            pendingDetectorSteps -= overlap;
            d -= overlap;
        }
        if (d > 0) addSteps(d, prevNanos, nanos);
    }

    /** Processes an Android TYPE_STEP_DETECTOR single-step event. */
    synchronized void onStepDetector(long nanos) {
        pendingDetectorSteps++;
        addSteps(1, nanos, nanos);
    }

    /**
     * Fallback accelerometer peak detector (m/s²), used only when hardware step sensors
     * are unavailable or ACTIVITY_RECOGNITION is not granted.
     */
    synchronized void onAccelerometer(float ax, float ay, float az, long nanos) {
        if (!Float.isFinite(ax) || !Float.isFinite(ay) || !Float.isFinite(az)) return;
        float mag = (float) Math.sqrt(ax * ax + ay * ay + az * az);
        if (!accelInit) {
            accelInit = true;
            accelGravity = mag;
            prevHp = 0.0f;
            prevPrevHp = 0.0f;
            return;
        }
        accelGravity = 0.90f * accelGravity + 0.10f * mag;
        float hp = mag - accelGravity;
        boolean peak = prevHp > ACCEL_STEP_MIN_PEAK && prevHp < ACCEL_STEP_MAX_PEAK
                && prevHp >= prevPrevHp && prevHp > hp;
        if (peak && (lastAccelStepNanos == 0 || nanos - lastAccelStepNanos >= ACCEL_STEP_MIN_GAP_NS)) {
            lastAccelStepNanos = nanos;
            addSteps(1, nanos, nanos);
        }
        prevPrevHp = prevHp;
        prevHp = hp;
    }

    private void addSteps(int count, long spanStartNanos, long nanos) {
        if (count <= 0) return;
        totalSteps += count;
        lastStepNanos = nanos;
        int record = Math.min(count, STEP_HISTORY_CAP);
        long start = (spanStartNanos > 0 && spanStartNanos < nanos) ? spanStartNanos : nanos;
        long span = Math.min(nanos - start, CADENCE_WINDOW_NS);
        for (int i = 0; i < record; ++i) {
            long ts = record > 1 && span > 0
                    ? (nanos - span + (span * (i + 1)) / record)
                    : nanos;
            stepTimes[stepHead] = ts;
            stepHead = (stepHead + 1) % STEP_HISTORY_CAP;
            if (stepCountHist < STEP_HISTORY_CAP) stepCountHist++;
        }
    }

    private float computeCadence(long nanos) {
        if (stepCountHist == 0 || lastStepNanos == 0 || nanos < lastStepNanos
                || (nanos - lastStepNanos) > CADENCE_WINDOW_NS) {
            return 0.0f;
        }
        int recent = 0;
        long oldest = nanos;
        for (int i = 0; i < stepCountHist; ++i) {
            long t = stepTimes[i];
            if (t <= nanos && (nanos - t) <= CADENCE_WINDOW_NS) {
                recent++;
                if (t < oldest) oldest = t;
            }
        }
        if (recent <= 0) return 0.0f;
        double spanSec = Math.max(1.0, (nanos - oldest) / 1e9);
        float c = (float) (recent / spanSec);
        return Math.max(0.5f, Math.min(c, 4.5f));
    }

    /**
     * Produces a snapshot when the pedometer/elevation/activity state changed (or for
     * the initial baseline), or returns null while idle with no change.
     */
    synchronized Snapshot pollSnapshot(long nanos) {
        float cadence = computeCadence(nanos);
        int state = cadence <= 0.0f ? STATE_STATIC
                : (cadence >= 2.5f ? STATE_RUNNING : STATE_WALKING);
        int deltaSteps = Math.max(0, totalSteps - lastEmittedSteps);
        boolean heartbeat = !hasPressure && lastPollNanos != 0 && nanos > lastPollNanos
                && (nanos - lastPollNanos) >= IDLE_HEARTBEAT_NS;
        boolean changed = !emittedInitial
                || heartbeat
                || deltaSteps > 0
                || floorsAscended != lastEmittedFloorsUp
                || floorsDescended != lastEmittedFloorsDown
                || elevAscendedCm != lastEmittedElevUp
                || elevDescendedCm != lastEmittedElevDown
                || state != lastEmittedState;
        if (!changed) return null;

        int intervalMs = 1000;
        if (lastPollNanos != 0 && nanos > lastPollNanos) {
            long ms = (nanos - lastPollNanos) / 1_000_000L;
            intervalMs = (int) Math.max(100L, Math.min(ms, 10_000L));
        }
        if (deltaSteps > 0) {
            activeTimeS += Math.min(intervalMs / 1000.0f, 5.0f);
        }
        float strideM = strideForCadence(cadence);
        float pressurePa = hasPressure ? (float) (smoothedPressureHpa * 100.0) : 0.0f;

        emittedInitial = true;
        lastPollNanos = nanos;
        lastEmittedSteps = totalSteps;
        lastEmittedFloorsUp = floorsAscended;
        lastEmittedFloorsDown = floorsDescended;
        lastEmittedElevUp = elevAscendedCm;
        lastEmittedElevDown = elevDescendedCm;
        lastEmittedState = state;

        return new Snapshot(totalSteps, deltaSteps, floorsAscended, floorsDescended,
                elevAscendedCm, elevDescendedCm, strideM, cadence, activeTimeS,
                pressurePa, state, 2, intervalMs);
    }
}
