package com.fusionstudio.sidecar.gpmf;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

public final class GpmfExtractor {

    public record Vec3Sample(double timestampSec, float x, float y, float z) {}
    public record SensorPacket(String key, String label, String units, double packetTimeSec, double packetDurationSec,
                               long timestampMicros, long tickMillis, long totalSamples, int firstSampleIndex, int sampleCount) {}
    public record TelemetryData(List<Vec3Sample> gyroRadSec, List<Vec3Sample> accelMps2,
                                List<Vec3Sample> magnetometer, List<SensorPacket> sensorPackets) {
        public TelemetryData(List<Vec3Sample> gyro, List<Vec3Sample> accel) { this(gyro,accel,List.of(),List.of()); }
    }

    private static final Set<String> CONTAINER_BOXES = Set.of(
            "moov", "trak", "mdia", "minf", "stbl", "edts", "dinf"
    );

    public TelemetryData extract(Path mp4File) throws IOException {
        try (FileChannel channel = FileChannel.open(mp4File, StandardOpenOption.READ)) {
            long fileSize = channel.size();
            TrackTable gpmdTrack = findTrackByHandler(channel, 0, fileSize, "gpmd");
            if (gpmdTrack == null) {
                throw new IllegalArgumentException("No 'gpmd' telemetry track found in " + mp4File);
            }
            return parseAllSamples(channel, gpmdTrack);
        }
    }

    /**
     * Fusion source seek correction: positive means advance Back, negative
     * means advance Front. The counter difference is Back minus Front; these
     * camera counters must not be interpreted as wall-clock recording starts.
     * Diagnostic only: rendering uses the user's explicit sync setting.
     * Returns 0.0 when either file lacks a readable tmcd track.
     */
    public static double extractBackOffsetSec(Path frontMp4, Path backMp4) throws IOException {
        TmcdTrack front = readTmcdTrack(frontMp4);
        TmcdTrack back = readTmcdTrack(backMp4);
        if (front == null || back == null) {
            return 0.0;
        }
        double fps = front.fps;
        if (!Double.isFinite(fps) || fps <= 0.0) {
            return 0.0;
        }
        double offsetSec = (back.startFrame - front.startFrame) / fps;
        return offsetSec;
    }

    private record TmcdTrack(long startFrame, double fps) {}

    // Reads the tmcd track's start-frame counter — the 4-byte big-endian int at the
    // first chunk offset from stco/co64 — and its fps (stsd timescale /
    // frame_duration). Returns null when the file has no tmcd track, no chunk
    // offsets, or a first-chunk offset pointing past EOF.
    private static TmcdTrack readTmcdTrack(Path mp4File) throws IOException {
        try (FileChannel channel = FileChannel.open(mp4File, StandardOpenOption.READ)) {
            long fileSize = channel.size();
            TrackTable track = findTrackByHandler(channel, 0, fileSize, "tmcd");
            if (track == null || track.tmcdTimescale == 0
                    || track.chunkOffsets == null || track.chunkOffsets.length == 0) {
                return null;
            }
            long frameOffset = track.chunkOffsets[0];
            if (frameOffset < 0 || frameOffset + 4L > fileSize) {
                return null;
            }
            ByteBuffer buf = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN);
            if (channel.read(buf, frameOffset) != 4) {
                return null;
            }
            buf.flip();
            double fps = (double) track.tmcdTimescale / Math.max(track.tmcdFrameDuration, 1);
            return new TmcdTrack(buf.getInt(), fps);
        }
    }

    // --- 1. ISO BMFF (MP4) Box Walker ---

    private record BoxHeader(String type, long payloadOffset, long totalSize) {}

    private static final class TrackTable {
        String handlerSubType;
        String sampleFormat;
        long timescale = 1000;
        long[] chunkOffsets;
        int[] sampleSizes;
        int defaultSampleSize;
        int[] stscFirstChunk;
        int[] stscSamplesPerChunk;
        long tmcdTimescale;
        long tmcdFrameDuration;
        List<Long> sampleDurations = new ArrayList<>();

        boolean matches(String handlerType) {
            return handlerType.equals(handlerSubType) || handlerType.equals(sampleFormat);
        }
    }

    private static BoxHeader readBoxHeader(FileChannel ch, long pos, long limit) throws IOException {
        if (pos + 8 > limit) return null;
        ByteBuffer hdr = ByteBuffer.allocate(16).order(ByteOrder.BIG_ENDIAN);
        hdr.limit(8);
        ch.read(hdr, pos);
        hdr.flip();

        long size = Integer.toUnsignedLong(hdr.getInt());
        byte[] typeBytes = new byte[4];
        hdr.get(typeBytes);
        String type = new String(typeBytes, StandardCharsets.US_ASCII);
        long headerLen = 8;

        if (size == 1) {
            if (pos + 16 > limit) return null;
            hdr.clear();
            hdr.limit(8);
            ch.read(hdr, pos + 8);
            hdr.flip();
            size = hdr.getLong();
            headerLen = 16;
        } else if (size == 0) {
            size = limit - pos;
        }
        return new BoxHeader(type, pos + headerLen, size);
    }

    private static TrackTable findTrackByHandler(FileChannel ch, long start, long end, String handlerType) throws IOException {
        long pos = start;
        while (pos < end) {
            BoxHeader box = readBoxHeader(ch, pos, end);
            if (box == null || box.totalSize < 8) break;

            if ("trak".equals(box.type)) {
                TrackTable candidate = new TrackTable();
                parseTrackBoxes(ch, box.payloadOffset, pos + box.totalSize, candidate);
                if (candidate.matches(handlerType)) {
                    return candidate;
                }
            } else if (CONTAINER_BOXES.contains(box.type)) {
                TrackTable found = findTrackByHandler(ch, box.payloadOffset, pos + box.totalSize, handlerType);
                if (found != null) return found;
            }
            pos += box.totalSize;
        }
        return null;
    }

    private static void parseTrackBoxes(FileChannel ch, long start, long end, TrackTable track) throws IOException {
        long pos = start;
        while (pos < end) {
            BoxHeader box = readBoxHeader(ch, pos, end);
            if (box == null || box.totalSize < 8) break;

            if (CONTAINER_BOXES.contains(box.type)) {
                parseTrackBoxes(ch, box.payloadOffset, pos + box.totalSize, track);
            } else {
                long payloadLen = (pos + box.totalSize) - box.payloadOffset;
                switch (box.type) {
                    case "hdlr" -> {
                        ByteBuffer buf = readPayload(ch, box.payloadOffset, (int) Math.min(payloadLen, 32));
                        buf.position(8); // version(4) + predefined(4)
                        byte[] sub = new byte[4];
                        buf.get(sub);
                        track.handlerSubType = new String(sub, StandardCharsets.US_ASCII);
                    }
                    case "stsd" -> {
                        // FullBox header (4) + entry_count (4) + entry_size (4) + format FourCC (4) = 16 bytes
                        int stsdLen = (int) Math.min(payloadLen, 40);
                        if (stsdLen >= 16) {
                            ByteBuffer buf = readPayload(ch, box.payloadOffset, stsdLen);
                            buf.position(12);
                            byte[] fmt = new byte[4];
                            buf.get(fmt);
                            track.sampleFormat = new String(fmt, StandardCharsets.US_ASCII);
                            // After the stsd header (8), the timecode sample entry
                            // contains size/format (8), reserved/data reference (8),
                            // reserved (4), and flags (4), then timescale/duration.
                            if ("tmcd".equals(track.sampleFormat) && stsdLen >= 40) {
                                buf.position(32);
                                track.tmcdTimescale = Integer.toUnsignedLong(buf.getInt());
                                track.tmcdFrameDuration = Integer.toUnsignedLong(buf.getInt());
                            }
                        }
                    }
                    case "mdhd" -> {
                        ByteBuffer buf = readPayload(ch, box.payloadOffset, (int) Math.min(payloadLen, 32));
                        int version = Byte.toUnsignedInt(buf.get());
                        buf.position(version == 1 ? 20 : 12);
                        track.timescale = Integer.toUnsignedLong(buf.getInt());
                    }
                    case "stts" -> {
                        ByteBuffer buf = readPayload(ch, box.payloadOffset, (int) payloadLen);
                        buf.position(4);
                        int entryCount = buf.getInt();
                        for (int i = 0; i < entryCount; i++) {
                            int count = buf.getInt();
                            long delta = Integer.toUnsignedLong(buf.getInt());
                            for (int c = 0; c < count; c++) track.sampleDurations.add(delta);
                        }
                    }
                    case "stsc" -> {
                        ByteBuffer buf = readPayload(ch, box.payloadOffset, (int) payloadLen);
                        buf.position(4);
                        int entryCount = buf.getInt();
                        track.stscFirstChunk = new int[entryCount];
                        track.stscSamplesPerChunk = new int[entryCount];
                        for (int i = 0; i < entryCount; i++) {
                            track.stscFirstChunk[i] = buf.getInt();
                            track.stscSamplesPerChunk[i] = buf.getInt();
                            buf.getInt(); // sample_description_index
                        }
                    }
                    case "stsz" -> {
                        ByteBuffer buf = readPayload(ch, box.payloadOffset, (int) payloadLen);
                        buf.position(4);
                        track.defaultSampleSize = buf.getInt();
                        int sampleCount = buf.getInt();
                        if (track.defaultSampleSize == 0) {
                            track.sampleSizes = new int[sampleCount];
                            for (int i = 0; i < sampleCount; i++) track.sampleSizes[i] = buf.getInt();
                        }
                    }
                    case "stco" -> {
                        ByteBuffer buf = readPayload(ch, box.payloadOffset, (int) payloadLen);
                        buf.position(4);
                        int entryCount = buf.getInt();
                        track.chunkOffsets = new long[entryCount];
                        for (int i = 0; i < entryCount; i++) {
                            track.chunkOffsets[i] = Integer.toUnsignedLong(buf.getInt());
                        }
                    }
                    case "co64" -> {
                        ByteBuffer buf = readPayload(ch, box.payloadOffset, (int) payloadLen);
                        buf.position(4);
                        int entryCount = buf.getInt();
                        track.chunkOffsets = new long[entryCount];
                        for (int i = 0; i < entryCount; i++) {
                            track.chunkOffsets[i] = buf.getLong();
                        }
                    }
                }
            }
            pos += box.totalSize;
        }
    }

    private static ByteBuffer readPayload(FileChannel ch, long offset, int length) throws IOException {
        ByteBuffer buf = ByteBuffer.allocate(length).order(ByteOrder.BIG_ENDIAN);
        ch.read(buf, offset);
        buf.flip();
        return buf;
    }

    // --- 2. GPMF KLV Stream Decoder ---

    private TelemetryData parseAllSamples(FileChannel ch, TrackTable track) throws IOException {
        List<Vec3Sample> gyroOut = new ArrayList<>();
        List<Vec3Sample> accelOut = new ArrayList<>();
        List<Vec3Sample> magOut = new ArrayList<>();
        List<SensorPacket> packets = new ArrayList<>();

        int sampleIdx = 0;
        long currentTicks = 0;

        for (int chunkIdx = 0; chunkIdx < track.chunkOffsets.length; chunkIdx++) {
            int chunkNumber1Based = chunkIdx + 1;
            int samplesInChunk = getSamplesForChunk(track, chunkNumber1Based);
            long fileOffset = track.chunkOffsets[chunkIdx];

            for (int s = 0; s < samplesInChunk; s++) {
                int size = (track.defaultSampleSize != 0)
                        ? track.defaultSampleSize
                        : track.sampleSizes[sampleIdx];
                long durationTicks = (sampleIdx < track.sampleDurations.size())
                        ? track.sampleDurations.get(sampleIdx)
                        : 0;

                double startSec = (double) currentTicks / track.timescale;
                double durSec = (double) durationTicks / track.timescale;

                ByteBuffer payload = readPayload(ch, fileOffset, size);
                parseGpmfContainer(payload, 0, size, startSec, durSec, new float[]{1f, 1f, 1f}, gyroOut, accelOut, magOut, packets);

                fileOffset += size;
                currentTicks += durationTicks;
                sampleIdx++;
            }
        }
        return new TelemetryData(gyroOut, accelOut, magOut, packets);
    }

    /** Bounded packet decoder shared with standalone metadata tests. Source
     * timestamps remain the legacy packet interpolation until separately validated. */
    static TelemetryData decodePacket(byte[] bytes, double time, double duration) {
        var gyro=new ArrayList<Vec3Sample>();var accel=new ArrayList<Vec3Sample>();
        var mag=new ArrayList<Vec3Sample>();var packets=new ArrayList<SensorPacket>();
        new GpmfExtractor().parseGpmfContainer(ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN),0,bytes.length,
                time,duration,new float[]{1,1,1},gyro,accel,mag,packets);
        return new TelemetryData(gyro,accel,mag,packets);
    }

    private int getSamplesForChunk(TrackTable track, int chunk1Based) {
        if (track.stscFirstChunk == null || track.stscFirstChunk.length == 0) return 1;
        int spc = track.stscSamplesPerChunk[0];
        for (int i = 0; i < track.stscFirstChunk.length; i++) {
            if (chunk1Based >= track.stscFirstChunk[i]) {
                spc = track.stscSamplesPerChunk[i];
            } else {
                break;
            }
        }
        return spc;
    }

    private void parseGpmfContainer(
            ByteBuffer buf, int start, int end,
            double startSec, double durSec, float[] currentScale,
            List<Vec3Sample> gyroOut, List<Vec3Sample> accelOut, List<Vec3Sample> magOut, List<SensorPacket> packets) {
        int pos = start;
        float[] localScale = currentScale.clone();
        String label="",units="";
        long timestampMicros=-1,tickMillis=-1,totalSamples=-1;
        while (pos + 8 <= end) {
            byte[] keyBytes = new byte[4];
            buf.position(pos);
            buf.get(keyBytes);
            String key = new String(keyBytes, StandardCharsets.US_ASCII);
            byte type = buf.get();
            int structSize = Byte.toUnsignedInt(buf.get());
            int repeat = Short.toUnsignedInt(buf.getShort());
            int dataBytes = structSize * repeat;
            int paddedBytes = (dataBytes + 3) & ~3; // 32-bit alignment
            int dataStart = pos + 8;
            if (dataStart + dataBytes > end) break;
            if (type == 0x00) {
// Nested container (DEVC, STRM, etc.)
                parseGpmfContainer(buf, dataStart, dataStart + dataBytes, startSec, durSec, localScale, gyroOut, accelOut, magOut, packets);
            } else if (("STNM".equals(key) || "SIUN".equals(key)) && type=='c') {
                byte[] text=new byte[dataBytes];buf.position(dataStart);buf.get(text);
                // Fusion SIUN uses single-byte µ and superscript ², not UTF-8.
                String value=new String(text,key.equals("SIUN") ? StandardCharsets.ISO_8859_1 : StandardCharsets.UTF_8).replace("\0","");
                if(key.equals("STNM"))label=value;else units=value;
            } else if ("STMP".equals(key) && type=='J' && dataBytes==8) {
                timestampMicros=buf.getLong(dataStart);
            } else if ("TICK".equals(key) && type=='L' && dataBytes==4) {
                tickMillis=Integer.toUnsignedLong(buf.getInt(dataStart));
            } else if ("TSMP".equals(key) && type=='L' && dataBytes==4) {
                totalSamples=Integer.toUnsignedLong(buf.getInt(dataStart));
            } else if ("SCAL".equals(key)) {
                localScale = readScaleFactors(buf, dataStart, type, structSize, repeat);
            } else if ("GYRO".equals(key) && type == 's' && structSize == 6) {
                // GoPro Fusion stores GYRO as 3x int16 (rad/s after SCAL).
                packets.add(new SensorPacket(key,label,units,startSec,durSec,timestampMicros,tickMillis,totalSamples,gyroOut.size(),repeat));
                readTriplets(buf, dataStart, type, repeat, startSec, durSec, localScale, gyroOut);
            } else if ("ACCL".equals(key) && type == 'f' && structSize == 12) {
                // GoPro Fusion stores ACCL as 3x float32 (m/s^2 after SCAL).
                packets.add(new SensorPacket(key,label,units,startSec,durSec,timestampMicros,tickMillis,totalSamples,accelOut.size(),repeat));
                readTriplets(buf, dataStart, type, repeat, startSec, durSec, localScale, accelOut);
            } else if ("MAGN".equals(key) && type=='f' && structSize==12) {
                packets.add(new SensorPacket(key,label,units,startSec,durSec,timestampMicros,tickMillis,totalSamples,magOut.size(),repeat));
                readTriplets(buf,dataStart,type,repeat,startSec,durSec,localScale,magOut);
            }
            pos = dataStart + paddedBytes;
        }
    }
    private float[] readScaleFactors(ByteBuffer buf, int offset, byte type, int structSize, int repeat) {
        buf.position(offset);
        int count = (structSize * repeat) / (type == 'l' || type == 'f' ? 4 : 2);
        float[] raw = new float[Math.max(count, 1)];
        for (int i = 0; i < count; i++) {
            raw[i] = switch (type) {
                case 's' -> buf.getShort();
                case 'S' -> Short.toUnsignedInt(buf.getShort());
                case 'l' -> buf.getInt();
                case 'f' -> buf.getFloat();
                default -> 1.0f;
            };
            if (raw[i] == 0f) raw[i] = 1.0f;
        }
        return (raw.length >= 3) ? new float[]{raw[0], raw[1], raw[2]} : new float[]{raw[0], raw[0], raw[0]};
    }
    private void readTriplets(
            ByteBuffer buf, int offset, byte type, int repeat,
            double startSec, double durSec, float[] scale, List<Vec3Sample> out) {
        buf.position(offset);
        for (int i = 0; i < repeat; i++) {
            // GoPro Fusion sensor axes: Z, X, Y or Y, X, Z depending on orientation;
            // GYRO stored as 3x int16, ACCL stored as 3x float32
            float v0 = (type == 'f' ? buf.getFloat() : buf.getShort()) / scale[0];
            float v1 = (type == 'f' ? buf.getFloat() : buf.getShort()) / scale[1];
            float v2 = (type == 'f' ? buf.getFloat() : buf.getShort()) / scale[2];
            double t = startSec + (repeat > 1 ? (durSec * i / repeat) : 0.0);
            out.add(new Vec3Sample(t, v0, v1, v2));
        }
    }
}
