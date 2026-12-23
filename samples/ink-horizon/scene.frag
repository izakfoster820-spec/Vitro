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
uniform sampler2D uTex3; // ink_brush.webp   (512x512 linear RGBA seamless: R=bristles, G=droplets, B=grain, A=mist)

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

// Chroma-preserving 3-stop pigment ramp (prevents ACES Hill whiteout on VoidViolet / EclipseGold)
vec3 plasmaPalette(float temp) {
    float t = clamp(temp, 0.0, 1.0);
    vec3 deepOuter = pow(max(pOuterPlasmaColor, vec3(1e-4)), vec3(1.12));
    vec3 midTone = mix(pOuterPlasmaColor, pInnerPlasmaColor, 0.62);
    vec3 lo = mix(deepOuter, pOuterPlasmaColor, smoothstep(0.0, 0.58, t));
    vec3 hi = mix(pOuterPlasmaColor, midTone, smoothstep(0.52, 0.90, t));
    vec3 base = mix(lo, hi, smoothstep(0.48, 0.64, t));
    return mix(base, pInnerPlasmaColor, smoothstep(0.88, 1.0, t));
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
    // 4th fine deep-space stardust layer on Ultra (Snapdragon 8 Elite / Adreno 825)
    if (uQuality >= 2) {
        vec3 d3 = safeNorm(mat3( 0.48,  0.64, -0.60, -0.60,  0.64,  0.48,  0.64,  0.42,  0.64) * dir);
        stars += starLayer3D(d3, 168.0, 0.885, 0.0012, 129.7, tw * 0.65, minDim) * 0.52;
    }
    return stars * pBrightness * occ;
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

    // Unified isotropic 3D camera pan (1:1 symmetric X & Y sensitivity, consistent sign across all 3 planes)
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

        // FIX 1: Root-pivoted rigid-pendulum hair sway anchored at the crown.
        // Ultra-smooth C^2 hairW (0.0 on face, glasses, collar, shoulders) + bounded rotation
        // guarantees silky weighted outer-lock motion with ZERO rear-hair rippling or tearing.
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
            // Crisp monochrome manga ink whites (~1.12 linear, cleanly below 1.35 bloom threshold)
            float unlockLift = 1.0 - 0.10 * lockedAmt + 0.09 * pulseAmt;
            vec3 ambientTint = mix(vec3(1.0), mix(pOuterPlasmaColor, pInnerPlasmaColor, 0.55), 0.07);
            float charGain = clamp(1.16 * (0.55 + 0.45 * pBrightness) * unlockLift, 0.48, 1.48);
            charFinal = inkRgb * ambientTint * charGain;

            // Delicate upper-left rim light strictly along hair & wire-frame contour
            if (rimM > 0.004 && pRimGlow > 0.001) {
                vec3 rimCol = mix(pOuterPlasmaColor, pInnerPlasmaColor, 0.58);
                float rimGain = pRimGlow * (0.48 + 0.36 * pBrightness) * unlockLift * (0.86 + 0.28 * pulseAmt);
                charFinal += rimCol * rimM * rimGain * 0.68;
            }

            // Crisp specular glints across convex round glasses lenses
            charFinal += computeLensSpecular(charUv, lensM, scleraM, motionRate, pulseAmt);

            // GPU EARLY-OUT: Opaque body/sweater/face/hair skips all background space & black hole math
            if (charAlpha > 0.995) {
                fragColor = vec4(clamp(max(charFinal, vec3(0.0)), vec3(0.0), vec3(24.0)), 1.0);
                return;
            }
        }
    }

    // =========================================================================
    // STAGE 2: COHESIVE 3D STARFIELD & GRACEFUL WRAPPING SUMI-E BLACK HOLE
    // =========================================================================
    vec2 pScreen = (vUv - 0.5) * (res / minDim);
    float lockedCalm = 1.0 - 0.14 * lockedAmt;
    float zoom = clamp(9.2 / max(pCameraDistance, 4.0), 0.68, 1.38)
               * (1.0 + 0.05 * lockedAmt - 0.025 * pulseAmt);

    // Smooth aspect-aware anchor for giant top-cropped black hole (clear of girl in bottom-right)
    vec2 bhAnchor = mix(vec2(0.16, 1.02), vec2(-0.14, 0.61), landMix);
    float rCore = mix(0.445, 0.405, landMix) * zoom;

    // Coherent mid-depth 3D parallax (same sign as 3D starfield camera, 0.48x depth ratio)
    vec2 bhCenter = bhAnchor - camPan * 0.48;

    // True circular relativistic event horizon shadow
    vec2 dRaw = pScreen - bhCenter;
    float rSphere = length(dRaw);

    // Subtle 3D perspective foreshortening of the accretion sheet around the spherical shadow
    vec2 tiltVec = camPan * 0.24;
    float perspDenom = max(1.0 + dot(dRaw, tiltVec) * 0.55, 0.72);
    vec2 dDisk = (dRaw + tiltVec * dot(dRaw, tiltVec) * 0.18) / perspDenom;
    float r = length(dDisk);
    vec2 dir2 = dDisk / max(r, 1e-4);
    float cosA = dir2.x;
    float sinA = dir2.y;

    // ---- 2A. Deep 360-Degree Sub-Pixel Anti-Aliased 3D Starfield ----
    float starYaw = camPan.x - 0.20 * lockedAmt;
    float starPitch = clamp(-camPan.y + 0.10 * lockedAmt, -0.85, 0.85);
    float cy = cos(starYaw), sy = sin(starYaw);
    float cp = cos(starPitch), sp = sin(starPitch);
    vec3 rayLocal = safeNorm(vec3(pScreen.x, pScreen.y, 1.05));
    vec3 rayP = vec3(rayLocal.x, rayLocal.y * cp - rayLocal.z * sp, rayLocal.y * sp + rayLocal.z * cp);
    vec3 starDir = safeNorm(vec3(rayP.x * cy + rayP.z * sy, rayP.y, -rayP.x * sy + rayP.z * cy));

    float starOcc = smoothstep(rCore * 0.99, rCore * 1.18, rSphere);
    vec3 spaceCol = vec3(0.0004, 0.0005, 0.0008) * pBrightness
                  + sampleRichStars(starDir, starOcc, motionRate, minDim);

    // ---- 2B. Seam-Free 360-Degree Wrapping Sumi-e Accretion Ring (FIX 2 & FIX 3) ----
    // Exact integer angular winding (2.0, 4.0, 7.0) on wrap:repeat uTex3 -> 0.0000 seam at 10 o'clock!
    float uTurn = atan(dir2.y, dir2.x) * INV_TAU + 0.5;
    float spiral = log(max(r / max(rCore, 1e-4), 1.0)) * 0.36;
    float flow = mod(uTime * 0.026 * motionRate, 1.0);

    // Asymmetric Doppler-beamed thickness: crisp calligraphic bands upper-left,
    // sweeping luminous crest along lower-right into sculpted lower-left crescent (~7 o'clock)
    float lowerArc = smoothstep(0.28, -0.58, sinA);
    float rightSweep = smoothstep(-0.55, 0.45, cosA) * lowerArc;
    float crescentFocus = exp(-pow(dot(dir2, normalize(vec2(-0.58, -0.81))) - 1.0, 2.0) * 5.2);
    float ringWidth = rCore * (0.34 + 0.22 * rightSweep + 0.16 * crescentFocus);
    float uRad = (r - rCore) / max(ringWidth, 1e-4);

    float ringIntensity = 0.0;
    float ringTemp = 0.0;
    float ringAlpha = 0.0;

    if (uRad > -0.02 && uRad < 1.38) {
        float uNorm = clamp(uRad, 0.0, 1.0);

        // Exact integer winding multipliers on uTurn eliminate polar seam completely
        vec2 uv1 = vec2(uTurn * 2.0 - spiral * 0.70 - flow,        uNorm * 0.38 + 0.07);
        vec2 uv2 = vec2(uTurn * 4.0 - spiral * 1.25 - flow * 1.60, uNorm * 0.68 + 0.43);
        float b1 = texture(uTex3, uv1).r;
        float b2 = texture(uTex3, uv2).r;
        float grain = texture(uTex3, vec2(uTurn * 4.0 - flow * 0.70, uNorm * 1.15 + 0.21)).b;

        float strokes = b1 * 0.62 + b2 * 0.38;
        if (uQuality >= 2) {
            float b3 = texture(uTex3, vec2(uTurn * 7.0 - spiral * 1.85 - flow * 2.15, uNorm * 0.92 + 0.73)).r;
            strokes = strokes * 0.78 + b3 * 0.22;
        }

        float innerEdge = smoothstep(-0.012, 0.032, uRad);
        float outerFade = pow(max(1.0 - smoothstep(0.16, 1.02, uRad), 0.0), 1.30);
        float dryBrush = smoothstep(0.16, 0.76, strokes + (1.0 - uNorm) * 0.26 * (0.5 + 0.5 * lowerArc));
        float outerRag = smoothstep(0.18, 0.70, strokes + (1.0 - uNorm) * 0.38);
        float env = innerEdge * outerFade * outerRag;

        // Crisp inner gravitational lensing lip hugging the event horizon
        float lipCore = exp(-max(uRad, 0.0) * 5.8) * (0.38 + 0.72 * lowerArc + 0.55 * crescentFocus);
        float sweepGain = 0.78 + 0.58 * rightSweep + 0.62 * crescentFocus;

        ringIntensity = (env * dryBrush * (0.76 + 0.24 * grain) + innerEdge * lipCore * (0.68 + 0.32 * b1))
                      * sweepGain;
        ringTemp = clamp(
            0.22 + 0.42 * dryBrush * lowerArc + 0.36 * lipCore + 0.28 * crescentFocus * (1.0 - uNorm),
            0.0,
            1.0
        );
        ringAlpha = clamp(env * 0.92 + innerEdge * lipCore * 0.65, 0.0, 1.0);

        // Soft feathered ink-mist wisps streaming off outer underside of the ring
        if (uRad > 0.56 && uRad < 1.38) {
            float wispEnv = smoothstep(0.56, 0.84, uRad) * (1.0 - smoothstep(0.92, 1.38, uRad))
                          * (0.35 + 0.65 * lowerArc);
            float wispTex = texture(uTex3, vec2(uTurn * 3.0 - spiral * 0.80 - flow * 1.20, uRad * 0.95)).a;
            float wispVal = smoothstep(0.28, 0.82, wispTex) * wispEnv * 0.42;
            ringIntensity += wispVal;
            ringAlpha = max(ringAlpha, wispVal * 0.65);
        }
    }

    // ---- 2C. Graceful Tangential Sumi-e Ink-Wash Tail (FIX 3: Wraps & Peels, NEVER Bisects Core!) ----
    // Originates tangentially along the outer left accretion limb (~8:30-9:00 o'clock),
    // peeling seamlessly off the circular dry-brush flow and curving gently down-left into fine mist.
    vec2 pStart = vec2(-1.06, -0.24) * rCore;
    vec2 tDir = normalize(vec2(-0.36, -0.933));
    vec2 nDir = vec2(-tDir.y, tDir.x);
    vec2 relTail = dDisk - pStart;
    float sTail = dot(relTail, tDir) / max(rCore, 1e-4);
    float nTail = dot(relTail, nDir) / max(rCore, 1e-4);

    // Smooth outward gravitational curve: hugs ring tangent at sTail <= 0, sweeps gently left & down
    float curveY = -0.15 * max(sTail + 0.25, 0.0) * max(sTail + 0.25, 0.0);
    float dAcross = nTail - curveY;

    float outsideCore = smoothstep(rCore * 0.992, rCore * 1.055, rSphere);
    float tailStart = smoothstep(-0.42, 0.12, sTail);
    float tailEnd = 1.0 - smoothstep(0.72, 1.38, sTail);
    float tailLenMask = tailStart * tailEnd * outsideCore;
    float tailHalfW = mix(0.24, 0.048, smoothstep(-0.25, 1.30, sTail));

    float tailIntensity = 0.0;
    float tailTemp = 0.0;
    float tailAlpha = 0.0;

    if (tailLenMask > 0.004 && abs(dAcross) < tailHalfW * 2.5) {
        float uAcross = dAcross / max(tailHalfW, 1e-4);
        float absU = abs(uAcross);
        float flowTail = mod(uTime * 0.088 * motionRate, 1.0);

        // Long silky calligraphic brush filaments + soft ink mist + sparse deliberate droplets
        vec2 tUv1 = vec2(sTail * 0.42 - flowTail,        dAcross * 1.65 + 0.14);
        vec2 tUv2 = vec2(sTail * 0.78 - flowTail * 1.40, dAcross * 2.70 + 0.57);
        float tBristle = texture(uTex3, tUv1).r;
        float tMist    = texture(uTex3, tUv2).a;
        float tGrain   = texture(uTex3, vec2(sTail * 1.05 - flowTail * 0.75, dAcross * 2.1)).b;
        float tDrop    = texture(uTex3, vec2(sTail * 0.68 - flowTail * 1.15, dAcross * 2.1 + 0.31)).g;

        float spine = exp(-absU * absU * 2.1) * exp(-max(sTail, 0.0) * 0.90);
        float strokeField = tBristle * 0.56 + tMist * 0.36 + tGrain * 0.16;
        float edgeThresh = mix(0.22, 0.88, smoothstep(0.08, 1.50, absU));
        float body = smoothstep(edgeThresh, edgeThresh + 0.24, strokeField + spine * 0.48) * tailLenMask;

        // Refined, sparse micro-droplets along outer stream edge (NOT dense TV static)
        float dropBand = smoothstep(0.50, 1.08, absU) * (1.0 - smoothstep(1.28, 2.25, absU));
        float flecks = smoothstep(0.76, 0.93, tDrop) * dropBand * tailLenMask * 0.34;

        tailIntensity = body * (0.44 + 0.74 * tBristle) + spine * body * 0.72 + flecks;
        tailTemp = clamp(0.16 + 0.50 * spine + 0.22 * tBristle * (1.0 - smoothstep(0.0, 1.05, sTail)), 0.0, 0.92);
        tailAlpha = clamp(body * 0.85 + flecks * 0.65, 0.0, 1.0);
    }

    // ---- 2D. Sculpted Lower-Left Periastron Crescent Highlight (Strictly Outside Black Core) ----
    vec2 crescentPos = vec2(-0.62, -0.84) * rCore;
    vec2 cOff = (dDisk - crescentPos) / max(rCore, 1e-4);
    vec2 cWarp = vec2(cOff.x * 0.95 + cOff.y * 0.45, cOff.y * 1.55 - cOff.x * 0.45);
    float cDist2 = dot(cWarp, cWarp);
    float cTex = texture(uTex3, vec2(uTurn * 2.0 - flow, clamp(uRad, 0.0, 1.0) * 0.5)).r;
    float crescentGlow = exp(-cDist2 * 10.5) * outsideCore * (0.72 + 0.28 * cTex) * (1.0 + 0.28 * pulseAmt);

    // ---- 2E. Pure-Black Event Horizon Core + Razor Inner Rim + Ultra Photon Halo ----
    float insideCore = 1.0 - smoothstep(rCore * 0.988, rCore * 1.010, rSphere);
    float horizonRim = exp(-abs(rSphere - rCore) / max(rCore * 0.018, 1e-4))
                     * smoothstep(0.42, -0.45, sinA) * 0.92;
    float photonHalo = 0.0;
    if (uQuality >= 2) {
        photonHalo = exp(-pow((rSphere - rCore * 1.018) / max(rCore * 0.010, 1e-4), 2.0))
                   * (0.28 + 0.42 * lowerArc);
    }

    // ---- 2F. Calibrated Chroma-Preserving HDR Composite ----
    float brightGain = pBrightness * lockedCalm * (1.0 + 0.20 * pulseAmt);
    vec3 ringCol = plasmaPalette(ringTemp) * (ringIntensity * 1.08 + horizonRim * 0.95 + photonHalo * 0.65) * brightGain;
    vec3 tailCol = plasmaPalette(tailTemp) * (tailIntensity * 1.05) * brightGain;
    vec3 cresCol = plasmaPalette(clamp(0.76 + 0.24 * crescentGlow, 0.0, 1.0)) * (crescentGlow * 1.65) * brightGain;

    float totalOcc = clamp(max(ringAlpha, tailAlpha) * 0.90, 0.0, 0.92);
    spaceCol = spaceCol * (1.0 - totalOcc) + ringCol + tailCol + cresCol;

    // Enforce absolute deep obsidian pitch-black (#000000) inside the spherical event horizon
    spaceCol *= (1.0 - insideCore);

    // Soft anti-aliased composite on character silhouette fringe
    vec3 color = mix(spaceCol, charFinal, charAlpha);
    color = clamp(max(color, vec3(0.0)), vec3(0.0), vec3(24.0));
    fragColor = vec4(color, 1.0);
}
