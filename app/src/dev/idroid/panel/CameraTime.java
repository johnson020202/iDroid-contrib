// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

/**
 * Converts Camera2 frame timestamps to host CLOCK_MONOTONIC nanoseconds so camera PTS
 * shares the same clock domain as MotionSensors IMU events.
 */
final class CameraTime {
    private CameraTime() {}

    static long toMonotonicNanos(long frameTimestampNs, boolean realtimeSource,
                                 long elapsedRealtimeNs, long monotonicNs) {
        if (!realtimeSource || frameTimestampNs <= 0L) return frameTimestampNs;
        long converted = frameTimestampNs - (elapsedRealtimeNs - monotonicNs);
        return converted > 0L ? converted : frameTimestampNs;
    }
}
