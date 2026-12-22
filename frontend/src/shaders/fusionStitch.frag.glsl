precision highp float;

uniform sampler2D uFrontTex;     // GPFR video texture
uniform sampler2D uBackTex;      // GPBK video texture
uniform vec4 uGyroQuat;          // (x, y, z, w) stabilization quaternion
uniform int uMode;               // 0 = Equirectangular 360, 1 = OverCapture Flat Rectilinear
uniform vec3 uCamEuler;          // OverCapture camera (yaw, pitch, roll) in radians
uniform float uCamFovRad;        // OverCapture horizontal FOV in radians (e.g., 1.57 for 90 deg)
uniform float uAspect;           // Viewport width / height

// Lens calibration parameters (defaults tuned for GoPro Fusion ~195 deg lenses)
uniform float uLensFovRad;       // Default: radians(195.0)
uniform float uFeatherDeg;       // Default: 12.0 degrees overlap blend
uniform vec3 uBackEulerOffset;   // Fine extrinsic alignment (yaw, pitch, roll) in radians
uniform vec2 uFrontCenter;       // Normalized UV center (default 0.5, 0.5)
uniform vec2 uBackCenter;        // Normalized UV center (default 0.5, 0.5)
uniform float uFrontRadius;      // Normalized fisheye circle radius (default 0.5)
uniform float uBackRadius;       // Normalized fisheye circle radius (default 0.5)
uniform float uTexAspect;       // Sensor pixel aspect (2704/2624) so the fisheye circle stays true
uniform float uBackGain;        // Back sensor exposure gain (default 1.0) to match front/back

varying vec2 vUv;

const float PI = 3.14159265359;

// Rotate vector v by unit quaternion q = (x, y, z, w)
vec3 rotateByQuat(vec3 v, vec4 q) {
    vec3 t = 2.0 * cross(q.xyz, v);
    return v + q.w * t + cross(q.xyz, t);
}

// Inverse quaternion rotation (conjugate)
vec3 rotateByQuatInv(vec3 v, vec4 q) {
    vec4 qInv = vec4(-q.xyz, q.w);
    return rotateByQuat(v, qInv);
}

mat3 eulerToMat3(vec3 euler) {
    float cy = cos(euler.x), sy = sin(euler.x); // Yaw (Y)
    float cp = cos(euler.y), sp = sin(euler.y); // Pitch (X)
    float cr = cos(euler.z), sr = sin(euler.z); // Roll (Z)

    mat3 rotY = mat3(
         cy, 0.0, sy,
        0.0, 1.0, 0.0,
        -sy, 0.0, cy
    );
    mat3 rotX = mat3(
        1.0, 0.0, 0.0,
        0.0,  cp, -sp,
        0.0,  sp,  cp
    );
    mat3 rotZ = mat3(
         cr, -sr, 0.0,
         sr,  cr, 0.0,
        0.0, 0.0, 1.0
    );
    return rotY * rotX * rotZ;
}

// Sample equidistant fisheye lens looking down +Z
vec4 sampleFisheye(sampler2D tex, vec3 dir, vec2 center, float radius) {
    float alpha = acos(clamp(dir.z, -1.0, 1.0));
    float maxHalfFov = uLensFovRad * 0.5;
    if (alpha > maxHalfFov) {
        return vec4(0.0);
    }
    float r = (alpha / maxHalfFov) * radius;
    // Mask the ~15px green sensor padding along the outer edge of the fisheye
    // circle to black. Without this, WebKit's video texture sampler reads the
    // uninitialized YUV chroma of the sensor-frame border and renders a bright
    // green band. 0.965 keeps the mask just inside the padding.
    if (r > radius * 0.965) {
        return vec4(0.0, 0.0, 0.0, 1.0);
    }
    float phi = atan(dir.y, dir.x);
    // Scale the Y offset by the sensor aspect (2704/2624) so the 90-degree
    // stitch boundary is a true circle in pixel space, not an oval in UV space.
    vec2 uv = center + vec2(r * cos(phi), r * sin(phi) * uTexAspect);
    // Reject out-of-range lookups before sampling: WebKit's video texture sampler can
    // read uninitialized YUV chroma for coordinates outside the frame, which renders as
    // a bright green band.
    if (uv.x < 0.0 || uv.x > 1.0 || uv.y < 0.0 || uv.y > 1.0) {
        return vec4(0.0, 0.0, 0.0, 1.0);
    }
    // Clamp just inside the frame edges so no texel fetch ever touches the boundary.
    uv = clamp(uv, vec2(0.001), vec2(0.999));
    return texture2D(tex, uv);
}

void main() {
    vec3 rayWorld;

    if (uMode == 0) {
        // Equirectangular projection
        float theta = (vUv.x - 0.5) * 2.0 * PI;
        float phi = (vUv.y - 0.5) * PI;
        rayWorld = vec3(
            cos(phi) * sin(theta),
            sin(phi),
            cos(phi) * cos(theta)
        );
    } else {
        // OverCapture rectilinear virtual camera
        vec2 ndc = vUv * 2.0 - 1.0;
        float halfTan = tan(uCamFovRad * 0.5);
        vec3 rayCam = normalize(vec3(
            ndc.x * halfTan,
            (ndc.y / uAspect) * halfTan,
            1.0
        ));
        rayWorld = eulerToMat3(uCamEuler) * rayCam;
    }

    // Apply gyro stabilization (counter-rotate world ray into camera body frame)
    vec3 rayBody = rotateByQuatInv(rayWorld, uGyroQuat);

    // Front lens looks along +Z; Back lens looks along -Z (rotated 180 deg around Y + calibration offset)
    vec3 rayFront = rayBody;
    vec3 rayBack = eulerToMat3(vec3(PI, 0.0, 0.0) + uBackEulerOffset) * rayBody;

    float alphaFront = acos(clamp(rayFront.z, -1.0, 1.0));
    float halfFov = uLensFovRad * 0.5;
    float featherRad = radians(uFeatherDeg);

    // Smooth blend across the ~90-degree seam boundary
    float blendStart = (PI * 0.5) - (featherRad * 0.5);
    float blendEnd   = (PI * 0.5) + (featherRad * 0.5);
    float wBack = smoothstep(blendStart, blendEnd, alphaFront);

    vec4 colFront = (wBack < 1.0) ? sampleFisheye(uFrontTex, rayFront, uFrontCenter, uFrontRadius) : vec4(0.0);
    vec4 colBack  = (wBack > 0.0) ? sampleFisheye(uBackTex, rayBack, uBackCenter, uBackRadius) : vec4(0.0);

    // Match the back sensor's exposure to the front before blending the seam.
    colBack.rgb *= uBackGain;

    gl_FragColor = mix(colFront, colBack, wBack);
}

