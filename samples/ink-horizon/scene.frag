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
uniform sampler2D uTex2; // masks.webp       (512x512 linear RGBA: R=hair, G=blink/sclera, B=lens, A=rim)
uniform sampler2D uTex3; // plasma_silk.webp (512x512 linear RGBA seamless: R=sharp silk, G=braid, B=warp, A=wisps)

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
uniform float pCoreSize;
uniform float pDiskScale;

in vec2 vUv;
out vec4 fragColor;

const float TAU     = 6.28318531;
const float INV_TAU = 0.159154943;

vec3 safeNorm(vec3 v) {
    float l2 = dot(v, v);
    return (l2 > 1e-10) ? (v * inversesqrt(l2)) : vec3(0.0, 0.0, 1.0);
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

float motionSpeed(int preset) {
    if (preset <= 0) return 0.06;
    if (preset == 1) return 0.34;
    if (preset == 2) return 0.78;
    return 1.42;
}

// Chroma-preserving 4-stop plasma ramp (obsidian troughs -> vivid outer -> saturated electric mid -> blazing inner core)
vec3 plasmaPalette(float temp) {
    float t = clamp(temp, 0.0, 1.0);
    vec3 outerSafe = max(pOuterPlasmaColor, vec3(1e-4));
    vec3 innerSafe = max(pInnerPlasmaColor, vec3(1e-4));

    vec3 deepOuter = pow(outerSafe, vec3(1.42)) * 0.72;
    vec3 vividOuter = pow(outerSafe, vec3(1.06)) * 1.05;
    vec3 midElectric = pow(mix(outerSafe, innerSafe, 0.50), vec3(1.58)) * 1.38;
    vec3 brightSky = mix(midElectric, innerSafe, 0.65);
    vec3 hotCore = mix(innerSafe, vec3(1.0), 0.32);

    vec3 c0 = mix(deepOuter, vividOuter, smoothstep(0.0, 0.34, t));
    vec3 c1 = mix(c0, midElectric, smoothstep(0.30, 0.62, t));
    vec3 c2 = mix(c1, brightSky, smoothstep(0.58, 0.85, t));
    return mix(c2, hotCore, smoothstep(0.83, 1.0, t));
}

// Crisp subtle specular glints across convex round glasses lenses (zero murky fog over eyes)
vec3 computeLensSpecular(vec2 charUv, float lensM, float scleraM, float motionRate, float pulseAmt) {
    if (lensM <= 0.004 || pRimGlow <= 0.001) {
        return vec3(0.0);
    }
    vec2 cL = vec2(0.3656, 0.4755);
    vec2 cR = vec2(0.5915, 0.5165);
    vec2 dL = charUv - cL;
    vec2 dR = charUv - cR;
    vec2 d = (dot(dL, dL) < dot(dR, dR)) ? dL : dR;
    vec2 n = d / 0.092;
    float r2 = clamp(dot(n, n), 0.0, 1.0);

    // Convex glass refraction + isotropic live gyro parallax
    vec2 reflUv = n * (0.85 + 0.28 * r2) + vec2(-uGyro.x, uGyro.y) * 0.48;

    // Thin razor-crisp diagonal specular highlight sweeping across top-left glass curve
    float diag = reflUv.x * 0.72 + reflUv.y * 0.69 + 0.18 + 0.14 * r2;
    float specLine = exp(-pow(diag * 8.2, 2.0)) * 0.38;
    float specSecondary = exp(-pow((diag - 0.34) * 11.0, 2.0)) * 0.16;

    // Pinpoint specular star glint gliding across glass (skipped on Battery tier for Mali-G57 speed)
    float glint = 0.0;
    if (uQuality >= 1) {
        vec2 starCoord = reflUv * 5.6 + vec2(uTime * 0.020 * motionRate, -uTime * 0.013 * motionRate);
        vec2 scCell = floor(starCoord);
        vec2 scF = fract(starCoord) - 0.5;
        float rnd = hash21(scCell + vec2(17.3, 41.9));
        if (rnd > 0.74) {
            vec2 off = vec2(hash21(scCell + 3.7), hash21(scCell + 9.1)) - 0.5;
            vec2 sd = scF - off * 0.52;
            glint = exp(-dot(sd, sd) * 95.0) * smoothstep(0.74, 0.98, rnd);
        }
    }

    float edgeSheen = smoothstep(0.64, 0.98, r2) * 0.22;
    float eyeClear = 1.0 - 0.65 * scleraM;
    vec3 specCol = mix(pOuterPlasmaColor, pInnerPlasmaColor, 0.70);
    vec3 refl = specCol * (specLine + specSecondary + edgeSheen) + pStarColor * glint * 1.05;
    return refl * lensM * eyeClear * pRimGlow * (0.45 + 0.30 * pBrightness) * (0.74 + 0.26 * pulseAmt);
}

// Sub-pixel anti-aliased 3D spherical starfield layer (zero 1px flickering while tilting)
vec3 starLayer3D(
    vec3 dir,
    float scale,
    float threshold,
    float baseSigma2,
    float seed,
    float twinklePhase,
    float minDim
) {
    vec3 p = dir * scale;
    vec3 cell = floor(p);
    vec3 f = fract(p) - 0.5;
    vec3 rnd = hash33(cell + seed);
    if (rnd.x < threshold) {
        return vec3(0.0);
    }
    vec3 d = f - (rnd - 0.5) * 0.66;
    float r2 = dot(d, d);
    float pxCell = scale / max(minDim * 1.05, 1.0);
    float effSigma2 = baseSigma2 + (pxCell * 0.62) * (pxCell * 0.62);
    float energyNorm = baseSigma2 / max(effSigma2, 1e-5);
    float core = exp(-r2 / max(2.0 * effSigma2, 1e-5)) * energyNorm;
    float mag = pow(max((rnd.x - threshold) / max(1.0 - threshold, 1e-4), 0.0), 1.90);
    float twinkle = 0.87 + 0.13 * sin(twinklePhase + rnd.z * TAU);
    vec3 tintShift = mix(vec3(0.88, 0.93, 1.04), vec3(1.04, 0.98, 0.90), rnd.y);
    return pStarColor * tintShift * mix(0.42, 2.55, mag) * core * twinkle;
}

vec3 sampleRichStars(vec3 dir, float occ, float motionRate, float minDim) {
    if (occ <= 0.005) {
        return vec3(0.0);
    }
    float tw = mod(uTime * (0.80 + 0.60 * motionRate), TAU);
    vec3 d1 = safeNorm(mat3( 0.36, -0.80,  0.48,  0.80,  0.00, -0.60,  0.48,  0.60,  0.64) * dir);
    // 2 crisp AA layers on Battery (uQuality == 0)
    vec3 stars = starLayer3D(dir, 34.0, 0.858, 0.0022, 11.3, tw, minDim) * 1.20
               + starLayer3D(d1,  62.0, 0.842, 0.0017, 37.7, tw * 1.25, minDim) * 1.00;
    // 3rd layer on Balanced & Ultra
    if (uQuality >= 1) {
        vec3 d2 = safeNorm(mat3(-0.60,  0.48,  0.64,  0.80,  0.36,  0.48,  0.00,  0.80, -0.60) * dir);
        stars += starLayer3D(d2, 108.0, 0.860, 0.0014, 73.1, tw * 0.82, minDim) * 0.72;
    }
    // 4th fine deep-space stardust layer on Ultra
    if (uQuality >= 2) {
        vec3 d3 = safeNorm(mat3( 0.48,  0.64, -0.60, -0.60,  0.64,  0.48,  0.64,  0.42,  0.64) * dir);
        stars += starLayer3D(d3, 168.0, 0.885, 0.0012, 129.7, tw * 0.65, minDim) * 0.52;
    }
    return stars * pBrightness * occ;
}

// Closed-form analytic ray-plane intersection returning ray parameter t (< 0 if behind/parallel)
float intersectPlane(vec3 ro, vec3 rd, vec3 p0, vec3 n) {
    float denom = dot(rd, n);
    if (abs(denom) < 1e-4) {
        return -1.0;
    }
    return dot(p0 - ro, n) / denom;
}

// Seam-free polar angle in [0, 1) with branch cut rotated straight into the invisible upper-right dead zone
float hiddenSeamAngle(vec2 pxy) {
    // Rotate so dead zone direction (0.54, 0.84) maps to (-1, 0) where atan2 jumps -pi <-> +pi
    vec2 r = vec2(-0.54 * pxy.x - 0.84 * pxy.y, 0.84 * pxy.x - 0.54 * pxy.y);
    return atan(r.y, r.x) * INV_TAU + 0.5;
}

void main() {
    vec2 res = max(uResolution, vec2(1.0));
    float aspect = res.x / res.y;
    float minDim = max(min(res.x, res.y), 1.0);
    float landMix = smoothstep(0.72, 1.25, aspect);

    float motionRate = motionSpeed(pMotionPreset);
    float lockEase = smoothstep(0.0, 1.0, clamp(uLockState, 0.0, 1.0));
    float transOn = pUnlockTransition ? 1.0 : 0.0;
    float lockedAmt = (1.0 - lockEase) * transOn;
    float pulseAmt = clamp(uUnlockPulse, 0.0, 1.0) * transOn;

    // Unified isotropic 3D camera pan (1:1 symmetric X & Y sensitivity, consistent sign across all planes)
    float scrollOff = uScroll - 0.5;
    vec2 camTilt = uGyro * 0.26;
    vec2 camPan = vec2(camTilt.x + scrollOff * 0.20, camTilt.y);

    // =========================================================================
    // STAGE 1: FOREGROUND CHARACTER FIRST (GPU Early-Out for Mali-G57 MC2)
    // =========================================================================
    float portraitH = clamp(0.84 * aspect, 0.36, 0.45);
    float baseCharH = mix(portraitH, 0.60, landMix);
    float charScale = 1.0 - 0.028 * lockedAmt + 0.014 * pulseAmt;
    float charH = baseCharH * charScale;
    float charW = charH / aspect;

    // Grounded flush at bottom-right with safe overscan so micro-parallax & breathing NEVER expose a gap
    float breath = sin(uTime * 1.05) * 0.0014;
    float rightEdge = mix(1.11, 1.05, landMix);
    vec2 charOrigin = vec2(
        rightEdge - charW + 0.010 * lockedAmt - camPan.x * 0.022,
        -0.024 + breath - camPan.y * 0.016
    );
    vec2 localUv = (vUv - charOrigin) / vec2(charW, charH);
    // TextureLoader uploads Bitmap rows top-to-bottom -> flip Y so charUv.y = 0 top, 1 bottom
    vec2 charUv = vec2(localUv.x, 1.0 - localUv.y);

    float charAlpha = 0.0;
    vec3 charFinal = vec3(0.0);

    if (charUv.x > 0.001 && charUv.x < 0.999 && charUv.y > 0.001 && charUv.y < 0.999) {
        vec4 masks = texture(uTex2, charUv);
        float hairW   = masks.r;
        float blinkM  = smoothstep(0.05, 0.42, masks.g);
        float scleraM = smoothstep(0.60, 0.90, masks.g);
        float lensM   = masks.b;
        float rimM    = masks.a;

        float physAmt = clamp(pPhysicsStrength, 0.0, 2.0);

        // Root-pivoted rigid-pendulum hair sway anchored at the crown.
        vec2 sampleUv = charUv;
        if (hairW > 0.002 && physAmt > 0.001) {
            vec2 crown = vec2(0.485, 0.12);
            float rawTheta = (uPhysics.x * 0.036 + uGyro.x * 0.014 - sin(uTime * 0.95) * 0.0018) * physAmt;
            float theta = clamp(rawTheta, -0.044, 0.044) * hairW;
            float ct = cos(-theta);
            float st = sin(-theta);
            vec2 rel = charUv - crown;
            vec2 rotRel = vec2(rel.x * ct - rel.y * st, rel.x * st + rel.y * ct);
            float vInertia = clamp((-uPhysics.y * 0.006 - uGyro.y * 0.003) * physAmt, -0.009, 0.009) * hairW;
            sampleUv = clamp(crown + rotRel + vec2(0.0, vInertia), vec2(0.001), vec2(0.999));
        }

        // Lock-screen wake animation (0.0-0.5s closed, 0.5-1.1s vertical eyelid-sweep open)
        // plus natural calm blink every ~5.5 seconds once awake / on Home Screen.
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

        vec4 openTex = texture(uTex0, sampleUv);
        vec3 inkRgb = openTex.rgb;
        charAlpha = openTex.a;

        // Strict pupil-only gyro gaze tracking inside scleraM (0.0 on lashes/lids/frames/cheeks)
        if (scleraM > 0.005 && physAmt > 0.001 && lidClosed < 0.98) {
            vec2 gazeOffset = clamp(
                vec2(uGyro.x, -uGyro.y) * 0.0048 * physAmt * (1.0 - lidClosed),
                vec2(-0.0062, -0.0046),
                vec2(0.0062, 0.0046)
            );
            vec2 shiftedUv = clamp(charUv - gazeOffset, vec2(0.001), vec2(0.999));
            float shiftedSclera = smoothstep(0.60, 0.90, texture(uTex2, shiftedUv).g);
            vec3 shiftedRgb = texture(uTex0, shiftedUv).rgb;
            vec3 scleraFill = vec3(0.84);
            vec3 movedEye = mix(scleraFill, shiftedRgb, shiftedSclera);
            inkRgb = mix(inkRgb, movedEye, scleraM);
        }

        // Vertical eyelid-sweep blend strictly localized by blinkM
        if (blinkM > 0.004 && lidClosed > 0.002) {
            float eyeSpanY = clamp((charUv.y - (0.415 + (charUv.x - 0.39) * 0.19)) / 0.068, 0.0, 1.0);
            float lidLine = mix(-0.22, 1.22, lidClosed);
            float closedBlend = (1.0 - smoothstep(lidLine - 0.18, lidLine + 0.18, eyeSpanY)) * blinkM;
            if (closedBlend > 0.002) {
                vec3 closedRgb = texture(uTex1, charUv).rgb;
                inkRgb = mix(inkRgb, closedRgb, closedBlend);
            }
        }

        if (charAlpha > 0.002) {
            float unlockLift = 1.0 - 0.10 * lockedAmt + 0.09 * pulseAmt;
            vec3 ambientTint = mix(vec3(1.0), mix(pOuterPlasmaColor, pInnerPlasmaColor, 0.55), 0.07);
            float charGain = clamp(1.16 * (0.55 + 0.45 * pBrightness) * unlockLift, 0.48, 1.48);
            charFinal = inkRgb * ambientTint * charGain;

            if (rimM > 0.004 && pRimGlow > 0.001) {
                vec3 rimCol = mix(pOuterPlasmaColor, pInnerPlasmaColor, 0.58);
                float rimGain = pRimGlow * (0.48 + 0.36 * pBrightness) * unlockLift * (0.86 + 0.28 * pulseAmt);
                charFinal += rimCol * rimM * rimGain * 0.68;
            }

            charFinal += computeLensSpecular(charUv, lensM, scleraM, motionRate, pulseAmt);

            // GPU EARLY-OUT: Opaque body/sweater/face/hair skips ALL background space & black hole math
            if (charAlpha > 0.995) {
                fragColor = vec4(clamp(max(charFinal, vec3(0.0)), vec3(0.0), vec3(24.0)), 1.0);
                return;
            }
        }
    }

    // =========================================================================
    // STAGE 2: EXACT TOP-2/3 CROPPED CIRCULAR DOME & ANALYTIC 3D SILK LAYERS
    //          (ZERO raymarch loops, <= 8 texture() fetches per background pixel)
    // =========================================================================
    // Isotropic screen-height space: y in [0, 1], x in [0, aspect] -> GUARANTEED true circle across all ratios
    vec2 pH = vec2(vUv.x * aspect, vUv.y);
    float lockedCalm = 1.0 - 0.14 * lockedAmt;

    // Aspect-safe radius R (in screen-height units) & horizontal center u_c
    //   9:20 (0.45): R ~= 0.200, u_c ~= 0.640  (bottom dips to v = 0.867)
    //   1:1  (1.02): R ~= 0.275, u_c ~= 0.660  (bottom dips to v = 0.817, FULL left+right arc hits top edge!)
    //   16:10(1.60): R ~= 0.295, u_c ~= 0.640  (bottom dips to v = 0.803, FULL left+right arc hits top edge!)
    float t1 = smoothstep(0.45, 1.02, aspect);
    float t2 = smoothstep(1.02, 1.60, aspect);
    float baseR = 0.200 + 0.075 * t1 + 0.020 * t2;
    float uCenter = 0.640 + 0.020 * t1 - 0.020 * t2;

    float camZoom = clamp(9.2 / max(pCameraDistance, 4.0), 0.72, 1.32)
                  * (1.0 + 0.04 * lockedAmt - 0.02 * pulseAmt);
    float coreScale = clamp(pCoreSize, 0.60, 1.45);
    float dScale = clamp(pDiskScale, 0.70, 1.55);

    float rScreen = clamp(baseR * coreScale * camZoom, 0.11, 0.43);
    // EXACT TOP-2/3 CROP LAW: v_c = 1.0 + R / 3.0 -> top ~67% cropped, bottom ~33% forms crisp circular dome!
    float vCenter = 1.0 + rScreen * 0.333333;
    vec2 domeAnchor = vec2(uCenter * aspect, vCenter) - vec2(camPan.x * 0.11, camPan.y * 0.06);

    // Off-axis 3D orbital camera around stationary unit 3D sphere |P| = 1.0 at (0, 0, 0)
    // Fixed orbit distance D = 6.6; focalLen = rScreen * sqrt(D^2 - 1) maps unit sphere to EXACT radius rScreen
    float D = 6.6;
    float focalLen = rScreen * 6.5238026;
    float orbitYaw = uGyro.x * 0.40 + scrollOff * 0.16 - 0.10 * lockedAmt;
    float orbitPitch = clamp(uGyro.y * 0.30 - 0.06 * lockedAmt, -0.44, 0.44);
    float cy = cos(orbitYaw);
    float sy = sin(orbitYaw);
    float cp = cos(orbitPitch);
    float sp = sin(orbitPitch);

    vec3 ro = D * vec3(-sy * cp, -sp, cy * cp);
    vec3 camFwd = safeNorm(-ro);
    vec3 camRight = safeNorm(cross(camFwd, vec3(0.0, 1.0, 0.0)));
    vec3 camUp = cross(camRight, camFwd);

    vec2 qH = pH - domeAnchor;
    vec3 rd = safeNorm(camRight * qH.x + camUp * qH.y + camFwd * focalLen);

    // Analytic 3D ray-sphere intersection with pitch-black Event Horizon |P| = 1.0
    float bSph = dot(ro, rd);
    float cSph = dot(ro, ro) - 1.0;
    float discSph = bSph * bSph - cSph;
    float tClosest = max(-bSph, 0.0);
    vec3 pClosest = ro + rd * tClosest;
    float rMin3D = length(pClosest);

    // Razor-crisp ~1.1px anti-aliased circular silhouette (pure #000000 obsidian inside)
    float pxWorld = D / max(focalLen * res.y, 1.0);
    float hitHorizon = 1.0 - smoothstep(1.0 - 1.15 * pxWorld, 1.0 + 1.15 * pxWorld, rMin3D);
    float tHorizon = (discSph > 0.0) ? max(-bSph - sqrt(discSph), 0.0) : 1e6;

    // ---- 2A. Deep 360-Degree Sub-Pixel Anti-Aliased 3D Starfield ----
    float lensDeflect = 0.075 / max(rMin3D * rMin3D, 0.95);
    vec3 starDir = safeNorm(rd - safeNorm(pClosest + vec3(1e-5)) * lensDeflect);
    float starOcc = 1.0 - hitHorizon;
    vec3 spaceCol = vec3(0.0003, 0.0004, 0.0007) * pBrightness
                  + sampleRichStars(starDir, starOcc, motionRate, minDim);

    // ---- 2B. Fast Screen-Space Bounding Early-Out & Protected Bottom-Right Girl Sanctuary ----
    vec2 girlHeadUv = charOrigin + vec2(0.50 * charW, 0.62 * charH);
    vec2 girlRel = (vUv - girlHeadUv) / max(vec2(charW * 0.56, charH * 0.60), vec2(0.05));
    float sanctuaryMask = smoothstep(0.92, 1.42, length(max(abs(girlRel) - vec2(0.14, 0.10), vec2(0.0))));

    // Conservative normalized bbox around dome + left sweeping stream (empty sky skips ALL uTex3 fetches!)
    vec2 qNorm = qH / max(rScreen, 1e-4);
    float maxEnv = 1.0 + 1.45 * dScale;
    bool inEnv = (sanctuaryMask > 0.004)
              && (qNorm.x > -maxEnv - 1.55 * dScale)
              && (qNorm.x <  maxEnv + 0.35 * dScale)
              && (qNorm.y > -maxEnv - 2.65 * dScale)
              && (qNorm.y <  0.65);

    vec3 plasmaAccum = vec3(0.0);
    float plasmaOcc = 0.0;

    if (inEnv) {
        float flowRing = mod(uTime * 0.032 * motionRate, 1.0);
        float flowPlume = mod(uTime * 0.088 * motionRate, 1.0);
        float flowCross = mod(uTime * 0.072 * motionRate, 1.0);
        float invScale = 1.0 / max(dScale, 0.45);

        // Shared lower-left tangential junction point & plume axis (anchored cleanly near ~7:30 o'clock)
        vec2 pJ = vec2(-0.48, -0.88);
        vec2 axisDown  = normalize(vec2(-0.22, -0.9755));
        vec2 axisRight = vec2(-axisDown.y, axisDown.x);

        // =====================================================================
        // LAYER 1 (Back Depth z = -0.34, Balanced/Ultra): Outer Deep-Violet Halo
        // =====================================================================
        vec3 backCol = vec3(0.0);
        float backAlpha = 0.0;
        if (uQuality >= 1) {
            float t1p = intersectPlane(ro, rd, vec3(0.0, 0.0, -0.34), safeNorm(vec3(0.14, 0.18, 1.0)));
            if (t1p > 0.0 && t1p < tHorizon) {
                vec3 P1 = ro + rd * t1p;
                float r1 = length(P1.xy);
                float ringW1 = 0.84 * dScale;
                float u1 = (r1 - 1.0) / max(ringW1, 1e-4);
                if (u1 > 0.0 && u1 < 1.15) {
                    vec2 dir1 = P1.xy / max(r1, 1e-4);
                    float ang1 = hiddenSeamAngle(P1.xy);
                    float lower1 = smoothstep(0.45, -0.55, dir1.y);
                    float urFade1 = 1.0 - smoothstep(0.32, 0.82, dot(dir1, vec2(0.54, 0.84)));
                    vec4 s1 = texture(uTex3, vec2(u1 * 1.15, ang1 * 2.0 - flowRing * 0.65));
                    float env1 = smoothstep(0.02, 0.25, u1) * (1.0 - smoothstep(0.55, 1.15, u1)) * urFade1 * (0.48 + 0.52 * lower1);
                    float dens1 = (s1.a * 0.68 + s1.g * 0.32) * env1 * 0.84;
                    backCol = plasmaPalette(0.14 + 0.18 * s1.g) * dens1;
                    backAlpha = clamp(dens1 * 0.58, 0.0, 0.62);
                }
            }
        }

        // =====================================================================
        // LAYER 2 (Mid Depth z = +0.06): Wrapping Circular Silk Arc + Single Down-Left Stream
        // =====================================================================
        vec3 midCol = vec3(0.0);
        float midAlpha = 0.0;
        float t2p = intersectPlane(ro, rd, vec3(0.0, 0.0, 0.06), safeNorm(vec3(0.14, 0.18, 1.0)));
        if (t2p > 0.0 && t2p < tHorizon) {
            vec3 P2 = ro + rd * t2p;
            float r2 = length(P2.xy);
            vec2 dir2 = P2.xy / max(r2, 1e-4);

            // ---- 2A. Razor-Sharp Wrapping Circular Silk Arc (0.0000 polar seam) ----
            float lowerW = smoothstep(0.48, -0.55, dir2.y);
            float rightSweep = smoothstep(-0.25, 0.72, dir2.x) * smoothstep(0.50, -0.25, dir2.y);
            float ringW2 = (0.46 + 0.18 * lowerW + 0.12 * rightSweep) * dScale;
            float uRad = (r2 - 1.0) / max(ringW2, 1e-4);

            float arcDens = 0.0;
            float arcTemp = 0.0;
            if (uRad > -0.02 && uRad < 1.18) {
                float ang2 = hiddenSeamAngle(P2.xy);
                // Exact integer winding multipliers on seamless wrap:repeat uTex3 -> 0.0000 seam
                vec4 st1 = texture(uTex3, vec2(uRad * 1.15, ang2 * 2.0 - flowRing));
                float warp = (st1.b - 0.5) * 0.045;
                vec4 st2 = texture(uTex3, vec2((uRad + warp) * 1.65 + 0.31, ang2 * 3.0 - flowRing * 1.35));

                float sharpFib = st1.r * 0.64 + st2.r * 0.36;
                float braidFib = st1.g * 0.55 + st2.g * 0.45;
                if (uQuality >= 2) {
                    vec4 st3 = texture(uTex3, vec2((uRad - warp * 0.7) * 2.6 + 0.17, ang2 * 5.0 - flowRing * 1.85));
                    sharpFib = sharpFib * 0.74 + st3.r * 0.26;
                }

                // High-contrast dark troughs between glowing silk threads!
                float fibers = clamp(sharpFib * 0.80 + braidFib * 0.36, 0.0, 1.28);
                float urFade2 = 1.0 - smoothstep(0.34, 0.84, dot(dir2, vec2(0.54, 0.84)));
                float inCut = smoothstep(-0.015, 0.032, uRad);
                float outCut = 1.0 - smoothstep(0.58, 1.14, uRad);
                float arcEnv = inCut * outCut * urFade2 * (0.78 + 0.48 * lowerW);

                float coreBand  = exp(-max(uRad, 0.0) * 7.2) * (0.58 + 0.68 * sharpFib) * (0.72 + 0.42 * lowerW);
                float midBand   = smoothstep(0.01, 0.12, uRad) * exp(-pow((uRad - 0.28) / 0.28, 2.0)) * fibers;
                float outerBand = smoothstep(0.18, 0.42, uRad) * exp(-pow((uRad - 0.64) / 0.34, 2.0)) * (st1.a * 0.48 + fibers * 0.68);

                float dC = coreBand  * arcEnv * 1.38;
                float dM = midBand   * arcEnv * 1.30;
                float dO = outerBand * arcEnv * 1.24;
                arcDens = dC + dM + dO;
                if (arcDens > 1e-4) {
                    arcTemp = (dC * 0.96 + dM * (0.54 + 0.28 * sharpFib) + dO * (0.14 + 0.18 * braidFib)) / arcDens;
                }
            }

            // ---- 2B. SINGLE Sleek Gracefully Curved Down-Left Tapered Silk Stream (NO Double V!) ----
            float plumeDens = 0.0;
            float plumeTemp = 0.0;
            vec2 relP = P2.xy - pJ;
            float sP = dot(relP, axisDown);
            float nP = dot(relP, axisRight);
            float sMax = 2.75 * dScale;
            if (sP > -0.45 * dScale && sP < sMax && nP > -0.95 * dScale && nP < 1.35 * dScale) {
                float sPos = max(sP, 0.0);
                float sNorm = clamp(sPos / max(sMax, 1e-4), 0.0, 1.0);
                // Smooth graceful single curve sweeping softly down-left, staying completely inside 9:20 frame!
                float nCurve = -0.055 * (sPos * sPos) * invScale;
                float nRel = nP - nCurve;

                // Lush concave right spillway fillet + sweeping shoulder pulling the lower arc smoothly into ONE stream
                float rightSide = smoothstep(-0.06 * dScale, 0.28 * dScale, nRel);
                float fillet = 0.62 * dScale * exp(-pow((sP - 0.12 * dScale) / max(0.46 * dScale, 0.18), 2.0)) * rightSide;
                float leftShoulder = 0.14 * dScale * exp(-pow((sP - 0.18 * dScale) / max(0.55 * dScale, 0.22), 2.0)) * (1.0 - rightSide);
                float halfW = mix(0.36, 0.065, smoothstep(0.0, 0.94, sNorm)) * dScale + fillet + leftShoulder;
                float uPlume = nRel / max(halfW, 1e-4);
                float absU = abs(uPlume);

                if (absU < 1.35) {
                    float spStart = smoothstep(-0.34 * dScale, 0.14 * dScale, sP);
                    float spEnd = 1.0 - smoothstep(0.52, 1.0, sNorm);
                    float spanEnv = spStart * spEnd;

                    vec4 pt1 = texture(uTex3, vec2(uPlume * 0.56 + 0.50, sP * 0.23 * invScale - flowPlume));
                    vec4 pt2 = texture(uTex3, vec2(uPlume * 0.90 + 0.19 + (pt1.b - 0.5) * 0.055, sP * 0.36 * invScale - flowPlume * 1.42));

                    float pSharp = pt1.r * 0.64 + pt2.r * 0.36;
                    float pBraid = pt1.g * 0.56 + pt2.g * 0.44;
                    float pWisp  = pt1.a * 0.55 + pt2.a * 0.45;
                    float pFib   = mix(pSharp * 0.80 + pBraid * 0.38, pWisp * 0.92 + pSharp * 0.42, smoothstep(0.48, 0.94, sNorm));

                    // Single asymmetric luminous spine with subtle soft curve & rich royal-violet outer silk veil
                    float edgeFade = 1.0 - smoothstep(0.42, 1.25, absU);
                    float innerCore = exp(-pow((uPlume - 0.16) / 0.32, 2.0)) * (1.0 - smoothstep(0.24, 0.78, sNorm)) * (0.46 + 0.82 * pSharp);
                    float midStream = exp(-pow(absU / 0.74, 2.0)) * pFib;
                    float outerVeil = exp(-pow((uPlume + 0.18) / 1.00, 2.0)) * (pBraid * 0.56 + pWisp * 0.68);

                    float dpC = innerCore * spanEnv * 1.30;
                    float dpM = midStream * spanEnv * 1.26;
                    float dpO = outerVeil * spanEnv * 1.12;
                    plumeDens = (dpC + dpM + dpO) * edgeFade;
                    if (plumeDens > 1e-4) {
                        plumeTemp = (dpC * 0.93 + dpM * (0.50 + 0.26 * pSharp) + dpO * (0.14 + 0.18 * pBraid)) / max(dpC + dpM + dpO, 1e-4);
                    }
                }
            }

            // Energy-conserving silky union of wrapping arc and single down-left plume
            float mDens = max(arcDens, plumeDens) + 0.24 * min(arcDens, plumeDens);
            if (mDens > 1e-4) {
                float mTemp = (arcDens * arcTemp + plumeDens * plumeTemp) / max(arcDens + plumeDens, 1e-4);
                float tempGain = mix(0.70, 1.72, pow(mTemp, 1.55));
                midCol = plasmaPalette(mTemp) * mDens * tempGain * 0.90;
                midAlpha = clamp(mDens * 0.80, 0.0, 0.94);
            }
        }

        // =====================================================================
        // LAYER 3 (Front Depth z = +0.52): Upper-Left Front-Crossing Luminous Silk Stream
        //           Passes physically in front of the sphere, anchored tightly to pJ on uGyro orbit!
        // =====================================================================
        vec3 frontCol = vec3(0.0);
        float frontAlpha = 0.0;
        // Anchor plane passes smoothly through (pJ.x, pJ.y, 0.52) with slight dome curvature tilt
        // so orbiting uGyro = (-1,0) -> (+1,0) sweeps the upper stream dramatically across the sphere
        // while keeping the lower junction seamlessly locked to the photon rim!
        float t3p = intersectPlane(ro, rd, vec3(pJ, 0.42), safeNorm(vec3(0.10, -0.34, 0.935)));
        if (t3p > 0.0 && t3p < tHorizon) {
            vec3 P3 = ro + rd * t3p;
            vec2 relC = P3.xy - pJ;
            float sC = dot(relC, axisDown);
            float nC = dot(relC, axisRight);

            // Rises steeply from pJ across front-left of dark circular dome up into top border
            if (sC > -2.35 && sC < 0.42 * dScale && nC > -0.58 * dScale && nC < 0.52 * dScale) {
                float sNeg = max(-sC, 0.0);
                float nCurveC = 0.052 * sNeg * sNeg;
                float nRelC = nC - nCurveC;
                float spanC = (1.0 - smoothstep(0.02, 0.40 * dScale, sC))
                            * smoothstep(-2.35, -1.80, sC);

                // Asymmetric razor-crisp silk band matching Image 1:
                // Blazing ice-cyan white spine on the right edge, crisp parallel blue & violet threads trailing left
                float uC = (nRelC + 0.042 * dScale) / max(0.24 * dScale, 0.08);
                if (uC > -1.35 && uC < 0.85) {
                    vec4 cf1 = texture(uTex3, vec2(uC * 0.84 + 0.55, sC * 0.30 - flowCross));
                    float cSharp = cf1.r;
                    float cBraid = cf1.g;
                    if (uQuality >= 1) {
                        vec4 cf2 = texture(uTex3, vec2(uC * 1.40 + 0.22 + (cf1.b - 0.5) * 0.05, sC * 0.46 - flowCross * 1.38));
                        cSharp = cf1.r * 0.62 + cf2.r * 0.38;
                        cBraid = cf1.g * 0.54 + cf2.g * 0.46;
                    }
                    float rightClip = 1.0 - smoothstep(0.04 * dScale, 0.13 * dScale, nRelC - 0.04 * dScale);
                    float leftFade = 1.0 - smoothstep(0.35, 1.25, max(-uC, 0.0));
                    float spine = exp(-pow((nRelC - 0.032 * dScale) / max(0.066 * dScale, 0.03), 2.0)) * (0.62 + 0.72 * cSharp);
                    float body  = exp(-pow((nRelC + 0.025 * dScale) / max(0.115 * dScale, 0.05), 2.0)) * (cSharp * 0.78 + cBraid * 0.38);
                    float trail = exp(-pow((nRelC + 0.105 * dScale) / max(0.165 * dScale, 0.065), 2.0)) * (cBraid * 0.66 + cf1.a * 0.58);

                    float dfC = spine * 1.45;
                    float dfM = body  * 1.20;
                    float dfO = trail * 1.04;
                    float fDens = (dfC + dfM + dfO) * spanC * rightClip * leftFade;
                    if (fDens > 1e-4) {
                        float fTemp = (dfC * 0.96 + dfM * (0.56 + 0.26 * cSharp) + dfO * 0.16) / max(dfC + dfM + dfO, 1e-4);
                        float fGain = mix(0.70, 1.78, pow(fTemp, 1.50));
                        frontCol = plasmaPalette(fTemp) * fDens * fGain * 0.96;
                        frontAlpha = clamp(fDens * 0.86, 0.0, 0.95);
                    }
                }
            }
        }

        // Front-to-back depth composite across Back (z=-0.34) -> Mid (z=+0.06) -> Front (z=+0.42..1.0+)
        plasmaAccum = backCol;
        plasmaOcc = backAlpha;
        plasmaAccum = plasmaAccum * (1.0 - midAlpha) + midCol;
        plasmaOcc = midAlpha + plasmaOcc * (1.0 - midAlpha);
        plasmaAccum = plasmaAccum * (1.0 - frontAlpha) + frontCol;
        plasmaOcc = frontAlpha + plasmaOcc * (1.0 - frontAlpha);

        // ---- 2C. Analytic Razor-Thin Blazing Photon-Ring Rim (0 texture fetches, strictly outside dome) ----
        float rimDist = max(rMin3D - 1.0, 0.0);
        vec2 cDir = pClosest.xy / max(length(pClosest.xy), 1e-4);
        float rimArc = smoothstep(0.45, -0.45, cDir.y) * 0.78 + smoothstep(0.40, -0.60, cDir.x) * 0.45;
        float rimUrCut = 1.0 - smoothstep(0.36, 0.84, dot(cDir, vec2(0.54, 0.84)));
        float rimCore = exp(-rimDist / 0.011) * (1.0 - hitHorizon) * rimArc * rimUrCut;
        float rimHalo = exp(-rimDist / 0.042) * (1.0 - hitHorizon) * rimArc * rimUrCut * 0.28;
        plasmaAccum += plasmaPalette(0.97) * (rimCore * 2.45) + plasmaPalette(0.68) * (rimHalo * 1.10);

        plasmaAccum *= sanctuaryMask;
        plasmaOcc *= sanctuaryMask;
    }

    // ---- 2D. Calibrated HDR Composite (Pure #000000 Dome Core + Crisp 3D Silk + AA Stars) ----
    float brightGain = pBrightness * lockedCalm * (1.0 + 0.20 * pulseAmt);
    vec3 finalSpace = spaceCol * (1.0 - clamp(plasmaOcc, 0.0, 0.94)) + plasmaAccum * brightGain;

    // Soft anti-aliased composite on character silhouette fringe
    vec3 color = mix(finalSpace, charFinal, charAlpha);
    color = clamp(max(color, vec3(0.0)), vec3(0.0), vec3(24.0));
    fragColor = vec4(color, 1.0);
}
