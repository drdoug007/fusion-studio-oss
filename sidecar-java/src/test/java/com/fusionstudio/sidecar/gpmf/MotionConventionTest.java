package com.fusionstudio.sidecar.gpmf;

import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class MotionConventionTest {
    @Test void signedAxesRejectMissingRepeatedOrOutOfRangeChannels() {
        for(int[] axes:List.of(new int[]{0,2,3},new int[]{1,1,3},new int[]{1,-1,3},new int[]{1,2,4},new int[]{Integer.MIN_VALUE,2,3}))
            assertThrows(IllegalArgumentException.class,()->new MadgwickAHRS.SensorAxes(axes[0],axes[1],axes[2]));
    }

    @Test void gyroOnlySignedConventionsMatchKnownConstantAngularVelocity() {
        List<GpmfExtractor.Vec3Sample> gyro=new ArrayList<>();
        for(int i=0;i<=100;i++)gyro.add(new GpmfExtractor.Vec3Sample(i*.01,.1f,-.2f,.3f));
        var data=new GpmfExtractor.TelemetryData(gyro,List.of());
        int[][] conventions={{1,2,3},{2,3,1},{-2,3,1},{2,-3,-1}};
        double[][] expectedRates={{.1,-.2,.3},{-.2,.3,.1},{.2,.3,.1},{-.2,-.3,-.1}};
        for(int i=0;i<conventions.length;i++) {
            int[] axes=conventions[i];double[] w=expectedRates[i];
            var orientations=new MadgwickAHRS(.05f).computeOrientations(data,new MadgwickAHRS.SensorAxes(axes[0],axes[1],axes[2]),MadgwickAHRS.LEGACY_SENSOR_AXES);
            var q=orientations.getLast();double angle=Math.sqrt(w[0]*w[0]+w[1]*w[1]+w[2]*w[2]);
            assertArrayEquals(new double[]{Math.cos(angle/2),Math.sin(angle/2)*w[0]/angle,Math.sin(angle/2)*w[1]/angle,Math.sin(angle/2)*w[2]/angle},
                    new double[]{q.w(),q.x(),q.y(),q.z()},1e-4);
        }
    }

    @Test void diagnosticMappingsNeverChangeProductionDefaults() {
        var data=new GpmfExtractor.TelemetryData(List.of(new GpmfExtractor.Vec3Sample(0,.1f,.2f,.3f),new GpmfExtractor.Vec3Sample(.01,.1f,.2f,.3f)),
                List.of(new GpmfExtractor.Vec3Sample(0,6.85f,.2f,7.63f)));
        var filter=new MadgwickAHRS(.05f);
        var baseline=filter.computeOrientations(data);
        filter.computeOrientations(data,new MadgwickAHRS.SensorAxes(2,-3,-1),new MadgwickAHRS.SensorAxes(-2,3,1));
        assertEquals(baseline,filter.computeOrientations(data));
        assertEquals(baseline,filter.computeOrientations(data,MadgwickAHRS.LEGACY_SENSOR_AXES,MadgwickAHRS.LEGACY_SENSOR_AXES));
    }
}
