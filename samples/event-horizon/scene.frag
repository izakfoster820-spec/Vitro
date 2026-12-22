#version 300 es
precision highp float;
precision highp int;

// ---- Vitro engine uniforms (declare only the ones you use) ----
uniform float uTime;        // visible seconds, [0, 14400); wraps only while invisible
uniform vec2  uResolution;  // scene buffer size in px (already tier-scaled)
uniform vec2  uGyro;        // [-1,1]^2  x=yaw(right +), y=pitch(up +); recentered, sensitivity applied
uniform float uScroll;      // [0,1]; 0.5 when unavailable/disabled/preview
uniform float uLockState;   // 0 = locked/screen off ... 1 = unlocked (eased over 0.8 s)
uniform float uUnlockPulse; // 0->1->0 over 1.5 s on unlock, else 0
uniform int   uQuality;     // 0 Battery, 1 Balanced, 2 Ultra (EFFECTIVE tier)

// ---- Package params: names must match manifest.json ----
uniform float pMass;
uniform float pLensing;
uniform float pSpin;
uniform int   pPalette;
uniform vec3  pCoreColor;      // linear RGB
uniform vec3  pOuterColor;     // linear RGB
uniform float pDiskDensity;
uniform float pDiskBrightness;
uniform float pDoppler;
uniform float pDistance;
uniform float pInclination;
uniform float pStarDensity;
uniform float pNebula;
uniform bool  pUnlockSweep;

in vec2 vUv;                // [0,1]^2, origin bottom-left
out vec4 fragColor;         // rgb = linear HDR radiance >= 0; alpha ignored

const float PI  = 3.14159265;
const float TAU = 6.28318531;

vec3 safeNormalize(vec3 v) {
    float len2 = dot(v, v);
    return (len2 > 1e-10) ? (v * inversesqrt(len2)) : vec3(0.0, 0.0, 1.0);
}

mat2 rot2(float a) {
    float c = cos(a);
    float s = sin(a);
    return mat2(c, -s, s, c);
}

float ignHash(vec2 p) {
    return fract(52.9829189 * fract(dot(p, vec2(0.06711056, 0.00583715))));
}

float hash21(vec2 p) {
    vec3 p3 = fract(vec3(p.xyx) * 0.1031);
    p3 += dot(p3, p3.yzx + 33.33);
    return fract((p3.x + p3.y) * p3.z);
}

vec3 hash33(vec3 p3) {
    p3 = fract(p3 * vec3(0.1031, 0.1030, 0.0973));
    p3 += dot(p3, p3.yxz + 33.33);
    return fract((p3.xxy + p3.yxx) * p3.zyx);
}

float hash31(vec3 p3) {
    p3 = fract(p3 * 0.1031);
    p3 += dot(p3, p3.zyx + 31.32);
    return fract((p3.x + p3.y) * p3.z);
}

float valueNoise2(vec2 p) {
    vec2 i = floor(p);
    vec2 f = fract(p);
    vec2 u = f * f * (3.0 - 2.0 * f);
    float a = hash21(i);
    float b = hash21(i + vec2(1.0, 0.0));
    float c = hash21(i + vec2(0.0, 1.0));
    float d = hash21(i + vec2(1.0, 1.0));
    return mix(mix(a, b, u.x), mix(c, d, u.x), u.y);
}

float fbm2(vec2 p, int octaves) {
    float sum = 0.0;
    float amp = 0.5;
    mat2 m = mat2(0.80, -0.60, 0.60, 0.80);
    for (int i = 0; i < 4; i++) {
        if (i >= octaves) break;
        sum += amp * valueNoise2(p);
        p = m * p * 2.04 + vec2(17.13, 31.71);
        amp *= 0.5;
    }
    return sum;
}

float valueNoise3(vec3 p) {
    vec3 i = floor(p);
    vec3 f = fract(p);
    vec3 u = f * f * (3.0 - 2.0 * f);

    float n000 = hash31(i + vec3(0.0, 0.0, 0.0));
    float n100 = hash31(i + vec3(1.0, 0.0, 0.0));
    float n010 = hash31(i + vec3(0.0, 1.0, 0.0));
    float n110 = hash31(i + vec3(1.0, 1.0, 0.0));
    float n001 = hash31(i + vec3(0.0, 0.0, 1.0));
    float n101 = hash31(i + vec3(1.0, 0.0, 1.0));
    float n011 = hash31(i + vec3(0.0, 1.0, 1.0));
    float n111 = hash31(i + vec3(1.0, 1.0, 1.0));

    float nx00 = mix(n000, n100, u.x);
    float nx10 = mix(n010, n110, u.x);
    float nx01 = mix(n001, n101, u.x);
    float nx11 = mix(n011, n111, u.x);

    float nxy0 = mix(nx00, nx10, u.y);
    float nxy1 = mix(nx01, nx11, u.y);
    return mix(nxy0, nxy1, u.z);
}

float fbm3(vec3 p, int octaves) {
    float sum = 0.0;
    float amp = 0.5;
    for (int i = 0; i < 3; i++) {
        if (i >= octaves) break;
        sum += amp * valueNoise3(p);
        p = p * 2.03 + vec3(13.7, 29.3, 7.9);
        amp *= 0.5;
    }
    return sum;
}

void getPaletteColors(
    int palette,
    out vec3 midTint,
    out vec3 dopplerHot,
    out vec3 dopplerCool,
    out vec3 nebulaPrimary,
    out vec3 nebulaSecondary,
    out vec3 ringTint
) {
    if (palette == 1) {
        // Quasar Blue
        midTint         = vec3(0.24, 0.58, 1.00);
        dopplerHot      = vec3(0.82, 0.95, 1.00);
        dopplerCool     = vec3(0.14, 0.26, 0.72);
        nebulaPrimary   = vec3(0.035, 0.070, 0.140);
        nebulaSecondary = vec3(0.015, 0.038, 0.075);
        ringTint        = vec3(0.74, 0.90, 1.00);
    } else if (palette == 2) {
        // Crimson Void
        midTint         = vec3(0.95, 0.24, 0.08);
        dopplerHot      = vec3(1.00, 0.78, 0.45);
        dopplerCool     = vec3(0.55, 0.06, 0.04);
        nebulaPrimary   = vec3(0.105, 0.025, 0.020);
        nebulaSecondary = vec3(0.045, 0.014, 0.028);
        ringTint        = vec3(1.00, 0.62, 0.34);
    } else if (palette == 3) {
        // Obsidian Silver
        midTint         = vec3(0.62, 0.70, 0.82);
        dopplerHot      = vec3(0.92, 0.96, 1.00);
        dopplerCool     = vec3(0.32, 0.38, 0.48);
        nebulaPrimary   = vec3(0.030, 0.036, 0.048);
        nebulaSecondary = vec3(0.016, 0.020, 0.028);
        ringTint        = vec3(0.88, 0.93, 1.00);
    } else {
        // Gargantua (0 - default)
        midTint         = vec3(0.98, 0.56, 0.18);
        dopplerHot      = vec3(1.00, 0.93, 0.80);
        dopplerCool     = vec3(0.68, 0.20, 0.05);
        nebulaPrimary   = vec3(0.040, 0.046, 0.085);
        nebulaSecondary = vec3(0.070, 0.038, 0.022);
        ringTint        = vec3(1.00, 0.84, 0.58);
    }
}

vec4 evaluateDiskSample(
    vec3 hitPos,
    vec3 rayDir,
    float rs,
    float rIn,
    float rOut,
    int fbmOctaves,
    float lockedCalm,
    vec3 midTint,
    vec3 dopplerHot,
    vec3 dopplerCool
) {
    float r = length(hitPos.xz);
    float radialSpan = max(rOut - rIn, 1e-4);
    float uRad = clamp((r - rIn) / radialSpan, 0.0, 1.0);

    // Smooth inner ISCO falloff and soft outer dust taper
    float innerEdge = smoothstep(0.0, 0.09, uRad);
    float outerEdge = pow(max(1.0 - smoothstep(0.38, 1.0, uRad), 0.0), 1.45);
    float radialMask = innerEdge * outerEdge;
    if (radialMask <= 1e-4) {
        return vec4(0.0);
    }

    // Seamless differential Keplerian orbital shear (no atan seam, stable at large uTime)
    float rNorm = max(r / max(rs, 1e-4), 1.0);
    float spiralTwist = log(rNorm) * 3.15;
    float baseAngle = mod(uTime * 0.22 * pSpin, TAU);
    vec2 diskCoord = hitPos.xz / max(rs, 1e-4);

    float plasma = 0.0;
    float fineStrands = 0.0;
    if (uQuality >= 1) {
        float cycle = 14.0;
        float ph0 = fract(uTime / cycle);
        float ph1 = fract(uTime / cycle + 0.5);
        float w0 = 0.5 - 0.5 * cos(TAU * ph0);
        float w1 = 1.0 - w0;

        float omega = (1.65 / pow(max(rNorm, 1.15), 1.35)) * pSpin;
        vec2 q0 = rot2(baseAngle + spiralTwist + omega * (ph0 - 0.5) * 2.4) * diskCoord;
        vec2 q1 = rot2(baseAngle + spiralTwist + omega * (ph1 - 0.5) * 2.4) * diskCoord;

        float n0 = fbm2(q0 * 1.35 + vec2(0.0, rNorm * 0.6), fbmOctaves);
        float n1 = fbm2(q1 * 1.35 + vec2(0.0, rNorm * 0.6), fbmOctaves);
        plasma = n0 * w0 + n1 * w1;

        float s0 = valueNoise2(q0 * 3.4 - vec2(rNorm * 1.4, 0.0));
        float s1 = valueNoise2(q1 * 3.4 - vec2(rNorm * 1.4, 0.0));
        fineStrands = s0 * w0 + s1 * w1;
    } else {
        vec2 q0 = rot2(baseAngle + spiralTwist) * diskCoord;
        plasma = fbm2(q0 * 1.35 + vec2(0.0, rNorm * 0.6), fbmOctaves);
        fineStrands = valueNoise2(q0 * 2.8);
    }

    // Concentric shearing plasma lanes and glowing hot knots
    float laneWave = 0.5 + 0.5 * sin(rNorm * 5.2 - plasma * 5.6);
    float filament = mix(0.32, 1.0, smoothstep(0.18, 0.84, plasma * 0.72 + fineStrands * 0.28));
    float hotKnots = pow(max(plasma * fineStrands * 1.45, 0.0), 2.4) * (1.0 - uRad * 0.75);
    float density = radialMask * (filament * (0.62 + 0.38 * laneWave) + hotKnots * 0.65) * pDiskDensity;

    // Relativistic Doppler beaming: approaching limb brighter/hotter, receding limb dimmer/cooler
    vec3 tangent = safeNormalize(vec3(-hitPos.z, 0.0, hitPos.x));
    float vLos = dot(tangent, -rayDir);
    float beta = clamp(0.44 * sqrt(max(rs / max(r, rs), 0.0)) * pDoppler, 0.0, 0.62);
    float dopplerRatio = clamp((1.0 + beta * vLos) / max(1.0 - beta * vLos, 0.26), 0.28, 3.1);
    float dopplerIntensity = pow(dopplerRatio, 0.85);

    // Blackbody-inspired radial temperature gradient modulated by user colors & palette
    float temp = pow(max(1.0 - uRad, 0.0), 1.55);
    vec3 midColor = mix(pOuterColor, midTint, 0.42);
    vec3 baseColor = mix(pOuterColor, midColor, smoothstep(0.0, 0.55, temp));
    baseColor = mix(baseColor, pCoreColor, smoothstep(0.42, 0.96, temp));

    // Apply Doppler color shift
    float hotAmt = clamp(vLos * pDoppler * 0.32, 0.0, 0.42);
    float coolAmt = clamp(-vLos * pDoppler * 0.36, 0.0, 0.48);
    baseColor = mix(baseColor, dopplerHot, hotAmt);
    baseColor = mix(baseColor, dopplerCool, coolAmt);

    // Unlock pulse relativistic outward energy wave across the accretion disk
    float pulseWave = 0.0;
    if (uUnlockPulse > 0.001) {
        float waveRadius = mix(0.05, 0.95, clamp(1.0 - uUnlockPulse, 0.0, 1.0));
        float waveBand = exp(-pow((uRad - waveRadius) * 6.5, 2.0));
        pulseWave = uUnlockPulse * (0.28 + 0.72 * waveBand);
    }

    float radialTempBoost = 0.35 + 2.35 * temp + hotKnots * 1.4;
    float emissionScale = pDiskBrightness * dopplerIntensity * radialTempBoost * lockedCalm * (1.0 + pulseWave * 0.55);

    vec3 emission = baseColor * emissionScale * density;
    float alpha = clamp(density * 0.72, 0.0, 0.92);
    return vec4(emission, alpha);
}

vec3 starLayer3D(vec3 dir, float scale, float threshold, float sharpness, float seed) {
    vec3 p = dir * scale;
    vec3 cell = floor(p);
    vec3 f = fract(p) - 0.5;

    vec3 rnd = hash33(cell + seed);
    if (rnd.x < threshold) {
        return vec3(0.0);
    }

    vec3 jitter = (rnd - 0.5) * 0.72;
    vec3 d = f - jitter;
    float dist2 = dot(d, d);
    float star = exp(-dist2 * sharpness);

    float mag = pow(max((rnd.x - threshold) / max(1.0 - threshold, 1e-4), 0.0), 2.4);
    float brightness = mix(0.18, 2.6, mag) * star;

    // Realistic stellar color temperatures: blue-white, pure white, soft amber
    vec3 starCol = vec3(1.0, 0.98, 0.95);
    if (rnd.y < 0.30) {
        starCol = vec3(0.72, 0.86, 1.00);
    } else if (rnd.y > 0.74) {
        starCol = vec3(1.00, 0.82, 0.62);
    }
    return starCol * brightness;
}

vec3 sampleDeepSpace(vec3 escDir, vec3 nebulaPrimary, vec3 nebulaSecondary, int starLayers) {
    vec3 col = vec3(0.0025, 0.0030, 0.0050);

    // Galactic plane tilted in 3D space (sampled purely from escaped 3D ray direction)
    mat3 galRot = mat3(
        0.84,  0.34, -0.42,
       -0.28,  0.92,  0.27,
        0.47, -0.11,  0.88
    );
    vec3 gDir = safeNormalize(galRot * escDir);

    if (pNebula > 0.001) {
        int nebOct = (uQuality >= 1) ? 3 : 2;
        float band = exp(-abs(gDir.y) * 4.4);
        float cloud = fbm3(gDir * 2.8 + vec3(1.4, -0.7, 2.1), nebOct);
        float wisp = fbm3(gDir * 6.2 - vec3(2.3, 1.1, -1.8), nebOct);
        float dustLane = smoothstep(0.30, 0.74, wisp);

        vec3 nebCol = mix(nebulaSecondary, nebulaPrimary, smoothstep(0.25, 0.80, cloud));
        float nebAmt = band * smoothstep(0.22, 0.85, cloud) * (1.0 - 0.58 * dustLane);
        float wideGlow = (0.14 + 0.36 * cloud) * exp(-abs(gDir.y) * 1.9);
        col += nebCol * (nebAmt * 1.45 + wideGlow * 0.45) * pNebula;
    }

    if (pStarDensity > 0.001) {
        float densityFactor = clamp(pStarDensity, 0.0, 2.0);
        float t0 = clamp(0.955 - 0.032 * densityFactor, 0.86, 0.992);
        float t1 = clamp(0.968 - 0.028 * densityFactor, 0.88, 0.995);
        float t2 = clamp(0.978 - 0.022 * densityFactor, 0.91, 0.997);

        vec3 d0 = escDir;
        vec3 d1 = safeNormalize(mat3(
            0.36, -0.80,  0.48,
            0.80,  0.00, -0.60,
            0.48,  0.60,  0.64
        ) * escDir);
        vec3 d2 = safeNormalize(mat3(
           -0.64,  0.48,  0.60,
            0.48,  0.84, -0.24,
           -0.60,  0.14, -0.79
        ) * escDir);

        vec3 stars = starLayer3D(d0, 56.0, t0, 150.0, 11.3);
        stars += starLayer3D(d1, 98.0, t1, 220.0, 37.7) * 0.85;
        if (starLayers >= 3) {
            stars += starLayer3D(d2, 148.0, t2, 310.0, 73.1) * 0.62;
        }
        col += stars * clamp(0.55 + 0.45 * densityFactor, 0.0, 1.8);
    }

    return col;
}

void main() {
    vec2 res = max(uResolution, vec2(1.0));
    float minDim = max(min(res.x, res.y), 1.0);
    vec2 p = (vUv - 0.5) * (res / minDim);

    // Physical scale anchored strictly at world origin (0, 0, 0)
    float rs = 0.78 * pMass;
    float gravCoeff = 1.5 * rs * pLensing;
    float rPhoton = max(rs * 1.05, gravCoeff);
    float rIn = rs * 2.15;
    float rOut = rs * 6.40;

    // Wake / unlock choreography signals
    float lockEase = smoothstep(0.0, 1.0, clamp(uLockState, 0.0, 1.0));
    float sweepFactor = pUnlockSweep ? 1.0 : 0.0;
    float lockedAmt = (1.0 - lockEase) * sweepFactor;
    float lockedCalm = 1.0 - 0.18 * lockedAmt;

    // 3D Orbital Camera: gyro yaw/pitch, launcher scroll azimuth, unlock orbital arc
    float scrollOffset = (uScroll - 0.5);
    float yaw = uGyro.x * 0.42 + scrollOffset * 0.65 - 0.52 * lockedAmt;
    float pitch = clamp(pInclination + uGyro.y * 0.28 + 0.19 * lockedAmt, -0.85, 0.85);
    float camDist = max(pDistance - 1.05 * lockedAmt, rs * 4.2);

    float cosP = cos(pitch);
    vec3 ro = vec3(
        camDist * cosP * sin(yaw),
        camDist * sin(pitch),
        camDist * cosP * cos(yaw)
    );

    vec3 forward = safeNormalize(-ro);
    vec3 worldUp = vec3(0.0, 1.0, 0.0);
    vec3 baseRight = safeNormalize(cross(forward, worldUp));
    vec3 baseUp = safeNormalize(cross(baseRight, forward));

    // Subtle cinematic horizon tilt
    float roll = 0.20 - 0.08 * lockedAmt - scrollOffset * 0.06;
    float cr = cos(roll);
    float sr = sin(roll);
    vec3 right = baseRight * cr + baseUp * sr;
    vec3 up = -baseRight * sr + baseUp * cr;

    vec3 rd = safeNormalize(right * p.x + up * p.y + forward * 0.92);

    // Palette configuration
    vec3 midTint, dopplerHot, dopplerCool, nebulaPrimary, nebulaSecondary, ringTint;
    getPaletteColors(pPalette, midTint, dopplerHot, dopplerCool, nebulaPrimary, nebulaSecondary, ringTint);

    // Quality tier scaling (0 Battery, 1 Balanced, 2 Ultra)
    int maxSteps = 78;
    float stepScale = 0.105;
    int fbmOctaves = 3;
    int starLayers = 3;
    if (uQuality <= 0) {
        maxSteps = 54;
        stepScale = 0.145;
        fbmOctaves = 2;
        starLayers = 2;
    } else if (uQuality >= 2) {
        maxSteps = 112;
        stepScale = 0.078;
        fbmOctaves = 4;
        starLayers = 3;
    }

    // Schwarzschild null-geodesic integration
    vec3 hVec = cross(ro, rd);
    float h2 = dot(hVec, hVec);
    float escapeR = max(camDist * 1.45, rOut * 2.4);

    vec3 pos = ro;
    vec3 vel = rd;
    vec3 accum = vec3(0.0);
    float transmittance = 1.0;
    bool absorbed = false;
    float minR = 1e6;
    float minDoppler = 0.0;
    float jitter = ignHash(gl_FragCoord.xy);

    for (int i = 0; i < 112; i++) {
        if (i >= maxSteps) break;

        float r2 = max(dot(pos, pos), 1e-5);
        float r = sqrt(r2);

        if (r < minR) {
            minR = r;
            vec3 tanMin = safeNormalize(vec3(-pos.z, 0.0, pos.x));
            minDoppler = dot(tanMin, -safeNormalize(vel));
        }

        // Event Horizon capture
        if (r < rs * 1.01) {
            absorbed = true;
            break;
        }

        // Escaped to deep space
        if (r > escapeR && dot(pos, vel) > 0.0) {
            break;
        }

        // Adaptive spatial step size: tight near photon sphere and equatorial disk plane
        float ds = max(r * stepScale, 0.07);
        if (r < rOut * 1.25) {
            float nearHorizon = max((r - rs * 0.90) * 0.22, rs * 0.045);
            ds = min(ds, nearHorizon);
            if (r > rIn * 0.80) {
                float nearPlane = max(abs(pos.y) * 0.34 + rs * 0.055, rs * 0.05);
                ds = min(ds, nearPlane);
            }
        }
        if (i == 0) {
            ds *= mix(0.60, 1.0, jitter);
        }

        float speed = max(length(vel), 1.0);
        float dt = ds / speed;

        // Symplectic Euler gravitational deflection: a = -1.5 * rs * pLensing * h^2 * x / r^5
        float r5 = max(r2 * r2 * r, 1e-4);
        vec3 acc = (-gravCoeff * h2 / r5) * pos;
        vel += acc * dt;
        vec3 nextPos = pos + vel * dt;

        // 1) Exact equatorial plane crossing for crisp primary & lensed secondary disk arches
        if (pos.y * nextPos.y <= 0.0) {
            float denom = pos.y - nextPos.y;
            float tHit = (abs(denom) > 1e-6) ? clamp(pos.y / denom, 0.0, 1.0) : 0.5;
            vec3 hitPos = mix(pos, nextPos, tHit);
            float hitR = length(hitPos.xz);
            if (hitR > rIn * 0.92 && hitR < rOut * 1.04) {
                vec3 rayDir = safeNormalize(vel);
                vec4 diskSample = evaluateDiskSample(
                    hitPos,
                    rayDir,
                    rs,
                    rIn,
                    rOut,
                    fbmOctaves,
                    lockedCalm,
                    midTint,
                    dopplerHot,
                    dopplerCool
                );
                float crossWeight = clamp(0.46 / max(abs(rayDir.y), 0.20), 0.46, 2.0);
                float hitAlpha = clamp(diskSample.a * crossWeight, 0.0, 0.94);
                accum += transmittance * diskSample.rgb * crossWeight * 0.78;
                transmittance *= (1.0 - hitAlpha);
            }
        } else {
            // 2) Flared volumetric slab sampling for soft 3D atmospheric plasma thickness
            vec3 midPos = 0.5 * (pos + nextPos);
            float rMid = length(midPos.xz);
            if (rMid > rIn * 0.90 && rMid < rOut * 1.02) {
                float uMid = clamp((rMid - rIn) / max(rOut - rIn, 1e-4), 0.0, 1.0);
                float halfH = rs * (0.09 + 0.14 * uMid);
                if (abs(midPos.y) < halfH) {
                    float yNorm = midPos.y / max(halfH, 1e-4);
                    float vProf = exp(-3.6 * yNorm * yNorm);
                    vec3 rayDir = safeNormalize(vel);
                    vec4 volSample = evaluateDiskSample(
                        midPos,
                        rayDir,
                        rs,
                        rIn,
                        rOut,
                        fbmOctaves,
                        lockedCalm,
                        midTint,
                        dopplerHot,
                        dopplerCool
                    );
                    float stepWeight = ds * vProf * 0.44;
                    float volAlpha = clamp(volSample.a * stepWeight, 0.0, 0.85);
                    accum += transmittance * volSample.rgb * stepWeight;
                    transmittance *= (1.0 - volAlpha);
                }
            }
        }

        pos = nextPos;
        if (transmittance < 0.015) {
            break;
        }
    }

    vec3 color = accum;

    // Razor-thin HDR Photon Ring & gravitationally lensed 3D deep space (escaped rays only)
    if (!absorbed) {
        float ringDist = abs(minR - rPhoton) / max(rs, 1e-4);
        float ringSharpness = (uQuality >= 2) ? 28.0 : 22.0;
        float sharpRing = exp(-ringDist * ringSharpness);
        float softHalo = exp(-ringDist * 6.5) * 0.22;

        float ringDoppler = clamp(1.0 + 0.28 * minDoppler * pDoppler, 0.55, 1.55);
        float pulseShimmer = 1.0 + uUnlockPulse * (pUnlockSweep ? 0.58 : 0.26);
        vec3 photonCol = mix(pCoreColor, ringTint, 0.42);
        float ringEnergy = (sharpRing * 2.45 + softHalo * 0.65) * pDiskBrightness * ringDoppler * lockedCalm * pulseShimmer;
        color += transmittance * photonCol * ringEnergy;

        if (transmittance > 0.015) {
            vec3 escDir = safeNormalize(vel);
            vec3 bg = sampleDeepSpace(escDir, nebulaPrimary, nebulaSecondary, starLayers);
            color += transmittance * bg;
        }
    }

    // Non-negative finite linear HDR radiance clamped safely below RGBA16F overflow
    color = clamp(max(color, vec3(0.0)), vec3(0.0), vec3(24.0));
    fragColor = vec4(color, 1.0);
}
