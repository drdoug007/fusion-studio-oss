package com.fusionstudio.sidecar;

import com.fusionstudio.sidecar.ai.Json;
import com.fusionstudio.sidecar.gpmf.FusionCalibration;
import com.fusionstudio.sidecar.render.AbsoluteLensProjection;
import com.fusionstudio.sidecar.render.StitchMapGenerator;
import org.junit.jupiter.api.Test;
import java.nio.file.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class AbsoluteLensProjectionTest {
    private static Map<String,Object> object(Object value) { return Json.parseObject(Json.write(value)); }
    private static List<Double> numbers(Object value) { return ((List<?>)value).stream().map(n->((Number)n).doubleValue()).toList(); }
    private static double[] vector(Object value) { return numbers(value).stream().mapToDouble(Double::doubleValue).toArray(); }
    private static FusionCalibration.Lens lens(Object value) {
        var m=object(value);
        return new FusionCalibration.Lens(numbers(m.get("polynomial")),((Number)m.get("centerX")).doubleValue(),
                ((Number)m.get("centerY")).doubleValue(),((Number)m.get("maxHalfFovDeg")).doubleValue(),Map.of());
    }
    private static Map<String,Object> fixture() throws Exception {
        return Json.parseObject(Files.readString(Path.of("../tools/calibration/data/0640-absolute-rays.json")));
    }
    private static FusionCalibration.Profile profile(Map<String,Object> fixture) {
        var p=object(fixture.get("profile"));
        Map<String,List<Double>> geometry=new HashMap<>();
        object(p.get("geometry")).forEach((key,value)->geometry.put(key,numbers(value)));
        return new FusionCalibration.Profile(lens(p.get("front")),lens(p.get("back")),geometry,(String)p.get("fingerprint"));
    }

    @Test void exportProjectionRecoversIndependentFrozenCandidateSourceCoordinates() throws Exception {
        var fixture=fixture();var profile=profile(fixture);
        var projection=new AbsoluteLensProjection(profile,0,0,0);
        for(Object value:(List<?>)fixture.get("samples")) {
            var sample=object(value);
            double[] body=vector(sample.get("bodyRay")), local=body.clone(), uv=new double[2], expected=vector(sample.get("uvTopDown"));
            boolean back=Boolean.TRUE.equals(sample.get("back"));
            if(back) projection.backRay(body,local);
            projection.projectLocal(local,back,Math.toRadians(100),.453,.5,.5,uv);
            assertEquals(expected[0],uv[0],1e-8);
            assertEquals(1-expected[1],uv[1],1e-8);
            // Same center/radius correction semantics as the preview shader.
            double[] adjusted=new double[2];
            projection.projectLocal(local,back,Math.toRadians(100),.46,.501,.498,adjusted);
            double dy=(back?profile.back():profile.front()).centerY()/profile.geometry().get("CAPH").getFirst();
            assertEquals(.501+(uv[0]-.5)*.46/.453,adjusted[0],1e-12);
            assertEquals(.498+dy+(uv[1]-.5-dy)*.46/.453,adjusted[1],1e-12);
        }
    }

    @Test void signedUserCorrectionOrderMatchesShaderAndCutoffIsNotClamped() throws Exception {
        var p=profile(fixture());
        var neutral=new AbsoluteLensProjection(p,0,0,0);
        var corrected=new AbsoluteLensProjection(p,1.2,-1.7,.6);
        double[] input={.3,-.4,Math.sqrt(.75)}, expected=new double[3], actual=new double[3];
        // Apply shader Rz(-roll), Rx(-pitch), Ry(-yaw) to a vector independently.
        double x=input[0],y=input[1],z=input[2],a=Math.toRadians(-.6);
        double nx=Math.cos(a)*x-Math.sin(a)*y;y=Math.sin(a)*x+Math.cos(a)*y;x=nx;
        a=Math.toRadians(1.7);double ny=Math.cos(a)*y-Math.sin(a)*z;z=Math.sin(a)*y+Math.cos(a)*z;y=ny;
        a=Math.toRadians(-1.2);nx=Math.cos(a)*x+Math.sin(a)*z;z=-Math.sin(a)*x+Math.cos(a)*z;x=nx;
        neutral.backRay(new double[]{x,y,z},expected);corrected.backRay(input,actual);
        assertArrayEquals(expected,actual,1e-12);
        double[] uv=new double[2];
        neutral.projectLocal(new double[]{0,0,-1},false,Math.toRadians(100),.453,.5,.5,uv);
        assertArrayEquals(new double[]{-1,-1},uv);
        assertFalse(AbsoluteLensProjection.supported(new FusionCalibration.Profile(p.front(),p.back(),Map.of(),p.fingerprint())));
    }

    @Test void exportMapsUseDistinctModeCacheAndBlackForUnsupportedRays() throws Exception {
        var p=profile(fixture());var cal=StitchMapGenerator.Calibration.defaults();
        var absolute=StitchMapGenerator.generateOrGetCached(16,8,cal,p,true);
        var normalized=StitchMapGenerator.generateOrGetCached(16,8,cal,p);
        assertNotEquals(absolute.frontX(),normalized.frontX());
        byte[] bytes=Files.readAllBytes(absolute.frontX());
        int start="P5\n16 8\n65535\n".length();
        // First output column points away from Front, outside its FOV.
        assertEquals(65535,((bytes[start]&255)<<8)|(bytes[start+1]&255));
        assertThrows(java.io.IOException.class,()->StitchMapGenerator.generateOrGetCached(16,8,cal,null,true));
    }
}
