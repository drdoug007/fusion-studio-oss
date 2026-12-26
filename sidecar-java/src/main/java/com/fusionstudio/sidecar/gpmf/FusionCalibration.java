package com.fusionstudio.sidecar.gpmf;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.*;

/** Static moov/udta/GPMF metadata, distinct from timed gpmd samples. */
public final class FusionCalibration {
    private static final int MAX_PAYLOAD = 1 << 20;
    private FusionCalibration() {}

    public record Lens(List<Double> polynomial, double centerX, double centerY, double maxHalfFovDeg,
                       Map<String, List<Double>> auxiliary) {
        public Lens { polynomial = List.copyOf(polynomial); auxiliary = Map.copyOf(auxiliary); }
        public double radial(double angle) {
            return angle * (polynomial.get(0) + angle * (polynomial.get(1)
                    + angle * (polynomial.get(2) + angle * polynomial.get(3))));
        }
        public double normalizedRadius(double angle, double halfFov) {
            return radial(angle) / radial(halfFov);
        }
        public Map<String, Object> json() {
            return Map.of("polynomial", polynomial, "centerX", centerX, "centerY", centerY,
                    "maxHalfFovDeg", maxHalfFovDeg, "auxiliary", auxiliary);
        }
    }
    /** The signed-short WEWC table is retained separately from unverified center/crop transforms. */
    public record CaptureWidth(int encodedWidth, int captureWidth) {
        public Map<String,Object> json() {
            return Map.of("encodedWidth",encodedWidth,"captureWidth",captureWidth,
                    "widthScale",(double)encodedWidth/captureWidth);
        }
    }
    public record Profile(Lens front, Lens back, Map<String, List<Double>> geometry, String fingerprint) {
        public Profile { geometry = Map.copyOf(geometry); }
        public List<CaptureWidth> captureWidths() {
            List<Double> table=geometry.get("WEWC");
            if (table==null) return List.of();
            List<CaptureWidth> result=new ArrayList<>();
            for(int i=0;i<table.size();i+=2) result.add(new CaptureWidth(table.get(i).intValue(),table.get(i+1).intValue()));
            return List.copyOf(result);
        }
        public Map<String, Object> json() {
            return Map.of("available", true, "front", front.json(), "back", back.json(),
                    "geometry", geometry, "fingerprint", fingerprint,
                    "captureWidths", captureWidths().stream().map(CaptureWidth::json).toList(),
                    "factoryMappingVerified", false,
                    "status", "Experimental metadata modes. Absolute capture convention validated on clip 0640 against Fusion Studio; CTRX, depth translation and other cameras remain unverified.");
        }
    }

    public static Optional<Profile> read(Path file) throws IOException {
        try (FileChannel ch = FileChannel.open(file, StandardOpenOption.READ)) {
            byte[] data = find(ch, 0, ch.size(), 0);
            if (data == null) return Optional.empty();
            return Optional.of(decode(data));
        }
    }

    private static byte[] find(FileChannel ch, long start, long end, int depth) throws IOException {
        for (long pos = start; pos < end;) {
            if (end - pos < 8) throw new IOException("Truncated MP4 box");
            ByteBuffer h = bytes(ch, pos, 8);
            long size = Integer.toUnsignedLong(h.getInt());
            byte[] typeBytes = new byte[4]; h.get(typeBytes);
            String type = new String(typeBytes, StandardCharsets.US_ASCII);
            int header = 8;
            if (size == 1) { size = bytes(ch, pos + 8, 8).getLong(); header = 16; }
            else if (size == 0) size = end - pos;
            if (size < header || size > end - pos) throw new IOException("Invalid MP4 box length");
            if ((depth == 0 && type.equals("moov")) || (depth == 1 && type.equals("udta"))) {
                byte[] found = find(ch, pos + header, pos + size, depth + 1);
                if (found != null) return found;
            } else if (depth == 2 && type.equals("GPMF")) {
                if (size - header > MAX_PAYLOAD) throw new IOException("Static GPMF exceeds size limit");
                return bytes(ch, pos + header, (int) size - header).array();
            }
            pos += size;
        }
        return null;
    }

    private static ByteBuffer bytes(FileChannel ch, long pos, int count) throws IOException {
        ByteBuffer b = ByteBuffer.allocate(count).order(ByteOrder.BIG_ENDIAN);
        while (b.hasRemaining()) {
            int n = ch.read(b, pos + b.position());
            if (n <= 0) throw new IOException("Truncated calibration data");
        }
        return b.flip();
    }

    private record Entry(String key, int type, int size, int repeat, ByteBuffer value) {}
    private static List<Entry> entries(ByteBuffer b) throws IOException {
        List<Entry> result = new ArrayList<>();
        while (b.remaining() >= 8) {
            byte[] key = new byte[4]; b.get(key);
            int type = Byte.toUnsignedInt(b.get()), size = Byte.toUnsignedInt(b.get());
            int repeat = Short.toUnsignedInt(b.getShort());
            int length = size * repeat;
            int padded = (length + 3) & ~3;
            if (size == 0 || padded > b.remaining()) throw new IOException("Invalid calibration KLV length");
            result.add(new Entry(new String(key, StandardCharsets.US_ASCII), type, size, repeat,
                    b.slice().limit(length).order(ByteOrder.BIG_ENDIAN)));
            b.position(b.position() + padded);
        }
        while (b.hasRemaining()) if (b.get() != 0) throw new IOException("Invalid calibration trailing bytes");
        return result;
    }

    static Profile decode(byte[] payload) throws IOException {
        Map<String, Map<String, List<Double>>> devices = new HashMap<>();
        for (Entry device : entries(ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN))) {
            if (!device.key.equals("DEVC") || device.type != 0) continue;
            String name = "";
            Map<String, List<Double>> fields = new HashMap<>();
            for (Entry entry : entries(device.value)) {
                if (entry.key.equals("DVNM") && entry.type == 'c') {
                    byte[] text = new byte[entry.value.remaining()]; entry.value.get(text);
                    name = new String(text, StandardCharsets.UTF_8).replace("\0", "");
                } else if (entry.key.equals("STRM") && entry.type == 0) {
                    for (Entry field : entries(entry.value)) {
                        int width = switch (field.type) { case 'd' -> 8; case 'f', 'L' -> 4; case 'S', 's' -> 2; default -> 0; };
                        if (width == 0) continue;
                        if (field.value.remaining() % width != 0) throw new IOException("Misaligned numeric calibration field");
                        List<Double> values = new ArrayList<>();
                        while (field.value.hasRemaining()) {
                            double v = switch (field.type) {
                                case 'd' -> field.value.getDouble(); case 'f' -> field.value.getFloat();
                                case 'L' -> Integer.toUnsignedLong(field.value.getInt());
                                case 's' -> field.value.getShort();
                                default -> Short.toUnsignedInt(field.value.getShort());
                            };
                            if (!Double.isFinite(v)) throw new IOException("Non-finite calibration value");
                            values.add(v);
                        }
                        if (fields.put(field.key, List.copyOf(values)) != null) throw new IOException("Duplicate calibration field");
                    }
                }
            }
            if (devices.put(name, fields) != null) throw new IOException("Duplicate calibration device");
        }
        try {
            Lens front = lens(devices.get("Front Lens")), back = lens(devices.get("Back Lens"));
            Map<String, List<Double>> geometry = Objects.requireNonNull(devices.get("Geometry Calibrations"));
            for (String key : List.of("CALW", "CALH", "CAPW", "CAPH")) if (scalar(geometry, key) <= 0) throw new IllegalArgumentException();
            List<Double> widths=geometry.get("WEWC");
            if (widths!=null && (widths.isEmpty() || widths.size()%2!=0 || widths.size()>32
                    || widths.stream().anyMatch(v->v<1 || v>32767 || v!=Math.rint(v))))
                throw new IllegalArgumentException("Invalid capture width table");
            String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(payload));
            return new Profile(front, back, geometry, hash);
        } catch (Exception e) { throw new IOException("Unsupported or incomplete Fusion calibration", e); }
    }

    private static double scalar(Map<String, List<Double>> values, String key) {
        List<Double> v = values.get(key);
        if (v == null || v.size() != 1) throw new IllegalArgumentException("Missing " + key);
        return v.getFirst();
    }
    private static Lens lens(Map<String, List<Double>> fields) {
        List<Double> p = fields.get("POLY");
        if (p == null || p.size() != 4) throw new IllegalArgumentException("Expected four Fusion coefficients");
        Map<String,List<Double>> auxiliary=new LinkedHashMap<>();
        for(String key:List.of("LCTO","LCTR","HCTO","HCTR")) {
            List<Double> values=fields.get(key);
            if(values!=null) {
                if(values.size()!=3 || values.stream().anyMatch(v->v<0 || v>65535 || v!=Math.rint(v)))
                    throw new IllegalArgumentException("Invalid auxiliary lens field");
                auxiliary.put(key,values);
            }
        }
        Lens lens = new Lens(p, scalar(fields, "CTRX"), scalar(fields, "CTRY"), scalar(fields, "MFOV"), auxiliary);
        if (lens.maxHalfFovDeg < 90 || lens.maxHalfFovDeg > 110 || p.getFirst() <= 0) throw new IllegalArgumentException();
        double previous = 0;
        for (int i = 1; i <= 1024; i++) {
            double r = lens.radial(Math.toRadians(lens.maxHalfFovDeg) * i / 1024);
            if (!Double.isFinite(r) || r <= previous) throw new IllegalArgumentException("Non-monotonic candidate radial polynomial");
            previous = r;
        }
        return lens;
    }
}
