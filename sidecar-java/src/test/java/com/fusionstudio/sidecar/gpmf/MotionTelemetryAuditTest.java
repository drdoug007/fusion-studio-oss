package com.fusionstudio.sidecar.gpmf;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class MotionTelemetryAuditTest {
    private static byte[] join(byte[]... parts) {
        var out = new ByteArrayOutputStream();
        for (byte[] part : parts) out.writeBytes(part);
        return out.toByteArray();
    }

    private static byte[] klv(String key, char type, int size, byte[] payload) {
        var out = ByteBuffer.allocate(8 + ((payload.length + 3) & ~3));
        out.put(key.getBytes(StandardCharsets.US_ASCII)).put((byte) type).put((byte) size)
                .putShort((short) (payload.length / size)).put(payload);
        return out.array();
    }

    @Test void decodesScopedClocksUnsignedCountersUnitsAndLegacySampleTimes() {
        byte[] gyro = klv("STRM", (char) 0, 1, join(
                klv("STNM", 'c', 1, "Gyroscope (z,x,y)".getBytes(StandardCharsets.UTF_8)),
                klv("SIUN", 'c', 1, "rad/s".getBytes(StandardCharsets.ISO_8859_1)),
                klv("STMP", 'J', 8, ByteBuffer.allocate(8).putLong(10117134).array()),
                klv("TICK", 'L', 4, ByteBuffer.allocate(4).putInt(-1).array()),
                klv("TSMP", 'L', 4, ByteBuffer.allocate(4).putInt(-2).array()),
                klv("SCAL", 's', 2, ByteBuffer.allocate(2).putShort((short) 2).array()),
                klv("GYRO", 's', 6, ByteBuffer.allocate(12).putShort((short) 2).putShort((short) 4)
                        .putShort((short) -6).putShort((short) 8).putShort((short) 10).putShort((short) 12).array())));
        byte[] accel = klv("STRM", (char) 0, 1, join(
                klv("SIUN", 'c', 1, "m/s²".getBytes(StandardCharsets.ISO_8859_1)),
                klv("ACCL", 'f', 12, ByteBuffer.allocate(12).putFloat(1).putFloat(2).putFloat(3).array())));
        byte[] mag = klv("STRM", (char) 0, 1, join(
                klv("SIUN", 'c', 1, "µT".getBytes(StandardCharsets.ISO_8859_1)),
                klv("MAGN", 'f', 12, ByteBuffer.allocate(12).putFloat(-5.6f).putFloat(-13.4f).putFloat(-28.8f).array())));
        var data = GpmfExtractor.decodePacket(klv("DEVC", (char) 0, 1, join(gyro, accel, mag)), 4, 1);
        assertEquals(2, data.gyroRadSec().size());
        assertEquals(new GpmfExtractor.Vec3Sample(4, 1, 2, -3), data.gyroRadSec().getFirst());
        assertEquals(4.5, data.gyroRadSec().getLast().timestampSec());
        var packet = data.sensorPackets().getFirst();
        assertEquals(10117134L, packet.timestampMicros());
        assertEquals(4294967295L, packet.tickMillis());
        assertEquals(4294967294L, packet.totalSamples());
        assertEquals("Gyroscope (z,x,y)", packet.label());
        assertEquals("m/s²", data.sensorPackets().get(1).units());
        assertEquals("µT", data.sensorPackets().get(2).units());
        assertEquals(-1, data.sensorPackets().get(1).timestampMicros());
        assertEquals("", data.sensorPackets().get(2).label());
        assertEquals(new GpmfExtractor.Vec3Sample(4, 1, 2, 3), data.accelMps2().getFirst());
        assertEquals(-5.6f, data.magnetometer().getFirst().x());
    }
}
