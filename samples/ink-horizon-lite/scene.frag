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
uniform mediump vec3  pStarColor;
uniform mediump vec3  pOuterPlasmaColor;
uniform mediump vec3  pInnerPlasmaColor;
uniform mediump float pBrightness;
uniform mediump float pPlasmaGlow;
uniform mediump float pRimGlow;
uniform float pPosX;
uniform float pPosY;
uniform float pCoreSize;
uniform float pDiskScale;
uniform float pDiskRoll;
uniform float pDiskPitch;
uniform mediump float pDiskDensity;
uniform float pPlasmaSpeed;
uniform float pLensing;
uniform mediump float pDoppler;
uniform float pCameraDistance;
uniform int   pMotionPreset;
uniform float pPhysicsStrength;
uniform bool  pUnlockTransition;

in vec2 vUv;
out vec4 fragColor;

const float TAU = 6.28318531;

// Verified Schwarzschild geodesic base constants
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

// Fast dot-product hashes (zero sin calls; highp hash mix -> mediump output safe on Mali-G57 FP16)
mediump float hash21(vec2 p) {
    vec3 p3 = fract(vec3(p.xyx) * 0.1031);
    p3 += dot(p3, p3.yzx + 33.33);
    return fract((p3.x + p3.y) * p3.z);
}

mediump vec3 hash33(vec3 p3) {
    p3 = fract(p3 * vec3(0.1031, 0.1030, 0.0973));
    p3 += dot(p3, p3.yxz + 33.33);
    return fract((p3.xxy + p3.yxx) * p3.zyx);
}

mediump float noise2(vec2 p) {
    vec2 i = floor(p);
    mediump vec2 f = fract(p);
    mediump vec2 u = f * f * (3.0 - 2.0 * f);
    mediump float a = hash21(i);
    mediump float b = hash21(i + vec2(1.0, 0.0));
    mediump float c = hash21(i + vec2(0.0, 1.0));
    mediump float d = hash21(i + vec2(1.0, 1.0));
    return mix(mix(a, b, u.x), mix(c, d, u.x), u.y);
}

// Analytically band-limited 2D fBM (executed post-loop in FP16 for Mali-G57 dual-issue throughput)
mediump float fbm2AA(vec2 p, mediump float baseFreq, int octaves, mediump float fw) {
    mediump float sum = 0.0;
    mediump float wSum = 0.0;
    mediump float amp = 0.5;
    mediump float freq = baseFreq;
    const mat2 m = mat2(0.80, -0.60, 0.60, 0.80);
    for (int i = 0; i < 3; i++) {
        if (i >= octaves) break;
        mediump float aa = 1.0 - smoothstep(0.35, 0.70, fw * freq);
        mediump float w = amp * aa;
        if (w > 1e-3) {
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
    return (wSum > 1e-3) ? (sum / wSum) : 0.5;
}

mediump float motionSpeed(int preset) {
    if (preset <= 0) return 0.06;
    if (preset == 1) return 0.34;
    if (preset == 2) return 0.78;
    return 1.42;
}

// Active palette chroma in [0, 1]: 0 for neutral Monochrome, 1 for vivid colored presets
mediump float computePaletteChroma() {
    mediump vec3 o = max(pOuterPlasmaColor, vec3(0.0));
    mediump vec3 n = max(pInnerPlasmaColor, vec3(0.0));
    mediump float cO = max(o.r, max(o.g, o.b)) - min(o.r, min(o.g, o.b));
    mediump float cI = max(n.r, max(n.g, n.b)) - min(n.r, min(n.g, n.b));
    return smoothstep(0.16, 0.42, max(cO, cI));
}

// Neutral-safe chroma-preserving plasma ramp (FP16 Valhall dual-issue, zero hue bias)
mediump vec3 plasmaPalette(mediump float temp, mediump float chroma) {
    mediump float t = clamp(temp, 0.0, 1.0);
    mediump vec3 outerRaw = max(pOuterPlasmaColor, vec3(1e-4));
    mediump vec3 innerRaw = max(pInnerPlasmaColor, vec3(1e-4));

    // When chroma == 0 (Monochrome), lock strictly to neutral luminance (zero blue/orange cast)
    mediump float oLuma = dot(outerRaw, vec3(0.2126, 0.7152, 0.0722));
    mediump float iLuma = dot(innerRaw, vec3(0.2126, 0.7152, 0.0722));
    mediump vec3 outerSafe = mix(vec3(oLuma), outerRaw, chroma);
    mediump vec3 innerSafe = mix(vec3(iLuma), innerRaw, chroma);

    mediump float satExp = mix(1.0, 1.42, chroma);
    mediump vec3 deepOuter = pow(outerSafe, vec3(satExp)) * mix(0.56, 0.78, chroma);
    mediump vec3 vividOuter = pow(outerSafe, vec3(mix(1.0, 1.10, chroma))) * mix(0.94, 1.12, chroma);
    mediump vec3 midElectric = pow(mix(outerSafe, innerSafe, 0.46), vec3(mix(1.0, 1.46, chroma))) * mix(1.05, 1.38, chroma);
    mediump vec3 brightInner = mix(midElectric, innerSafe, 0.64);
    mediump vec3 hotCore = mix(innerSafe, vec3(1.0), 0.28);

    mediump vec3 c0 = mix(deepOuter, vividOuter, smoothstep(0.0, 0.32, t));
    mediump vec3 c1 = mix(c0, midElectric, smoothstep(0.28, 0.64, t));
    mediump vec3 c2 = mix(c1, brightInner, smoothstep(0.60, 0.86, t));
    return mix(c2, hotCore, smoothstep(0.84, 1.0, t));
}

// Crisp subtle specular glints across convex round glasses lenses (zero murky fog over eyes)
mediump vec3 computeLensSpecular(
    vec2 charUv,
    mediump float lensM,
    mediump float scleraM,
    mediump float motionRate,
    mediump float pulseAmt
) {
    if (lensM <= 0.004 || pRimGlow <= 0.001) {
        return vec3(0.0);
    }
    vec2 dL = charUv - vec2(0.3656, 0.4755);
    vec2 dR = charUv - vec2(0.5915, 0.5165);
    vec2 d = (dot(dL, dL) < dot(dR, dR)) ? dL : dR;
    mediump vec2 n = d * (1.0 / 0.092);
    mediump float r2 = clamp(dot(n, n), 0.0, 1.0);

    // Convex glass refraction + isotropic live gyro parallax
    mediump vec2 reflUv = n * (0.85 + 0.28 * r2) + vec2(-uGyro.x, uGyro.y) * 0.48;

    // Thin razor-crisp diagonal specular highlight sweeping across top-left glass curve
    mediump float diag = reflUv.x * 0.72 + reflUv.y * 0.69 + 0.18 + 0.14 * r2;
    mediump float d0 = diag * 8.2;
    mediump float d1 = (diag - 0.34) * 11.0;
    mediump float specLine = exp(-(d0 * d0)) * 0.38;
    mediump float specSecondary = exp(-(d1 * d1)) * 0.16;

    // Pinpoint specular star glint gliding across glass (skipped on Battery tier for Mali-G57 speed)
    mediump float glint = 0.0;
    if (uQuality >= 1) {
        vec2 starDrift = vec2(mod(uTime * 0.020 * motionRate, 64.0), -mod(uTime * 0.013 * motionRate, 64.0));
        vec2 starCoord = vec2(reflUv) * 5.6 + starDrift;
        vec2 scCell = floor(starCoord);
        mediump vec2 scF = fract(starCoord) - 0.5;
        mediump float rnd = hash21(scCell + vec2(17.3, 41.9));
        if (rnd > 0.74) {
            mediump vec2 off = vec2(hash21(scCell + 3.7), hash21(scCell + 9.1)) - 0.5;
            mediump vec2 sd = scF - off * 0.52;
            glint = exp(-dot(sd, sd) * 95.0) * smoothstep(0.74, 0.98, rnd);
        }
    }

    mediump float edgeSheen = smoothstep(0.64, 0.98, r2) * 0.22;
    mediump float eyeClear = 1.0 - 0.65 * scleraM;
    mediump vec3 specCol = mix(pOuterPlasmaColor, pInnerPlasmaColor, 0.70);
    mediump vec3 refl = specCol * (specLine + specSecondary + edgeSheen) + pStarColor * (glint * 1.05);
    return refl * (lensM * eyeClear * pRimGlow * (0.45 + 0.30 * pBrightness) * (0.74 + 0.26 * pulseAmt));
}

// Sub-pixel anti-aliased 3D spherical starfield layer (zero 1px flickering while tilting)
mediump vec3 starLayer3D(
    vec3 dir,
    float scale,
    mediump float threshold,
    mediump float baseSigma2,
    float seed,
    mediump float twinklePhase,
    float minDim
) {
    vec3 p = dir * scale;
    vec3 cell = floor(p);
    mediump vec3 f = fract(p) - 0.5;
    mediump vec3 rnd = hash33(cell + seed);
    if (rnd.x < threshold) {
        return vec3(0.0);
    }
    mediump vec3 d = f - (rnd - 0.5) * 0.66;
    mediump float r2 = dot(d, d);
    mediump float pxCell = scale / max(minDim * 1.05, 1.0);
    mediump float effSigma2 = baseSigma2 + (pxCell * 0.62) * (pxCell * 0.62);
    mediump float energyNorm = baseSigma2 / max(effSigma2, 1e-4);
    mediump float core = exp(-r2 / max(2.0 * effSigma2, 1e-4)) * energyNorm;
    mediump float mag = pow(max((rnd.x - threshold) / max(1.0 - threshold, 1e-3), 0.0), 1.90);
    mediump float twinkle = 0.87 + 0.13 * sin(twinklePhase + rnd.z * TAU);
    mediump vec3 tintShift = mix(vec3(0.88, 0.93, 1.04), vec3(1.04, 0.98, 0.90), rnd.y);
    return pStarColor * tintShift * (mix(0.42, 2.55, mag) * core * twinkle);
}

mediump vec3 sampleRichStars(vec3 dir, mediump float occ, mediump float motionRate, float minDim) {
    if (occ <= 0.005) {
        return vec3(0.0);
    }
    mediump float tw = mod(uTime * (0.80 + 0.60 * motionRate), TAU);
    mediump vec3 stars;
    if (uQuality <= 0) {
        // Battery: 1 dense crisp AA layer
        stars = starLayer3D(dir, 46.0, 0.790, 0.0019, 11.3, tw, minDim) * 1.28;
    } else if (uQuality == 1) {
        // Balanced: 2 crisp AA layers (orthonormal rotation, zero extra normalize)
        vec3 d1 = mat3( 0.36, -0.80,  0.48,  0.80,  0.00, -0.60,  0.48,  0.60,  0.64) * dir;
        stars = starLayer3D(dir, 36.0, 0.835, 0.0021, 11.3, tw, minDim) * 1.20
              + starLayer3D(d1,  76.0, 0.815, 0.0016, 37.7, tw * 1.25, minDim) * 0.96;
    } else {
        // Ultra: 3 crisp AA layers (orthonormal rotations, zero extra normalize)
        vec3 d1 = mat3( 0.36, -0.80,  0.48,  0.80,  0.00, -0.60,  0.48,  0.60,  0.64) * dir;
        vec3 d2 = mat3(-0.60,  0.48,  0.64,  0.80,  0.36,  0.48,  0.00,  0.80, -0.60) * dir;
        stars = starLayer3D(dir, 34.0, 0.852, 0.0022, 11.3, tw, minDim) * 1.20
              + starLayer3D(d1,  64.0, 0.835, 0.0017, 37.7, tw * 1.25, minDim) * 1.00
              + starLayer3D(d2, 118.0, 0.845, 0.00135, 73.1, tw * 0.82, minDim) * 0.76;
    }
    return stars * (pBrightness * occ);
}

// Braided, anti-aliased turbulent log-spiral plasma evaluated POST-LOOP (zero register spill inside loop)
mediump vec4 shadeDiskHit(
    vec3 hitPos,
    vec3 rayDir,
    float r,
    float rIn,
    float rOut,
    int fbmOctaves,
    float swirlRate,
    mediump float diskDensity,
    mediump float plasmaGlow,
    mediump float dopplerAmt,
    mediump float lockedCalm,
    mediump float pulseAmt,
    mediump float fw,
    mediump float chroma
) {
    mediump float uRad = clamp((r - rIn) / max(rOut - rIn, 1e-4), 0.0, 1.0);
    mediump float innerEdge = smoothstep(0.0, 0.024, uRad);
    mediump float outerEdge = pow(max(1.0 - smoothstep(0.28, 1.0, uRad), 0.0), 1.38);
    mediump float radialMask = innerEdge * outerEdge;
    if (radialMask <= 1e-4) {
        return vec4(0.0);
    }

    // Lensing-aware analytic pixel footprint: account for radial demagnification near the critical curve
    mediump float fwEff = fw * (1.0 + 1.30 / max(r - RS, 0.22));

    // Seamless Keplerian log-spiral shear (zero atan2 seam, highp angle wrap stable at large uTime)
    float rNorm = max(r / RS, 1.0);
    float spiral = log(rNorm) * 2.55;
    vec2 diskCoord = hitPos.xz * (1.0 / RS);

    // Clockwise orbital spin matching Doppler tangent (left sweeping wing approaches viewer)
    float slowAngle = -mod(uTime * 0.20 * swirlRate, TAU);
    float fastAngle = -mod(uTime * 0.52 * swirlRate, TAU);
    vec2 qOuter = rot2(slowAngle + spiral) * diskCoord;
    vec2 qInner = rot2(fastAngle + spiral * 1.40) * diskCoord;

    // Analytic pixel-footprint-filtered 2D domain warp + braided turbulent filaments
    int warpOct = max(fbmOctaves - 1, 1);
    mediump vec2 warp = vec2(
        fbm2AA(qOuter * 0.92 + vec2(3.7, -5.2), 0.92, warpOct, fwEff) - 0.5,
        fbm2AA(qOuter * 0.92 + vec2(-6.1, 4.3), 0.92, warpOct, fwEff) - 0.5
    );
    mediump float billow = fbm2AA(qOuter * 1.30 + vec2(warp) * 1.35 + vec2(0.0, rNorm * 0.28), 1.30, fbmOctaves, fwEff);
    mediump float fineWisp = fbm2AA(qInner * 2.75 + vec2(warp) * 0.85 - vec2(rNorm * 0.58, 0.0), 2.75, max(fbmOctaves - 1, 2), fwEff);
    mediump float innerBlend = pow(max(1.0 - uRad, 0.0), 1.15);
    mediump float turb = mix(billow, billow * 0.54 + fineWisp * 0.46, innerBlend);

    // Braided turbulent filaments & organic sheared streams separated by deep dark obsidian lanes
    mediump float braidAA = 1.0 - smoothstep(0.35, 0.70, fwEff * 2.8);
    mediump float streamAA = 1.0 - smoothstep(0.35, 0.70, fwEff * 4.2);
    mediump float braid = pow(max(1.0 - abs(2.0 * fineWisp - 1.0), 0.0), 2.35) * braidAA;
    mediump float streamArg = mod(rNorm * 3.8, TAU) - billow * 6.8 + warp.x * 2.6;
    mediump float streamLine = pow(max(1.0 - abs(sin(streamArg)), 0.0), 2.30) * streamAA;

    // Deep obsidian rifts cut cleanly across both inner & outer disk (eliminates solid white donut)
    mediump float darkLane = smoothstep(0.27, 0.76, turb);
    mediump float outerBreakup = mix(1.0, smoothstep(0.20, 0.66, billow * 0.72 + fineWisp * 0.28), smoothstep(0.22, 0.88, uRad));
    mediump float hotKnots = pow(max(billow * fineWisp * 1.72, 0.0), 3.05) * (1.0 - uRad * 0.42);
    mediump float innerCorona = exp(-uRad * 11.5) * 0.36;

    mediump float density = radialMask * (
        darkLane * outerBreakup * (0.34 + 0.48 * billow + 0.54 * braid + 0.30 * streamLine)
        + hotKnots * 1.12
        + innerCorona
    ) * diskDensity;

    // Relativistic Doppler beaming (consistent with clockwise spin: left side approaches)
    vec3 tangent = safeNorm(vec3(hitPos.z, 0.0, -hitPos.x));
    mediump float vLos = dot(tangent, -rayDir);
    mediump float beta = clamp(0.46 * sqrt(max(RS / max(r, RS), 0.0)) * dopplerAmt, 0.0, 0.62);
    mediump float dopplerGain = pow(clamp((1.0 + beta * vLos) / max(1.0 - beta * vLos, 0.26), 0.34, 2.70), 0.82);

    // Preserve deep rich outer/mid plasma color; only braided crests & hot knots hit incandescent white
    mediump float temp = clamp(
        pow(max(1.0 - uRad, 0.0), 1.78) * (0.38 + 0.56 * turb)
        + braid * 0.24 * (1.0 - uRad * 0.45)
        + hotKnots * 0.50
        + innerCorona * 0.20,
        0.0,
        1.0
    );
    mediump vec3 col = plasmaPalette(temp, chroma);

    // Doppler hue shift scaled strictly by active palette chroma -> 0.0 color tint on Monochrome
    if (chroma > 0.001 && dopplerAmt > 0.001) {
        mediump vec3 blueShift = mix(col, pInnerPlasmaColor * vec3(1.06, 1.10, 1.20), clamp(vLos * dopplerAmt * 0.24, 0.0, 0.30) * chroma);
        col = mix(blueShift, pOuterPlasmaColor * vec3(1.04, 0.70, 0.54), clamp(-vLos * dopplerAmt * 0.26, 0.0, 0.32) * chroma);
    }

    // Unlock pulse outward relativistic ripple
    mediump float pulseWave = 0.0;
    if (pulseAmt > 0.001) {
        mediump float waveR = mix(0.04, 0.95, clamp(1.0 - pulseAmt, 0.0, 1.0));
        mediump float wd = (uRad - waveR) * 6.5;
        pulseWave = pulseAmt * (0.25 + 0.75 * exp(-(wd * wd)));
    }

    // Calibrated HDR radiance: vivid mid-disk filaments in [0.3, 1.1], hot knots & crests in [1.3, 3.2]
    mediump float gain = pBrightness * plasmaGlow * dopplerGain
                       * (0.28 + 1.14 * temp + hotKnots * 1.20 + innerCorona * 0.42)
                       * lockedCalm * (1.0 + pulseWave * 0.45);
    mediump float alpha = clamp(density * 0.80 + innerCorona * radialMask * 0.26, 0.0, 0.96);
    return vec4(col * (gain * density), alpha);
}

void main() {
    vec2 res = max(uResolution, vec2(1.0));
    float aspect = res.x / res.y;
    float minDim = max(min(res.x, res.y), 1.0);
    float landMix = smoothstep(0.72, 1.25, aspect);

    mediump float motionRate = motionSpeed(pMotionPreset);
    mediump float lockEase = smoothstep(0.0, 1.0, clamp(uLockState, 0.0, 1.0));
    mediump float transOn = pUnlockTransition ? 1.0 : 0.0;
    mediump float lockedAmt = (1.0 - lockEase) * transOn;
    mediump float pulseAmt = clamp(uUnlockPulse, 0.0, 1.0) * transOn;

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
    float breath = sin(mod(uTime * 1.05, TAU)) * 0.0014;
    float rightEdge = mix(1.11, 1.05, landMix);
    vec2 charOrigin = vec2(
        rightEdge - charW + 0.010 * lockedAmt - camPan.x * 0.022,
        -0.024 + breath - camPan.y * 0.016
    );
    vec2 localUv = (vUv - charOrigin) / vec2(charW, charH);
    // TextureLoader uploads Bitmap rows top-to-bottom -> flip Y so charUv.y = 0 top, 1 bottom
    vec2 charUv = vec2(localUv.x, 1.0 - localUv.y);

    mediump float charAlpha = 0.0;
    mediump vec3 charFinal = vec3(0.0);

    if (charUv.x > 0.001 && charUv.x < 0.999 && charUv.y > 0.001 && charUv.y < 0.999) {
        mediump vec4 masks = texture(uTex2, charUv);
        mediump float hairW   = masks.r;
        mediump float blinkM  = smoothstep(0.05, 0.42, masks.g);
        mediump float scleraM = smoothstep(0.60, 0.90, masks.g);
        mediump float lensM   = masks.b;
        mediump float rimM    = masks.a;

        float physAmt = clamp(pPhysicsStrength, 0.0, 2.0);

        // Root-pivoted rigid-pendulum hair sway anchored at the crown
        vec2 sampleUv = charUv;
        if (hairW > 0.002 && physAmt > 0.001) {
            vec2 crown = vec2(0.485, 0.12);
            float rawTheta = (uPhysics.x * 0.036 + uGyro.x * 0.014 - sin(mod(uTime * 0.95, TAU)) * 0.0018) * physAmt;
            float theta = clamp(rawTheta, -0.044, 0.044) * hairW;
            float ct = cos(-theta);
            float st = sin(-theta);
            vec2 rel = charUv - crown;
            vec2 rotRel = vec2(rel.x * ct - rel.y * st, rel.x * st + rel.y * ct);
            float vInertia = clamp((-uPhysics.y * 0.006 - uGyro.y * 0.003) * physAmt, -0.009, 0.009) * hairW;
            sampleUv = clamp(crown + rotRel + vec2(0.0, vInertia), vec2(0.001), vec2(0.999));
        }

        // Lock-screen wake animation (0.0-0.5s closed, 0.5-1.1s vertical eyelid-sweep open)
        // plus natural calm blink every ~5.5 seconds once awake / on Home Screen
        float onLockScreen = step(uLockState, 0.5);
        float wakeClosed = onLockScreen * (1.0 - smoothstep(0.50, 1.10, uScreenOnTime));

        float cycleLen = 5.5;
        float cycleIdx = floor(uTime / cycleLen);
        float cycleT = fract(uTime / cycleLen) * cycleLen;
        mediump float blinkJitter = hash21(vec2(cycleIdx, 7.13));
        float tBlink = 2.4 + 2.0 * blinkJitter;
        float blinkEnv = smoothstep(tBlink - 0.08, tBlink, cycleT)
                       * (1.0 - smoothstep(tBlink + 0.04, tBlink + 0.18, cycleT));
        mediump float lidClosed = max(wakeClosed, blinkEnv * (1.0 - wakeClosed));

        mediump vec4 openTex = texture(uTex0, sampleUv);
        mediump vec3 inkRgb = openTex.rgb;
        charAlpha = openTex.a;

        // Strict pupil-only gyro gaze tracking inside scleraM (0.0 on lashes/lids/frames/cheeks)
        if (scleraM > 0.005 && physAmt > 0.001 && lidClosed < 0.98) {
            vec2 gazeOffset = clamp(
                vec2(uGyro.x, -uGyro.y) * 0.0048 * physAmt * (1.0 - lidClosed),
                vec2(-0.0062, -0.0046),
                vec2(0.0062, 0.0046)
            );
            vec2 shiftedUv = clamp(charUv - gazeOffset, vec2(0.001), vec2(0.999));
            mediump float shiftedSclera = smoothstep(0.60, 0.90, texture(uTex2, shiftedUv).g);
            mediump vec3 shiftedRgb = texture(uTex0, shiftedUv).rgb;
            mediump vec3 movedEye = mix(vec3(0.84), shiftedRgb, shiftedSclera);
            inkRgb = mix(inkRgb, movedEye, scleraM);
        }

        // Vertical eyelid-sweep blend strictly localized by blinkM
        if (blinkM > 0.004 && lidClosed > 0.002) {
            mediump float eyeSpanY = clamp((charUv.y - (0.415 + (charUv.x - 0.39) * 0.19)) * (1.0 / 0.068), 0.0, 1.0);
            mediump float lidLine = mix(-0.22, 1.22, lidClosed);
            mediump float closedBlend = (1.0 - smoothstep(lidLine - 0.18, lidLine + 0.18, eyeSpanY)) * blinkM;
            if (closedBlend > 0.002) {
                mediump vec3 closedRgb = texture(uTex1, charUv).rgb;
                inkRgb = mix(inkRgb, closedRgb, closedBlend);
            }
        }

        if (charAlpha > 0.002) {
            mediump float unlockLift = 1.0 - 0.10 * lockedAmt + 0.09 * pulseAmt;
            mediump vec3 ambientTint = mix(vec3(1.0), mix(pOuterPlasmaColor, pInnerPlasmaColor, 0.55), 0.07);
            mediump float charGain = clamp(1.16 * (0.55 + 0.45 * pBrightness) * unlockLift, 0.48, 1.48);
            mediump vec3 charBase = inkRgb * ambientTint * charGain;
            // Bloom protection: clamp girl base linear luminance <= 0.95 before subtle rim/lens highlights
            mediump float basePeak = max(charBase.r, max(charBase.g, charBase.b));
            if (basePeak > 0.95) {
                charBase *= (0.95 / basePeak);
            }
            charFinal = charBase;

            if (rimM > 0.004 && pRimGlow > 0.001) {
                mediump vec3 rimCol = mix(pOuterPlasmaColor, pInnerPlasmaColor, 0.58);
                mediump float rimGain = pRimGlow * (0.40 + 0.30 * pBrightness) * unlockLift * (0.86 + 0.24 * pulseAmt);
                charFinal += rimCol * (rimM * rimGain * 0.52);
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
    // STAGE 2: RELATIVISTIC GEODESIC BLACK HOLE (MALI-G57 MICRO-OPTIMIZED)
    // =========================================================================
    vec2 pH = vec2(vUv.x * aspect, vUv.y);
    mediump float lockedCalm = 1.0 - 0.14 * lockedAmt;

    // Fixed-center scaling: baseAnchor derives strictly from unscaled baseRs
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
    float gravCoeff = 1.5 * RS * lensAmt;
    float rPhoton = max(RS * 1.05, gravCoeff);
    float rIn = max(RS * 1.12, rPhoton * 1.02);
    float rOut = RS * 6.20 * clamp(pDiskScale, 0.55, 2.00);
    mediump float diskDensity = clamp(pDiskDensity, 0.35, 1.80);
    mediump float plasmaGlow = clamp(pPlasmaGlow, 0.30, 2.20);
    mediump float dopplerAmt = clamp(pDoppler, 0.0, 1.50);
    float swirlRate = motionRate * clamp(pPlasmaSpeed, 0.0, 2.50);

    // Full 2-axis 3D disk orientation + gyro depth (clamped inside +/-78 deg to prevent gimbal lock)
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

    // Conservative analytic early-out with live gravCoeff, live rOut, and D = 16.0
    float rTest = 1.05 * rOut;
    bool skipMarch = false;
    if (rTest < CAM_D && rTest > gravCoeff) {
        float invR2 = 1.0 / (rTest * rTest);
        float gDenom = invR2 - (2.0 * gravCoeff) / (3.0 * rTest * rTest * rTest)
                     + (2.0 * gravCoeff) / (3.0 * CAM_D * CAM_D * CAM_D);
        if (gDenom > 1e-6) {
            float gMax = 1.0 / gDenom;
            skipMarch = (h2 > gMax);
        }
    }

    mediump vec3 finalSpace = vec3(0.0003, 0.0004, 0.0007) * pBrightness;

    if (skipMarch) {
        vec3 pClose = ro - dot(ro, rd) * rd;
        float b = sqrt(max(h2, 1.0));
        float defl = clamp((0.36 * gravCoeff) / max(b * b, 1.0), 0.0, 0.20);
        vec3 starDir = safeNorm(rd - safeNorm(pClose) * defl);
        finalSpace += sampleRichStars(starDir, 1.0, motionRate, minDim);
    } else {
        // Recalibrated Mali-G57 tier budgets (enabled by Sphere-Entry Advance + tight escape)
        int maxSteps = 34;
        float farScale = 0.195;
        float nearScale = 0.180;
        int fbmOctaves = 2;
        if (uQuality <= 0) {
            maxSteps = 22;
            farScale = 0.260;
            nearScale = 0.240;
            fbmOctaves = 2;
        } else if (uQuality >= 2) {
            maxSteps = 48;
            farScale = 0.145;
            nearScale = 0.138;
            fbmOctaves = 3;
        }

        // Analytic Sphere-Entry Advance + Born-integral velocity kick from D=16 to rEntry
        float rEntry = min(CAM_D - 0.25, max(rOut * 1.25, gravCoeff * 5.0));
        vec3 pos = ro;
        vec3 vel = rd;
        float rayDist = 0.0;
        float bEntry = dot(ro, rd);
        float discEntry = bEntry * bEntry - (CAM_D * CAM_D - rEntry * rEntry);
        if (discEntry > 0.0) {
            float s1 = -sqrt(discEntry);
            float tEntry = -bEntry + s1;
            if (tEntry > 0.0) {
                pos = ro + rd * tEntry;
                rayDist = tEntry;
                float invE = 1.0 / rEntry;
                float invD = 1.0 / CAM_D;
                float invE3 = invE * invE * invE;
                float invD3 = invD * invD * invD;
                float dvRd = (gravCoeff * h2 * (1.0 / 3.0)) * (invE3 - invD3);
                float perpInt = s1 * (2.0 * invE + h2 * invE3) - bEntry * (2.0 * invD + h2 * invD3);
                vec3 pCloseE = ro - bEntry * rd;
                vel = rd + rd * dvRd - pCloseE * ((gravCoeff / max(3.0 * h2, 1e-4)) * perpInt);
            }
        }

        // Precomputed squared loop thresholds (zero sqrt/length/safeNorm/shading inside loop)
        float rCapture = max(RS * 1.01, rPhoton * 0.81);
        float rsStop2 = rCapture * rCapture;
        float nearR2 = (RS * 3.8) * (RS * 3.8);
        float escapeR2 = (rEntry * 1.08) * (rEntry * 1.08);
        float gravH2 = -gravCoeff * h2;
        float rInMin2 = (rIn * 0.96) * (rIn * 0.96);
        float rOutMax2 = (rOut * 1.04) * (rOut * 1.04);

        bool absorbed = false;
        float minR2 = 1e12;
        vec3 minClosePt = vec3(0.0, 0.0, 1.0);
        vec3 minVel = vel;

        int hitCount = 0;
        vec3 hitPos0 = vec3(0.0);
        vec3 hitVel0 = vec3(0.0);
        float hitDist0 = 0.0;
        vec3 hitPos1 = vec3(0.0);
        vec3 hitVel1 = vec3(0.0);
        float hitDist1 = 0.0;

        for (int i = 0; i < 48; i++) {
            if (i >= maxSteps) break;

            float r2 = max(dot(pos, pos), 1e-5);
            if (r2 < rsStop2) {
                absorbed = true;
                break;
            }
            if (r2 > escapeR2 && dot(pos, vel) > 0.0) {
                break;
            }

            float invR = inversesqrt(r2);
            float r = r2 * invR;
            float invR2 = invR * invR;

            float ds = max(r * farScale, 0.08);
            if (r2 < nearR2) {
                ds = min(ds, max((r - RS * 0.85) * nearScale, RS * 0.06));
            }

            float dt = ds * inversesqrt(max(dot(vel, vel), 1.0));
            vel += ((gravH2 * (invR2 * invR2 * invR)) * pos) * dt;

            vec3 prevPos = pos;
            vec3 seg = vel * dt;
            pos = prevPos + seg;

            // Analytical segment closest approach (squared, zero sqrt)
            float seg2 = max(dot(seg, seg), 1e-6);
            float tClose = clamp(-dot(prevPos, seg) / seg2, 0.0, 1.0);
            vec3 closePt = prevPos + seg * tClose;
            float segMinR2 = dot(closePt, closePt);
            if (segMinR2 < minR2) {
                minR2 = segMinR2;
                minClosePt = closePt;
                minVel = vel;
            }

            bool segHitsHorizon = (segMinR2 < rsStop2);

            // Record up to 2 front-to-back equatorial crossings; shade AFTER loop to avoid register spill
            if (prevPos.y * pos.y <= 0.0 && hitCount < 2) {
                float denom = prevPos.y - pos.y;
                float tHit = (abs(denom) > 1e-6) ? clamp(prevPos.y / denom, 0.0, 1.0) : 0.5;
                if (!segHitsHorizon || tHit < tClose) {
                    vec3 hitPos = mix(prevPos, pos, tHit);
                    float hitR2 = dot(hitPos.xz, hitPos.xz);
                    if (hitR2 > rInMin2 && hitR2 < rOutMax2) {
                        if (hitCount == 0) {
                            hitPos0 = hitPos;
                            hitVel0 = vel;
                            hitDist0 = rayDist + ds * tHit;
                        } else {
                            hitPos1 = hitPos;
                            hitVel1 = vel;
                            hitDist1 = rayDist + ds * tHit;
                        }
                        hitCount++;
                    }
                }
            }

            if (segHitsHorizon) {
                absorbed = true;
                break;
            }

            rayDist += ds;
        }

        // Post-loop shading (completely hoisted out of geodesic march for zero Mali-G57 register spill)
        mediump float chroma = computePaletteChroma();
        mediump vec3 accum = vec3(0.0);
        mediump float transmittance = 1.0;

        if (hitCount >= 1) {
            float dThetaPx = 1.0 / max(f * res.y, 1.0);
            vec3 rayDir0 = safeNorm(hitVel0);
            float hitR0 = length(hitPos0.xz);
            float bend0 = max(1.0 - dot(rayDir0, rd), 0.0);
            float lensShear0 = 1.0 + 2.4 * bend0 * (hitR0 * (1.0 / RS));
            mediump float fw0 = ((hitDist0 * dThetaPx) / (RS * max(abs(rayDir0.y), 0.14))) * lensShear0;
            mediump vec4 disk0 = shadeDiskHit(
                hitPos0, rayDir0, hitR0, rIn, rOut, fbmOctaves, swirlRate,
                diskDensity, plasmaGlow, dopplerAmt, lockedCalm, pulseAmt, fw0, chroma
            );
            mediump float crossW0 = clamp(0.46 / max(abs(rayDir0.y), 0.22), 0.46, 1.75);
            accum += transmittance * disk0.rgb * (crossW0 * 0.84);
            transmittance *= (1.0 - clamp(disk0.a * crossW0, 0.0, 0.96));

            mediump float minTrans = (uQuality <= 0) ? 0.12 : 0.06;
            if (hitCount >= 2 && transmittance > minTrans) {
                vec3 rayDir1 = safeNorm(hitVel1);
                float hitR1 = length(hitPos1.xz);
                float bend1 = max(1.0 - dot(rayDir1, rd), 0.0);
                float lensShear1 = 1.0 + 2.4 * bend1 * (hitR1 * (1.0 / RS));
                mediump float fw1 = ((hitDist1 * dThetaPx) / (RS * max(abs(rayDir1.y), 0.14))) * lensShear1;
                mediump vec4 disk1 = shadeDiskHit(
                    hitPos1, rayDir1, hitR1, rIn, rOut, fbmOctaves, swirlRate,
                    diskDensity, plasmaGlow, dopplerAmt, lockedCalm, pulseAmt, fw1, chroma
                );
                mediump float crossW1 = clamp(0.46 / max(abs(rayDir1.y), 0.22), 0.46, 1.75);
                accum += transmittance * disk1.rgb * (crossW1 * 0.84);
                transmittance *= (1.0 - clamp(disk1.a * crossW1, 0.0, 0.96));
            }
        }

        finalSpace = accum;

        // Razor-thin inner double photon ring, tight corona bridge & occluded near-core starfield
        if (!absorbed) {
            float minR = sqrt(minR2);
            mediump float minDoppler = dot(safeNorm(vec3(minClosePt.z, 0.0, -minClosePt.x)), -safeNorm(minVel));
            mediump float ringDist = max(minR - rPhoton, 0.0) * (1.0 / RS);
            mediump float innerEdge = exp(-ringDist * ((uQuality >= 2) ? 46.0 : 38.0));
            mediump float secondEdge = exp(-abs(ringDist - 0.085) * 38.0) * 0.34;
            mediump float coronaBridge = exp(-ringDist * 7.2) * 0.14;

            mediump float ringDoppler = clamp(1.0 + 0.26 * minDoppler * dopplerAmt, 0.58, 1.48);
            mediump float pulseShimmer = 1.0 + pulseAmt * 0.40;
            mediump vec3 photonCol = plasmaPalette(0.98, chroma);
            mediump vec3 bridgeCol = plasmaPalette(0.58, chroma);
            mediump float ringScale = pBrightness * plasmaGlow * ringDoppler * lockedCalm * pulseShimmer;
            finalSpace += transmittance
                        * (photonCol * (innerEdge * 1.75 + secondEdge * 0.62) + bridgeCol * coronaBridge)
                        * ringScale;

            if (transmittance > 0.02) {
                mediump float starOcc = smoothstep(0.22, 1.45, ringDist);
                mediump float lensFade = 1.0 - smoothstep(0.55 * rOut, 1.05 * rOut, minR);
                vec3 pClose = ro - dot(ro, rd) * rd;
                float b = sqrt(max(h2, 1.0));
                vec3 weakDir = safeNorm(rd - safeNorm(pClose) * clamp((0.36 * gravCoeff) / max(b * b, 1.0), 0.0, 0.20));
                vec3 starDir = safeNorm(mix(weakDir, safeNorm(vel), float(lensFade) * 0.45));
                finalSpace += transmittance * (
                    vec3(0.0003, 0.0004, 0.0007) * pBrightness
                    + sampleRichStars(starDir, starOcc, motionRate, minDim)
                );
            }
        }
    }

    // Direct composite of foreground girl over relativistic disk
    mediump vec3 color = mix(finalSpace, charFinal, charAlpha);
    color = clamp(max(color, vec3(0.0)), vec3(0.0), vec3(24.0));
    fragColor = vec4(color, 1.0);
}
