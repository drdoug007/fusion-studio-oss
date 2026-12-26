package com.fusionstudio.sidecar;

import com.fusionstudio.sidecar.gpmf.GpmfExtractor;
import org.junit.jupiter.api.Test;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class TimecodeSyncTest {
    @Test void independentSourceStartsPreserveBothOffsets() {
        var params = java.util.Map.of("frontSyncSec", "0.4", "backSyncSec", "0.7");
        assertEquals(0.4, TimecodeSync.sourceStart(params, false));
        assertEquals(0.7, TimecodeSync.sourceStart(params, true));
        List<String> command = new ArrayList<>();
        TimecodeSync.addInputAt(command, "front.mp4", 5 + TimecodeSync.sourceStart(params, false));
        TimecodeSync.addInputAt(command, "back.mp4", 5 + TimecodeSync.sourceStart(params, true));
        assertEquals(List.of("-ss", "5.400000000", "-i", "front.mp4", "-ss", "5.700000000", "-i", "back.mp4"), command);
        assertEquals(0.5, TimecodeSync.sourceStart(java.util.Map.of("syncOffsetSec", "-0.5"), false));
        assertThrows(IllegalArgumentException.class, () -> TimecodeSync.sourceStart(java.util.Map.of("frontSyncSec", "-0.1"), false));
        assertThrows(IllegalArgumentException.class, () -> TimecodeSync.sourceStart(java.util.Map.of("backSyncSec", "NaN"), true));
        assertThrows(IllegalArgumentException.class, () -> TimecodeSync.sourceStart(java.util.Map.of("backSyncSec", "1.1"), true));
    }
    @Test void manualOffsetDefaultsToZeroAndRejectsInvalidValues() {
        assertEquals(0, TimecodeSync.parseOffset(null));
        assertEquals(-1, TimecodeSync.parseOffset("-1"));
        assertEquals(1, TimecodeSync.parseOffset("1"));
        assertThrows(IllegalArgumentException.class, () -> TimecodeSync.parseOffset("NaN"));
        assertThrows(IllegalArgumentException.class, () -> TimecodeSync.parseOffset("Infinity"));
        assertThrows(IllegalArgumentException.class, () -> TimecodeSync.parseOffset("1.01"));
        assertThrows(IllegalArgumentException.class, () -> TimecodeSync.parseOffset("-1.01"));
    }
    @Test void backStartingLaterTrimsFront() {
        double offset = -28 * 1001.0 / 30000;
        assertEquals(0.9342666667, TimecodeSync.sourceTime(0, offset, false), 1e-9);
        assertEquals(0, TimecodeSync.sourceTime(0, offset, true));
        assertEquals(10.9342666667, TimecodeSync.sourceTime(10, offset, false), 1e-9);
        assertEquals(10, TimecodeSync.sourceTime(10, offset, true));
    }
    @Test void frontStartingLaterTrimsBack() {
        assertEquals(0, TimecodeSync.sourceTime(0, 2.5, false));
        assertEquals(2.5, TimecodeSync.sourceTime(0, 2.5, true));
        assertEquals(12.5, TimecodeSync.sourceTime(10, 2.5, true));
    }
    @Test void alreadySyncedPairsAreNotShiftedAgain() {
        assertEquals(4, TimecodeSync.sourceTime(4, 0, false));
        assertEquals(4, TimecodeSync.sourceTime(4, 0, true));
    }
    @Test void seekIsPerInputAndNeverUsesTimestampDelay() {
        List<String> command = new ArrayList<>();
        TimecodeSync.addInput(command, "front.mp4", 5, -0.5, false);
        TimecodeSync.addInput(command, "back.mp4", 5, -0.5, true);
        TimecodeSync.addInput(command, "back.wav", 5, -0.5, true);
        assertEquals(List.of("-ss", "5.500000000", "-i", "front.mp4", "-ss", "5.000000000", "-i", "back.mp4", "-ss", "5.000000000", "-i", "back.wav"), command);
    }
    @Test void reportedFusionPairCountersRemainDiagnostic() throws Exception {
        Path root = Path.of(System.getProperty("user.home"), "2018-12-28");
        Path front = root.resolve("100GFRNT/GF010641.MP4");
        Path back = root.resolve("100GBACK/GB010641.MP4");
        assumeTrue(Files.isRegularFile(front) && Files.isRegularFile(back), "Optional real-footage regression");
        // Counter metadata is readable, but does not determine the manual
        // default: the user can choose zero or either offset direction.
        double offset = GpmfExtractor.extractBackOffsetSec(front, back);
        assertEquals(28 * 1001.0 / 30000, offset, 1e-8);
        assertEquals(0, TimecodeSync.sourceTime(0, offset, false));
        assertEquals(0.9342666667, TimecodeSync.sourceTime(0, offset, true), 1e-9);
    }
}
