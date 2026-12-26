package com.fusionstudio.sidecar.gpmf;

import com.fusionstudio.sidecar.ai.Json;
import java.nio.file.*;
import java.util.*;

/** Standalone numerical diagnostic; no video decoding or preset mutations.
 * java ...MotionConventionValidation original.MP4 output.json */
public final class MotionConventionValidation {
    private MotionConventionValidation() {}
    public static void main(String[] args) throws Exception {
        if(args.length!=2 && args.length!=3)throw new IllegalArgumentException("Expected original MP4, output JSON, optional signed accel axes CSV");
        var accelAxes=MadgwickAHRS.LEGACY_SENSOR_AXES;
        if(args.length==3) {
            int[] axes=Arrays.stream(args[2].split(",")).mapToInt(Integer::parseInt).toArray();
            if(axes.length!=3)throw new IllegalArgumentException("Expected three signed channel indices");
            accelAxes=new MadgwickAHRS.SensorAxes(axes[0],axes[1],axes[2]);
        }
        var data=new GpmfExtractor().extract(Path.of(args[0]));
        Map<String,Object> result=new LinkedHashMap<>();
        result.put("source",Path.of(args[0]).toAbsolutePath().toString());
        result.put("gyro",data.gyroRadSec().stream().map(s->List.of(s.timestampSec(),s.x(),s.y(),s.z())).toList());
        result.put("accel",data.accelMps2().stream().map(s->List.of(s.timestampSec(),s.x(),s.y(),s.z())).toList());
        List<Object> candidates=new ArrayList<>();
        double[] times={0,30,60,180,260,315,330,350,375,400};
        for(int x=1;x<=3;x++)for(int y=1;y<=3;y++)for(int z=1;z<=3;z++) {
            if(x==y || x==z || y==z)continue;
            for(int sx:new int[]{-1,1})for(int sy:new int[]{-1,1})for(int sz:new int[]{-1,1}) {
                var axes=new MadgwickAHRS.SensorAxes(x*sx,y*sy,z*sz);
                var orientations=new MadgwickAHRS(.05f).computeOrientations(data,axes,accelAxes);
                List<Object> samples=new ArrayList<>();
                int index=0;
                for(double time:times) {
                    while(index+1<orientations.size() && orientations.get(index+1).timestampSec()<=time)index++;
                    var q=orientations.get(index);
                    samples.add(Map.of("requestedTime",time,"sampleTime",q.timestampSec(),"wxyz",List.of(q.w(),q.x(),q.y(),q.z())));
                }
                candidates.add(Map.of("axes",List.of(axes.x(),axes.y(),axes.z()),"samples",samples));
            }
        }
        result.put("candidates",candidates);
        result.put("beta",.05);result.put("accelerometerAxes",List.of(accelAxes.x(),accelAxes.y(),accelAxes.z()));
        result.put("applicationChanged",false);
        Files.writeString(Path.of(args[1]),Json.write(result));
        System.out.println("Wrote "+candidates.size()+" explicit gyro conventions; production convention unchanged.");
    }
}
