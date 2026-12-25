// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import android.hardware.SensorManager;

public final class MotionLinkTest {
    private static int failures;

    private static float angleDiff(float a, float b) {
        float d = Math.abs(a - b) % 360f;
        return d > 180f ? 360f - d : d;
    }

    private static void check(boolean ok, String label) {
        if (!ok) {
            System.err.println("FAIL: " + label);
            failures++;
        } else {
            System.out.println("ok: " + label);
        }
    }

    private static float legacyHeading(float[] portrait) {
        float[] matrix = new float[9];
        float[] angles = new float[3];
        SensorManager.getRotationMatrixFromVector(matrix, portrait);
        SensorManager.getOrientation(matrix, angles);
        return (float) ((Math.toDegrees(angles[0]) + 360.0) % 360.0);
    }

    // Quaternion multiplication for [w, x, y, z].
    private static float[] mul(float[] a, float[] b) {
        return new float[] {
            a[0] * b[0] - a[1] * b[1] - a[2] * b[2] - a[3] * b[3],
            a[0] * b[1] + a[1] * b[0] + a[2] * b[3] - a[3] * b[2],
            a[0] * b[2] - a[1] * b[3] + a[2] * b[0] + a[3] * b[1],
            a[0] * b[3] + a[1] * b[2] - a[2] * b[1] + a[3] * b[0],
        };
    }

    private static float[] axisAngle(float ax, float ay, float az, double deg) {
        double half = Math.toRadians(deg) * 0.5;
        float s = (float) Math.sin(half);
        return new float[] { (float) Math.cos(half), ax * s, ay * s, az * s };
    }

    private static void testUnavailableFlags() {
        float[] portrait = { 0f, 0f, 0f, 1f };
        check(MotionLink.headingFromEnu(false, true, portrait) == -1f,
                "non-magnetic rotation returns -1");
        check(MotionLink.headingFromEnu(true, false, portrait) == -1f,
                "missing rotation sample returns -1");
        check(MotionLink.headingFromEnu(false, false, portrait) == -1f,
                "non-magnetic and missing sample returns -1");
    }

    private static void testFlatAndTiltedHeadings() {
        float[] enu = new float[4];
        float[] headings = { 0f, 90f, 180f, 270f };
        for (float h : headings) {
            float[] qFlat = axisAngle(0f, 0f, 1f, -h);
            MotionAxes.remapQuaternion(MotionAxes.ROTATION_0, qFlat, enu);
            float got = MotionLink.headingFromEnu(true, true, enu);
            float legacy = legacyHeading(enu);
            check(angleDiff(got, h) < 0.1f,
                    "flat heading=" + h + " got=" + got + " legacy=" + legacy);
            check(angleDiff(got, legacy) < 0.1f,
                    "flat matches getOrientation at " + h + " got=" + got + " legacy=" + legacy);
        }

        // Upright portrait (pitch +90 deg around +X): back camera faces heading h.
        for (float h : headings) {
            float[] qUpright = mul(axisAngle(0f, 0f, 1f, -h), axisAngle(1f, 0f, 0f, 90.0));
            MotionAxes.remapQuaternion(MotionAxes.ROTATION_0, qUpright, enu);
            float got = MotionLink.headingFromEnu(true, true, enu);
            float legacy = legacyHeading(enu);
            check(angleDiff(got, h) < 0.5f,
                    "upright heading=" + h + " got=" + got + " (legacy=" + legacy + ")");
        }

        // Tilted 10 deg past vertical (pitch +100 deg around +X, facing North).
        // Legacy getOrientation flips ~180 deg while headingFromEnu stays near 0 deg.
        float[] qPastVertical = mul(axisAngle(0f, 0f, 1f, 0.0), axisAngle(1f, 0f, 0f, 100.0));
        MotionAxes.remapQuaternion(MotionAxes.ROTATION_0, qPastVertical, enu);
        float gotPast = MotionLink.headingFromEnu(true, true, enu);
        float legacyPast = legacyHeading(enu);
        check(angleDiff(gotPast, 0f) < 1.0f,
                "past-vertical +100deg stays near 0: got=" + gotPast + " legacy=" + legacyPast);
        check(angleDiff(legacyPast, 180f) < 1.0f,
                "legacy getOrientation flips to ~180 at +100deg: legacy=" + legacyPast);

        // Landscape-natural tablet/foldable sensor remaps (ROTATION_90 / ROTATION_270).
        float[] qRot90 = mul(axisAngle(0f, 0f, 1f, -90.0), axisAngle(0f, 0f, 1f, 90.0));
        MotionAxes.remapQuaternion(MotionAxes.ROTATION_90, qRot90, enu);
        check(angleDiff(MotionLink.headingFromEnu(true, true, enu), 90f) < 0.5f,
                "ROTATION_90 remapped flat East stays 90");

        float[] qRot270 = mul(axisAngle(0f, 0f, 1f, -90.0), axisAngle(0f, 0f, 1f, -90.0));
        MotionAxes.remapQuaternion(MotionAxes.ROTATION_270, qRot270, enu);
        check(angleDiff(MotionLink.headingFromEnu(true, true, enu), 90f) < 0.5f,
                "ROTATION_270 remapped flat East stays 90");
    }

    public static void main(String[] args) {
        testUnavailableFlags();
        testFlatAndTiltedHeadings();
        if (failures > 0) {
            System.err.println(failures + " failed");
            System.exit(1);
        }
        System.out.println("MotionLinkTest: ok");
    }
}
