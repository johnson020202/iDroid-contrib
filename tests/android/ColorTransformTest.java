// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.os.Looper;
import android.view.SurfaceControl;
import android.view.SurfaceView;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Device test for ColorTransform target switching and previous-layer resets.
 * Run with app_process against ColorTransform, ColorTransformState, and hiddenapibypass classes.
 */
public final class ColorTransformTest {
    private static final float[] IDENTITY = {1, 0, 0, 0, 1, 0, 0, 0, 1};
    // Row-major non-symmetric matrix so column-major conversion is exercised too.
    private static final float[] WARM_ROWS = {
            1.0f, 0.02f, 0.0f,
            0.0f, 0.90f, 0.03f,
            0.0f, 0.0f, 0.72f
    };
    private static final float[] WARM_COLUMNS = {
            1.0f, 0.0f, 0.0f,
            0.02f, 0.90f, 0.0f,
            0.0f, 0.03f, 0.72f
    };
    private static final float[] ALMOST_IDENTITY = {
            0.998f, 0.0f, 0.0f,
            0.0f, 0.998f, 0.0f,
            0.0f, 0.0f, 0.998f
    };

    private static final class FixedSurfaceView extends SurfaceView {
        private final SurfaceControl sc;

        FixedSurfaceView(Context ctx, SurfaceControl sc) {
            super(ctx);
            this.sc = sc;
        }

        @Override
        public SurfaceControl getSurfaceControl() {
            return sc;
        }
    }

    private static final class Call {
        final SurfaceControl sc;
        final float[] columns;
        final boolean neutral;

        Call(SurfaceControl sc, float[] columns, boolean neutral) {
            this.sc = sc;
            this.columns = columns.clone();
            this.neutral = neutral;
        }
    }

    private static final class RecordingApplier implements ColorTransform.Applier {
        final List<Call> calls = new ArrayList<>();
        boolean result = true;
        Throwable failFor;
        SurfaceControl failControl;

        @Override
        public boolean apply(SurfaceControl sc, float[] columns, boolean neutral) throws Throwable {
            calls.add(new Call(sc, columns, neutral));
            if (failFor != null && (failControl == null || failControl == sc)) {
                Throwable t = failFor;
                failFor = null;
                failControl = null;
                throw t;
            }
            return result;
        }

        void clear() {
            calls.clear();
        }
    }

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
    }

    private static void checkCall(Call call, SurfaceControl sc, float[] columns, boolean neutral, String label) {
        check(call.sc == sc, label + ": unexpected SurfaceControl");
        check(call.neutral == neutral, label + ": unexpected neutral=" + call.neutral);
        check(Arrays.equals(call.columns, columns),
                label + ": unexpected columns=" + Arrays.toString(call.columns));
    }

    private static SurfaceControl makeControl(String name) {
        return new SurfaceControl.Builder().setName(name).build();
    }

    @SuppressWarnings("deprecation")
    private static Context systemContext() throws Exception {
        if (Looper.getMainLooper() == null) {
            Looper.prepareMainLooper();
        }
        Class<?> activityThread = Class.forName("android.app.ActivityThread");
        Object thread = activityThread.getMethod("systemMain").invoke(null);
        return (Context) activityThread.getMethod("getSystemContext").invoke(thread);
    }

    private static void testSwitchResetsPrevious(Context ctx, SurfaceControl sa, SurfaceControl sb) {
        SurfaceView a = new FixedSurfaceView(ctx, sa);
        SurfaceView b = new FixedSurfaceView(ctx, sb);
        RecordingApplier applier = new RecordingApplier();
        ColorTransform ct = new ColorTransform(applier);
        ct.set(WARM_ROWS);
        ct.target(a);
        check(applier.calls.size() == 1, "initial target count");
        checkCall(applier.calls.get(0), sa, WARM_COLUMNS, false, "initial warm");

        applier.clear();
        ct.target(b);
        check(applier.calls.size() == 2, "switch should reset previous then apply new");
        checkCall(applier.calls.get(0), sa, IDENTITY, true, "reset previous");
        checkCall(applier.calls.get(1), sb, WARM_COLUMNS, false, "apply new");

        // Switching back clears b and re-applies to a.
        applier.clear();
        ct.target(a);
        check(applier.calls.size() == 2, "switch back should reset external then apply phone");
        checkCall(applier.calls.get(0), sb, IDENTITY, true, "reset b");
        checkCall(applier.calls.get(1), sa, WARM_COLUMNS, false, "reapply a");
    }

    private static void testTargetNullResetsAndKeepsMatrix(Context ctx, SurfaceControl sa, SurfaceControl sc) {
        SurfaceView a = new FixedSurfaceView(ctx, sa);
        SurfaceView c = new FixedSurfaceView(ctx, sc);
        RecordingApplier applier = new RecordingApplier();
        ColorTransform ct = new ColorTransform(applier);
        ct.target(a);
        ct.set(WARM_ROWS);

        applier.clear();
        ct.target(null);
        check(applier.calls.size() == 1, "target(null) should reset previous");
        checkCall(applier.calls.get(0), sa, IDENTITY, true, "reset on null target");

        // Matrix is preserved for the next target, without resetting a second time.
        applier.clear();
        ct.target(c);
        check(applier.calls.size() == 1, "new target after null should only apply");
        checkCall(applier.calls.get(0), sc, WARM_COLUMNS, false, "reapply preserved matrix");
    }

    private static void testSameTargetAndSharedControlSkipReset(Context ctx, SurfaceControl sa, SurfaceControl sb) {
        SurfaceView a = new FixedSurfaceView(ctx, sa);
        SurfaceView aAlias = new FixedSurfaceView(ctx, sa);
        SurfaceView b = new FixedSurfaceView(ctx, sb);
        RecordingApplier applier = new RecordingApplier();
        ColorTransform ct = new ColorTransform(applier);
        ct.set(WARM_ROWS);
        ct.target(a);

        // Re-targeting the same view (e.g. surfaceChanged) must not reset or re-apply.
        applier.clear();
        ct.target(a);
        check(applier.calls.isEmpty(), "same target with identical applied state should be no-op");

        // Switching to a different view backed by the exact same SurfaceControl must not flash identity.
        applier.clear();
        ct.target(aAlias);
        check(applier.calls.size() == 1, "shared SurfaceControl should skip reset");
        checkCall(applier.calls.get(0), sa, WARM_COLUMNS, false, "shared SurfaceControl reapply");

        // Setting near-identity clears the layer so later target switches skip reset.
        applier.clear();
        ct.set(ALMOST_IDENTITY);
        check(applier.calls.size() == 1, "neutral update count");
        checkCall(applier.calls.get(0), sa, IDENTITY, true, "neutral update");

        applier.clear();
        ct.target(b);
        check(applier.calls.size() == 1, "neutral previous should not be reset again");
        checkCall(applier.calls.get(0), sb, IDENTITY, true, "neutral switch");
    }

    private static void testReleasedControlSkipsReset(Context ctx, SurfaceControl sb) {
        SurfaceControl transientSc = makeControl("idroid-ct-released");
        SurfaceView a = new FixedSurfaceView(ctx, transientSc);
        SurfaceView b = new FixedSurfaceView(ctx, sb);
        RecordingApplier applier = new RecordingApplier();
        ColorTransform ct = new ColorTransform(applier);
        ct.set(WARM_ROWS);
        ct.target(a);
        check(applier.calls.size() == 1, "initial warm on transient control");

        transientSc.release();
        applier.clear();
        ct.target(b);
        check(applier.calls.size() == 1, "released previous control should skip reset");
        checkCall(applier.calls.get(0), sb, WARM_COLUMNS, false, "apply new after release");
    }

    private static void testUnappliedResultTracksState(Context ctx, SurfaceControl sa, SurfaceControl sb) {
        SurfaceView a = new FixedSurfaceView(ctx, sa);
        SurfaceView b = new FixedSurfaceView(ctx, sb);
        RecordingApplier applier = new RecordingApplier();
        ColorTransform ct = new ColorTransform(applier);
        ct.set(WARM_ROWS);

        // Nothing applied when applier returns false.
        applier.result = false;
        ct.target(a);
        applier.clear();
        applier.result = true;
        ct.target(b);
        check(applier.calls.size() == 1, "unapplied previous should not be reset");
        checkCall(applier.calls.get(0), sb, WARM_COLUMNS, false, "apply b after unapplied a");

        // Failed neutral update must keep appliedNonNeutral so a later switch still resets b.
        applier.clear();
        applier.result = false;
        ct.set(IDENTITY);
        check(applier.calls.size() == 1, "attempted neutral update");

        applier.clear();
        applier.result = true;
        ct.target(a);
        check(applier.calls.size() == 2, "failed neutral must still trigger previous reset");
        checkCall(applier.calls.get(0), sb, IDENTITY, true, "reset b after failed neutral");
        checkCall(applier.calls.get(1), sa, IDENTITY, true, "apply neutral to a");
    }

    private static void testResetFailureDoesNotDisableTarget(Context ctx, SurfaceControl sa, SurfaceControl sb) {
        SurfaceView a = new FixedSurfaceView(ctx, sa);
        SurfaceView b = new FixedSurfaceView(ctx, sb);
        RecordingApplier applier = new RecordingApplier();
        ColorTransform ct = new ColorTransform(applier);
        ct.set(WARM_ROWS);
        ct.target(a);

        // A stale previous layer failing to reset must not disable transforms on the new view.
        applier.clear();
        applier.failControl = sa;
        applier.failFor = new IllegalStateException("previous layer released");
        ct.target(b);
        check(applier.calls.size() == 2, "active target should still be updated after reset error");
        checkCall(applier.calls.get(0), sa, IDENTITY, true, "attempted previous reset");
        checkCall(applier.calls.get(1), sb, WARM_COLUMNS, false, "active target still applied");

        // A failure on the active target disables further calls, preserving prior behavior.
        applier.clear();
        applier.failControl = sb;
        applier.failFor = new IllegalStateException("active layer failure");
        ct.set(IDENTITY);
        check(applier.calls.size() == 1, "active failure call count");

        applier.clear();
        ct.target(a);
        check(applier.calls.isEmpty(), "further calls stop after active target failure");
    }

    private static void testGpuBakedAtomicResetsPrevious(Context ctx, SurfaceControl sa, SurfaceControl sb) {
        SurfaceView a = new FixedSurfaceView(ctx, sa);
        SurfaceView b = new FixedSurfaceView(ctx, sb);
        RecordingApplier applier = new RecordingApplier();
        ColorTransform ct = new ColorTransform(applier);
        ct.target(a);
        ct.set(WARM_ROWS);
        applier.clear();

        // Failed atomic commit to neutral must not clear appliedNonNeutral on sa.
        boolean committedFail = ct.applyGpuBakedAtomic(WARM_ROWS, tx -> {
            check(tx != null, "expected non-null transaction when switching to GPU-baked warm");
            return false;
        });
        check(!committedFail, "failed atomic commit returns false");

        // Switch target: sa still had WARM_ROWS applied, so it must reset once;
        // gpuBaked now matches WARM_ROWS so sb receives IDENTITY (HWC neutral).
        ct.target(b);
        check(applier.calls.size() == 2, "switch after failed atomic commit resets a");
        checkCall(applier.calls.get(0), sa, IDENTITY, true, "reset a after failed atomic commit");
        checkCall(applier.calls.get(1), sb, IDENTITY, true, "apply neutral b with GPU-baked warm");

        // Committed atomic non-neutral update tracks sb, so switching back resets sb.
        RecordingApplier ct2Applier = new RecordingApplier();
        ct2Applier.result = false;
        ColorTransform ct2 = new ColorTransform(ct2Applier);
        ct2.target(a);
        ct2.set(WARM_ROWS);
        ct2Applier.clear();
        ct2Applier.result = true;

        boolean committedNonNeutral = ct2.applyGpuBakedAtomic(null, tx -> {
            check(tx != null, "expected non-null transaction for CPU fallback warm apply");
            return true;
        });
        check(committedNonNeutral, "atomic non-neutral commit returns true");

        ct2.target(b);
        check(ct2Applier.calls.size() == 2, "switch after atomic non-neutral resets a");
        checkCall(ct2Applier.calls.get(0), sa, IDENTITY, true, "reset a after atomic commit");
        checkCall(ct2Applier.calls.get(1), sb, WARM_COLUMNS, false, "apply b after atomic commit");

        // Committed atomic neutral update clears appliedNonNeutral, so switching skips reset.
        ct2Applier.clear();
        boolean committedNeutral = ct2.applyGpuBakedAtomic(WARM_ROWS, tx -> {
            check(tx != null, "expected non-null transaction when returning to GPU-baked neutral");
            return true;
        });
        check(committedNeutral, "atomic neutral commit returns true");

        ct2Applier.clear();
        ct2.target(a);
        check(ct2Applier.calls.size() == 1, "switch after atomic neutral should skip previous reset");
        checkCall(ct2Applier.calls.get(0), sa, IDENTITY, true, "apply neutral to a");
    }

    public static void main(String[] args) throws Exception {
        Context ctx = systemContext();
        SurfaceControl sa = makeControl("idroid-ct-a");
        SurfaceControl sb = makeControl("idroid-ct-b");
        SurfaceControl sc = makeControl("idroid-ct-c");
        try {
            testSwitchResetsPrevious(ctx, sa, sb);
            testTargetNullResetsAndKeepsMatrix(ctx, sa, sc);
            testSameTargetAndSharedControlSkipReset(ctx, sa, sb);
            testReleasedControlSkipsReset(ctx, sb);
            testUnappliedResultTracksState(ctx, sa, sb);
            testResetFailureDoesNotDisableTarget(ctx, sa, sb);
            testGpuBakedAtomicResetsPrevious(ctx, sa, sb);
        } finally {
            sa.release();
            sb.release();
            sc.release();
        }
        System.out.println("ColorTransformTest OK");
        System.exit(0);
    }
}
