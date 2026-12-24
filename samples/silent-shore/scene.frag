#version 300 es
precision mediump float;
precision mediump int;

// ---- Vitro engine uniforms ----
uniform highp float uTime;
uniform highp vec2  uResolution;
uniform vec2  uGyro;
uniform vec2  uPhysics;
uniform float uScroll;
uniform float uLockState;
uniform float uUnlockPulse;
uniform int   uQuality;

// ---- v1.1 slot textures ----
uniform sampler2D uTex0; // bg.webp      (1152x1664 sRGB RGBA: opaque RGB sky/ocean, zero premultiply loss)
uniform sampler2D uTex1; // pier.webp    (1205x931  sRGB RGBA: rigid pier with clean planks under tail)
uniform sampler2D uTex2; // cat.webp     (293x449   sRGB RGBA: cat sprite with wide tail pad & soft whiskers)
uniform sampler2D uTex3; // catmask.webp (293x449   linear RGBA: R=breath, G=earL, B=tail, A=earR)

// ---- Package params (exact match with manifest.json) ----
uniform float pStarTwinkle;
uniform float pStarDensity;
uniform float pSkyBrightness;
uniform float pMoonReflection;
uniform float pWaveSpeed;
uniform float pWaveStrength;
uniform float pGyroStrength;
uniform float pShakeResponse;
uniform float pCatMotion;
uniform int   pMotionPreset;
uniform float pExposure;

in vec2 vUv;
out vec4 fragColor;

// ---- Artwork layout constants (from tools/layout.json, top-down UV: v=0 top, v=1 bottom) ----
const float ART_ASPECT = 1512.0 / 2688.0;
const float HORIZON_V  = 0.560640;
const float BG_TOP_V   = 0.187500;
const float BG_INV_H   = 1.0 / (1.0 - 0.187500);
const vec4  PIER_RECT  = vec4(0.101190, 0.653646, 0.898148, 1.000000);
const vec4  CAT_RECT   = vec4(0.417989, 0.570312, 0.611772, 0.737351);
const vec2  CAT_SIZE   = vec2(CAT_RECT.z - CAT_RECT.x, CAT_RECT.w - CAT_RECT.y);
const vec2  PIER_SIZE  = vec2(PIER_RECT.z - PIER_RECT.x, PIER_RECT.w - PIER_RECT.y);
const vec2  TAIL_ROOT_LOCAL = vec2(0.44369, 0.61693);
const vec2  HEAD_PIVOT_LOCAL = vec2(0.42321, 0.24053);
const float CAT_ASPECT = 293.0 / 449.0;
const highp float TAU = 6.2831853;

float hash21(vec2 p) {
    vec3 p3 = fract(vec3(p.xyx) * 0.1031);
    p3 += dot(p3, p3.yzx + 33.33);
    return fract((p3.x + p3.y) * p3.z);
}

// One-layer crisp twinkling procedural starfield (zero loops, dot-product hash only)
float starLayer(highp vec2 uv, float scale, float densityThresh, float phase, float twinkleAmt) {
    highp vec2 g = uv * scale;
    highp vec2 id = floor(g);
    vec2 f = vec2(fract(g) - 0.5);
    float h = hash21(vec2(id));
    if (h < densityThresh) return 0.0;
    float h2 = hash21(vec2(id) + vec2(17.3, 41.9));
    vec2 jitter = (vec2(h2, fract(h2 * 13.7)) - 0.5) * 0.68;
    float d2 = dot(f - jitter, f - jitter);
    float mag = (h - densityThresh) / max(1.0 - densityThresh, 1e-3);
    float core = smoothstep(0.018 + mag * 0.022, 0.001, d2);
    float tw = 1.0 + sin(phase + h * TAU * 3.0) * 0.45 * twinkleAmt;
    return core * (0.28 + 0.95 * mag * mag) * max(tw, 0.15);
}

highp vec2 rotAroundPivot(highp vec2 localUv, vec2 pivot, float angle) {
    highp vec2 d = localUv - pivot;
    d.x *= CAT_ASPECT;
    float c = cos(angle);
    float s = sin(angle);
    highp vec2 r = vec2(d.x * c - d.y * s, d.x * s + d.y * c);
    r.x /= CAT_ASPECT;
    return pivot + r;
}

void main() {
    // Aspect-preserving cover framing with gentle overscan so gyro tilt exposes zero edges
    highp float scrAspect = uResolution.x / max(uResolution.y, 1.0);
    highp vec2 coverScale = (scrAspect < ART_ASPECT)
        ? vec2(scrAspect / ART_ASPECT, 1.0)
        : vec2(1.0, ART_ASPECT / scrAspect);
    highp vec2 anchor = vec2(0.5, 0.66);
    highp vec2 screenTD = vec2(vUv.x, 1.0 - vUv.y);
    highp vec2 baseArtUv = anchor + (screenTD - anchor) * (coverScale / 1.065);

    // Pure OLED #000000 early-out for the top sky band (0 texture fetches)
    if (baseArtUv.y < 0.194) {
        fragColor = vec4(0.0, 0.0, 0.0, 1.0);
        return;
    }

    // Wrap time phases in highp to prevent Mali-G57 FP16 precision jitter over long sessions
    highp float motionRate = (pMotionPreset == 0) ? 0.0 : ((pMotionPreset == 1) ? 1.0 : 1.65);
    float motionAmt = float(motionRate);
    float phBreath = float(mod(uTime * 1.48 * max(motionRate, 0.0), TAU));
    float phTail   = float(mod(uTime * 1.12 * max(motionRate, 0.0), TAU));
    float phStar1  = float(mod(uTime * (0.90 + 0.55 * pStarTwinkle), TAU));
    float phStar2  = float(mod(uTime * (1.42 + 0.65 * pStarTwinkle), TAU));

    // Periodic crisp ear twitch every ~5.4s, alternating left/right
    highp float earCycle = mod(uTime, 5.4);
    highp float earIdx = mod(floor(uTime / 5.4), 2.0);
    float twitchEnv = (smoothstep(3.60, 3.66, float(earCycle))
                    * (1.0 - smoothstep(3.72, 3.84, float(earCycle))))
                    + 0.65 * (smoothstep(3.92, 3.97, float(earCycle))
                    * (1.0 - smoothstep(4.02, 4.12, float(earCycle))));
    float twitchLeft  = twitchEnv * (1.0 - float(earIdx));
    float twitchRight = twitchEnv * float(earIdx);

    // Non-repeating periodic head tilt / look-around (~7.2-11.2s between tilts, hold 1.5-2.0s, +-4.2..5.8 deg)
    highp float headCycleLen = 9.2;
    highp float headIdx = floor(uTime / headCycleLen);
    highp float headT = mod(uTime, headCycleLen);
    float hRand = hash21(vec2(headIdx, 19.7));
    float hRand2 = hash21(vec2(headIdx, 47.3));
    float hStart = 1.2 + 2.0 * hRand;
    float hHold = 1.5 + 0.5 * hRand2;
    float hEnv = smoothstep(hStart, hStart + 0.75, float(headT))
               * (1.0 - smoothstep(hStart + 0.75 + hHold, hStart + 1.60 + hHold, float(headT)));
    float hDir = (mod(headIdx, 2.0) < 0.5) ? 1.0 : -1.0;
    float headTilt = hEnv * hDir * (0.073 + 0.028 * hRand2); // +-4.2..5.8 deg in rad

    vec2 gyro = clamp(uGyro, vec2(-1.0), vec2(1.0)) * pGyroStrength;
    vec2 phys = clamp(uPhysics, vec2(-1.0), vec2(1.0));
    float shakeE = pow(max(length(phys), 0.0), 0.65) * pShakeResponse;
    float lockDim = 1.0 - 0.14 * (1.0 - clamp(uLockState, 0.0, 1.0));
    float scrollX = (clamp(uScroll, 0.0, 1.0) - 0.5) * 0.014;
    float expScale = 1.12 * pExposure * lockDim;

    // Coherent rigid foreground shift (pier + cat stay locked together, zero bend/warp)
    highp vec2 fgShift = vec2(-gyro.x * 0.020 + scrollX, gyro.y * 0.011);
    highp vec2 fgUv = baseArtUv + fgShift;

    // Smooth wave phase (never multiply uTime by shakeE; bounded shake kick applied in sin())
    highp float waveRate = max(pWaveSpeed, 0.0) * motionRate;
    float phWave1 = float(mod(uTime * 1.18 * waveRate, TAU));
    float phWave2 = float(mod(uTime * 0.79 * waveRate, TAU));
    float shakeKick = phys.x * 1.6 * pShakeResponse;

    // ---- STAGE 1: FOREGROUND CAT (only ~2% of screen) ----
    vec3 fgColor = vec3(0.0);
    float fgAlpha = 0.0;
    highp vec2 catLocal = (fgUv - CAT_RECT.xy) / CAT_SIZE;
    if (catLocal.x >= 0.0 && catLocal.x <= 1.0 && catLocal.y >= 0.0 && catLocal.y <= 1.0) {
        vec4 cm = texture(uTex3, catLocal); // R=breath, G=earL, B=tail, A=earR
        float catLife = pCatMotion * motionAmt;

        // Subtle vertical chest breathing (0 at pier contact)
        highp vec2 cUv = catLocal;
        cUv.y -= sin(phBreath) * 0.0062 * catLife * cm.r;

        // Periodic head tilt / look-around around neck pivot + tiny shake alert perk (zero extra taps)
        float headW = smoothstep(0.275, 0.195, float(catLocal.y));
        if (headW > 0.002) {
            float shakeHead = phys.x * 0.045 * pShakeResponse;
            float headAngle = (headTilt * catLife + shakeHead) * headW;
            cUv = mix(cUv, rotAroundPivot(cUv, HEAD_PIVOT_LOCAL, headAngle), headW);
            cUv.x -= (headTilt * 0.055 * catLife) * headW;
            cUv.y += min(length(phys), 1.0) * 0.004 * pShakeResponse * headW;
        }

        // Crisp periodic ear twitch strictly localized at tips
        cUv.x += (twitchLeft * cm.g - twitchRight * cm.a) * 0.022 * catLife;
        cUv.y -= (twitchLeft * cm.g + twitchRight * cm.a) * 0.014 * catLife;

        // Wider lazy S-curve tail sway with traveling phase lag, firmly anchored at tail root
        if (cm.b > 0.004) {
            float tailLag = cm.b * 1.45;
            float lazyTail = (sin(phTail - tailLag) * 0.125
                            + sin(phTail * 0.53 + 1.1 - tailLag * 0.7) * 0.045) * catLife;
            float shakeTail = phys.x * pShakeResponse * (0.145 + 0.045 * sin(phTail * 2.2 - tailLag));
            float tailAngle = clamp((lazyTail + shakeTail) * cm.b, -0.32, 0.32);
            cUv = mix(cUv, rotAroundPivot(cUv, TAIL_ROOT_LOCAL, tailAngle), smoothstep(0.0, 0.06, cm.b));
        }

        vec4 catTex = texture(uTex2, clamp(cUv, vec2(0.001), vec2(0.999)));
        // Preserve crisp moonlit rim-light on the dark cat silhouette
        float rimLum = max(catTex.r, max(catTex.g, catTex.b));
        vec3 catCol = catTex.rgb * (1.0 + 0.14 * smoothstep(0.04, 0.22, rimLum) * pMoonReflection);
        catCol *= (0.94 + 0.06 * pSkyBrightness) * expScale;
        fgColor = catCol;
        fgAlpha = catTex.a;

        // Early-out for solid cat interior (skips pier + ocean + sky completely)
        if (fgAlpha > 0.992) {
            fragColor = vec4(clamp(max(fgColor, vec3(0.0)), vec3(0.0), vec3(24.0)), 1.0);
            return;
        }
    }

    // ---- STAGE 2: RIGID WOODEN PIER ----
    highp vec2 pierLocal = (fgUv - PIER_RECT.xy) / PIER_SIZE;
    if (pierLocal.x >= 0.0 && pierLocal.x <= 1.0 && pierLocal.y >= 0.0 && pierLocal.y <= 1.0) {
        vec4 pierTex = texture(uTex1, pierLocal);
        if (pierTex.a > 0.004) {
            float pLum = dot(pierTex.rgb, vec3(0.2126, 0.7152, 0.0722));
            vec3 pierCol = pierTex.rgb * (0.90 + 0.14 * smoothstep(0.02, 0.16, pLum) * pMoonReflection) * expScale;
            float invA = 1.0 - fgAlpha;
            fgColor = fgColor * fgAlpha + pierCol * (pierTex.a * invA);
            fgAlpha = fgAlpha + pierTex.a * invA;
            if (fgAlpha > 0.992) {
                fragColor = vec4(clamp(max(fgColor / max(fgAlpha, 1e-4), vec3(0.0)), vec3(0.0), vec3(24.0)), 1.0);
                return;
            }
            fgColor /= max(fgAlpha, 1e-4);
        }
    }

    // ---- STAGE 3: REGION-GATED SKY vs OCEAN (shared vertical shift for seamless horizon) ----
    highp float bgShiftY = gyro.y * 0.006;
    highp float bgY = baseArtUv.y + bgShiftY;
    vec3 bgCol = vec3(0.0);
    if (bgY < HORIZON_V) {
        // SKY BRANCH: zero ocean math
        highp vec2 skyShift = vec2(-gyro.x * 0.008 + scrollX * 0.4, bgShiftY);
        highp vec2 skyUv = clamp(baseArtUv + skyShift, vec2(0.0, BG_TOP_V), vec2(1.0, HORIZON_V - 0.001));
        highp vec2 texUv = vec2(skyUv.x, (skyUv.y - BG_TOP_V) * BG_INV_H);
        vec4 bgTex = texture(uTex0, texUv);

        // Star twinkle directly from bright pinpoint star RGB (moon core stays calm & steady)
        float sLum = max(bgTex.r, max(bgTex.g, bgTex.b));
        float starMask = smoothstep(0.14, 0.48, sLum) * (1.0 - smoothstep(0.62, 0.92, sLum));
        float twWave = sin(phStar1 + dot(vec2(skyUv), vec2(93.1, 141.7)));
        float twinkleBoost = 1.0 + starMask * twWave * 0.42 * pStarTwinkle * (0.35 + 0.65 * motionAmt);
        bgCol = bgTex.rgb * max(twinkleBoost, 0.45) * pSkyBrightness;

        // Lightweight procedural 3D parallax stars (0 Battery, 1 Balanced, 2 Ultra; fades cleanly below OLED black)
        float skyFade = smoothstep(0.225, 0.31, float(bgY)) * (1.0 - smoothstep(HORIZON_V - 0.04, HORIZON_V, float(bgY)));
        if (skyFade > 0.005 && pStarDensity > 0.01 && uQuality >= 1) {
            float thresh = clamp(0.955 - 0.045 * pStarDensity, 0.84, 0.992);
            highp vec2 starUv = baseArtUv + vec2(-gyro.x * 0.016 + scrollX * 0.7, gyro.y * 0.010);
            float s = starLayer(starUv, 52.0, thresh, phStar1, pStarTwinkle * (0.35 + 0.65 * motionAmt));
            if (uQuality >= 2) {
                highp vec2 starUv2 = baseArtUv + vec2(-gyro.x * 0.026 + scrollX, gyro.y * 0.015);
                s += starLayer(starUv2 + vec2(3.7, 1.9), 86.0, clamp(thresh + 0.015, 0.86, 0.995), phStar2, pStarTwinkle) * 0.65;
            }
            bgCol += vec3(0.84, 0.90, 1.00) * (s * skyFade * 0.65 * pSkyBrightness);
        }

        // Preserve pure #000000 across the top OLED black zone
        bgCol *= smoothstep(0.194, 0.235, float(bgY));
    } else {
        // OCEAN BRANCH: zero star math
        highp vec2 oceanShift = vec2(-gyro.x * 0.012 + scrollX * 0.55, bgShiftY);
        highp vec2 ocUv = baseArtUv + oceanShift;
        float d = max(float(ocUv.y) - HORIZON_V, 0.0);
        float horizonRamp = smoothstep(0.0, 0.032, d);

        // Strictly lateral (uv.x ONLY) 2-sine ripple displacement + smooth shake agitation
        float w1 = sin(d * 145.0 - phWave1 + shakeKick);
        float w2 = sin(d * 82.0 + float(ocUv.x) * 16.0 + phWave2 - shakeKick * 0.7);
        float waveAmp = (0.0020 * pWaveStrength * motionAmt + 0.0068 * shakeE) * horizonRamp * (0.55 + 0.90 * d);
        float dispX = (w1 * 0.62 + w2 * 0.38) * waveAmp;
        highp float sampleX = clamp(ocUv.x + dispX, 0.002, 0.998);
        highp float sampleY = clamp(ocUv.y, HORIZON_V + 0.001, 0.999);
        highp vec2 texUv = vec2(sampleX, (sampleY - BG_TOP_V) * BG_INV_H);
        vec4 bgTex = texture(uTex0, texUv);

        // Smooth horizontal-gliding silver moonlight column responding to gyro tilt & shake
        float reflCenter = 0.630 + d * 0.045 + gyro.x * 0.115 + phys.x * pShakeResponse * 0.030;
        float reflW = 0.105 + d * 0.18;
        float rx = (float(ocUv.x) - reflCenter) / max(reflW, 0.05);
        float colEnv = exp(-rx * rx);
        float shimmer = 0.86 + 0.14 * w1 + 0.36 * shakeE * (0.55 + 0.45 * w2) + 0.18 * uUnlockPulse;
        float reflFade = smoothstep(0.0, 0.014, d) * (1.0 - smoothstep(0.24, 0.44, d));
        float reflMask = colEnv * reflFade * shimmer * pMoonReflection;

        vec3 moonSilver = vec3(0.84, 0.91, 1.00);
        // Derive wave-facet sheen directly from ocean RGB luminance (zero alpha premultiply artifacts)
        float ocLum = dot(bgTex.rgb, vec3(0.2126, 0.7152, 0.0722));
        float waveFacet = smoothstep(0.012, 0.14, ocLum);
        float glintAdd = (0.045 + 0.165 * waveFacet) * reflMask;
        bgCol = bgTex.rgb * (0.95 + 0.08 * pSkyBrightness) + moonSilver * glintAdd;
    }

    vec3 outLinear = mix(bgCol * expScale, fgColor, fgAlpha);
    fragColor = vec4(clamp(max(outLinear, vec3(0.0)), vec3(0.0), vec3(24.0)), 1.0);
}
