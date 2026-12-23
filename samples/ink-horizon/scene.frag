#version 300 es
precision highp float;
precision highp int;

// ---- Vitro engine uniforms ----
uniform float uTime;
uniform float uScreenOnTime;
uniform vec2  uResolution;
uniform vec2  uGyro;
uniform vec2  uPhysics;
uniform float uScroll;
uniform float uLockState;
uniform float uUnlockPulse;
uniform int   uQuality;

// ---- v1.1 slot textures ----
uniform sampler2D uTex0; // girl_open.webp   (1024x1024 sRGB RGBA)
uniform sampler2D uTex1; // girl_closed.webp (1024x1024 sRGB RGBA)
uniform sampler2D uTex2; // masks.webp       (512x512 linear RGBA: R=hair, G=eye, B=lens, A=rim)

// ---- Package params ----
uniform vec3  pStarColor;
uniform vec3  pOuterPlasmaColor;
uniform vec3  pInnerPlasmaColor;
uniform float pBrightness;
uniform float pRimGlow;
uniform float pCameraDistance;
uniform int   pMotionPreset;
uniform float pPhysicsStrength;
uniform bool  pUnlockTransition;

in vec2 vUv;
out vec4 fragColor;

const float TAU = 6.28318531;

vec3 safeNorm(vec3 v) {
    float l2 = dot(v, v);
    return (l2 > 1e-10) ? (v * inversesqrt(l2)) : vec3(0.0, 0.0, 1.0);
}

mat2 rot2(float a) {
    float c = cos(a);
    float s = sin(a);
    return mat2(c, -s, s, c);
}

// Fast dot-product hashes (zero sin calls for Mali-G57 MC2 / Adreno occupancy)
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

float noise2(vec2 p) {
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
        sum += amp * noise2(p);
        p = m * p * 2.05 + vec2(17.13, 31.71);
        amp *= 0.5;
    }
    return sum;
}

float motionSpeed(int preset) {
    if (preset <= 0) return 0.08;
    if (preset == 1) return 0.42;
    if (preset == 2) return 0.90;
    return 1.60;
}

// Analytical live reflection across both round convex glasses lenses (no raymarch cost)
vec3 computeLensReflection(vec2 charUv, float lensM, float motionRate, float pulseAmt) {
    if (lensM <= 0.004 || pRimGlow <= 0.001) {
        return vec3(0.0);
    }
    vec2 cL = vec2(0.371, 0.467);
    vec2 cR = vec2(0.591, 0.515);
    vec2 dL = charUv - cL;
    vec2 dR = charUv - cR;
    vec2 d = (dot(dL, dL) < dot(dR, dR)) ? dL : dR;
    vec2 n = d / 0.089;
    float r2 = clamp(dot(n, n), 0.0, 1.0);

    // Convex glass curvature + live gyroscope parallax shift
    vec2 reflUv = n * (0.82 + 0.35 * r2) + vec2(-uGyro.x * 0.55, uGyro.y * 0.48);

    // Diagonal curved plasma horizon sweeping across the lens
    float diag = reflUv.x * 0.72 + reflUv.y * 0.69 - 0.14 + 0.16 * r2;
    float drift = mod(uTime * 0.18 * motionRate, TAU);
    float bandCore = exp(-pow(diag * 4.4, 2.0));
    float bandFilament = 0.55 + 0.45 * sin(diag * 22.0 + reflUv.x * 6.0 - drift * 2.0);
    float bandHalo = exp(-pow((diag + 0.12) * 2.1, 2.0)) * 0.42;

    // Subtle drifting specular star glints gliding across glass with gyro
    vec2 starCoord = reflUv * 5.2 + vec2(uTime * 0.025 * motionRate, -uTime * 0.015 * motionRate);
    vec2 scCell = floor(starCoord);
    vec2 scF = fract(starCoord) - 0.5;
    float rnd = hash21(scCell + vec2(19.7, 43.1));
    float glint = 0.0;
    if (rnd > 0.78) {
        vec2 off = vec2(hash21(scCell + 3.1), hash21(scCell + 8.7)) - 0.5;
        vec2 sd = scF - off * 0.55;
        glint = exp(-dot(sd, sd) * 70.0) * smoothstep(0.78, 0.98, rnd);
    }

    // Soft convex Fresnel sheen near lens rim
    float fresnel = smoothstep(0.32, 0.98, r2) * 0.35;
    vec3 plasmaCol = mix(pOuterPlasmaColor, pInnerPlasmaColor, clamp(bandCore * 0.85, 0.0, 1.0));
    vec3 refl = plasmaCol * (bandCore * bandFilament * 0.55 + bandHalo * 0.38 + fresnel * 0.28)
              + pStarColor * glint * 0.85;
    return refl * lensM * pRimGlow * pBrightness * (0.62 + 0.30 * pulseAmt);
}

// High-contrast monochrome ink-filament accretion disk shading
vec4 shadeInkDisk(
    vec3 hitPos,
    vec3 rayDir,
    float rs,
    float rIn,
    float rOut,
    int fbmOctaves,
    float motionRate,
    float lockedCalm
) {
    float r = length(hitPos.xz);
    float uRad = clamp((r - rIn) / max(rOut - rIn, 1e-4), 0.0, 1.0);
    float innerEdge = smoothstep(0.0, 0.022, uRad);
    float outerEdge = pow(max(1.0 - smoothstep(0.24, 1.0, uRad), 0.0), 1.45);
    float radialMask = innerEdge * outerEdge;
    if (radialMask <= 1e-4) {
        return vec4(0.0);
    }

    float rNorm = max(r / max(rs, 1e-4), 1.0);
    float spiral = log(rNorm) * 4.10;
    vec2 diskCoord = hitPos.xz / max(rs, 1e-4);

    float slowAngle = mod(uTime * 0.16 * motionRate, TAU);
    float fastAngle = mod(uTime * 0.44 * motionRate, TAU);
    vec2 qOuter = rot2(-slowAngle - spiral) * diskCoord;
    vec2 qInner = rot2(-fastAngle - spiral * 1.48) * diskCoord;

    float plasma = fbm2(qOuter * 1.55 + vec2(0.0, rNorm * 0.62), fbmOctaves);
    float fine = noise2(qInner * 4.2 - vec2(rNorm * 1.60, 0.0));
    float innerBlend = pow(max(1.0 - uRad, 0.0), 1.15);
    float swirl = mix(plasma, plasma * 0.52 + fine * 0.48, innerBlend);

    // High-contrast ink-wash brush streaks & crisp dark gaps between luminous filaments
    float ridgeA = 1.0 - abs(sin(rNorm * 10.5 - swirl * 7.2));
    float ridgeB = 1.0 - abs(sin(rNorm * 19.0 + fine * 5.6 - plasma * 3.8));
    float inkStrands = pow(max(ridgeA, 0.0), 2.15) * 0.64 + pow(max(ridgeB, 0.0), 2.60) * 0.36;
    float contrastBody = smoothstep(0.20, 0.84, swirl);
    float inkSpecks = pow(max(plasma * fine * 1.65, 0.0), 3.1) * (1.0 - uRad * 0.62);
    float plungingCorona = exp(-uRad * 8.2) * 0.95;

    float density = radialMask * (contrastBody * (0.28 + 1.05 * inkStrands) + inkSpecks * 0.95 + plungingCorona);

    // Relativistic Doppler beaming (brightens the sweeping down-left plasma plume)
    vec3 tangent = safeNorm(vec3(hitPos.z, 0.0, -hitPos.x));
    float vLos = dot(tangent, -rayDir);
    float beta = clamp(0.48 * sqrt(max(rs / max(r, rs), 0.0)), 0.0, 0.60);
    float dopplerGain = pow(clamp((1.0 + beta * vLos) / max(1.0 - beta * vLos, 0.25), 0.24, 3.4), 0.95);

    // Direct user color authority: pInnerPlasmaColor lights swirling inner plasma,
    // pOuterPlasmaColor lights outer sweeping filaments (event horizon core stays pure black)
    float innerTemp = pow(max(1.0 - uRad, 0.0), 1.38);
    float colorMix = smoothstep(0.08, 0.86, innerTemp + inkSpecks * 0.35 + plungingCorona * 0.35);
    vec3 col = mix(pOuterPlasmaColor, pInnerPlasmaColor, colorMix);

    // Subtle unlock pulse outward wave
    float pulseWave = 0.0;
    if (uUnlockPulse > 0.001) {
        float waveR = mix(0.04, 0.95, clamp(1.0 - uUnlockPulse, 0.0, 1.0));
        pulseWave = uUnlockPulse * (0.22 + 0.68 * exp(-pow((uRad - waveR) * 6.5, 2.0)));
    }

    float gain = pBrightness * dopplerGain * (0.26 + 2.20 * innerTemp + inkSpecks * 1.45 + plungingCorona * 0.85)
               * lockedCalm * (1.0 + pulseWave * 0.45);
    float alpha = clamp(density * 0.82 + plungingCorona * radialMask * 0.32, 0.0, 0.97);
    return vec4(col * gain * density, alpha);
}

vec3 starLayer3D(vec3 dir, float scale, float threshold, float sharpness, float seed) {
    vec3 p = dir * scale;
    vec3 cell = floor(p);
    vec3 f = fract(p) - 0.5;
    vec3 rnd = hash33(cell + seed);
    if (rnd.x < threshold) {
        return vec3(0.0);
    }
    vec3 d = f - (rnd - 0.5) * 0.72;
    float star = exp(-dot(d, d) * sharpness);
    float mag = pow(max((rnd.x - threshold) / max(1.0 - threshold, 1e-4), 0.0), 2.35);
    // Subtle organic temperature variation around user pStarColor
    vec3 tintShift = mix(vec3(0.86, 0.92, 1.04), vec3(1.04, 0.98, 0.90), rnd.y);
    return pStarColor * tintShift * mix(0.22, 2.40, mag) * star;
}

vec3 sampleInkSpace(vec3 escDir, float starOcc) {
    // Deep obsidian monochrome void
    vec3 col = vec3(0.0012, 0.0014, 0.0018) * pBrightness;

    if (starOcc > 0.005) {
        vec3 d1 = safeNorm(mat3(0.36, -0.80, 0.48, 0.80, 0.00, -0.60, 0.48, 0.60, 0.64) * escDir);
        vec3 stars = starLayer3D(escDir, 56.0, 0.928, 165.0, 11.3)
                   + starLayer3D(d1, 104.0, 0.946, 245.0, 37.7) * 0.80;
        col += stars * pBrightness * 0.95 * starOcc;
    }

    return col;
}

void main() {
    vec2 res = max(uResolution, vec2(1.0));
    float aspect = res.x / res.y;

    float motionRate = motionSpeed(pMotionPreset);
    float lockEase = smoothstep(0.0, 1.0, clamp(uLockState, 0.0, 1.0));
    float transOn = pUnlockTransition ? 1.0 : 0.0;
    float lockedAmt = (1.0 - lockEase) * transOn;
    float pulseAmt = clamp(uUnlockPulse, 0.0, 1.0) * transOn;

    // =========================================================================
    // STAGE 1: FOREGROUND CHARACTER FIRST (GPU Early-Out for Mali-G57 MC2)
    // =========================================================================
    // Keep square 1:1 framing anchored in the bottom-right dark region, clear of
    // bottom dock icons and upper lock-screen clock widgets.
    float baseCharH = (aspect < 1.0) ? clamp(0.96 * aspect, 0.38, 0.51) : 0.66;
    float charScale = 1.0 - 0.035 * lockedAmt + 0.015 * pulseAmt;
    float charH = baseCharH * charScale;
    float charW = charH / aspect;

    // Very faint calm breathing drift (zero bobbing or wobble)
    float breath = sin(uTime * 1.15) * 0.0026;
    vec2 charOrigin = vec2(1.08 - charW + 0.012 * lockedAmt, 0.006 - 0.012 * lockedAmt + breath);
    vec2 localUv = (vUv - charOrigin) / vec2(charW, charH);
    // TextureLoader uploads Bitmap rows top-to-bottom -> flip Y so texUv.y=0 is top of image
    vec2 charUv = vec2(localUv.x, 1.0 - localUv.y);

    float charAlpha = 0.0;
    vec3 charFinal = vec3(0.0);

    if (charUv.x > 0.001 && charUv.x < 0.999 && charUv.y > 0.001 && charUv.y < 0.999) {
        vec4 masks = texture(uTex2, charUv);
        float hairW = masks.r;
        float eyeM = masks.g;
        float lensM = masks.b;
        float rimM = masks.a;

        float physAmt = clamp(pPhysicsStrength, 0.0, 2.0);

        // Natural non-rubbery root-pivoted pendulum hair swing driven by uPhysics
        vec2 sampleUv = charUv;
        if (hairW > 0.002 && physAmt > 0.001) {
            vec2 fromRoot = charUv - vec2(0.49, 0.20);
            float swingAng = (-uPhysics.x * 0.044 + sin(uTime * 1.15) * 0.0032) * physAmt;
            vec2 pendulum = vec2(fromRoot.y, -fromRoot.x) * swingAng;
            pendulum.y += uPhysics.y * 0.006 * physAmt * clamp(fromRoot.y * 2.2, 0.0, 1.0);
            vec2 hairDisp = clamp(pendulum * hairW, vec2(-0.019), vec2(0.019));
            sampleUv = clamp(charUv - hairDisp, vec2(0.001), vec2(0.999));
        }

        // Lock-screen wake animation (0.0-0.5s closed, 0.5-1.1s vertical eyelid-sweep open)
        // plus natural calm blink every ~4.5 to 6.5 seconds once awake / on Home Screen.
        float onLockScreen = step(uLockState, 0.5);
        float wakeClosed = onLockScreen * (1.0 - smoothstep(0.50, 1.10, uScreenOnTime));

        float cycleLen = 5.5;
        float cycleIdx = floor(uTime / cycleLen);
        float cycleT = fract(uTime / cycleLen) * cycleLen;
        float blinkJitter = hash21(vec2(cycleIdx, 7.13));
        float tBlink = 2.4 + 2.0 * blinkJitter;
        float blinkEnv = smoothstep(tBlink - 0.08, tBlink, cycleT)
                       * (1.0 - smoothstep(tBlink + 0.04, tBlink + 0.18, cycleT));
        float lidClosed = max(wakeClosed, blinkEnv * (1.0 - wakeClosed));

        // Subtle gyroscope gaze follow inside eyes (strictly localized to pupil/iris core)
        vec2 openUv = sampleUv;
        if (eyeM > 0.01 && physAmt > 0.001 && lidClosed < 0.98) {
            float gazeWeight = eyeM * eyeM * (1.0 - lidClosed) * physAmt;
            vec2 gazeDisp = clamp(vec2(-uGyro.x * 0.0085, uGyro.y * 0.0065) * gazeWeight, vec2(-0.010), vec2(0.010));
            openUv = clamp(charUv + gazeDisp, vec2(0.001), vec2(0.999));
        }

        vec4 openTex = texture(uTex0, openUv);
        vec3 inkRgb = openTex.rgb;
        charAlpha = openTex.a;

        // Vertical eyelid-sweep blend strictly localized by masks.g (zero outside flicker)
        if (eyeM > 0.004 && lidClosed > 0.002) {
            float eyeSpanY = clamp((charUv.y - (0.392 + (charUv.x - 0.38) * 0.19)) / 0.078, 0.0, 1.0);
            float lidLine = mix(-0.22, 1.22, lidClosed);
            float closedBlend = (1.0 - smoothstep(lidLine - 0.20, lidLine + 0.20, eyeSpanY)) * eyeM;
            if (closedBlend > 0.002) {
                vec3 closedRgb = texture(uTex1, charUv).rgb;
                inkRgb = mix(inkRgb, closedRgb, closedBlend);
            }
        }

        if (charAlpha > 0.002) {
            // Calm, moody monochrome ink illumination grounded in live plasma ambience
            float inkLuma = dot(inkRgb, vec3(0.2126, 0.7152, 0.0722));
            float unlockLift = 1.0 - 0.14 * lockedAmt + 0.14 * pulseAmt;
            vec3 ambientTint = mix(vec3(1.0), mix(pOuterPlasmaColor, pInnerPlasmaColor, 0.55), 0.20);
            float faceShade = clamp(0.68 * pBrightness * unlockLift, 0.20, 1.45);
            charFinal = inkRgb * ambientTint * faceShade;

            // Dynamic rim lighting on top hair edges, bangs highlights & wire glasses frame
            if (rimM > 0.004 && pRimGlow > 0.001) {
                float topFactor = 1.0 - smoothstep(0.10, 0.56, charUv.y);
                vec3 rimCol = mix(pOuterPlasmaColor, pInnerPlasmaColor, clamp(0.35 + 0.50 * topFactor, 0.0, 1.0));
                float rimGain = (0.32 + 0.68 * smoothstep(0.06, 0.72, inkLuma)) * pRimGlow * pBrightness * unlockLift;
                charFinal += rimCol * rimM * rimGain * (0.92 + 0.35 * pulseAmt);
            }

            // Live reflections of plasma glow & drifting star speculars on round glasses lenses
            charFinal += computeLensReflection(charUv, lensM, motionRate, pulseAmt);

            // GPU EARLY-OUT: Opaque body/hair/face skips black hole raymarch + 3D starfield
            if (charAlpha > 0.995) {
                fragColor = vec4(clamp(max(charFinal, vec3(0.0)), vec3(0.0), vec3(24.0)), 1.0);
                return;
            }
        }
    }

    // =========================================================================
    // STAGE 2: 3D MONOCHROME INK BLACK HOLE & 360-DEGREE STARFIELD
    // (Proven Event Horizon v1.2.0 geodesic + analytic plane crossing engine)
    // =========================================================================
    vec2 p = (vUv - 0.5) * (res / max(min(res.x, res.y), 1.0));

    // Position the giant black hole in upper-center/upper-right, leaving bottom-right dark & clear
    vec2 bhCenter = (aspect < 1.0)
                  ? vec2(0.14, clamp(0.24 / max(aspect, 0.35), 0.34, 0.56))
                  : vec2(0.12, 0.16);
    vec2 pBh = p - bhCenter;

    float rs = 1.02;
    float gravCoeff = 1.5 * rs;
    float rPhoton = rs * 1.5;
    float rIn = rPhoton * 1.02;
    float rOut = rs * 6.50;

    float lockedCalm = 1.0 - 0.18 * lockedAmt;
    float scrollOffset = uScroll - 0.5;

    // Full 360-degree 3D camera orbit via uGyro + Lock-to-Home framing shift
    float yaw = uGyro.x * 0.45 + scrollOffset * 0.55 - 0.34 * lockedAmt + 0.14 * pulseAmt;
    float pitch = clamp(0.17 + uGyro.y * 0.30 + 0.20 * lockedAmt + 0.05 * pulseAmt, -0.82, 0.88);
    float camDist = max(pCameraDistance - 0.95 * lockedAmt - 0.45 * pulseAmt, rs * 4.4);

    float cosP = cos(pitch);
    vec3 ro = vec3(camDist * cosP * sin(yaw), camDist * sin(pitch), camDist * cosP * cos(yaw));
    vec3 forward = safeNorm(-ro);
    vec3 baseRight = safeNorm(cross(forward, vec3(0.0, 1.0, 0.0)));
    vec3 baseUp = safeNorm(cross(baseRight, forward));

    // Diagonal roll tilts accretion plume sweeping upper-right -> down-left (clear bottom-right!)
    float roll = -0.92 + 0.18 * lockedAmt - 0.06 * pulseAmt - scrollOffset * 0.05;
    float cr = cos(roll);
    float sr = sin(roll);
    vec3 right = baseRight * cr + baseUp * sr;
    vec3 up = -baseRight * sr + baseUp * cr;
    vec3 rd = safeNorm(right * pBh.x + up * pBh.y + forward * 0.88);

    // Proven adaptive step & FBM octave budgets (Battery=38/2, Balanced=52/3, Ultra=68/4)
    int maxSteps = 52;
    float farScale = 0.185;
    float nearScale = 0.175;
    int fbmOctaves = 3;
    if (uQuality <= 0) {
        maxSteps = 38;
        farScale = 0.250;
        nearScale = 0.230;
        fbmOctaves = 2;
    } else if (uQuality >= 2) {
        maxSteps = 68;
        farScale = 0.140;
        nearScale = 0.135;
        fbmOctaves = 4;
    }

    vec3 hVec = cross(ro, rd);
    float h2 = dot(hVec, hVec);
    float escapeR = max(camDist * 1.25, rOut * 1.85);

    vec3 pos = ro;
    vec3 vel = rd;
    vec3 accum = vec3(0.0);
    float transmittance = 1.0;
    bool absorbed = false;
    float minR = 1e6;
    float minDoppler = 0.0;

    for (int i = 0; i < 68; i++) {
        if (i >= maxSteps) break;

        float r2 = max(dot(pos, pos), 1e-5);
        float r = sqrt(r2);
        if (r < rs * 1.01) {
            absorbed = true;
            break;
        }
        if (r > escapeR && dot(pos, vel) > 0.0) {
            break;
        }

        float ds = max(r * farScale, 0.08);
        if (r < rs * 3.8) {
            ds = min(ds, max((r - rs * 0.85) * nearScale, rs * 0.06));
        }

        float dt = ds / max(length(vel), 1.0);
        vel += ((-gravCoeff * h2 / max(r2 * r2 * r, 1e-4)) * pos) * dt;

        vec3 prevPos = pos;
        pos = prevPos + vel * dt;

        // Analytic segment closest approach for razor-sharp shadow & photon ring
        vec3 seg = pos - prevPos;
        float tClose = clamp(-dot(prevPos, seg) / max(dot(seg, seg), 1e-6), 0.0, 1.0);
        vec3 closePt = prevPos + seg * tClose;
        float segMinR = length(closePt);
        if (segMinR < minR) {
            minR = segMinR;
            minDoppler = dot(safeNorm(vec3(closePt.z, 0.0, -closePt.x)), -safeNorm(vel));
        }
        if (segMinR < rs * 1.01) {
            absorbed = true;
            break;
        }

        // Analytic equatorial plane intersection (zero stepping artifacts at every tier)
        if (prevPos.y * pos.y <= 0.0) {
            float denom = prevPos.y - pos.y;
            float tHit = (abs(denom) > 1e-6) ? clamp(prevPos.y / denom, 0.0, 1.0) : 0.5;
            vec3 hitPos = mix(prevPos, pos, tHit);
            float hitR = length(hitPos.xz);
            if (hitR > rIn * 0.96 && hitR < rOut * 1.04) {
                vec3 rayDir = safeNorm(vel);
                vec4 disk = shadeInkDisk(hitPos, rayDir, rs, rIn, rOut, fbmOctaves, motionRate, lockedCalm);
                float crossWeight = clamp(0.50 / max(abs(rayDir.y), 0.18), 0.50, 2.2);
                accum += transmittance * disk.rgb * crossWeight * 0.88;
                transmittance *= (1.0 - clamp(disk.a * crossWeight, 0.0, 0.96));
                if (transmittance < 0.015) {
                    break;
                }
            }
        }
    }

    vec3 spaceCol = accum;

    // Razor-sharp inner double photon ring, plunging-corona bridge & zero black-core star gap
    if (!absorbed) {
        float ringDist = max(minR - rPhoton, 0.0) / max(rs, 1e-4);
        float innerEdge = exp(-ringDist * ((uQuality >= 2) ? 32.0 : 26.0));
        float secondEdge = exp(-abs(ringDist - 0.10) * 26.0) * 0.50;
        float coronaBridge = exp(-ringDist * 4.4) * 0.30;

        float ringDoppler = clamp(1.0 + 0.34 * minDoppler, 0.48, 1.65);
        float pulseShimmer = 1.0 + uUnlockPulse * (pUnlockTransition ? 0.48 : 0.22);
        vec3 bridgeCol = mix(pOuterPlasmaColor, pInnerPlasmaColor, 0.65);
        float ringScale = pBrightness * ringDoppler * lockedCalm * pulseShimmer;
        spaceCol += transmittance
                  * (pInnerPlasmaColor * (innerEdge * 2.40 + secondEdge * 1.05) + bridgeCol * coronaBridge)
                  * ringScale;

        if (transmittance > 0.02) {
            float starOcc = smoothstep(0.22, 1.45, ringDist);
            spaceCol += transmittance * sampleInkSpace(safeNorm(vel), starOcc);
        }
    }

    // Soft anti-aliased composite on character silhouette fringe
    vec3 color = mix(spaceCol, charFinal, charAlpha);
    color = clamp(max(color, vec3(0.0)), vec3(0.0), vec3(24.0));
    fragColor = vec4(color, 1.0);
}
