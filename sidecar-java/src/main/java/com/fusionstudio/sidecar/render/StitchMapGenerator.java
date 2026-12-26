package com.fusionstudio.sidecar.render;

import com.fusionstudio.sidecar.gpmf.FusionCalibration;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

public final class StitchMapGenerator {

    private static final int SRC_W = 2704;
    private static final int SRC_H = 2624;
    private static final double TEX_ASPECT = (double) SRC_W / (double) SRC_H;
    private static final int COORD_MAX = 65535;
    private static final int ALPHA_MAX = 255;

    public record Calibration(
            double lensFovDeg,
            double featherDeg,
            double backYawDeg,
            double backPitchDeg,
            double backRollDeg,
            double backGain,
            double backRedGain,
            double backGreenGain,
            double backBlueGain,
            double edgeLift,
            double frontGain,
            double frontRedGain,
            double frontGreenGain,
            double frontBlueGain,
            double frontSat,
            double backSat,
            double frontCenterX,
            double frontCenterY,
            double backCenterX,
            double backCenterY,
            double frontRadius,
            double backRadius) {

        public static Calibration defaults() {
            return new Calibration(
                    195.0, 12.0,
                    0.0, 0.0, 0.0,
                    1.0,
                    1.0, 1.0, 1.0,
                    0.0,
                    1.0,
                    1.0, 1.0, 1.0,
                    1.0, 1.0,
                    0.5, 0.5,
                    0.5, 0.5,
                    0.453, 0.453);
        }
    }

    // frontLift/backLift carry the radial fisheye edge-lift gain (128 = 1.0x)
    // and are null when edgeLift is 0, in which case exports skip the lift.
    public record MapFiles(Path frontX, Path frontY, Path backX, Path backY, Path alpha, Path frontLift, Path backLift) {}

    private StitchMapGenerator() {}

    public static MapFiles generateOrGetCached(int outW, int outH, Calibration cal, FusionCalibration.Profile profile) throws IOException {
        return generateOrGetCached(outW, outH, cal, profile, false);
    }

    public static MapFiles generateOrGetCached(int outW, int outH, Calibration cal, FusionCalibration.Profile profile, boolean absolute) throws IOException {
        if (absolute && !AbsoluteLensProjection.supported(profile)) throw new IOException("Absolute metadata geometry unavailable");
        Path dir = cacheDir(outW, outH, cal, profile, absolute);
        if (profile != null && cal.lensFovDeg() / 2 > Math.min(profile.front().maxHalfFovDeg(), profile.back().maxHalfFovDeg()))
            throw new IOException("FOV exceeds metadata radial domain");
        boolean edgeLift = cal.edgeLift() > 0.0;
        String[] names = edgeLift
                ? new String[] {"frontX.pgm", "frontY.pgm", "backX.pgm", "backY.pgm", "alpha.pgm", "frontLift.pgm", "backLift.pgm"}
                : new String[] {"frontX.pgm", "frontY.pgm", "backX.pgm", "backY.pgm", "alpha.pgm"};
        boolean complete = true;
        for (String name : names) {
            Path p = dir.resolve(name);
            if (!Files.isRegularFile(p) || Files.size(p) <= 0) {
                complete = false;
                break;
            }
        }

        if (!complete) {
            Files.createDirectories(dir);
            for (String name : names) Files.deleteIfExists(dir.resolve(name));

            double lensFovRad = Math.toRadians(cal.lensFovDeg());
            double maxHalfFov = lensFovRad * 0.5;
            double[][] backRot = eulerToMat3(
                    Math.PI + Math.toRadians(cal.backYawDeg()),
                    Math.toRadians(cal.backPitchDeg()),
                    Math.toRadians(cal.backRollDeg()));
            var absoluteProjection = absolute ? new AbsoluteLensProjection(profile, cal.backYawDeg(), cal.backPitchDeg(), cal.backRollDeg()) : null;

            double featherRad = Math.toRadians(cal.featherDeg());
            double blendStart = (Math.PI * 0.5) - (featherRad * 0.5);
            double blendEnd = (Math.PI * 0.5) + (featherRad * 0.5);

            double[] rayWorld = new double[3];
            double[] rayBack = new double[3];
            double[] frontUv = new double[2];
            double[] backUv = new double[2];

            try (OutputStream fx = openPgm(dir.resolve("frontX.pgm"), outW, outH, COORD_MAX);
                 OutputStream fy = openPgm(dir.resolve("frontY.pgm"), outW, outH, COORD_MAX);
                 OutputStream bx = openPgm(dir.resolve("backX.pgm"), outW, outH, COORD_MAX);
                 OutputStream by = openPgm(dir.resolve("backY.pgm"), outW, outH, COORD_MAX);
                 OutputStream al = openPgm(dir.resolve("alpha.pgm"), outW, outH, ALPHA_MAX);
                 // 8-bit radial gain maps in the equirect output space, written
                 // only when the lift is active (null resources are a no-op).
                 OutputStream fl = edgeLift ? openPgm(dir.resolve("frontLift.pgm"), outW, outH, ALPHA_MAX) : null;
                 OutputStream bl = edgeLift ? openPgm(dir.resolve("backLift.pgm"), outW, outH, ALPHA_MAX) : null) {

                byte[] fxRow = new byte[outW * 2];
                byte[] fyRow = new byte[outW * 2];
                byte[] bxRow = new byte[outW * 2];
                byte[] byRow = new byte[outW * 2];
                byte[] alRow = new byte[outW];
                byte[] flRow = edgeLift ? new byte[outW] : null;
                byte[] blRow = edgeLift ? new byte[outW] : null;

                for (int y = 0; y < outH; y++) {
                    // Flip V so row 0 is top of image (+phi) matching FFmpeg top-down coordinates
                    double v = 1.0 - ((y + 0.5) / outH);
                    double phi = (v - 0.5) * Math.PI;
                    double sinPhi = Math.sin(phi);
                    double cosPhi = Math.cos(phi);

                    for (int x = 0; x < outW; x++) {
                        double u = (x + 0.5) / outW;
                        double theta = (u - 0.5) * 2.0 * Math.PI;

                        rayWorld[0] = cosPhi * Math.sin(theta);
                        rayWorld[1] = sinPhi;
                        rayWorld[2] = cosPhi * Math.cos(theta);

                        if (absoluteProjection != null) {
                            absoluteProjection.backRay(rayWorld, rayBack);
                            absoluteProjection.projectLocal(rayWorld, false, maxHalfFov, cal.frontRadius(), cal.frontCenterX(), cal.frontCenterY(), frontUv);
                            absoluteProjection.projectLocal(rayBack, true, maxHalfFov, cal.backRadius(), cal.backCenterX(), cal.backCenterY(), backUv);
                        } else {
                            matVec(backRot, rayWorld, rayBack);
                            projectFisheye(rayWorld, maxHalfFov, cal.frontRadius(), cal.frontCenterX(), cal.frontCenterY(), frontUv, profile == null ? null : profile.front());
                            projectFisheye(rayBack, maxHalfFov, cal.backRadius(), cal.backCenterX(), cal.backCenterY(), backUv, profile == null ? null : profile.back());
                        }

                        writeU16(fxRow, x, absolute ? absoluteCoord(frontUv[0], SRC_W) : toCoord(frontUv[0], SRC_W));
                        writeU16(fyRow, x, absolute ? absoluteCoord(1.0 - frontUv[1], SRC_H) : toCoord(1.0 - frontUv[1], SRC_H));
                        writeU16(bxRow, x, absolute ? absoluteCoord(backUv[0], SRC_W) : toCoord(backUv[0], SRC_W));
                        writeU16(byRow, x, absolute ? absoluteCoord(1.0 - backUv[1], SRC_H) : toCoord(1.0 - backUv[1], SRC_H));


                        double alphaFront = Math.acos(clamp(rayWorld[2], -1.0, 1.0));
                        double wBack = smoothstep(blendStart, blendEnd, alphaFront);
                        alRow[x] = (byte) Math.round(wBack * ALPHA_MAX);

                        if (edgeLift) {
                            // Same angle the GLSL shader lifts by: each lens's ray
                            // measured against its own optical axis (+Z front,
                            // rotated ray in the back lens frame).
                            flRow[x] = (byte) gainToByte(alphaFront, cal.edgeLift());
                            blRow[x] = (byte) gainToByte(Math.acos(clamp(rayBack[2], -1.0, 1.0)), cal.edgeLift());
                        }
                    }

                    fx.write(fxRow);
                    fy.write(fyRow);
                    bx.write(bxRow);
                    by.write(byRow);
                    al.write(alRow);
                    if (edgeLift) {
                        fl.write(flRow);
                        bl.write(blRow);
                    }
                }
            }
        }

        return new MapFiles(
                dir.resolve("frontX.pgm"),
                dir.resolve("frontY.pgm"),
                dir.resolve("backX.pgm"),
                dir.resolve("backY.pgm"),
                dir.resolve("alpha.pgm"),
                edgeLift ? dir.resolve("frontLift.pgm") : null,
                edgeLift ? dir.resolve("backLift.pgm") : null);
    }

    private static void projectFisheye(
            double[] dir, double maxHalfFov, double radius,
            double centerX, double centerY, double[] outUv, FusionCalibration.Lens lens) {
        double alpha = Math.min(Math.acos(clamp(dir[2], -1.0, 1.0)), maxHalfFov);
        double r = (lens == null ? alpha / maxHalfFov : lens.normalizedRadius(alpha, maxHalfFov)) * radius;
        double ang = Math.atan2(dir[1], dir[0]);
        outUv[0] = centerX + r * Math.cos(ang);
        outUv[1] = centerY + r * Math.sin(ang) * TEX_ASPECT;
    }

    // Exact match to GLSL eulerToMat3: rotY * rotX * rotZ. GLSL mat3
    // constructors are column-major (each triplet fills a column), so the row-major
    // Java equivalent of the shader's matrices is the transpose of the constructor
    // literals: rotY/rotX/rotZ below must carry the shader's signs flipped or a
    // positive backYawDeg/backPitchDeg/backRollDeg rotates the back lens the
    // opposite way in the export maps versus the viewport.
    private static double[][] eulerToMat3(double yaw, double pitch, double roll) {
        double cy = Math.cos(yaw), sy = Math.sin(yaw);
        double cp = Math.cos(pitch), sp = Math.sin(pitch);
        double cr = Math.cos(roll), sr = Math.sin(roll);

        double[][] rotY = {
                {cy, 0.0, sy},
                {0.0, 1.0, 0.0},
                {-sy, 0.0, cy}
        };
        double[][] rotX = {
                {1.0, 0.0, 0.0},
                {0.0, cp, -sp},
                {0.0, sp, cp}
        };
        double[][] rotZ = {
                {cr, -sr, 0.0},
                {sr, cr, 0.0},
                {0.0, 0.0, 1.0}
        };
        return matMul(matMul(rotY, rotX), rotZ);
    }

    private static double[][] matMul(double[][] a, double[][] b) {
        double[][] r = new double[3][3];
        for (int i = 0; i < 3; i++) {
            for (int j = 0; j < 3; j++) {
                r[i][j] = a[i][0] * b[0][j] + a[i][1] * b[1][j] + a[i][2] * b[2][j];
            }
        }
        return r;
    }

    private static void matVec(double[][] m, double[] v, double[] out) {
        double x = v[0], y = v[1], z = v[2];
        out[0] = m[0][0] * x + m[0][1] * y + m[0][2] * z;
        out[1] = m[1][0] * x + m[1][1] * y + m[1][2] * z;
        out[2] = m[2][0] * x + m[2][1] * y + m[2][2] * z;
    }

    private static int toCoord(double uv, int srcDim) {
        return (int) Math.round(clamp(uv, 0.0, 1.0) * (srcDim - 1));
    }

    private static int absoluteCoord(double uv, int srcDim) {
        // Pixel-center texture UV to FFmpeg integer pixel; outside = black remap.
        return uv<0 || uv>1 ? COORD_MAX : (int)Math.round(clamp(uv*srcDim-0.5,0,srcDim-1));
    }

    // 8-bit encoding of the shader's radial edge lift
    // (1.0 + edgeLift * pow(alpha / (PI/2), 2)) on a 0..2.0 scale, so 128 = 1.0x
    // and 255 = 2.0x (edgeLift 0.5 -> 1.5x -> 191).
    private static int gainToByte(double alpha, double edgeLift) {
        double gain = 1.0 + edgeLift * Math.pow(clamp(alpha / (Math.PI * 0.5), 0.0, 1.0), 2.0);
        return (int) Math.round(clamp(gain / 2.0, 0.0, 1.0) * 255);
    }


    private static void writeU16(byte[] buf, int idx, int val) {
        buf[idx * 2] = (byte) ((val >> 8) & 0xFF);
        buf[idx * 2 + 1] = (byte) (val & 0xFF);
    }

    private static double clamp(double v, double lo, double hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    private static double smoothstep(double edge0, double edge1, double x) {
        double t = clamp((x - edge0) / (edge1 - edge0), 0.0, 1.0);
        return t * t * (3.0 - 2.0 * t);
    }

    private static OutputStream openPgm(Path file, int width, int height, int maxval) throws IOException {
        OutputStream os = new BufferedOutputStream(Files.newOutputStream(file));
        os.write(("P5\n" + width + " " + height + "\n" + maxval + "\n").getBytes(StandardCharsets.US_ASCII));
        return os;
    }

    private static Path cacheDir(int outW, int outH, Calibration cal, FusionCalibration.Profile profile, boolean absolute) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            String key = String.join("|",
                    String.valueOf(outW), String.valueOf(outH),
                    String.valueOf(cal.lensFovDeg()), String.valueOf(cal.featherDeg()),
                    String.valueOf(cal.backYawDeg()), String.valueOf(cal.backPitchDeg()),
                    String.valueOf(cal.backRollDeg()), String.valueOf(cal.edgeLift()),
                    String.valueOf(cal.frontCenterX()),
                    String.valueOf(cal.frontCenterY()), String.valueOf(cal.backCenterX()),
                    String.valueOf(cal.backCenterY()), String.valueOf(cal.frontRadius()),
                    String.valueOf(cal.backRadius()), profile == null ? "nominal" : (absolute ? "absolute-capture-v1|" : "radial-candidate-v1|") + profile.fingerprint());
            byte[] digest = md.digest(key.getBytes(StandardCharsets.UTF_8));
            return Path.of(System.getProperty("java.io.tmpdir"), "fusion_maps_" + HexFormat.of().formatHex(digest, 0, 8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
