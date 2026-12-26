package com.fusionstudio.sidecar.gpmf;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.file.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class FusionCalibrationTest {
    @TempDir Path temp;

    private static byte[] concat(byte[]... parts) throws IOException {
        var out = new ByteArrayOutputStream();
        for (byte[] part : parts) out.write(part);
        return out.toByteArray();
    }
    private static byte[] klv(String key, int type, int size, byte[] payload) throws IOException {
        var bytes = new ByteArrayOutputStream(); var out = new DataOutputStream(bytes);
        out.writeBytes(key); out.writeByte(type); out.writeByte(size); out.writeShort(payload.length / size);
        out.write(payload); while (bytes.size() % 4 != 0) out.writeByte(0);
        return bytes.toByteArray();
    }
    private static byte[] doubles(String key, double... values) throws IOException {
        var b = ByteBuffer.allocate(values.length * 8);
        for (double v : values) b.putDouble(v);
        return klv(key, 'd', values.length * 8, b.array());
    }
    private static byte[] device(String name, byte[] fields) throws IOException {
        return klv("DEVC", 0, 1, concat(klv("DVNM", 'c', 1, name.getBytes(java.nio.charset.StandardCharsets.US_ASCII)), klv("STRM", 0, 1, fields)));
    }
    private static byte[] payload(double lastCoefficient) throws IOException {
        byte[] lens = concat(doubles("POLY", 1097, -66, 23, lastCoefficient), doubles("CTRX", -249), doubles("CTRY", 3.5), doubles("MFOV", 100));
        byte[] geometry = concat(klv("CALW", 'L', 4, ByteBuffer.allocate(4).putInt(4000).array()),
                klv("CALH", 'L', 4, ByteBuffer.allocate(4).putInt(3000).array()),
                klv("CAPW", 'L', 4, ByteBuffer.allocate(4).putInt(3104).array()),
                klv("CAPH", 'L', 4, ByteBuffer.allocate(4).putInt(3000).array()));
        return concat(device("Geometry Calibrations", geometry), device("Front Lens", lens), device("Back Lens", lens));
    }
    private static byte[] box(String type, byte[] payload) throws IOException {
        return concat(ByteBuffer.allocate(4).putInt(payload.length + 8).array(), type.getBytes(java.nio.charset.StandardCharsets.US_ASCII), payload);
    }

    @Test void readsStaticMetadataThroughBoxHierarchyWithUnknownBoxes() throws Exception {
        Path mp4 = temp.resolve("fixture.mp4");
        Files.write(mp4, concat(box("ftyp", new byte[8]), box("moov", concat(box("free", new byte[4]), box("udta", box("GPMF", payload(-34)))))));
        var profile = FusionCalibration.read(mp4).orElseThrow();
        assertEquals(-249, profile.front().centerX());
        assertEquals(4000, profile.geometry().get("CALW").getFirst());
        assertEquals(profile.front(), profile.back());
        assertEquals(64, profile.fingerprint().length());
    }
    @Test void absentMetadataIsOptionalAndCorruptDataIsRejected() throws Exception {
        Path file = temp.resolve("empty.mp4");
        Files.write(file, box("ftyp", new byte[8]));
        assertTrue(FusionCalibration.read(file).isEmpty());
        Files.write(file, new byte[] {0, 0, 0, 100, 'm', 'o', 'o', 'v'});
        assertThrows(IOException.class, () -> FusionCalibration.read(file));
        byte[] truncated = Arrays.copyOf(payload(-34), 25);
        assertThrows(IOException.class, () -> FusionCalibration.decode(truncated));
        assertThrows(IOException.class, () -> FusionCalibration.decode(payload(-1000)));
        assertThrows(IOException.class, () -> FusionCalibration.decode(payload(Double.NaN)));
    }
    @Test void candidateIsMonotonicButNotTheNominalEquidistantProjection() throws Exception {
        var lens = FusionCalibration.decode(payload(-34)).front();
        double half = Math.toRadians(97.5);
        assertEquals(0, lens.normalizedRadius(0, half));
        assertEquals(1, lens.normalizedRadius(half, half));
        assertTrue(lens.normalizedRadius(half / 2, half) > 0.5);
        double previous = 0;
        for (int i = 1; i <= 100; i++) {
            double radius = lens.normalizedRadius(half * i / 100, half);
            assertTrue(radius > previous); previous = radius;
        }
    }
    @Test void actualPairHasMatchingMetadataAndKnownFactoryValues() throws Exception {
        Path root = Path.of(System.getProperty("user.home"), "2018-12-28");
        Path front = root.resolve("100GFRNT/GF010641.MP4"), back = root.resolve("100GBACK/GB010641.MP4");
        assumeTrue(Files.isRegularFile(front) && Files.isRegularFile(back));
        var f = FusionCalibration.read(front).orElseThrow();
        var b = FusionCalibration.read(back).orElseThrow();
        assertEquals(f, b);
        assertEquals("79c121b6eb68989b1c25ebe980102283999b05b309b87d25cf480ce082ff2029", f.fingerprint());
        assertEquals(1097.605377594686, f.front().polynomial().getFirst(), 1e-9);
        assertEquals(-277.4053176885423, f.back().centerX(), 1e-9);
    }
    private static byte[] signedTable(int... values) throws IOException {
        ByteBuffer b=ByteBuffer.allocate(values.length*2);
        for(int value:values)b.putShort((short)value);
        return klv("WEWC",'s',b.capacity(),b.array());
    }
    private static byte[] widthFixture(int... values) throws IOException {
        byte[] lens=concat(doubles("POLY",1097,-66,23,-34), doubles("CTRX",-249), doubles("CTRY",3.5), doubles("MFOV",100),
                klv("LCTO",'S',6,ByteBuffer.allocate(6).putShort((short)3638).putShort((short)4096).putShort((short)1424).array()));
        byte[] geom=concat(doubles("CALW",4000),doubles("CALH",3000),doubles("CAPW",3104),doubles("CAPH",3000),
                signedTable(values),klv("HEHC",'s',2,ByteBuffer.allocate(2).putShort((short)-1).array()));
        return concat(device("Geometry Calibrations",geom),device("Front Lens",lens),device("Back Lens",lens));
    }
    @Test void preservesSignedGeometryAndAuxiliaryLensFields() throws Exception {
        var profile=FusionCalibration.decode(widthFixture(2704,3104,1568,3136));
        assertEquals(List.of(-1.0),profile.geometry().get("HEHC"));
        assertEquals(List.of(3638.0,4096.0,1424.0),profile.front().auxiliary().get("LCTO"));
        assertEquals(2,profile.captureWidths().size());
        assertEquals(2704,profile.captureWidths().getFirst().encodedWidth());
        assertEquals(3104,profile.captureWidths().getFirst().captureWidth());
        assertEquals(false,profile.json().get("factoryMappingVerified"));
    }
    @Test void rejectsMalformedCaptureTables() {
        assertThrows(IOException.class,()->FusionCalibration.decode(widthFixture(2704,3104,1568)));
        assertThrows(IOException.class,()->FusionCalibration.decode(widthFixture(2704,0)));
        assertThrows(IOException.class,()->FusionCalibration.decode(widthFixture(2704,-3104)));
    }
    @Test void actualRecordingPreservesAllFactoryWidthAndLensAuxiliaryValues() throws Exception {
        Path file=Path.of(System.getProperty("user.home"),"2018-12-28/100GFRNT/GF010641.MP4");
        assumeTrue(Files.isRegularFile(file));
        var profile=FusionCalibration.read(file).orElseThrow();
        assertEquals(List.of(2704.0,3104.0,1568.0,3136.0,3104.0,3104.0,736.0,3104.0),profile.geometry().get("WEWC"));
        assertEquals(List.of(0.0),profile.geometry().get("HEHC"));
        assertEquals(Set.of("LCTO","LCTR","HCTO","HCTR"),profile.front().auxiliary().keySet());
        assertEquals(List.of(3638.0,4096.0,1424.0),profile.front().auxiliary().get("LCTO"));
        assertEquals(4,profile.captureWidths().size());
    }

}
