package com.fusionstudio.sidecar.gpmf;

import com.fusionstudio.sidecar.ai.Json;
import java.nio.file.*;
import java.util.*;

/** Read-only raw sensor clock/unit audit, separate from production filtering. */
public final class MotionTelemetryAudit {
    private MotionTelemetryAudit() {}
    public static void main(String[] args) throws Exception {
        if(args.length!=2)throw new IllegalArgumentException("Expected original MP4 and output JSON");
        var data=new GpmfExtractor().extract(Path.of(args[0]));
        List<Object> packets=new ArrayList<>();
        for(var p:data.sensorPackets()) {
            Map<String,Object> row=new LinkedHashMap<>();
            row.put("key",p.key());row.put("label",p.label());row.put("units",p.units());
            row.put("packetTimeSec",p.packetTimeSec());row.put("packetDurationSec",p.packetDurationSec());
            row.put("timestampMicros",p.timestampMicros());row.put("tickMillis",p.tickMillis());row.put("totalSamples",p.totalSamples());
            row.put("firstSampleIndex",p.firstSampleIndex());row.put("sampleCount",p.sampleCount());packets.add(row);
        }
        Map<String,Object> report=new LinkedHashMap<>();
        report.put("source",Path.of(args[0]).toAbsolutePath().toString());
        report.put("gyro",samples(data.gyroRadSec()));report.put("accel",samples(data.accelMps2()));
        report.put("magnetometer",samples(data.magnetometer()));report.put("packets",packets);
        report.put("productionTimestampsChanged",false);
        Files.writeString(Path.of(args[1]),Json.write(report));
        System.out.println("Audited "+data.sensorPackets().size()+" sensor packets; "+data.magnetometer().size()+" magnetic samples.");
    }
    private static List<List<Number>> samples(List<GpmfExtractor.Vec3Sample> samples) {
        return samples.stream().map(s->List.<Number>of(s.timestampSec(),s.x(),s.y(),s.z())).toList();
    }
}
