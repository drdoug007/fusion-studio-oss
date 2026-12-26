package com.fusionstudio.sidecar.gpmf;

import com.fusionstudio.sidecar.ai.Json;
import java.nio.file.*;
import java.util.*;

/** Standalone numerical diagnostic; no video decoding or preset mutations.
 * java ...MotionConventionValidation original.MP4 output.json [accelAxesCSV] [gyroTimeShiftSec] [gyroAxesCSV] [sampleTimesCSV] [rawBiasRadSecCSV] */
public final class MotionConventionValidation {
    private MotionConventionValidation() {}
    static GpmfExtractor.TelemetryData shiftGyroForDiagnostic(GpmfExtractor.TelemetryData data,double shift) {
        if(!Double.isFinite(shift) || Math.abs(shift)>.25)throw new IllegalArgumentException("Diagnostic gyro shift must be finite and within ±0.25 s");
        if(shift==0)return data;
        var gyro=data.gyroRadSec().stream()
                .map(s->new GpmfExtractor.Vec3Sample(s.timestampSec()-shift,s.x(),s.y(),s.z()))
                .filter(s->s.timestampSec()>=0).toList();
        return new GpmfExtractor.TelemetryData(gyro,data.accelMps2(),data.magnetometer(),data.sensorPackets());
    }
    private static MadgwickAHRS.SensorAxes parseAxes(String value) {
        int[] axes=Arrays.stream(value.split(",")).mapToInt(Integer::parseInt).toArray();
        if(axes.length!=3)throw new IllegalArgumentException("Expected three signed channel indices");
        return new MadgwickAHRS.SensorAxes(axes[0],axes[1],axes[2]);
    }
    static double[] parseSampleTimes(String value) {
        double[] times=Arrays.stream(value.split(",")).mapToDouble(Double::parseDouble).sorted().distinct().toArray();
        if(times.length==0 || Arrays.stream(times).anyMatch(t->!Double.isFinite(t) || t<0 || t>86400))
            throw new IllegalArgumentException("Expected finite sample times within 0..86400 seconds");
        return times;
    }
    static GpmfExtractor.TelemetryData subtractBiasForDiagnostic(GpmfExtractor.TelemetryData data,double[] bias) {
        if(bias.length!=3 || Arrays.stream(bias).anyMatch(b->!Double.isFinite(b) || Math.abs(b)>.05))
            throw new IllegalArgumentException("Expected three finite diagnostic raw gyro biases within ±0.05 rad/s");
        if(Arrays.stream(bias).allMatch(b->b==0))return data;
        var gyro=data.gyroRadSec().stream().map(s->new GpmfExtractor.Vec3Sample(s.timestampSec(),
                (float)(s.x()-bias[0]),(float)(s.y()-bias[1]),(float)(s.z()-bias[2]))).toList();
        return new GpmfExtractor.TelemetryData(gyro,data.accelMps2(),data.magnetometer(),data.sensorPackets());
    }
    public static void main(String[] args) throws Exception {
        if(args.length<2 || args.length>7)throw new IllegalArgumentException("Expected original MP4, output JSON, optional accel axes CSV, gyro time shift, gyro axes CSV, sample times CSV, raw bias CSV");
        var accelAxes=MadgwickAHRS.LEGACY_SENSOR_AXES;
        if(args.length>=3)accelAxes=parseAxes(args[2]);
        double gyroShift=args.length>=4 ? Double.parseDouble(args[3]) : 0;
        var selectedAxes=args.length>=5 ? parseAxes(args[4]) : null;
        double[] bias=args.length==7 ? Arrays.stream(args[6].split(",")).mapToDouble(Double::parseDouble).toArray() : new double[3];
        var data=subtractBiasForDiagnostic(shiftGyroForDiagnostic(new GpmfExtractor().extract(Path.of(args[0])),gyroShift),bias);
        Map<String,Object> result=new LinkedHashMap<>();
        result.put("source",Path.of(args[0]).toAbsolutePath().toString());
        result.put("gyroTimeShiftSec",gyroShift);
        result.put("rawGyroBiasRadSec",Arrays.stream(bias).boxed().toList());
        result.put("gyroSampleCount",data.gyroRadSec().size());result.put("accelSampleCount",data.accelMps2().size());
        if(selectedAxes==null) {
            result.put("gyro",data.gyroRadSec().stream().map(s->List.of(s.timestampSec(),s.x(),s.y(),s.z())).toList());
            result.put("accel",data.accelMps2().stream().map(s->List.of(s.timestampSec(),s.x(),s.y(),s.z())).toList());
        }
        List<Object> candidates=new ArrayList<>();
        double[] times=args.length>=6 ? parseSampleTimes(args[5]) : new double[]{0,30,60,180,260,315,330,350,375,400};
        if(data.gyroRadSec().isEmpty() || times[times.length-1]>data.gyroRadSec().getLast().timestampSec())
            throw new IllegalArgumentException("Requested diagnostic times exceed available gyro samples");
        for(int x=1;x<=3;x++)for(int y=1;y<=3;y++)for(int z=1;z<=3;z++) {
            if(x==y || x==z || y==z)continue;
            for(int sx:new int[]{-1,1})for(int sy:new int[]{-1,1})for(int sz:new int[]{-1,1}) {
                var axes=new MadgwickAHRS.SensorAxes(x*sx,y*sy,z*sz);
                if(selectedAxes!=null && !selectedAxes.equals(axes))continue;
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
