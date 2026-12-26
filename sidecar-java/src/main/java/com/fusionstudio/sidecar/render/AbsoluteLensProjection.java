package com.fusionstudio.sidecar.render;

import com.fusionstudio.sidecar.gpmf.FusionCalibration;

/** Fixed absolute-capture candidate. Numerical map coordinates only; no image
 * decoding. UV is Y-up, as in the preview shader and marker inverse. */
public final class AbsoluteLensProjection {
    private final FusionCalibration.Profile profile;
    private final double width, height;
    private final double[][] bodyToBack;

    public AbsoluteLensProjection(FusionCalibration.Profile profile, double yaw, double pitch, double roll) {
        if (!supported(profile)) throw new IllegalArgumentException("Absolute metadata geometry unavailable");
        this.profile = profile;
        width = scalar(profile, "CAPW"); height = scalar(profile, "CAPH");
        // Intrinsic XYZ local-to-body = Rx * Ry * Rz. Invert for texture lookup.
        double[][] factory = mul(mul(rx(scalar(profile,"ANGX")), ry(scalar(profile,"ANGY"))), rz(scalar(profile,"ANGZ")));
        double[][] inverse = new double[3][3];
        for (int i=0;i<3;i++) for (int j=0;j<3;j++) inverse[i][j]=factory[j][i];
        // GLSL column-major eulerToMat3 has negative right-handed angles.
        bodyToBack = mul(inverse, mul(mul(ry(-yaw), rx(-pitch)), rz(-roll)));
    }

    public static boolean supported(FusionCalibration.Profile profile) {
        if (profile == null) return false;
        for (String key : new String[]{"CAPW","CAPH","ANGX","ANGY","ANGZ"}) {
            var value=profile.geometry().get(key);
            if (value==null || value.size()!=1 || !Double.isFinite(value.getFirst())
                    || (key.startsWith("CAP") && value.getFirst()<=0)) return false;
        }
        return true;
    }

    public void backRay(double[] body, double[] out) {
        double x=body[0], y=body[1], z=body[2];
        for(int i=0;i<3;i++) out[i]=bodyToBack[i][0]*x+bodyToBack[i][1]*y+bodyToBack[i][2]*z;
    }

    public void projectLocal(double[] ray, boolean back, double halfFov, double radius,
                             double centerX, double centerY, double[] out) {
        var lens=back ? profile.back() : profile.front();
        double angle=Math.acos(Math.max(-1,Math.min(1,ray[2])));
        if (angle>halfFov) { out[0]=-1; out[1]=-1; return; }
        double phi=Math.atan2(ray[1],ray[0]);
        double r=lens.radial(angle)*radius/0.453;
        out[0]=centerX+r*Math.cos(phi)/width;
        out[1]=centerY+lens.centerY()/height+r*Math.sin(phi)/height;
    }

    private static double scalar(FusionCalibration.Profile p, String key) { return p.geometry().get(key).getFirst(); }
    private static double[][] rx(double degrees) {
        double c=Math.cos(Math.toRadians(degrees)),s=Math.sin(Math.toRadians(degrees));
        return new double[][]{{1,0,0},{0,c,-s},{0,s,c}};
    }
    private static double[][] ry(double degrees) {
        double c=Math.cos(Math.toRadians(degrees)),s=Math.sin(Math.toRadians(degrees));
        return new double[][]{{c,0,s},{0,1,0},{-s,0,c}};
    }
    private static double[][] rz(double degrees) {
        double c=Math.cos(Math.toRadians(degrees)),s=Math.sin(Math.toRadians(degrees));
        return new double[][]{{c,-s,0},{s,c,0},{0,0,1}};
    }
    private static double[][] mul(double[][] a,double[][] b) {
        double[][] out=new double[3][3];
        for(int i=0;i<3;i++) for(int j=0;j<3;j++)
            for(int k=0;k<3;k++) out[i][j]+=a[i][k]*b[k][j];
        return out;
    }
}
