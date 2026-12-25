// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

/**
 * Parses progress and error lines emitted by {@code libfwprep.so install}.
 * Kept free of Android imports so host JVM tests can verify protocol handling directly.
 */
final class FirmwareProgress {
    static final String[] STEPS = {"system", "cryptex", "cache", "registry", "data"};

    private final long[] weights;
    private final boolean[] completed;
    final long total;
    int step = -1;
    long base;
    long done;
    boolean finished;
    String lastError;

    FirmwareProgress(long[] weights) {
        this.weights = weights;
        this.completed = new boolean[weights.length];
        long sum = 0;
        for (long w : weights) {
            if (w > 0) sum = (sum > Long.MAX_VALUE - w) ? Long.MAX_VALUE : sum + w;
        }
        this.total = sum;
    }

    static String stepName(int step) {
        return step >= 0 && step < STEPS.length ? STEPS[step] : null;
    }

    private static int indexOf(String step) {
        for (int i = 0; i < STEPS.length; i++) if (STEPS[i].equals(step)) return i;
        return -1;
    }

    void accept(String line) {
        if (line == null || line.isEmpty()) return;
        String[] w = line.split(" ", 3);
        if (w[0].equals("step") && w.length > 1) {
            if (step >= 0 && step < weights.length && !completed[step]) {
                completed[step] = true;
                long weight = Math.max(0L, weights[step]);
                base = (base > total - weight) ? total : base + weight;
            }
            step = indexOf(w[1]);
            if (w[1].equals("done")) finished = true;
            done = Math.max(done, Math.min(base, total));
        } else if (w[0].equals("progress") && w.length > 2 && step >= 0 && step < weights.length) {
            if (completed[step]) return;
            long a, t;
            try {
                a = Long.parseLong(w[1]);
                t = Long.parseLong(w[2].split(" ", 2)[0]);
            } catch (NumberFormatException ignored) {
                return;
            }
            long weight = Math.max(0L, weights[step]);
            // Unpacking reports bytes written (and files); the others "n of t".
            long part;
            if (a <= 0 || weight == 0) {
                part = 0;
            } else if (step <= 1) {
                part = Math.min(a, weight);
            } else if (t <= 0) {
                part = 0;
            } else if (a >= t) {
                part = weight;
            } else {
                part = Math.min(weight, (long) (weight * ((double) a / t)));
            }
            long candidate = (base > total - part) ? total : base + part;
            done = Math.max(done, candidate);
        } else if (w[0].equals("error") && line.length() > 6 && line.charAt(5) == ' ') {
            String message = line.substring(6);
            if (!message.trim().isEmpty()) lastError = message;
        }
    }
}
