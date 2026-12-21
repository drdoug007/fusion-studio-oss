package com.fusionstudio.sidecar.gpmf;

import com.fusionstudio.sidecar.gpmf.GpmfExtractor.TelemetryData;
import com.fusionstudio.sidecar.gpmf.GpmfExtractor.Vec3Sample;

import java.util.ArrayList;
import java.util.List;

public final class MadgwickAHRS {

    public record OrientationSample(double timestampSec, float w, float x, float y, float z) {}

    private final float beta;
    private float q0 = 1.0f, q1 = 0.0f, q2 = 0.0f, q3 = 0.0f;

    /**
     * @param beta Filter gain (0.03f - 0.1f works well for GoPro Fusion; lower = smoother, higher = less drift)
     */
    public MadgwickAHRS(float beta) {
        this.beta = beta;
    }

    public List<OrientationSample> computeOrientations(TelemetryData telemetry) {
        List<Vec3Sample> gyros = telemetry.gyroRadSec();
        List<Vec3Sample> accels = telemetry.accelMps2();
        List<OrientationSample> out = new ArrayList<>(gyros.size());

        if (gyros.isEmpty()) return out;

        int accelIdx = 0;
        double lastTime = gyros.getFirst().timestampSec();

        for (Vec3Sample g : gyros) {
            double t = g.timestampSec();
            float dt = (float) Math.max(0.0001, Math.min(0.05, t - lastTime));
            lastTime = t;

            // Advance accelerometer index to closest sample <= current gyro timestamp
            while (accelIdx + 1 < accels.size() && accels.get(accelIdx + 1).timestampSec() <= t) {
                accelIdx++;
            }

            if (!accels.isEmpty()) {
                Vec3Sample a = accels.get(accelIdx);
                update(g.x(), g.y(), g.z(), a.x(), a.y(), a.z(), dt);
            } else {
                updateGyroOnly(g.x(), g.y(), g.z(), dt);
            }

            out.add(new OrientationSample(t, q0, q1, q2, q3));
        }
        return out;
    }

    public void update(float gx, float gy, float gz, float ax, float ay, float az, float dt) {
        float recipNorm;
        float s0, s1, s2, s3;
        float qDot1, qDot2, qDot3, qDot4;

        // Rate of change of quaternion from gyroscope
        qDot1 = 0.5f * (-q1 * gx - q2 * gy - q3 * gz);
        qDot2 = 0.5f * (q0 * gx + q2 * gz - q3 * gy);
        qDot3 = 0.5f * (q0 * gy - q1 * gz + q3 * gx);
        qDot4 = 0.5f * (q0 * gz + q1 * gy - q2 * gx);

        // Compute feedback only if accelerometer measurement valid (avoids NaN in normalisation)
        float normSq = ax * ax + ay * ay + az * az;
        if (normSq > 1e-6f) {
            recipNorm = (float) (1.0 / Math.sqrt(normSq));
            ax *= recipNorm;
            ay *= recipNorm;
            az *= recipNorm;

            float _2q0 = 2.0f * q0;
            float _2q1 = 2.0f * q1;
            float _2q2 = 2.0f * q2;
            float _2q3 = 2.0f * q3;
            float _4q0 = 4.0f * q0;
            float _4q1 = 4.0f * q1;
            float _4q2 = 4.0f * q2;
            float _8q1 = 8.0f * q1;
            float _8q2 = 8.0f * q2;
            float q0q0 = q0 * q0;
            float q1q1 = q1 * q1;
            float q2q2 = q2 * q2;
            float q3q3 = q3 * q3;

            // Gradient decent algorithm corrective step
            s0 = _4q0 * q2q2 + _2q2 * ax + _4q0 * q1q1 - _2q1 * ay;
            s1 = _4q1 * q3q3 - _2q3 * ax + 4.0f * q0q0 * q1 - _2q0 * ay - _4q1 + _8q1 * q1q1 + _8q1 * q2q2 + _4q1 * az;
            s2 = 4.0f * q0q0 * q2 + _2q0 * ax + _4q2 * q3q3 - _2q3 * ay - _4q2 + _8q2 * q1q1 + _8q2 * q2q2 + _4q2 * az;
            s3 = 4.0f * q1q1 * q3 - _2q1 * ax + 4.0f * q2q2 * q3 - _2q2 * ay;

            float sNormSq = s0 * s0 + s1 * s1 + s2 * s2 + s3 * s3;
            if (sNormSq > 1e-12f) {
                recipNorm = (float) (1.0 / Math.sqrt(sNormSq));
                s0 *= recipNorm;
                s1 *= recipNorm;
                s2 *= recipNorm;
                s3 *= recipNorm;

                qDot1 -= beta * s0;
                qDot2 -= beta * s1;
                qDot3 -= beta * s2;
                qDot4 -= beta * s3;
            }
        }

        q0 += qDot1 * dt;
        q1 += qDot2 * dt;
        q2 += qDot3 * dt;
        q3 += qDot4 * dt;

        recipNorm = (float) (1.0 / Math.sqrt(q0 * q0 + q1 * q1 + q2 * q2 + q3 * q3));
        q0 *= recipNorm;
        q1 *= recipNorm;
        q2 *= recipNorm;
        q3 *= recipNorm;
    }

    private void updateGyroOnly(float gx, float gy, float gz, float dt) {
        float qDot1 = 0.5f * (-q1 * gx - q2 * gy - q3 * gz);
        float qDot2 = 0.5f * (q0 * gx + q2 * gz - q3 * gy);
        float qDot3 = 0.5f * (q0 * gy - q1 * gz + q3 * gx);
        float qDot4 = 0.5f * (q0 * gz + q1 * gy - q2 * gx);

        q0 += qDot1 * dt;
        q1 += qDot2 * dt;
        q2 += qDot3 * dt;
        q3 += qDot4 * dt;

        float recipNorm = (float) (1.0 / Math.sqrt(q0 * q0 + q1 * q1 + q2 * q2 + q3 * q3));
        q0 *= recipNorm;
        q1 *= recipNorm;
        q2 *= recipNorm;
        q3 *= recipNorm;
    }
}

