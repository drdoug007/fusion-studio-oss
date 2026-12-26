package com.fusionstudio.sidecar.gpmf;

/** Explicit boundaries between Madgwick Z-up, renderer Y-up, and v360 Y-down. */
public final class StabilizationFrame {
    private StabilizationFrame() {}

    /** Left-compose Rx(-90deg): filter world +Z becomes renderer world +Y. */
    public static double[] rendererOrientation(double w, double x, double y, double z) {
        double h=Math.sqrt(0.5);
        return new double[]{h*(w+x), h*(x-w), h*(y+z), h*(z-y)};
    }

    /** v360 samples input rays in Y-down coordinates with Ry(yaw)Rx(pitch)Rz(roll).
     * Shader sampling is inverse(bodyToWorld). Reflecting that inverse into
     * Y-down gives the quaternion (w,x,-y,z), not ZYX aerospace Euler angles. */
    public static double[] v360Angles(double[] bodyToWorld) {
        double w=bodyToWorld[0],x=bodyToWorld[1],y=-bodyToWorld[2],z=bodyToWorld[3];
        double n=Math.sqrt(w*w+x*x+y*y+z*z);
        if(!Double.isFinite(n) || n<1e-12) throw new IllegalArgumentException("Invalid orientation quaternion");
        w/=n;x/=n;y/=n;z/=n;
        double sinPitch=Math.max(-1,Math.min(1,2*(w*x-y*z)));
        double pitch=Math.asin(sinPitch);
        double yaw,roll;
        if(Math.abs(sinPitch)<0.9999999) {
            yaw=Math.atan2(2*(x*z+w*y),1-2*(x*x+y*y));
            roll=Math.atan2(2*(x*y+w*z),1-2*(x*x+z*z));
        } else {
            yaw=Math.atan2(2*(w*y-x*z),1-2*(y*y+z*z));
            roll=0;
        }
        return new double[]{Math.toDegrees(yaw),Math.toDegrees(pitch),Math.toDegrees(roll)};
    }
}
