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

// ---- Package params (20 active controls) ----
uniform vec3  pStarColor;
uniform vec3  pOuterPlasmaColor;
uniform vec3  pInnerPlasmaColor;
uniform float pBrightness;
uniform float pPlasmaGlow;
uniform float pRimGlow;
uniform float pPosX;
uniform float pPosY;
uniform float pCoreSize;
uniform float pDiskScale;
uniform float pDiskRoll;
uniform float pDiskPitch;
uniform float pDiskDensity;
uniform float pPlasmaSpeed;
uniform float pLensing;
uniform float pDoppler;
uniform float pCameraDistance;
uniform int   pMotionPreset;
uniform float pPhysicsStrength;
uniform bool  pUnlockTransition;

in vec2 vUv;
out vec4 fragColor;

const float TAU = 6.28318531;

// Verified Schwarzschild geodesic base constants (from event-horizon)
const float RS    = 0.78;
const float K_REF = 1.17; // 1.5 * RS
const float CAM_D = 16.0; // safely > max 1.05 * rOut (10.16 at pDiskScale = 2.0)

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

// Analytically band-limited 2D fBM (zero fwidth inside raymarch loop)
float fbm2AA(vec2 p, float baseFreq, int octaves, float fw) {
    float sum = 0.0;
    float wSum = 0.0;
    float amp = 0.5;
    float freq = baseFreq;
    mat2 m = mat2(0.80, -0.60, 0.60, 0.80);
    for (int i = 0; i < 4; i++) {
        if (i >= octaves) break;
        float aa = 1.0 - smoothstep(0.35, 0.70, fw * freq);
        float w = amp * aa;
        if (w > 1e-4) {
            sum += w * noise2(p);
            wSum += w;
        } else {
            sum += amp * 0.5 * (1.0 - aa);
            wSum += amp * (1.0 - aa);
        }
        p = m * p * 2.05 + vec2(17.13, 31.71);
        freq *= 2.05;
        amp *= 0.5;
    }
    return (wSum > 1e-4) ? (sum / wSum) : 0.5;
}

float motionSpeed(int preset) {
    if (preset <= 0) return 0.06;
    if (preset == 1) return 0.34;
    if (preset == 2) return 0.78;
    return 1.42;
}

// Active palette chroma in [0, 1]: 0 for neutral Monochrome, 1 for vivid colored presets
float computePaletteChroma() {
    vec3 o = max(pOuterPlasmaColor, vec3(0.0));
    vec3 n = max(pInnerPlasmaColor, vec3(0.0));
    float cO = max(o.r, max(o.g, o.b)) - min(o.r, min(o.g, o.b));
    float cI = max(n.r, max(n.g, n.b)) - min(n.r, min(n.g, n.b));
    return smoothstep(0.16, 0.42, max(cO, cI));
}

// Neutral-safe chroma-preserving plasma ramp (zero hardcoded hue bias)
vec3 plasmaPalette(float temp, float chroma) {
    float t = clamp(temp, 0.0, 1.0);
    vec3 outerRaw = max(pOuterPlasmaColor, vec3(1e-4));
    vec3 innerRaw = max(pInnerPlasmaColor, vec3(1e-4));

    // When chroma == 0 (Monochrome), lock strictly to neutral luminance (zero blue/orange cast)
    float oLuma = dot(outerRaw, vec3(0.2126, 0.7152, 0.0722));
    float iLuma = dot(innerRaw, vec3(0.2126, 0.7152, 0.0722));
    vec3 outerSafe = mix(vec3(oLuma), outerRaw, chroma);
    vec3 innerSafe = mix(vec3(iLuma), innerRaw, chroma);

    float satExp = mix(1.0, 1.42, chroma);
    vec3 deepOuter = pow(outerSafe, vec3(satExp)) * mix(0.56, 0.78, chroma);
    vec3 vividOuter = pow(outerSafe, vec3(mix(1.0, 1.10, chroma))) * mix(0.94, 1.12, chroma);
    vec3 midElectric = pow(mix(outerSafe, innerSafe, 0.46), vec3(mix(1.0, 1.46, chroma))) * mix(1.05, 1.38, chroma);
    vec3 brightInner = mix(midElectric, innerSafe, 0.64);
    vec3 hotCore = mix(innerSafe, vec3(1.0), 0.28);

    vec3 c0 = mix(deepOuter, vividOuter, smoothstep(0.0, 0.32, t));
    vec3 c1 = mix(c0, midElectric, smoothstep(0.28, 0.64, t));
    vec3 c2 = mix(c1, brightInner, smoothstep(0.60, 0.86, t));
    return mix(c2, hotCore, smoothstep(0.84, 1.0, t));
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

// Braided, anti-aliased turbulent log-spiral plasma evaluated ONLY at equatorial plane crossings
vec4 shadeDiskHit(
    vec3 hitPos,
    vec3 rayDir,
    float rIn,
    float rOut,
    int fbmOctaves,
    float swirlRate,
    float diskDensity,
    float plasmaGlow,
    float dopplerAmt,
    float lockedCalm,
    float pulseAmt,
    float fw,
    float chroma
) {
    float r = length(hitPos.xz);
    float uRad = clamp((r - rIn) / max(rOut - rIn, 1e-4), 0.0, 1.0);
    float innerEdge = smoothstep(0.0, 0.024, uRad);
    float outerEdge = pow(max(1.0 - smoothstep(0.28, 1.0, uRad), 0.0), 1.38);
    float radialMask = innerEdge * outerEdge;
    if (radialMask <= 1e-4) {
        return vec4(0.0);
    }

    // Lensing-aware analytic pixel footprint: account for radial demagnification near the critical curve
    float fwEff = fw * (1.0 + 1.30 / max(r - RS, 0.22));

    // Seamless Keplerian log-spiral shear (zero atan2 seam, stable at large uTime)
    float rNorm = max(r / RS, 1.0);
    float spiral = log(rNorm) * 2.55;
    vec2 diskCoord = hitPos.xz / RS;

    // Clockwise orbital spin matching Doppler tangent (left sweeping wing approaches viewer)
    float slowAngle = -mod(uTime * 0.20 * swirlRate, TAU);
    float fastAngle = -mod(uTime * 0.52 * swirlRate, TAU);
    vec2 qOuter = rot2(slowAngle + spiral) * diskCoord;
    vec2 qInner = rot2(fastAngle + spiral * 1.40) * diskCoord;

    // Analytic pixel-footprint-filtered 2D domain warp + braided turbulent filaments (zero fwidth in loop)
    vec2 warp = vec2(
        fbm2AA(qOuter * 0.92 + vec2(3.7, -5.2), 0.92, max(fbmOctaves - 1, 2), fwEff) - 0.5,
        fbm2AA(qOuter * 0.92 + vec2(-6.1, 4.3), 0.92, max(fbmOctaves - 1, 2), fwEff) - 0.5
    );
    float billow = fbm2AA(qOuter * 1.30 + warp * 1.35 + vec2(0.0, rNorm * 0.28), 1.30, fbmOctaves, fwEff);
    float fineWisp = fbm2AA(qInner * 2.75 + warp * 0.85 - vec2(rNorm * 0.58, 0.0), 2.75, max(fbmOctaves - 1, 2), fwEff);
    float innerBlend = pow(max(1.0 - uRad, 0.0), 1.15);
    float turb = mix(billow, billow * 0.54 + fineWisp * 0.46, innerBlend);

    // Braided turbulent filaments & organic sheared streams separated by deep dark obsidian lanes
    float braidAA = 1.0 - smoothstep(0.35, 0.70, fwEff * 2.8);
    float streamAA = 1.0 - smoothstep(0.35, 0.70, fwEff * 4.2);
    float braid = pow(max(1.0 - abs(2.0 * fineWisp - 1.0), 0.0), 2.35) * braidAA;
    float streamLine = pow(max(1.0 - abs(sin(rNorm * 3.8 - billow * 6.8 + warp.x * 2.6)), 0.0), 2.30) * streamAA;

    // Deep obsidian rifts cut cleanly across both inner & outer disk (eliminates solid white donut!)
    float darkLane = smoothstep(0.27, 0.76, turb);
    float outerBreakup = mix(1.0, smoothstep(0.20, 0.66, billow * 0.72 + fineWisp * 0.28), smoothstep(0.22, 0.88, uRad));
    float hotKnots = pow(max(billow * fineWisp * 1.72, 0.0), 3.05) * (1.0 - uRad * 0.42);
    float innerCorona = exp(-uRad * 11.5) * 0.36;

    float density = radialMask * (
        darkLane * outerBreakup * (0.34 + 0.48 * billow + 0.54 * braid + 0.30 * streamLine)
        + hotKnots * 1.12
        + innerCorona
    ) * diskDensity;

    // Relativistic Doppler beaming (consistent with clockwise spin: left side approaches)
    vec3 tangent = safeNorm(vec3(hitPos.z, 0.0, -hitPos.x));
    float vLos = dot(tangent, -rayDir);
    float beta = clamp(0.46 * sqrt(max(RS / max(r, RS), 0.0)) * dopplerAmt, 0.0, 0.62);
    float dopplerGain = pow(clamp((1.0 + beta * vLos) / max(1.0 - beta * vLos, 0.26), 0.34, 2.70), 0.82);

    // Preserve deep rich outer/mid plasma color; only braided crests & hot knots hit incandescent white
    float temp = clamp(
        pow(max(1.0 - uRad, 0.0), 1.78) * (0.38 + 0.56 * turb)
        + braid * 0.24 * (1.0 - uRad * 0.45)
        + hotKnots * 0.50
        + innerCorona * 0.20,
        0.0,
        1.0
    );
    vec3 col = plasmaPalette(temp, chroma);

    // Doppler hue shift scaled strictly by active palette chroma -> 0.0 color tint on Monochrome!
    if (chroma > 0.001 && dopplerAmt > 0.001) {
        vec3 blueShift = mix(col, pInnerPlasmaColor * vec3(1.06, 1.10, 1.20), clamp(vLos * dopplerAmt * 0.24, 0.0, 0.30) * chroma);
        col = mix(blueShift, pOuterPlasmaColor * vec3(1.04, 0.70, 0.54), clamp(-vLos * dopplerAmt * 0.26, 0.0, 0.32) * chroma);
    }

    // Unlock pulse outward relativistic ripple
    float pulseWave = 0.0;
    if (pulseAmt > 0.001) {
        float waveR = mix(0.04, 0.95, clamp(1.0 - pulseAmt, 0.0, 1.0));
        pulseWave = pulseAmt * (0.25 + 0.75 * exp(-pow((uRad - waveR) * 6.5, 2.0)));
    }

    // Calibrated HDR radiance: vivid mid-disk filaments in [0.3, 1.1], hot knots & crests in [1.3, 3.2]
    float gain = pBrightness * plasmaGlow * dopplerGain
               * (0.28 + 1.14 * temp + hotKnots * 1.20 + innerCorona * 0.42)
               * lockedCalm * (1.0 + pulseWave * 0.45);
    float alpha = clamp(density * 0.80 + innerCorona * radialMask * 0.26, 0.0, 0.96);
    return vec4(col * gain * density, alpha);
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
            vec3 charBase = inkRgb * ambientTint * charGain;
            // Bloom protection: clamp girl base linear luminance <= 0.95 before subtle rim/lens highlights
            float basePeak = max(charBase.r, max(charBase.g, charBase.b));
            if (basePeak > 0.95) {
                charBase *= (0.95 / basePeak);
            }
            charFinal = charBase;

            if (rimM > 0.004 && pRimGlow > 0.001) {
                vec3 rimCol = mix(pOuterPlasmaColor, pInnerPlasmaColor, 0.58);
                float rimGain = pRimGlow * (0.40 + 0.30 * pBrightness) * unlockLift * (0.86 + 0.24 * pulseAmt);
                charFinal += rimCol * rimM * rimGain * 0.52;
            }

            charFinal += computeLensSpecular(charUv, lensM, scleraM, motionRate, pulseAmt) * 0.72;

            // GPU EARLY-OUT: Opaque body/sweater/face/hair skips ALL background space & black hole math
            if (charAlpha > 0.995) {
                fragColor = vec4(clamp(max(charFinal, vec3(0.0)), vec3(0.0), vec3(24.0)), 1.0);
                return;
            }
        }
    }

    // =========================================================================
    // STAGE 2: RELATIVISTIC GEODESIC BLACK HOLE + FULL 2-AXIS 3D EQUATORIAL DISK
    // =========================================================================
    vec2 pH = vec2(vUv.x * aspect, vUv.y);
    float lockedCalm = 1.0 - 0.14 * lockedAmt;

    // Fixed-center scaling: Option A baseAnchor derives strictly from unscaled baseRs
    float t1 = smoothstep(0.45, 1.02, aspect);
    float t2 = smoothstep(1.02, 1.60, aspect);
    float baseR = 0.215 + 0.070 * t1 + 0.020 * t2;
    float baseRs = min(0.83 * baseR, 0.19);
    float uCenter = 0.650 + 0.015 * t1 - 0.020 * t2;
    vec2 baseAnchor = vec2(uCenter * aspect, 1.0 - baseRs / 3.0);
    vec2 anchor = baseAnchor + vec2(pPosX * aspect, pPosY) - vec2(camPan.x * 0.06, camPan.y * 0.04);

    float camZoom = clamp(9.2 / max(pCameraDistance, 4.0), 0.72, 1.32)
                  * (1.0 + 0.04 * lockedAmt - 0.02 * pulseAmt);
    float Rs = baseRs * clamp(pCoreSize, 0.45, 1.80) * camZoom;

    // Exact focal length from critical impact parameter hcRef at D = 16.0, kRef = 1.17
    float invHc2 = 1.0 / (3.0 * K_REF * K_REF) + (2.0 * K_REF) / (3.0 * CAM_D * CAM_D * CAM_D);
    float hcRef = inversesqrt(invHc2);
    float f = Rs * sqrt(CAM_D * CAM_D - hcRef * hcRef) / hcRef;

    // Live relativistic parameters
    float lensAmt = clamp(pLensing, 0.40, 1.60);
    float k = 1.5 * RS * lensAmt;
    float rPhoton = max(RS * 1.05, k);
    float rIn = max(RS * 1.12, rPhoton * 1.02);
    float rOut = RS * 6.20 * clamp(pDiskScale, 0.55, 2.00);
    float diskDensity = clamp(pDiskDensity, 0.35, 1.80);
    float plasmaGlow = clamp(pPlasmaGlow, 0.30, 2.20);
    float dopplerAmt = clamp(pDoppler, 0.0, 1.50);
    float swirlRate = motionRate * clamp(pPlasmaSpeed, 0.0, 2.50);

    // Full 2-axis 3D disk orientation + gyro depth (strictly clamped inside +/-78 deg to prevent gimbal lock)
    float elev = clamp(
        radians(clamp(pDiskPitch, -75.0, 75.0))
        + clamp(0.20 * uGyro.y + 0.10 * uGyro.x, -0.17, 0.17)
        - 0.08 * lockedAmt,
        -1.36,
        1.36
    );
    float yaw = 0.30 * uGyro.x + scrollOff * 0.30 - 0.18 * lockedAmt;
    float roll = radians(clamp(pDiskRoll, -180.0, 180.0)) - 0.10 * uGyro.x + 0.06 * lockedAmt;

    float cosE = cos(elev);
    vec3 ro = CAM_D * vec3(cosE * sin(yaw), sin(elev), cosE * cos(yaw));
    vec3 fwd = safeNorm(-ro);
    vec3 baseRight = safeNorm(cross(fwd, vec3(0.0, 1.0, 0.0)));
    vec3 baseUp = safeNorm(cross(baseRight, fwd));

    float cr = cos(roll);
    float sr = sin(roll);
    vec3 right = baseRight * cr + baseUp * sr;
    vec3 up = -baseRight * sr + baseUp * cr;

    vec2 p = pH - anchor;
    vec3 rd = safeNorm(right * p.x + up * p.y + fwd * f);

    vec3 hVec = cross(ro, rd);
    float h2 = dot(hVec, hVec);

    // Conservative analytic early-out with live k, live rOut, and D = 16.0
    float rTest = 1.05 * rOut;
    bool skipMarch = false;
    if (rTest < CAM_D && rTest > k) {
        float invR2 = 1.0 / (rTest * rTest);
        float gDenom = invR2 - (2.0 * k) / (3.0 * rTest * rTest * rTest)
                     + (2.0 * k) / (3.0 * CAM_D * CAM_D * CAM_D);
        if (gDenom > 1e-6) {
            float gMax = 1.0 / gDenom;
            skipMarch = (h2 > gMax);
        }
    }

    vec3 finalSpace = vec3(0.0003, 0.0004, 0.0007) * pBrightness;

    if (skipMarch) {
        vec3 pClose = ro - dot(ro, rd) * rd;
        float b = sqrt(max(h2, 1.0));
        float defl = clamp((0.36 * k) / max(b * b, 1.0), 0.0, 0.20);
        vec3 starDir = safeNorm(rd - safeNorm(pClose) * defl);
        finalSpace += sampleRichStars(starDir, 1.0, motionRate, minDim);
    } else {
        float chroma = computePaletteChroma();
        float dThetaPx = 1.0 / max(f * res.y, 1.0);

        // Exact event-horizon step budgets: Battery = 38, Balanced = 52, Ultra = 68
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

        float escapeR = max(CAM_D * 1.25, rOut * 1.85);
        vec3 pos = ro;
        vec3 vel = rd;
        vec3 accum = vec3(0.0);
        float transmittance = 1.0;
        bool absorbed = false;
        float minR = 1e6;
        float minDoppler = 0.0;
        float rayDist = 0.0;

        for (int i = 0; i < 68; i++) {
            if (i >= maxSteps) break;

            float r2 = max(dot(pos, pos), 1e-5);
            float r = sqrt(r2);
            if (r < RS * 1.01) {
                absorbed = true;
                break;
            }
            if (r > escapeR && dot(pos, vel) > 0.0) {
                break;
            }

            float ds = max(r * farScale, 0.08);
            if (r < RS * 3.8) {
                ds = min(ds, max((r - RS * 0.85) * nearScale, RS * 0.06));
            }

            float dt = ds / max(length(vel), 1.0);
            vel += ((-k * h2 / max(r2 * r2 * r, 1e-4)) * pos) * dt;

            vec3 prevPos = pos;
            pos = prevPos + vel * dt;
            vec3 seg = pos - prevPos;
            float segLen = length(seg);

            // Analytical segment closest approach for razor-sharp shadow & photon ring
            float tClose = clamp(-dot(prevPos, seg) / max(dot(seg, seg), 1e-6), 0.0, 1.0);
            vec3 closePt = prevPos + seg * tClose;
            float segMinR = length(closePt);
            if (segMinR < minR) {
                minR = segMinR;
                minDoppler = dot(safeNorm(vec3(closePt.z, 0.0, -closePt.x)), -safeNorm(vel));
            }

            bool segHitsHorizon = (segMinR < RS * 1.01);

            // Exact linear equatorial plane crossing interpolation BEFORE horizon break if crossing is in front
            if (prevPos.y * pos.y <= 0.0) {
                float denom = prevPos.y - pos.y;
                float tHit = (abs(denom) > 1e-6) ? clamp(prevPos.y / denom, 0.0, 1.0) : 0.5;
                if (!segHitsHorizon || tHit < tClose) {
                    vec3 hitPos = mix(prevPos, pos, tHit);
                    float hitR = length(hitPos.xz);
                    if (hitR > rIn * 0.96 && hitR < rOut * 1.04) {
                        vec3 rayDir = safeNorm(vel);
                        float hitDist = rayDist + segLen * tHit;
                        float bend = max(1.0 - dot(rayDir, rd), 0.0);
                        float lensShear = 1.0 + 2.4 * bend * (hitR / RS);
                        float fw = ((hitDist * dThetaPx) / (RS * max(abs(rayDir.y), 0.14))) * lensShear;
                        vec4 disk = shadeDiskHit(
                            hitPos, rayDir, rIn, rOut, fbmOctaves, swirlRate,
                            diskDensity, plasmaGlow, dopplerAmt, lockedCalm, pulseAmt, fw, chroma
                        );
                        float crossWeight = clamp(0.46 / max(abs(rayDir.y), 0.22), 0.46, 1.75);
                        accum += transmittance * disk.rgb * crossWeight * 0.84;
                        transmittance *= (1.0 - clamp(disk.a * crossWeight, 0.0, 0.96));
                        if (transmittance < 0.015) {
                            break;
                        }
                    }
                }
            }

            if (segHitsHorizon) {
                absorbed = true;
                break;
            }

            rayDist += segLen;
        }

        finalSpace = accum;

        // Razor-thin inner double photon ring, tight corona bridge & occluded near-core starfield
        if (!absorbed) {
            float ringDist = max(minR - rPhoton, 0.0) / RS;
            float innerEdge = exp(-ringDist * ((uQuality >= 2) ? 46.0 : 38.0));
            float secondEdge = exp(-abs(ringDist - 0.085) * 38.0) * 0.34;
            float coronaBridge = exp(-ringDist * 7.2) * 0.14;

            float ringDoppler = clamp(1.0 + 0.26 * minDoppler * dopplerAmt, 0.58, 1.48);
            float pulseShimmer = 1.0 + pulseAmt * 0.40;
            vec3 photonCol = plasmaPalette(0.98, chroma);
            vec3 bridgeCol = plasmaPalette(0.58, chroma);
            float ringScale = pBrightness * plasmaGlow * ringDoppler * lockedCalm * pulseShimmer;
            finalSpace += transmittance
                        * (photonCol * (innerEdge * 1.75 + secondEdge * 0.62) + bridgeCol * coronaBridge)
                        * ringScale;

            if (transmittance > 0.02) {
                float starOcc = smoothstep(0.22, 1.45, ringDist);
                float lensFade = 1.0 - smoothstep(0.55 * rOut, 1.05 * rOut, minR);
                vec3 pClose = ro - dot(ro, rd) * rd;
                float b = sqrt(max(h2, 1.0));
                vec3 weakDir = safeNorm(rd - safeNorm(pClose) * clamp((0.36 * k) / max(b * b, 1.0), 0.0, 0.20));
                vec3 starDir = safeNorm(mix(weakDir, safeNorm(vel), lensFade * 0.45));
                finalSpace += transmittance * (
                    vec3(0.0003, 0.0004, 0.0007) * pBrightness
                    + sampleRichStars(starDir, starOcc, motionRate, minDim)
                );
            }
        }
    }

    // Direct composite of foreground girl over relativistic disk (zero sanctuaryMask)
    vec3 color = mix(finalSpace, charFinal, charAlpha);
    color = clamp(max(color, vec3(0.0)), vec3(0.0), vec3(24.0));
    fragColor = vec4(color, 1.0);
}
