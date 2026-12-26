package com.fusionstudio.sidecar.gpmf;

import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class MotionConventionTest {
    @Test void diagnosticBiasIsSubtractedInRawChannelsWithoutChangingSourceSamples() {
        var data=new GpmfExtractor.TelemetryData(List.of(new GpmfExtractor.Vec3Sample(1,.1f,.2f,.3f)),List.of());
        var corrected=MotionConventionValidation.subtractBiasForDiagnostic(data,new double[]{.01,-.02,.03});
        assertEquals(.09,corrected.gyroRadSec().getFirst().x(),1e-6);
        assertEquals(.22,corrected.gyroRadSec().getFirst().y(),1e-6);
        assertEquals(.27,corrected.gyroRadSec().getFirst().z(),1e-6);
        assertEquals(.1,data.gyroRadSec().getFirst().x(),1e-6);
        assertSame(data,MotionConventionValidation.subtractBiasForDiagnostic(data,new double[3]));
        for(double[] bad:List.of(new double[]{1,0,0},new double[]{0,0},new double[]{Double.NaN,0,0}))
            assertThrows(IllegalArgumentException.class,()->MotionConventionValidation.subtractBiasForDiagnostic(data,bad));
    }
    @Test void denseDiagnosticTimesAreSortedUniqueFiniteAndBounded() {
        assertArrayEquals(new double[]{0,10,30},MotionConventionValidation.parseSampleTimes("30,0,10,10"));
        for(String invalid:List.of("NaN","Infinity","-1","86401",""))
            assertThrows(IllegalArgumentException.class,()->MotionConventionValidation.parseSampleTimes(invalid));
    }
    @Test void diagnosticShiftUsesTheSameSamplingDirectionAndPreservesProductionData() {
        var data=new GpmfExtractor.TelemetryData(List.of(new GpmfExtractor.Vec3Sample(0,1,2,3),new GpmfExtractor.Vec3Sample(.1,4,5,6)),List.of());
        var shifted=MotionConventionValidation.shiftGyroForDiagnostic(data,-.04);
        assertEquals(.04,shifted.gyroRadSec().getFirst().timestampSec(),1e-12);
        assertEquals(0,data.gyroRadSec().getFirst().timestampSec());
        assertSame(data,MotionConventionValidation.shiftGyroForDiagnostic(data,0));
        assertSame(data.accelMps2(),shifted.accelMps2());
        assertEquals(1,MotionConventionValidation.shiftGyroForDiagnostic(data,.04).gyroRadSec().size());
        for(double invalid:new double[]{Double.NaN,Double.POSITIVE_INFINITY,.3})
            assertThrows(IllegalArgumentException.class,()->MotionConventionValidation.shiftGyroForDiagnostic(data,invalid));
    }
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
