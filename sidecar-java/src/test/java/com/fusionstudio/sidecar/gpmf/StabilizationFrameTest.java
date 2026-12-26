package com.fusionstudio.sidecar.gpmf;

import org.junit.jupiter.api.Test;
import java.nio.file.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class StabilizationFrameTest {
    private static double[] rotate(double[] q,double[] v) {
        double w=q[0],x=q[1],y=q[2],z=q[3],n=Math.sqrt(w*w+x*x+y*y+z*z);
        w/=n;x/=n;y/=n;z/=n;
        double tx=2*(y*v[2]-z*v[1]),ty=2*(z*v[0]-x*v[2]),tz=2*(x*v[1]-y*v[0]);
        return new double[]{v[0]+w*tx+y*tz-z*ty,v[1]+w*ty+z*tx-x*tz,v[2]+w*tz+x*ty-y*tx};
    }
    private static double[] v360Rotate(double[] angles,double[] v) {
        double y=Math.toRadians(angles[0]),p=Math.toRadians(angles[1]),r=Math.toRadians(angles[2]);
        double x1=Math.cos(r)*v[0]-Math.sin(r)*v[1],y1=Math.sin(r)*v[0]+Math.cos(r)*v[1];
        double y2=Math.cos(p)*y1-Math.sin(p)*v[2],z2=Math.sin(p)*y1+Math.cos(p)*v[2];
        return new double[]{Math.cos(y)*x1+Math.sin(y)*z2,y2,-Math.sin(y)*x1+Math.cos(y)*z2};
    }
    private static GpmfExtractor.TelemetryData stationary(float raw0,float raw1,float raw2) {
        return new GpmfExtractor.TelemetryData(
                List.of(new GpmfExtractor.Vec3Sample(0,0,0,0),new GpmfExtractor.Vec3Sample(0.01,0,0,0)),
                List.of(new GpmfExtractor.Vec3Sample(0,raw0,raw1,raw2)));
    }
    private static double[] values(MadgwickAHRS.OrientationSample q) { return new double[]{q.w(),q.x(),q.y(),q.z()}; }
    @Test void gravityIsRendererYUpForUprightTiltedAndInvertedPoses() {
        for(float[] raw:List.of(new float[]{1,0,0},new float[]{0,0,1},new float[]{0,0,-1},new float[]{6.85f,0.2f,7.63f},new float[]{-1,0,0})) {
            var samples=new MadgwickAHRS(0.05f).computeOrientations(stationary(raw[0],raw[1],raw[2]));
            double n=Math.sqrt(raw[0]*raw[0]+raw[1]*raw[1]+raw[2]*raw[2]);
            for(var sample:samples) assertArrayEquals(new double[]{0,1,0},rotate(values(sample),new double[]{raw[1]/n,raw[0]/n,raw[2]/n}),1e-4);
        }
    }
    @Test void noGravityReferencePreservesInitialCameraAndFilterReuseResetsState() {
        var filter=new MadgwickAHRS(0.05f);
        filter.computeOrientations(stationary(0,0,1));
        var gyroOnly=new GpmfExtractor.TelemetryData(List.of(new GpmfExtractor.Vec3Sample(0,0,0,0)),List.of());
        assertArrayEquals(new double[]{1,0,0,0},values(filter.computeOrientations(gyroOnly).getFirst()),1e-7);
        assertEquals(new MadgwickAHRS(0.05f).computeOrientations(stationary(1,0,0)),filter.computeOrientations(stationary(1,0,0)));
    }
    @Test void v360MatchesShaderInverseQuaternionInYDownIncludingGimbalLock() {
        for(double[] q:List.of(new double[]{1,0,0,0},new double[]{0.85,0.17,0.28,-0.35},new double[]{Math.sqrt(0.5),Math.sqrt(0.5),0,0},new double[]{0,0,1,0})) {
            for(double[] downRay:List.of(new double[]{1,0,0},new double[]{0,1,0},new double[]{0,0,1})) {
                double[] bodyUp=rotate(new double[]{q[0],-q[1],-q[2],-q[3]},new double[]{downRay[0],-downRay[1],downRay[2]});
                double[] expected={bodyUp[0],-bodyUp[1],bodyUp[2]};
                assertArrayEquals(expected,v360Rotate(StabilizationFrame.v360Angles(q),downRay),1e-7);
            }
        }
    }
    @Test void original0640GravityIsLeveledWithoutChangingLensGeometry() throws Exception {
        Path source=Path.of(System.getProperty("user.home"),"2018-12-28/100GFRNT/GPFR0640.MP4");
        assumeTrue(Files.isRegularFile(source));
        var data=new GpmfExtractor().extract(source);
        var a=data.accelMps2().getFirst();
        var q=new MadgwickAHRS(0.05f).computeOrientations(data).getFirst();
        double n=Math.sqrt(a.x()*a.x()+a.y()*a.y()+a.z()*a.z());
        assertArrayEquals(new double[]{0,1,0},rotate(values(q),new double[]{a.y()/n,a.x()/n,a.z()/n}),0.002);
    }
}
