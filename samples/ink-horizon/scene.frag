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

float hash31(vec3 p3) {
    p3 = fract(p3 * 0.1031);
    p3 += dot(p3, p3.zyx + 31.32);
    return fract((p3.x + p3.y) * p3.z);
}

vec3 hash33(vec3 p3) {
    p3 = fract(p3 * vec3(0.1031, 0.1030, 0.0973));
    p3 += dot(p3, p3.yxz + 33.33);
    return fract((p3.xxy + p3.yxx) * p3.zyx);
}

// Smooth quintic 3D value noise (zero textures, zero sin hashes, silky C^2 continuity)
float noise3(vec3 p) {
    vec3 i = floor(p);
    vec3 f = fract(p);
    vec3 u = f * f * f * (f * (f * 6.0 - 15.0) + 10.0);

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

// Quality-adaptive silky filament FBM (2 octaves Battery, 3 octaves Balanced/Ultra; zero splatter)
float silkFbm3(vec3 p) {
    float v = noise3(p) * 0.62;
    vec3 q = p * 2.04 + vec3(13.7, -9.2, 5.4);
    v += noise3(q) * 0.28;
    if (uQuality >= 1) {
        v += noise3(q * 2.08 + vec3(-7.3, 11.1, -6.5)) * 0.14;
        return v * 0.9615;
    }
    return v * 1.111;
}

float motionSpeed(int preset) {
    if (preset <= 0) return 0.06;
    if (preset == 1) return 0.34;
    if (preset == 2) return 0.78;
    return 1.42;
}

// Chroma-preserving 4-stop plasma ramp (deep outer -> vivid outer -> saturated electric mid -> crisp hot core)
// Preserves rich royal-violet / electric-blue / ice-cyan separation under ACES Hill + Dual-Kawase bloom.
vec3 plasmaPalette(float temp) {
    float t = clamp(temp, 0.0, 1.0);
    vec3 outerSafe = max(pOuterPlasmaColor, vec3(1e-4));
    vec3 innerSafe = max(pInnerPlasmaColor, vec3(1e-4));

    vec3 deepOuter = pow(outerSafe, vec3(1.42)) * 0.78;
    vec3 vividOuter = pow(outerSafe, vec3(1.08)) * 1.08;
    // Chroma-boosted electric mid-stop (yields saturated cobalt-azure in VoidViolet, silver in Monochrome, amber in EclipseGold)
    vec3 midElectric = pow(mix(outerSafe, innerSafe, 0.50), vec3(1.62)) * 1.42;
    vec3 brightSky = mix(midElectric, innerSafe, 0.62);
    vec3 hotCore = mix(innerSafe, vec3(1.0), 0.30);

    vec3 c0 = mix(deepOuter, vividOuter, smoothstep(0.0, 0.36, t));
    vec3 c1 = mix(c0, midElectric, smoothstep(0.32, 0.64, t));
    vec3 c2 = mix(c1, brightSky, smoothstep(0.60, 0.86, t));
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
    // 4th fine deep-space stardust layer on Ultra (Snapdragon 8 Elite / Adreno 825)
    if (uQuality >= 2) {
        vec3 d3 = safeNorm(mat3( 0.48,  0.64, -0.60, -0.60,  0.64,  0.48,  0.64,  0.42,  0.64) * dir);
        stars += starLayer3D(d3, 168.0, 0.885, 0.0012, 129.7, tw * 0.65, minDim) * 0.52;
    }
    return stars * pBrightness * occ;
}

// Fast analytic ray-sphere intersection returning (tNear, tFar); tNear > tFar on miss.
vec2 intersectSphere(vec3 ro, vec3 rd, vec3 center, float radius) {
    vec3 oc = ro - center;
    float b = dot(oc, rd);
    float c = dot(oc, oc) - radius * radius;
    float h = b * b - c;
    if (h < 0.0) {
        return vec2(1e6, -1e6);
    }
    float s = sqrt(h);
    return vec2(-b - s, -b + s);
}

// Evaluates volumetric plasma density (x), color temperature (y), and optical opacity (z) at 3D point P.
// Zero atan2 polar seams: uses continuous unit-circle rotated vector embedding + 3D curved manifold coordinates.
vec3 evaluatePlasma3D(
    vec3 P,
    float rH,
    float dScale,
    float flowRing,
    float flowPlume
) {
    float rXY2 = dot(P.xy, P.xy);
    float rXY = sqrt(rXY2 + 1e-8);
    float r3 = sqrt(rXY2 + P.z * P.z + 1e-8);
    vec2 uDir = P.xy / rXY;

    // -------------------------------------------------------------------------
    // PART 1: 3D Cupped Multi-Shell Wrapping Accretion Arc (Left, Bottom, Lower-Right)
    // -------------------------------------------------------------------------
    float ringDens = 0.0;
    float ringTemp = 0.0;

    float dSphere = r3 - rH;
    // Slightly wider luminous sweep along lower-left and lower-right; tighter sleek arc on upper-left
    float lowerWeight = smoothstep(0.42, -0.60, uDir.y);
    float rightSweep = smoothstep(-0.30, 0.72, uDir.x) * smoothstep(0.45, -0.25, uDir.y);
    float ringW = (0.47 + 0.14 * lowerWeight + 0.10 * rightSweep) * dScale * mix(1.0, rH, 0.30);
    float uRad = dSphere / max(ringW, 1e-4);

    if (dSphere > -0.04 * rH && uRad < 1.38) {
        // Warped 3D cupped mid-surface: upper-right tilts behind sphere, lower-left arcs slightly forward
        float zRing = clamp(-0.18 * P.x - 0.22 * P.y, -0.48 * rH, 0.38 * rH);
        vec2 jDiff = P.xy - vec2(-0.34, -0.92) * rH;
        zRing += 0.20 * dScale * exp(-dot(jDiff, jDiff) / max(0.70 * rH * rH, 0.20));
        float dz = P.z - zRing;

        // Three distinct volumetric depth shells so uGyro tilt reveals genuine 3D thickness & parallax
        float invSigInner = 1.0 / max(0.068 * dScale, 0.035);
        float invSigMid   = 1.0 / max(0.145 * dScale, 0.07);
        float invSigOuter = 1.0 / max(0.245 * dScale, 0.10);

        float zInner = exp(-0.5 * dz * dz * invSigInner * invSigInner);
        float zMid   = exp(-0.5 * dz * dz * invSigMid * invSigMid);
        float zOuter = exp(-0.5 * dz * dz * invSigOuter * invSigOuter);

        // Seam-free continuous unit-circle rotation (ZERO atan2 polar seam across 360 deg)
        float spAngle = 0.85 * log(max(r3 / max(rH, 0.15), 1.0)) - flowRing;
        float ca = cos(spAngle);
        float sa = sin(spAngle);
        vec2 uRot = vec2(uDir.x * ca - uDir.y * sa, uDir.x * sa + uDir.y * ca);

        // Crisp concentric braided silk harp-strings (high ridge-to-trough contrast, zero noise gravel)
        float fNoise = silkFbm3(vec3(uRot * 1.45, uRad * 2.6 + P.z * 0.65));
        float rWarp = uRad + (fNoise - 0.5) * 0.11;

        float w1 = 0.5 + 0.5 * sin(rWarp * 36.0 + fNoise * 4.8);
        float w2 = 0.5 + 0.5 * sin(rWarp * 76.0 - fNoise * 4.2);
        float fibDetail = pow(w1, 2.2) * 0.62 + pow(w2, 2.6) * 0.38;
        if (uQuality >= 2) {
            float w3 = 0.5 + 0.5 * sin(rWarp * 124.0 + silkFbm3(vec3(uRot * 2.4, rWarp * 4.0)) * 3.8);
            fibDetail = fibDetail * 0.78 + pow(w3, 2.6) * 0.22;
        }
        float streakMod = 0.58 + 0.42 * silkFbm3(vec3(uRot * 1.8 + vec2(3.1, -2.4), rWarp * 4.2));
        float silk = mix(0.11, 1.0, fibDetail) * streakMod;

        // Fade upper-right quadrant behind horizon while keeping left (11:00..8:00), bottom, and right (5:30..2:30) lush
        float urFade = 1.0 - smoothstep(0.32, 0.86, dot(uDir, normalize(vec2(0.52, 0.85))));
        float innerCut = smoothstep(-0.015, 0.038, uRad);
        float outerCut = 1.0 - smoothstep(0.76, 1.32, uRad);

        // Razor-tight hot cyan-white inner lip, lush electric-blue braided band, rich royal-violet outer silk sheath
        float shellCore  = zInner * exp(-max(uRad, 0.0) * 8.2) * (0.74 + 0.36 * lowerWeight) * mix(0.50, 1.0, w1);
        float shellMid   = zMid   * smoothstep(0.015, 0.13, uRad) * exp(-pow((uRad - 0.26) / 0.30, 2.0)) * silk;
        float shellOuter = zOuter * smoothstep(0.16, 0.40, uRad) * exp(-pow((uRad - 0.64) / 0.40, 2.0)) * silk;

        float arcEnv = innerCut * outerCut * urFade * (0.72 + 0.42 * lowerWeight);
        float dCore  = shellCore  * arcEnv * 1.25;
        float dMid   = shellMid   * arcEnv * 1.32;
        float dOuter = shellOuter * arcEnv * 1.28;

        ringDens = dCore + dMid + dOuter;
        if (ringDens > 1e-4) {
            ringTemp = (dCore * 0.94 + dMid * (0.50 + 0.26 * w1) + dOuter * (0.14 + 0.18 * fibDetail))
                     / max(ringDens, 1e-4);
        }
    }

    // -------------------------------------------------------------------------
    // PART 2 & PART 3: 3D Front-Crossing Filament Stream + Sweeping Nested Hairpin Vortex Plume
    // -------------------------------------------------------------------------
    float plumeDens = 0.0;
    float plumeTemp = 0.0;

    // Junction point at ~7:15 o'clock where the steep front-crossing stream meets the lower-left rim
    vec2 pJ = vec2(-0.54, -0.84) * rH;
    // Steep graceful axis matching target_ref.jpg so the tapered plume stays cleanly framed inside 9:20 portrait!
    vec2 axisDown  = vec2(-0.245, -0.9695);
    vec2 axisRight = vec2( 0.9695, -0.245);

    vec2 rel = P.xy - pJ;
    float s = dot(rel, axisDown);
    float n = dot(rel, axisRight);

    float sMax = 2.75 * dScale;
    float sMin = -2.35 * rH - 0.55 * dScale;

    if (s > sMin && s < sMax && n > -1.05 * dScale && n < 1.55 * dScale) {
        // Gentle graceful S-curve spine:
        // - Above junction (s < 0): rises smoothly across front-left of black sphere with a clean dark crescent gap
        // - Below junction (s > 0): bends subtly down-left, dissolving organically inside the left half of 9:20
        float sPos = max(s, 0.0);
        float sNeg = max(-s, 0.0);
        float nCurve = -0.022 * (sPos * sPos) / max(dScale, 0.5)
                     + 0.036 * (sNeg * sNeg) / max(rH, 0.45);
        float nRel = n - nCurve;

        // 3D depth curve of the front-crossing stream & vortex plume (strictly in front of black sphere)
        float zFrontArch = rH * (0.74 + 0.38 * exp(-pow((s + 0.82 * rH) / max(0.95 * rH, 0.35), 2.0)));
        float zPlumeSweep = zFrontArch + 0.24 * dScale * smoothstep(0.0, 2.2 * dScale, sPos)
                          - 0.11 * abs(nRel);
        float dzP = P.z - zPlumeSweep;

        // ---- 2A. Steep Upper-Left Front-Crossing Stream (s <= 0.42 * dScale) ----
        float crossDens = 0.0;
        float crossTemp = 0.0;
        float crossSpan = (1.0 - smoothstep(0.04 * dScale, 0.48 * dScale, s))
                        * smoothstep(sMin, sMin + 0.45 * rH, s);
        if (crossSpan > 0.002) {
            // Sleek asymmetric cross-section matching target_ref.jpg:
            // Razor-crisp bright cyan-white spine on the right, fine parallel blue & royal-violet strands trailing left
            float cShift = 0.048 * dScale;
            float uR = (nRel - cShift) / max(0.088 * dScale, 0.04);
            float uL = (nRel + 0.055 * dScale) / max(0.22 * dScale, 0.075);

            float cNoise = silkFbm3(vec3(nRel * 5.0, s * 0.95 - flowPlume * 1.15, dzP * 2.0));
            float cw1 = 0.5 + 0.5 * sin((nRel / max(dScale, 0.4)) * 58.0 + cNoise * 4.5);
            float cw2 = 0.5 + 0.5 * sin((nRel / max(dScale, 0.4)) * 116.0 - cNoise * 3.8);
            float cSilk = mix(0.14, 1.0, pow(cw1, 2.1) * 0.64 + pow(cw2, 2.5) * 0.36)
                        * (0.62 + 0.38 * cNoise);

            float invZC  = 1.0 / max(0.085 * dScale, 0.04);
            float invZCW = 1.0 / max(0.175 * dScale, 0.07);
            float zC  = exp(-0.5 * dzP * dzP * invZC * invZC);
            float zCW = exp(-0.5 * dzP * dzP * invZCW * invZCW);

            float rightClip = 1.0 - smoothstep(0.03 * dScale, 0.13 * dScale, nRel - cShift);
            float hotRib = zC * exp(-uR * uR * 2.2) * rightClip * mix(0.55, 1.0, cw1);
            float midRib = zC * exp(-pow((nRel + 0.015 * dScale) / max(0.115 * dScale, 0.05), 2.0)) * rightClip * cSilk;
            float outerViolet = zCW * exp(-uL * uL * 1.35) * smoothstep(0.09 * dScale, -0.05 * dScale, nRel) * cSilk;

            float jBoost = 0.86 + 0.32 * exp(-pow(s / max(0.60 * rH, 0.28), 2.0));
            float dcHot = hotRib * crossSpan * jBoost * 1.32;
            float dcMid = midRib * crossSpan * jBoost * 1.24;
            float dcOut = outerViolet * crossSpan * jBoost * 1.22;

            crossDens = dcHot + dcMid + dcOut;
            if (crossDens > 1e-4) {
                crossTemp = (dcHot * 0.94 + dcMid * 0.58 + dcOut * 0.16) / max(crossDens, 1e-4);
            }
        }

        // ---- 2B. Sweeping Down-Left Nested Hairpin Vortex Plume + Right Spillway Fillet ----
        float vortDens = 0.0;
        float vortTemp = 0.0;
        float plumeSpan = smoothstep(-0.34 * dScale, 0.12 * dScale, s)
                        * (1.0 - smoothstep(sMax * 0.70, sMax, s));
        if (plumeSpan > 0.002) {
            float sNorm = clamp(sPos / max(sMax, 1e-4), 0.0, 1.0);

            // Concave spillway funnel on the right side near the junction (merges lower wrapping arc into plume!)
            float rightMask = smoothstep(-0.08 * dScale, 0.32 * dScale, nRel);
            float spillwayFlare = 0.62 * dScale * exp(-pow((s - 0.06 * dScale) / max(0.38 * dScale, 0.16), 2.0)) * rightMask;
            float halfW = mix(0.38, 0.10, smoothstep(0.0, 0.96, sNorm)) * dScale + spillwayFlare;
            float uN = nRel / max(halfW, 1e-4);

            // Nested parabolic hairpin loop coordinate: level sets trace crisp concentric U/V vortex loops!
            float hairpinBase = uN * uN * 0.78 + sNorm * 0.96;

            float pNoise1 = silkFbm3(vec3(uN * 1.45, s * 0.92 - flowPlume, dzP * 1.8));
            float pNoise2 = silkFbm3(vec3(uN * 2.7 + 5.2, s * 1.65 - flowPlume * 1.35, dzP * 2.6));
            float hairpinW = hairpinBase + (pNoise1 - 0.5) * 0.14;

            // High-contrast silky nested hairpin ribbons (distinct glowing U-loops separated by deep violet troughs)
            float hw1 = 0.5 + 0.5 * sin(hairpinW * 34.0 + pNoise1 * 4.2);
            float hw2 = 0.5 + 0.5 * sin(hairpinW * 70.0 - pNoise2 * 3.6);
            float hDetail = pow(hw1, 2.25) * 0.64 + pow(hw2, 2.6) * 0.36;
            if (uQuality >= 2) {
                float hw3 = 0.5 + 0.5 * sin(hairpinW * 112.0 + pNoise2 * 3.4);
                hDetail = hDetail * 0.78 + pow(hw3, 2.6) * 0.22;
            }
            float hSilk = mix(0.10, 1.0, hDetail) * (0.56 + 0.44 * pNoise2);

            // 3D multi-shell depth thickness across the vortex plume
            float invZPIn  = 1.0 / max(0.088 * dScale, 0.045);
            float invZPMid = 1.0 / max(0.165 * dScale, 0.075);
            float invZPOut = 1.0 / max(0.265 * dScale, 0.105);
            float zPIn  = exp(-0.5 * dzP * dzP * invZPIn * invZPIn);
            float zPMid = exp(-0.5 * dzP * dzP * invZPMid * invZPMid);
            float zPOut = exp(-0.5 * dzP * dzP * invZPOut * invZPOut);

            // Crisp bright nested white-cyan inner hairpin loops (never bloated into a solid white blob)
            float loopInner = zPIn  * exp(-pow(max(hairpinW - 0.08, 0.0) / 0.32, 2.0)) * mix(0.24, 1.0, pow(hw1, 1.7));
            // Saturated electric-blue middle nested hairpin loops
            float loopMid   = zPMid * exp(-pow((hairpinW - 0.38) / 0.30, 2.0)) * hSilk;
            // Deep royal-violet outer nested loops + ethereal dissolving tail wisps
            float loopOuter = zPOut * exp(-pow((hairpinW - 0.72) / 0.36, 2.0)) * hSilk;
            float tailWisp  = zPOut * smoothstep(0.48, 0.90, sNorm) * exp(-uN * uN * 1.45)
                            * smoothstep(0.32, 0.80, pNoise1 * 0.55 + pNoise2 * 0.45) * 0.76;

            float dvIn  = loopInner * plumeSpan * 1.38;
            float dvMid = loopMid   * plumeSpan * 1.42;
            float dvOut = (loopOuter + tailWisp) * plumeSpan * 1.36;

            vortDens = dvIn + dvMid + dvOut;
            if (vortDens > 1e-4) {
                vortTemp = (dvIn * 0.91 + dvMid * (0.48 + 0.26 * hw1) + dvOut * (0.14 + 0.16 * hDetail))
                         / max(vortDens, 1e-4);
            }
        }

        // Energy-conserving silky union of crossing stream & hairpin plume (zero whiteout bloating)
        plumeDens = max(crossDens, vortDens) + 0.36 * min(crossDens, vortDens);
        if (plumeDens > 1e-4) {
            plumeTemp = (crossDens * crossTemp + vortDens * vortTemp) / max(crossDens + vortDens, 1e-4);
        }
    }

    // Energy-conserving union of wrapping accretion arc + crossing stream / vortex plume
    float totalDens = max(ringDens, plumeDens) + 0.30 * min(ringDens, plumeDens);
    if (totalDens <= 1e-4) {
        return vec3(0.0);
    }
    float totalTemp = (ringDens * ringTemp + plumeDens * plumeTemp) / max(ringDens + plumeDens, 1e-4);
    // Subtle luminous warmth strictly at the tight inner lower-left confluence rim
    float junctionBoost = exp(-dot(P.xy - vec2(-0.50, -0.88) * rH, P.xy - vec2(-0.50, -0.88) * rH) / max(0.20 * rH * rH, 0.08));
    totalTemp = clamp(totalTemp + junctionBoost * 0.10, 0.0, 1.0);
    float opacity = clamp(totalDens * 0.82, 0.0, 1.0);
    return vec3(totalDens, totalTemp, opacity);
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

        // Root-pivoted rigid-pendulum hair sway anchored at the crown.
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
    // STAGE 2: TRUE 3D ORBITAL CAMERA, 3D STARFIELD & VOLUMETRIC PLASMA BLACK HOLE
    // =========================================================================
    vec2 halfExt = 0.5 * (res / minDim);
    vec2 pScreen = (vUv - 0.5) * (res / minDim);
    float lockedCalm = 1.0 - 0.14 * lockedAmt;

    // Independent user controls: black sphere radius & plasma/plume spread
    float rH = clamp(pCoreSize, 0.60, 1.45);
    float dScale = clamp(pDiskScale, 0.70, 1.55);

    // Off-axis 3D orbital camera anchored cleanly in upper-right (portrait) / upper-center-left (landscape)
    // Target black sphere ~17.5% smaller than target_ref.jpg (rScreen ~= 0.348 portrait, 0.306 landscape at default 1.0)
    vec2 portraitAnchor = vec2(0.225, halfExt.y - 0.135);
    vec2 landscapeAnchor = vec2(-0.10, 0.45);
    vec2 bhAnchor = mix(portraitAnchor, landscapeAnchor, landMix);
    vec2 sensorAnchor = bhAnchor - camPan * 0.30;

    float camDist = clamp(pCameraDistance, 6.5, 14.0) * (1.0 - 0.045 * lockedAmt + 0.022 * pulseAmt);
    float D = camDist * 0.72;
    float focalLen = mix(2.279, 2.004, landMix);

    // Real 3D orbital gyroscope rotation around stationary 3D black hole at (0, 0, 0)
    float orbitYaw = uGyro.x * 0.42 + scrollOff * 0.18 - 0.12 * lockedAmt;
    float orbitPitch = clamp(uGyro.y * 0.34 - 0.08 * lockedAmt, -0.46, 0.46);
    float cy = cos(orbitYaw);
    float sy = sin(orbitYaw);
    float cp = cos(orbitPitch);
    float sp = sin(orbitPitch);

    // Camera position orbiting sphere of radius D (Z+ toward viewer, X+ right, Y+ up)
    vec3 ro = D * vec3(-sy * cp, -sp, cy * cp);
    vec3 camFwd = safeNorm(-ro);
    vec3 camRight = safeNorm(cross(camFwd, vec3(0.0, 1.0, 0.0)));
    vec3 camUp = cross(camRight, camFwd);

    vec2 qCam = pScreen - sensorAnchor;
    vec3 rd = safeNorm(camRight * qCam.x + camUp * qCam.y + camFwd * focalLen);

    // Exact 3D ray intersection with pitch-black spherical Event Horizon |P| = rH
    float bSph = dot(ro, rd);
    float cSph = dot(ro, ro) - rH * rH;
    float discSph = bSph * bSph - cSph;
    float tClosest = max(-bSph, 0.0);
    vec3 pClosest = ro + rd * tClosest;
    float rMin3D = length(pClosest);

    // Anti-aliased ~1.5px 3D horizon silhouette mask
    float pxWorld = D / max(focalLen * minDim, 1.0);
    float hitHorizon = 1.0 - smoothstep(rH - 1.4 * pxWorld, rH + 1.4 * pxWorld, rMin3D);
    float tHorizon = (discSph > 0.0) ? max(-bSph - sqrt(discSph), 0.0) : 1e6;

    // ---- 2A. Deep 360-Degree Sub-Pixel Anti-Aliased 3D Starfield with Gravitational Deflection ----
    float lensDeflect = 0.085 * rH * rH / max(rMin3D * rMin3D, rH * rH * 0.95);
    vec3 starDir = safeNorm(rd - safeNorm(pClosest + vec3(1e-5)) * lensDeflect);
    float starOcc = 1.0 - hitHorizon;
    vec3 spaceCol = vec3(0.0004, 0.0005, 0.0009) * pBrightness
                  + sampleRichStars(starDir, starOcc, motionRate, minDim);

    // ---- 2B. Conservative 3D Bounding-Volume Early-Out + Tight Z-Slab Clipping ----
    vec2 hitA = intersectSphere(ro, rd, vec3(0.0), rH + 1.15 * dScale);
    vec2 hitB = intersectSphere(ro, rd, vec3(-0.74 * dScale - 0.42 * rH, -1.78 * dScale - 0.55 * rH, 0.72 * rH + 0.14 * dScale), 2.25 * dScale + 0.45 * rH);

    float tNear = min(hitA.x, hitB.x);
    float tFar = max(hitA.y, hitB.y);

    // Intersect with the tight 3D z-slab enclosing all plasma shells so every raymarch step lands inside plasma!
    float zSlabMin = -0.68 * rH - 0.48 * dScale;
    float zSlabMax =  1.28 * rH + 0.55 * dScale;
    if (abs(rd.z) > 1e-4) {
        float tz0 = (zSlabMin - ro.z) / rd.z;
        float tz1 = (zSlabMax - ro.z) / rd.z;
        tNear = max(tNear, min(tz0, tz1));
        tFar = min(tFar, max(tz0, tz1));
    }
    bool hasBound = (tNear < tFar) && (tFar > 0.0);

    // Protected bottom-right sanctuary mask around the girl (zero plasma behind her head across all aspects/sliders)
    vec2 girlHeadUv = charOrigin + vec2(0.50 * charW, 0.62 * charH);
    vec2 girlRel = (vUv - girlHeadUv) / max(vec2(charW * 0.56, charH * 0.60), vec2(0.05));
    float sanctuaryMask = smoothstep(0.95, 1.45, length(max(abs(girlRel) - vec2(0.15, 0.10), vec2(0.0))));
    float brCorner = smoothstep(-0.08, 0.24, (girlHeadUv.x - vUv.x) / max(charW, 0.1) + (vUv.y - (charOrigin.y + charH * 1.02)) / max(charH, 0.1));
    sanctuaryMask = min(sanctuaryMask, clamp(brCorner + 0.15, 0.0, 1.0));

    vec3 plasmaAccum = vec3(0.0);
    float plasmaTrans = 1.0;

    if (hasBound && sanctuaryMask > 0.004) {
        // Clip volumetric ray interval to front of 3D event horizon sphere when ray hits the black core!
        float tStart = max(tNear, 0.05);
        float tEnd = (discSph > 0.0) ? min(tFar, tHorizon) : tFar;

        // Quality-scaled volumetric step count (tight z-slab gives ~3x denser slicing & zero dither grain!)
        int stepCount = (uQuality == 0) ? 14 : ((uQuality == 1) ? 20 : 28);
        float invSteps = 1.0 / float(stepCount);

        float flowRing = mod(uTime * 0.24 * motionRate, TAU);
        float flowPlume = mod(uTime * 0.58 * motionRate, 100.0);

        // Interleaved gradient noise per-pixel ray jitter eliminates volumetric slicing bands
        float jitter = fract(52.9829189 * fract(dot(gl_FragCoord.xy, vec2(0.06711056, 0.00583715))));

        if (tEnd > tStart + 1e-4) {
            float dt = (tEnd - tStart) * invSteps;
            float t = tStart + jitter * dt;

            for (int i = 0; i < 28; i++) {
                if (i >= stepCount || plasmaTrans < 0.04) {
                    break;
                }
                vec3 P = ro + rd * t;
                vec3 sampleVol = evaluatePlasma3D(P, rH, dScale, flowRing, flowPlume);
                float dens = sampleVol.x * sanctuaryMask;
                if (dens > 0.002) {
                    vec3 emitCol = plasmaPalette(sampleVol.y);
                    // Calibrated chroma-preserving HDR radiance (rich violet/blue fibers, crisp white-cyan bloom on spines)
                    float stepAlpha = 1.0 - exp(-dens * dt * 1.55);
                    float tempBoost = mix(0.76, 1.62, pow(sampleVol.y, 1.65));
                    plasmaAccum += plasmaTrans * emitCol * dens * dt * tempBoost * 1.38;
                    plasmaTrans *= (1.0 - stepAlpha * sampleVol.z * 0.65);
                }
                t += dt;
            }
        }

        // ---- 2C. Razor-Crisp 3D Spherical Grazing Photon-Ring Rim (Strictly Outside Event Horizon) ----
        float rimDist = max(rMin3D - rH, 0.0);
        vec2 closestDir = pClosest.xy / max(length(pClosest.xy), 1e-4);
        float rimArcWeight = smoothstep(0.45, -0.50, closestDir.y) * 0.72
                           + smoothstep(0.40, -0.65, closestDir.x) * 0.52;
        float rimUrCut = 1.0 - smoothstep(0.35, 0.85, dot(closestDir, normalize(vec2(0.55, 0.84))));
        float rimCore = exp(-rimDist / max(0.015 * rH, 0.007)) * (1.0 - hitHorizon) * rimArcWeight * rimUrCut;
        float rimGlow = exp(-rimDist / max(0.055 * rH, 0.022)) * (1.0 - hitHorizon) * rimArcWeight * rimUrCut * 0.30;

        // Subtle animated photon-ring shimmer on Ultra tier (uQuality == 2)
        float ultraShimmer = 1.0;
        if (uQuality >= 2) {
            float shimAngle = flowRing * 1.5;
            vec2 sRot = vec2(closestDir.x * cos(shimAngle) - closestDir.y * sin(shimAngle),
                             closestDir.x * sin(shimAngle) + closestDir.y * cos(shimAngle));
            ultraShimmer = 0.88 + 0.24 * noise3(vec3(sRot * 3.6, uTime * 0.35 * motionRate));
        }

        vec3 photonCol = plasmaPalette(0.96) * (rimCore * 2.15 * ultraShimmer)
                       + plasmaPalette(0.66) * (rimGlow * 1.05);
        plasmaAccum += photonCol * sanctuaryMask;
    }

    // ---- 2D. Calibrated HDR Composite (Pitch-Black Sphere Occlusion + Volumetric Plasma + 3D Stars) ----
    float brightGain = pBrightness * lockedCalm * (1.0 + 0.20 * pulseAmt);
    vec3 finalSpace = spaceCol * mix(1.0, plasmaTrans, 0.88) + plasmaAccum * brightGain;

    // Soft anti-aliased composite on character silhouette fringe
    vec3 color = mix(finalSpace, charFinal, charAlpha);
    color = clamp(max(color, vec3(0.0)), vec3(0.0), vec3(24.0));
    fragColor = vec4(color, 1.0);
}
