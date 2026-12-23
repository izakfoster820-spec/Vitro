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
uniform sampler2D uTex3; // ink_brush.webp   (512x512 linear RGBA seamless: R=dry-brush, G=splatter, B=grain, A=wisps)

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

const float PI  = 3.14159265;
const float TAU = 6.28318531;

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
    if (preset == 1) return 0.36;
    if (preset == 2) return 0.82;
    return 1.50;
}

// Crisp subtle specular glints across convex round glasses lenses (zero murky fog over eyes)
vec3 computeLensSpecular(vec2 charUv, float lensM, float scleraM, float motionRate, float pulseAmt) {
    if (lensM <= 0.004 || pRimGlow <= 0.001) {
        return vec3(0.0);
    }
    vec2 cL = vec2(0.366, 0.476);
    vec2 cR = vec2(0.592, 0.517);
    vec2 dL = charUv - cL;
    vec2 dR = charUv - cR;
    vec2 d = (dot(dL, dL) < dot(dR, dR)) ? dL : dR;
    vec2 n = d / 0.092;
    float r2 = clamp(dot(n, n), 0.0, 1.0);

    // Convex glass refraction + live gyro parallax
    vec2 reflUv = n * (0.84 + 0.30 * r2) + vec2(-uGyro.x * 0.58, uGyro.y * 0.50);

    // Thin razor-crisp diagonal specular highlight sweeping across top-left glass curve
    float diag = reflUv.x * 0.72 + reflUv.y * 0.69 + 0.18 + 0.14 * r2;
    float specLine = exp(-pow(diag * 7.8, 2.0)) * 0.42;
    float specSecondary = exp(-pow((diag - 0.34) * 10.5, 2.0)) * 0.18;

    // Crisp pinpoint specular star glints gliding across glass with uGyro
    vec2 starCoord = reflUv * 5.6 + vec2(uTime * 0.022 * motionRate, -uTime * 0.014 * motionRate);
    vec2 scCell = floor(starCoord);
    vec2 scF = fract(starCoord) - 0.5;
    float rnd = hash21(scCell + vec2(17.3, 41.9));
    float glint = 0.0;
    if (rnd > 0.72) {
        vec2 off = vec2(hash21(scCell + 3.7), hash21(scCell + 9.1)) - 0.5;
        vec2 sd = scF - off * 0.52;
        glint = exp(-dot(sd, sd) * 95.0) * smoothstep(0.72, 0.98, rnd);
    }

    // Subtle crisp edge Fresnel sheen only near the outer rim of the glass
    float edgeSheen = smoothstep(0.62, 0.98, r2) * 0.24;

    // Keep eyes & pupils razor-clear (attenuate reflection right over sclera/iris cavity)
    float eyeClear = 1.0 - 0.62 * scleraM;
    vec3 specCol = mix(pOuterPlasmaColor, pInnerPlasmaColor, 0.75);
    vec3 refl = specCol * (specLine + specSecondary + edgeSheen) + pStarColor * glint * 1.15;
    return refl * lensM * eyeClear * pRimGlow * (0.48 + 0.32 * pBrightness) * (0.72 + 0.28 * pulseAmt);
}

// Crisp, abundant 3D spherical starfield layer (no heavy loops, Mali-G57 MC2 friendly)
vec3 starLayer3D(vec3 dir, float scale, float threshold, float sharpness, float seed, float twinklePhase) {
    vec3 p = dir * scale;
    vec3 cell = floor(p);
    vec3 f = fract(p) - 0.5;
    vec3 rnd = hash33(cell + seed);
    if (rnd.x < threshold) {
        return vec3(0.0);
    }
    vec3 d = f - (rnd - 0.5) * 0.68;
    float r2 = dot(d, d);
    float core = exp(-r2 * sharpness);
    float mag = pow(max((rnd.x - threshold) / max(1.0 - threshold, 1e-4), 0.0), 1.85);
    float twinkle = 0.85 + 0.15 * sin(twinklePhase + rnd.z * TAU);
    // Subtle spectral temperature variety anchored around user pStarColor
    vec3 tintShift = mix(vec3(0.88, 0.93, 1.04), vec3(1.04, 0.98, 0.90), rnd.y);
    return pStarColor * tintShift * mix(0.45, 2.85, mag) * core * twinkle;
}

vec3 sampleRichStars(vec3 dir, float occ, float motionRate) {
    if (occ <= 0.005) {
        return vec3(0.0);
    }
    float tw = mod(uTime * (0.85 + 0.65 * motionRate), TAU);
    vec3 d1 = safeNorm(mat3( 0.36, -0.80,  0.48,  0.80,  0.00, -0.60,  0.48,  0.60,  0.64) * dir);
    vec3 stars = starLayer3D(dir, 34.0, 0.855, 225.0, 11.3, tw) * 1.25
               + starLayer3D(d1,  64.0, 0.840, 295.0, 37.7, tw * 1.3) * 1.05;
    if (uQuality >= 1) {
        vec3 d2 = safeNorm(mat3(-0.60,  0.48,  0.64,  0.80,  0.36,  0.48,  0.00,  0.80, -0.60) * dir);
        stars += starLayer3D(d2, 112.0, 0.862, 345.0, 73.1, tw * 0.8) * 0.72;
    }
    return stars * pBrightness * occ;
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
    // Grounded cleanly at the bottom-right edge (y = 0.0 flush, NEVER floating!).
    // Portrait (9:20) keeps her snugly in the bottom-right dark quadrant clear of
    // the steep down-left ink slash; Landscape (16:10) grounds her in bottom-right
    // cleanly below the upper ink ring.
    float baseCharH = (aspect < 1.0) ? clamp(0.84 * aspect, 0.35, 0.46) : 0.62;
    float charScale = 1.0 - 0.030 * lockedAmt + 0.014 * pulseAmt;
    float charH = baseCharH * charScale;
    float charW = charH / aspect;

    // Very subtle calm breathing anchored at bottom edge (never exposes a bottom gap)
    float breath = sin(uTime * 1.10) * 0.0018;
    float rightEdge = (aspect < 1.0) ? 1.11 : 1.05;
    vec2 charOrigin = vec2(rightEdge - charW + 0.010 * lockedAmt, -0.012 + breath);
    vec2 localUv = (vUv - charOrigin) / vec2(charW, charH);
    // TextureLoader uploads Bitmap rows top-to-bottom -> flip Y so charUv.y = 0 top, 1 bottom
    vec2 charUv = vec2(localUv.x, 1.0 - localUv.y);

    float charAlpha = 0.0;
    vec3 charFinal = vec3(0.0);

    if (charUv.x > 0.001 && charUv.x < 0.999 && charUv.y > 0.001 && charUv.y < 0.999) {
        vec4 masks = texture(uTex2, charUv);
        float hairW   = masks.r;
        float blinkM  = smoothstep(0.05, 0.42, masks.g);
        float scleraM = smoothstep(0.58, 0.92, masks.g);
        float lensM   = masks.b;
        float rimM    = masks.a;

        float physAmt = clamp(pPhysicsStrength, 0.0, 2.0);

        // Natural, clearly visible, root-pivoted weighted hair physics driven by BOTH
        // reactive spring inertia (uPhysics) AND subtle gravity-tilt lean (uGyro).
        // Padded masks.r halo ensures displaced hair tips never clip while face/glasses/shoulders
        // stay 100% locked (hairW == 0.0).
        vec2 sampleUv = charUv;
        if (hairW > 0.002 && physAmt > 0.001) {
            float lenY = max(charUv.y - 0.17, 0.0);
            float pendCurve = clamp(lenY * 1.48 + 0.18, 0.0, 1.0);
            float horzShift = (-uPhysics.x * 0.048 - uGyro.x * 0.015 + sin(uTime * 1.05) * 0.0016)
                            * physAmt * pendCurve;
            float arcLift = -min(horzShift * horzShift * 2.2, 0.008);
            float vertShift = (uPhysics.y * 0.013 + uGyro.y * 0.004) * physAmt * pendCurve + arcLift;
            vec2 hairDisp = clamp(vec2(horzShift, vertShift) * hairW, vec2(-0.044, -0.020), vec2(0.044, 0.020));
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

        vec4 openTex = texture(uTex0, sampleUv);
        vec3 inkRgb = openTex.rgb;
        charAlpha = openTex.a;

        // TRUE LIVE2D-STYLE PUPIL-ONLY GAZE TRACKING:
        // Strictly clipped inside scleraM (0.0 on ALL eyelashes, eyelids, eye corners,
        // glasses frames, and cheek skin). On the trailing side where shiftedUv steps out
        // of the sclera opening, fills cleanly with bright sclera tone (ZERO lash smearing!).
        if (scleraM > 0.005 && physAmt > 0.001 && lidClosed < 0.98) {
            vec2 gazeOffset = clamp(
                vec2(uGyro.x * 0.0054, -uGyro.y * 0.0036) * physAmt * (1.0 - lidClosed),
                vec2(-0.0068, -0.0046),
                vec2(0.0068, 0.0046)
            );
            vec2 shiftedUv = clamp(charUv - gazeOffset, vec2(0.001), vec2(0.999));
            float shiftedSclera = smoothstep(0.58, 0.92, texture(uTex2, shiftedUv).g);
            vec3 shiftedRgb = texture(uTex0, shiftedUv).rgb;
            vec3 scleraFill = vec3(0.84);
            vec3 movedEye = mix(scleraFill, shiftedRgb, shiftedSclera);
            inkRgb = mix(inkRgb, movedEye, scleraM);
        }

        // Vertical eyelid-sweep blend strictly localized by blinkM (zero flicker outside eyes)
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
            // Crisp high-contrast monochrome manga ink clarity at Exposure = 1.00,
            // decoupled from black hole HDR bloom (whites land ~1.35 linear, below 1.75 bloom threshold).
            float unlockLift = 1.0 - 0.10 * lockedAmt + 0.10 * pulseAmt;
            vec3 ambientTint = mix(vec3(1.0), mix(pOuterPlasmaColor, pInnerPlasmaColor, 0.60), 0.07);
            float charGain = clamp(1.38 * (0.55 + 0.45 * pBrightness) * unlockLift, 0.55, 1.72);
            charFinal = inkRgb * ambientTint * charGain;

            // Thin crisp silhouette rim light strictly on upper-left hair/glasses edge (zero face wash)
            if (rimM > 0.004 && pRimGlow > 0.001) {
                vec3 rimCol = mix(pOuterPlasmaColor, pInnerPlasmaColor, 0.68);
                float rimGain = pRimGlow * (0.50 + 0.38 * pBrightness) * unlockLift * (0.85 + 0.30 * pulseAmt);
                charFinal += rimCol * rimM * rimGain * 0.70;
            }

            // Crisp subtle specular glints across round glasses lenses (zero fogging over eyes)
            charFinal += computeLensSpecular(charUv, lensM, scleraM, motionRate, pulseAmt);

            // GPU EARLY-OUT: Opaque body/sweater/face/hair skips background ink horizon & starfield
            if (charAlpha > 0.995) {
                fragColor = vec4(clamp(max(charFinal, vec3(0.0)), vec3(0.0), vec3(24.0)), 1.0);
                return;
            }
        }
    }

    // =========================================================================
    // STAGE 2: MANGA INK BLACK HOLE (MATCHING blackhole_ref.jpg) & 3D STARFIELD
    // =========================================================================
    // Aspect-unified square-pixel coordinate space so the giant black hole is
    // ALWAYS a true geometric circle on both 9:20 portrait and 16:10 landscape.
    vec2 span = (aspect < 1.0) ? vec2(1.0, 1.0 / aspect) : vec2(aspect, 1.0);
    vec2 coord = vUv * span;

    float lockedCalm = 1.0 - 0.15 * lockedAmt;
    float scrollOff = uScroll - 0.5;
    float zoom = clamp(9.2 / max(pCameraDistance, 4.0), 0.68, 1.38)
               * (1.0 + 0.06 * lockedAmt - 0.03 * pulseAmt);

    // 3D depth parallax offsets driven by uGyro & uScroll
    vec2 parallax = vec2(uGyro.x * 0.055 + scrollOff * 0.08, -uGyro.y * 0.042);

    // Giant black event horizon core anchored HIGH at top-center/top-right so
    // the top ~38-45% of the circle is cropped off the top edge (matching blackhole_ref.jpg!)
    // while keeping the bottom-right quadrant deep pure black behind the girl.
    vec2 coreCenter;
    float rCore;
    if (aspect < 1.0) {
        coreCenter = vec2(0.73, span.y - 0.10) + parallax * 0.50;
        rCore = 0.455 * zoom;
    } else {
        coreCenter = vec2(span.x * 0.48, 1.16) + parallax * 0.50;
        rCore = 0.415 * zoom;
    }

    vec2 dCore = coord - coreCenter;
    float r = length(dCore);
    float ang = atan(dCore.y, dCore.x); // -PI (left), -PI/2 (bottom), 0 (right)

    float cosA = dCore.x / max(r, 1e-4);
    float sinA = dCore.y / max(r, 1e-4);

    // ---- 2A. Rich 360-Degree 3D Starfield (occluded cleanly inside black core) ----
    float starYaw = uGyro.x * 0.52 + scrollOff * 0.62 - 0.25 * lockedAmt;
    float starPitch = clamp(uGyro.y * 0.38 + 0.12 * lockedAmt, -0.85, 0.85);
    float cy = cos(starYaw), sy = sin(starYaw);
    float cp = cos(starPitch), sp = sin(starPitch);
    vec2 pCentered = (vUv - 0.5) * span;
    vec3 rayLocal = safeNorm(vec3(pCentered.x, pCentered.y, 0.92));
    vec3 rayP = vec3(rayLocal.x, rayLocal.y * cp - rayLocal.z * sp, rayLocal.y * sp + rayLocal.z * cp);
    vec3 starDir = safeNorm(vec3(rayP.x * cy + rayP.z * sy, rayP.y, -rayP.x * sy + rayP.z * cy));

    float starOcc = smoothstep(rCore * 0.995, rCore * 1.045, r);
    vec3 spaceCol = vec3(0.0005, 0.0006, 0.0009) * pBrightness
                  + sampleRichStars(starDir, starOcc, motionRate);

    // ---- 2B. Bold Sweeping Dry-Brush Ink Accretion Ring (uTex3.r + uTex3.a) ----
    // Asymmetric width matching blackhole_ref.jpg: crisp banded ink arc on upper-left,
    // sweeping bold luminous silver-white dry-brush torrent along the bottom & right!
    float lowerRightSweep = smoothstep(-0.62, 0.50, cosA) * smoothstep(0.20, -0.45, sinA);
    float upperLeftArc = smoothstep(-0.20, -0.82, cosA);
    float ringWidth = rCore * mix(0.35, 0.58, lowerRightSweep);

    float flowRing = uTime * 0.030 * motionRate;
    float uRad = (r - rCore) / max(ringWidth, 1e-4);

    float ringIntensity = 0.0;
    float ringHot = 0.0;
    float ringMaskAlpha = 0.0;

    if (uRad > -0.02 && uRad < 1.32) {
        float uNorm = clamp(uRad, 0.0, 1.0);
        // Broader, painterly sumi-e brush bristle sampling (avoids thin vinyl-groove artifacts!)
        vec2 brushUv1 = vec2(ang * 0.32 - flowRing, uNorm * 0.34 + 0.08);
        vec2 brushUv2 = vec2(ang * 0.68 - flowRing * 1.7 + uNorm * 0.16, uNorm * 0.62 + 0.41);
        float bristle1 = texture(uTex3, brushUv1).r;
        float bristle2 = texture(uTex3, brushUv2).r;
        float grainR   = texture(uTex3, vec2(ang * 1.15 - flowRing * 0.8, uNorm * 1.35)).b;

        // Bold high-contrast dry-brush ink strokes: solid luminous white sweeps on lower-right,
        // crisp black-and-white sumi-e bristle bands on upper-left arc (just like blackhole_ref.jpg!)
        float rawStrokes = clamp(bristle1 * 0.62 + bristle2 * 0.52, 0.0, 1.0);
        float dryBrushLeft = smoothstep(0.22, 0.74, rawStrokes);
        float dryBrushRight = mix(smoothstep(0.10, 0.68, rawStrokes), 0.92, (1.0 - uNorm) * 0.58);
        float dryBrush = mix(dryBrushLeft, dryBrushRight, lowerRightSweep);

        // Radial envelope with jagged dry-brush outer tips
        float innerEdge = smoothstep(-0.012, 0.028, uRad);
        float outerFade = pow(max(1.0 - smoothstep(0.18, 1.02, uRad), 0.0), 1.25);
        float outerRag  = smoothstep(0.14, 0.68, rawStrokes + (1.0 - uNorm) * 0.42);
        float ringEnv   = innerEdge * outerFade * outerRag;

        // Luminous sweeping inner band pouring out from the lower-left flare into the right arc
        float rightPour = smoothstep(-0.65, 0.35, cosA) * smoothstep(0.15, -0.55, sinA);
        float lipCore = exp(-max(uRad, 0.0) * 4.8) * (0.45 + 1.05 * rightPour);
        float sweepGain = mix(0.95, 1.85, lowerRightSweep) + 0.25 * upperLeftArc;

        ringIntensity = (ringEnv * dryBrush * (0.95 + 0.25 * grainR) + innerEdge * lipCore * (0.65 + 0.35 * bristle1))
                      * sweepGain;
        ringHot = clamp(lipCore * 0.72 + ringEnv * dryBrush * lowerRightSweep * 0.68, 0.0, 1.0);
        ringMaskAlpha = clamp(ringEnv * 0.96 + innerEdge * lipCore * 0.70, 0.0, 1.0);

        // Delicate scattered ink wind streaks fanning off the underside of the right curve
        if (lowerRightSweep > 0.20 && uRad > 0.60 && uRad < 1.32) {
            float wispEnv = smoothstep(0.60, 0.85, uRad) * (1.0 - smoothstep(0.92, 1.32, uRad)) * lowerRightSweep;
            float wispTex = texture(uTex3, vec2(ang * 0.70 - flowRing * 1.3, uRad * 1.25)).a;
            float wispVal = smoothstep(0.38, 0.85, wispTex) * wispEnv * 0.62;
            ringIntensity += wispVal;
            ringMaskAlpha = max(ringMaskAlpha, wispVal * 0.7);
        }
    }

    // ---- 2C. Absolute Pure-Black Event Horizon Core + Razor Inner Ink Rim ----
    float insideCore = 1.0 - smoothstep(rCore * 0.985, rCore * 1.012, r);
    float horizonRim = exp(-abs(r - rCore) / max(rCore * 0.022, 1e-4))
                     * smoothstep(0.45, -0.50, sinA) * 1.15;

    // Composite curved ink ring over stars
    vec3 ringCol = mix(pOuterPlasmaColor, pInnerPlasmaColor, smoothstep(0.08, 0.78, ringHot))
                 * (ringIntensity * 1.32 + horizonRim) * pBrightness * lockedCalm;
    spaceCol = spaceCol * (1.0 - ringMaskAlpha * 0.92) + ringCol;
    // Enforce absolute deep pitch black inside the giant event horizon circle
    spaceCol *= (1.0 - insideCore);

    // ---- 2D. Sleek Steep Jagged Ink-Splatter Slash River & Sculpted Lower-Left Flare ----
    // Stronger foreground parallax so the slash floats in 3D in front of the giant core!
    vec2 slashCoord = coord - parallax * 1.15;
    vec2 flarePt = coreCenter + vec2(-0.58, -0.77) * rCore;
    // Steep down-left direction matching blackhole_ref.jpg (~19 deg left of vertical)
    vec2 slashDir = normalize(vec2(-0.32, -0.947));
    vec2 slashPerp = vec2(-slashDir.y, slashDir.x);

    vec2 relSlash = slashCoord - flarePt;
    float sAlong = dot(relSlash, slashDir);
    // Subtle graceful sweep curve along the torrent spine
    float spineCurve = 0.024 * rCore * sin(sAlong * 1.8 / max(rCore, 1e-4));
    float tAcross = dot(relSlash, slashPerp) - spineCurve;

    float flowSlash = uTime * 0.16 * motionRate;

    float upperSide = smoothstep(0.18 * rCore, -0.22 * rCore, sAlong);
    float sPos = max(sAlong, 0.0) / max(rCore, 1e-4);
    float sNeg = max(-sAlong, 0.0) / max(rCore, 1e-4);

    // Sleek, authentic proportions from blackhole_ref.jpg:
    //   Upper cut (crossing in front of pure black circle): razor-narrow jagged fissure!
    //   Down-left river: tapers cleanly from wide blazing mouth to sharp needle tail near bottom-left!
    float widthDown = rCore * mix(0.20, 0.038, smoothstep(0.0, 2.75, sPos));
    float widthUp   = rCore * mix(0.085, 0.032, smoothstep(0.0, 1.45, sNeg));
    float halfW     = mix(widthDown, widthUp, upperSide);

    float lengthFade = mix(
        1.0 - smoothstep(2.55, 3.45, sPos),
        1.0 - smoothstep(1.15, 1.95, sNeg),
        upperSide
    );

    float slashMask = 0.0;
    float slashInk = 0.0;
    float slashCoreWhite = 0.0;

    if (lengthFade > 0.005 && abs(tAcross) < halfW * 2.6) {
        float uAcross = tAcross / max(halfW, 1e-4);
        float absU = abs(uAcross);

        // Anisotropically STRETCHED splatter sampling along sAlong (3.2x!) so the river
        // reads as high-speed rushing manga ink streaks + torn droplets, NOT blobby noise!
        vec2 spUv1 = vec2(tAcross * 2.15 / max(rCore, 1e-4), sAlong * 0.42 / max(rCore, 1e-4) - flowSlash);
        vec2 spUv2 = vec2(tAcross * 3.85 / max(rCore, 1e-4) + 0.37, sAlong * 0.95 / max(rCore, 1e-4) - flowSlash * 1.6);
        float splat1 = texture(uTex3, spUv1).g;
        float splat2 = texture(uTex3, spUv2).g;
        float grainS = texture(uTex3, vec2(tAcross * 4.2 / max(rCore, 1e-4), sAlong * 1.8 / max(rCore, 1e-4) - flowSlash * 1.2)).b;
        float streakS = texture(uTex3, vec2(sAlong * 0.45 / max(rCore, 1e-4) - flowSlash * 0.9, tAcross * 2.6 / max(rCore, 1e-4))).r;

        // Sharp torn ink edges + rushing filament core
        float jagField = splat1 * 0.52 + splat2 * 0.38 + streakS * 0.42;
        float coreSpine = exp(-absU * absU * 2.4) * (1.0 - upperSide * 0.62) * exp(-sPos * 0.55);
        float edgeThreshold = mix(0.18, 0.94, smoothstep(0.12, 1.55, absU));
        float tornBody = smoothstep(edgeThreshold, edgeThreshold + 0.16, jagField + coreSpine * 0.55) * lengthFade;

        // Crisp detached splatter droplets & ink sparks flung along the stream edges
        float fleckBand = smoothstep(0.45, 1.05, absU) * (1.0 - smoothstep(1.30, 2.35, absU));
        float outerFlecks = smoothstep(0.68, 0.86, splat2 * 0.65 + grainS * 0.62) * fleckBand * lengthFade;

        // High-contrast ink grit: crisp black ink tears inside white streaks
        float inkGrit = smoothstep(0.16, 0.72, splat1 * 0.58 + streakS * 0.48 + grainS * 0.25);
        float upperRiftBias = mix(1.0, 0.72 + 0.45 * smoothstep(0.15, 0.85, absU), upperSide);

        slashInk = (tornBody * (0.48 + 1.05 * inkGrit) * upperRiftBias + outerFlecks * 1.15)
                 + coreSpine * tornBody * 1.45;
        slashMask = clamp(tornBody * 0.95 + outerFlecks * 0.82, 0.0, 1.0);

        // Blazing bright white core pouring from the lip down through the upper-middle torrent
        slashCoreWhite = clamp(coreSpine * 1.25 + tornBody * (0.42 - 0.18 * upperSide), 0.0, 1.0);
    }

    // ---- 2E. Sculpted Blazing White Ink Mouth at Lower-Left Lip ----
    // Hugs the exterior lower-left curve where the sweeping ring pours into the diagonal slash,
    // strictly masked OUT of the pure-black event horizon core (ZERO gray haze inside core!).
    vec2 flareAnchor = flarePt + vec2(0.15, -0.08) * rCore;
    vec2 fOff = slashCoord - flareAnchor;
    // Sculpt into a sweeping V-crescent mouth aligned with the lower-left curve + downward pour
    vec2 fWarp = vec2(fOff.x * 0.88 + fOff.y * 0.34, fOff.y * 1.32 - fOff.x * 0.24);
    float fDist = length(fWarp) / max(rCore, 1e-4);
    float flareTex = texture(uTex3, vec2(tAcross * 1.75 / max(rCore, 1e-4), sAlong * 0.55 / max(rCore, 1e-4) - flowSlash)).g;
    // Strictly keep the flare outside the pure-black event horizon core & tight to ink strokes!
    float outsideCoreMask = smoothstep(rCore * 0.96, rCore * 1.04, r);
    float flareCore = exp(-fDist * fDist * 11.5) * outsideCoreMask * (0.90 + 0.20 * flareTex);
    float inkSupport = clamp(max(ringMaskAlpha, slashMask) + exp(-fDist * fDist * 16.0), 0.0, 1.0);
    float flareMouth = exp(-fDist * fDist * 6.5) * outsideCoreMask * inkSupport
                     * (0.45 + 0.55 * smoothstep(0.22, 0.82, flareTex));
    float flareIntensity = (flareCore * 3.15 + flareMouth * 1.35) * (1.0 + 0.32 * pulseAmt);

    // Composite jagged splatter slash + sculpted white mouth in front of core & ring
    vec3 slashCol = mix(pOuterPlasmaColor, pInnerPlasmaColor, smoothstep(0.10, 0.72, slashCoreWhite))
                  * slashInk * 1.62 * pBrightness * lockedCalm * (1.0 + 0.25 * pulseAmt);
    vec3 flareCol = mix(pOuterPlasmaColor, pInnerPlasmaColor, clamp(0.62 + 0.38 * flareCore, 0.0, 1.0))
                  * flareIntensity * pBrightness * lockedCalm;

    // Crisp dark ink cut gives the diagonal rift real manga contrast where it crosses the ring
    float slashDarkCut = clamp(slashMask * 0.60 * (1.0 - slashCoreWhite * 0.70), 0.0, 0.60);
    spaceCol = spaceCol * (1.0 - slashDarkCut) + slashCol + flareCol;

    // Soft anti-aliased composite on character silhouette fringe
    vec3 color = mix(spaceCol, charFinal, charAlpha);
    color = clamp(max(color, vec3(0.0)), vec3(0.0), vec3(24.0));
    fragColor = vec4(color, 1.0);
}
