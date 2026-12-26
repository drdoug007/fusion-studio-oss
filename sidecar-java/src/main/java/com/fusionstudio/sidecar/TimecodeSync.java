package com.fusionstudio.sidecar;

import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Positive offset advances Back; negative advances Front. Both output
 * timelines begin at matching content without duplicating missing frames. */
final class TimecodeSync {
    private TimecodeSync() {}

    static double sourceStart(Map<String, ?> params, boolean back) {
        String key = back ? "backSyncSec" : "frontSyncSec";
        Object raw = params.get(key);
        if (raw == null) {
            Object legacy = params.get("syncOffsetSec");
            return sourceTime(0, parseOffset(legacy == null ? null : legacy.toString()), back);
        }
        double value = Double.parseDouble(raw.toString());
        if (!Double.isFinite(value) || value < 0 || value > 1) {
            throw new IllegalArgumentException(key + " must be between 0 and 1 seconds");
        }
        return value;
    }

    static void addInputAt(List<String> cmd, String input, double sourceSec) {
        cmd.addAll(List.of("-ss", String.format(Locale.ROOT, "%.9f", sourceSec), "-i", input));
    }

    static double parseOffset(String raw) {
        double value = raw == null ? 0 : Double.parseDouble(raw);
        if (!Double.isFinite(value) || value < -1 || value > 1) {
            throw new IllegalArgumentException("syncOffsetSec must be between -1 and +1 seconds");
        }
        return value;
    }

    static double sourceTime(double timelineSec, double offset, boolean back) {
        return timelineSec + Math.max(0.0, back ? offset : -offset);
    }

    static void addInput(List<String> cmd, String input, double timelineSec, double offset, boolean back) {
        cmd.addAll(List.of("-ss", String.format(Locale.ROOT, "%.9f", sourceTime(timelineSec, offset, back)), "-i", input));
    }
}
