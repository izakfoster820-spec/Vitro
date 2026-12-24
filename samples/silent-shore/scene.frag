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
uniform sampler2D uTex2; // cat.webp     (272x320   sRGB RGBA: body [0..192] + 24px gutter + tail [216..272])
uniform sampler2D uTex3; // catmask.webp (192x320   linear RGBA: R=breath, G=earL, B=0, A=earR)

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

// ---- Artwork layout constants (highp prevents Mali-G57 FP16 drift between pier, cat & tail) ----
const highp float ART_ASPECT = 1512.0 / 2688.0;
const highp float HORIZON_V  = 0.560640;
const highp float BG_TOP_V   = 0.187500;
const highp float BG_INV_H   = 1.0 / (1.0 - 0.187500);
const highp vec4  PIER_RECT       = vec4(0.101190, 0.653646, 0.898148, 1.000000);
const highp vec4  BODY_RECT       = vec4(0.436508, 0.573289, 0.563492, 0.692336);
const highp vec2  BODY_SIZE       = vec2(BODY_RECT.z - BODY_RECT.x, BODY_RECT.w - BODY_RECT.y);
const highp vec2  PIER_SIZE       = vec2(PIER_RECT.z - PIER_RECT.x, PIER_RECT.w - PIER_RECT.y);
const highp float BODY_ATLAS_U    = 192.0 / 272.0;
const highp vec4  TAIL_ATLAS_RECT = vec4(0.794118, 0.062500, 1.000000, 0.656250);
const highp vec2  TAIL_ROOT_ART   = vec2(0.500000, 1799.0 / 2688.0); // 10px tucked behind rump y=1809
const highp float TAIL_LEN_PX     = 128.0; // ~0.81x reach so tail rests across upper 2-2.5 planks
const highp float TAIL_LEN_V      = TAIL_LEN_PX / 2688.0;
const highp float TAIL_X_SCALE    = 1512.0 / TAIL_LEN_PX;
const highp vec2  HEAD_PIVOT_LOCAL = vec2(0.50000, 0.31250);
const highp float BODY_ASPECT     = 192.0 / 320.0;
const highp vec2  MOON_CENTER     = vec2(0.662037, 0.302455);
const highp float MOON_INNER_R    = 0.048;
const highp float MOON_OUTER_R    = 0.085;
const highp float TAU             = 6.2831853;
const highp float TAIL_OMEGA      = TAU / 8.5; // slow 8.5s lazy feline period

float hash21(vec2 p) {
    vec3 p3 = fract(vec3(p.xyx) * 0.1031);
    p3 += dot(p3, p3.yzx + 33.33);
    return fract((p3.x + p3.y) * p3.z);
}

// One-layer crisp circular steady-scintillating starfield (zero loops, never drops to 0 brightness)
vec3 starLayer(highp vec2 uv, float scale, float densityThresh, vec3 slowPhases, float twinkleAmt) {
    highp vec2 g = uv * vec2(ART_ASPECT, 1.0) * scale;
    highp vec2 id = floor(g);
    vec2 f = vec2(fract(g) - 0.5);
    float h = hash21(vec2(id));
    if (h < densityThresh) return vec3(0.0);
    float h2 = hash21(vec2(id) + vec2(17.3, 41.9));
    float h3 = hash21(vec2(id) + vec2(53.1, 11.7));
    vec2 jitter = (vec2(h2, fract(h2 * 13.7)) - 0.5) * 0.68;
    float d2 = dot(f - jitter, f - jitter);
    float mag = (h - densityThresh) / max(1.0 - densityThresh, 1e-3);
    // Crisp circular pinpoint sizes (mostly fine background stars + a few brighter pinpoints)
    float core = smoothstep(0.0080 + mag * 0.0110, 0.0005, d2);
    // Staggered slow periods (4.3s / 5.2s / 7.3s), continuous subtle shimmer around steady baseline
    float ph = (h3 < 0.333) ? slowPhases.x : ((h3 < 0.666) ? slowPhases.y : slowPhases.z);
    float twDepth = clamp(twinkleAmt * 0.65, 0.0, 0.85);
    float tw = mix(1.0, 0.78 + 0.22 * sin(ph + h * TAU), twDepth);
    // Subtle natural star tints matching bg.webp (cool-white / pale-blue / faint warm-gold)
    vec3 tint = mix(vec3(0.84, 0.90, 1.00), mix(vec3(0.75, 0.85, 1.00), vec3(1.00, 0.93, 0.82), h3), 0.55);
    return tint * (core * (0.24 + 0.88 * mag * mag) * tw);
}

highp vec2 rotAroundPivot(highp vec2 localUv, highp vec2 pivot, float angle) {
    highp vec2 d = localUv - pivot;
    d.x *= BODY_ASPECT;
    float c = cos(angle);
    float s = sin(angle);
    highp vec2 r = vec2(d.x * c - d.y * s, d.x * s + d.y * c);
    r.x /= BODY_ASPECT;
    return pivot + r;
}

// Smooth soft saturation (eliminates hard clamp() snap walls; guarded against FP16 exp overflow)
float softSat(float x, float maxAmp) {
    float t = clamp(x / max(maxAmp, 1e-4), -4.0, 4.0);
    return maxAmp * tanh(t);
}

// Analytical pure-sine traveling-wave rope spine (k = 1.25 rad) + gentle tip gyro follow-through lean
vec2 evalTailSpine(float y, float ph, float a1, float aShake, float aGyroLean) {
    float yc = max(y, 1e-4);
    float yP = pow(yc, 1.35);
    float dyP = 1.35 * pow(yc, 0.35);
    float ph1 = ph - 1.25 * yc;
    float phS = -1.10 * yc;
    float baseWave = a1 * sin(ph1) + aShake * sin(phS);
    float dWave = -1.25 * a1 * cos(ph1) - 1.10 * aShake * cos(phS);
    float yLean = pow(yc, 1.60);
    float dyLean = 1.60 * pow(yc, 0.60);
    return vec2(yP * baseWave + aGyroLean * yLean, dyP * baseWave + yP * dWave + aGyroLean * dyLean);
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

    // Wrap time phases in highp to prevent Mali-G57 FP16 precision jitter over long sessions
    highp float motionRate = (pMotionPreset == 0) ? 0.0 : ((pMotionPreset == 1) ? 1.0 : 1.65);
    float motionAmt = float(motionRate);
    float phBreath = float(mod(uTime * 1.48 * max(motionRate, 0.0), TAU));
    float phTail   = float(mod(uTime * TAIL_OMEGA * max(motionRate, 0.0), TAU));
    // Staggered slow scintillation periods (4.3s, 5.2s, 7.3s), cleanly wrapped in highp
    highp float twRate = 0.65 + 0.35 * clamp(pStarTwinkle, 0.0, 2.0);
    vec3 starPhases = vec3(
        float(mod(uTime * (TAU / 4.3) * twRate, TAU)),
        float(mod(uTime * (TAU / 5.2) * twRate, TAU)),
        float(mod(uTime * (TAU / 7.3) * twRate, TAU))
    );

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

    // Shared moonlight reflection sync signal (ties ocean path, cat/tail rim-light & contact shadow in lockstep)
    float moonShift = clamp(gyro.x + phys.x * pShakeResponse * 0.28, -1.5, 1.5);
    float moonShimmer = 1.0 + 0.16 * shakeE + 0.18 * uUnlockPulse;
    float moonRimBias = clamp(1.0 + 0.34 * moonShift, 0.55, 1.55);

    // Coherent rigid foreground shift (pier + cat + tail root locked to exact same highp fgUv)
    highp vec2 fgShift = vec2(-gyro.x * 0.020 + scrollX, gyro.y * 0.011);
    highp vec2 fgUv = baseArtUv + fgShift;

    // Smooth wave phase (never multiply uTime by shakeE; bounded shake kick applied in sin())
    highp float waveRate = max(pWaveSpeed, 0.0) * motionRate;
    float phWave1 = float(mod(uTime * 1.18 * waveRate, TAU));
    float phWave2 = float(mod(uTime * 0.79 * waveRate, TAU));
    float shakeKick = phys.x * 1.6 * pShakeResponse;

    // ---- STAGE 1: SEATED CAT BODY (only ~1.5% of screen; zero tail warp on body) ----
    vec3 fgColor = vec3(0.0);
    float fgAlpha = 0.0;
    float catLife = pCatMotion * motionAmt;
    highp vec2 bodyLocal = (fgUv - BODY_RECT.xy) / BODY_SIZE;
    if (bodyLocal.x >= 0.0 && bodyLocal.x <= 1.0 && bodyLocal.y >= 0.0 && bodyLocal.y <= 1.0) {
        vec4 cm = texture(uTex3, bodyLocal); // R=breath, G=earL, B=0, A=earR

        // Subtle vertical chest breathing (0 at pier contact)
        highp vec2 cUv = bodyLocal;
        cUv.y -= sin(phBreath) * 0.0086 * catLife * cm.r;

        // Periodic head tilt / look-around around neck pivot + tiny shake alert perk (zero extra taps)
        float headW = smoothstep(0.385, 0.275, float(bodyLocal.y));
        if (headW > 0.002) {
            float shakeHead = phys.x * 0.045 * pShakeResponse;
            float headAngle = (headTilt * catLife + shakeHead) * headW;
            cUv = mix(cUv, rotAroundPivot(cUv, HEAD_PIVOT_LOCAL, headAngle), headW);
            cUv.x -= (headTilt * 0.084 * catLife) * headW;
            cUv.y += min(length(phys), 1.0) * 0.0056 * pShakeResponse * headW;
        }

        // Crisp periodic ear twitch strictly localized at tips
        cUv.x += (twitchLeft * cm.g - twitchRight * cm.a) * 0.034 * catLife;
        cUv.y -= (twitchLeft * cm.g + twitchRight * cm.a) * 0.020 * catLife;

        // Sample body sub-rect only (strictly inside [0, BODY_ATLAS_U] before 24px gutter)
        highp vec2 bodyAtlasUv = vec2(clamp(cUv.x, 0.003, 0.997) * BODY_ATLAS_U, clamp(cUv.y, 0.002, 0.998));
        vec4 catTex = texture(uTex2, bodyAtlasUv);
        float rimLum = max(catTex.r, max(catTex.g, catTex.b));
        // Sync upper-right ear/silhouette rim & subtle lower-rump water-glint bounce with moonlight reflection
        float rightSil = smoothstep(0.46, 0.76, float(bodyLocal.x));
        float upperEar = 1.0 - smoothstep(0.28, 0.62, float(bodyLocal.y));
        float rumpBounce = smoothstep(0.58, 0.84, float(bodyLocal.y)) * rightSil;
        float rimSync = 1.0 + 0.14 * smoothstep(0.04, 0.22, rimLum) * pMoonReflection * mix(1.0, moonRimBias * moonShimmer, rightSil * (0.45 + 0.55 * upperEar));
        vec3 catCol = catTex.rgb * rimSync
                    + vec3(0.014, 0.020, 0.032) * (rumpBounce * pMoonReflection * moonRimBias * moonShimmer * catTex.a);
        catCol *= (0.94 + 0.06 * pSkyBrightness) * expScale;
        fgColor = catCol;
        fgAlpha = catTex.a;

        // Early-out for solid cat interior (skips tail + pier + ocean + sky completely)
        if (fgAlpha > 0.992) {
            fragColor = vec4(clamp(max(fgColor, vec3(0.0)), vec3(0.0), vec3(24.0)), 1.0);
            return;
        }
    }

    // ---- STAGE 1b: TRAVELING-WAVE ROPE TAIL (locked to exact pier fgUv; generous +50px safety bbox) ----
    float tailShadow = 0.0;
    highp float tpx = (fgUv.x - TAIL_ROOT_ART.x) * TAIL_X_SCALE;
    highp float tpy = (fgUv.y - TAIL_ROOT_ART.y) / TAIL_LEN_V;
    if (abs(tpx) <= 1.40 && tpy >= -0.06 && tpy <= 1.40) {
        float yEval = clamp(float(tpy), 0.0, 1.35);
        float tailPh = (pMotionPreset == 0) ? 0.85 : phTail;
        float a1 = (pMotionPreset == 0) ? 0.30 : softSat(0.48 * catLife, 0.68);
        float aShake = softSat(phys.x * pShakeResponse * 0.132, 0.18);
        // Gentle physically plausible gyro follow-through lean toward tail tip (root stays 100% locked)
        float aGyroLean = softSat(gyro.x * 0.085, 0.095);

        vec2 sp = evalTailSpine(yEval, tailPh, a1, aShake, aGyroLean);
        vec2 spMid = evalTailSpine(yEval * 0.5, tailPh, a1, aShake, aGyroLean);
        // Gentle bounded arc-length compensation (prevents plunge at center or snap on reversal)
        float sl2 = min(sp.y * sp.y, 1.4);
        float slMid2 = min(spMid.y * spMid.y, 1.4);
        float s = float(tpy) * (1.0 + 0.18 * (0.65 * slMid2 + 0.35 * sl2));
        // Exact Frenet normal distance preserves 100% constant tail thickness at every slope
        float invNorm = inversesqrt(1.0 + sp.y * sp.y);
        float perpDist = (float(tpx) - sp.x) * invNorm;
        float tailU = 0.5 + perpDist * (float(TAIL_LEN_PX) / 56.0);

        if (tailU >= 0.01 && tailU <= 0.99 && s >= 0.0 && s <= 1.02) {
            highp vec2 tUv = vec2(
                mix(TAIL_ATLAS_RECT.x, TAIL_ATLAS_RECT.z, tailU),
                mix(TAIL_ATLAS_RECT.y, TAIL_ATLAS_RECT.w, clamp(s, 0.0, 1.0))
            );
            vec4 tailTex = texture(uTex2, tUv);
            if (tailTex.a > 0.004) {
                float tRim = max(tailTex.r, max(tailTex.g, tailTex.b));
                // Synced silver moonlight rim-light + subtle water-glint bounce on moon-facing right edge
                float rightEdgeRim = smoothstep(0.54, 0.72, tailU) * (1.0 - smoothstep(0.72, 0.82, tailU));
                float leftGlint = smoothstep(0.46, 0.28, tailU) * (1.0 - smoothstep(0.28, 0.18, tailU)) * max(-moonShift, 0.0) * 0.28;
                float rimGain = (0.45 + 0.55 * pMoonReflection) * moonRimBias * moonShimmer;
                vec3 tailCol = tailTex.rgb * (1.0 + 0.18 * smoothstep(0.03, 0.20, tRim) * pMoonReflection * moonShimmer)
                             + vec3(0.028, 0.038, 0.056) * (rightEdgeRim * rimGain + leftGlint * pMoonReflection) * tailTex.a;
                tailCol *= (0.94 + 0.06 * pSkyBrightness) * expScale;
                // Blend tail seamlessly UNDER the rounded rump edge
                float invA = 1.0 - fgAlpha;
                float ta = tailTex.a * invA;
                fgColor = fgColor * fgAlpha + tailCol * ta;
                fgAlpha = fgAlpha + ta;
                if (fgAlpha > 0.992) {
                    fragColor = vec4(clamp(max(fgColor / max(fgAlpha, 1e-4), vec3(0.0)), vec3(0.0), vec3(24.0)), 1.0);
                    return;
                }
                fgColor /= max(fgAlpha, 1e-4);
            }
        }

        // Subtle close-contact soft penumbra synced to moonlight reflection angle (max 0.26; luminance-gated on pier)
        float shS = max(s - (5.0 / float(TAIL_LEN_PX)), 0.0);
        float shOffX = (4.0 + 3.0 * moonShift) / float(TAIL_LEN_PX);
        float shPerp = ((float(tpx) + shOffX) - sp.x) * invNorm;
        float shEnv = exp(-(shPerp / 0.145) * (shPerp / 0.145));
        tailShadow = shEnv * smoothstep(0.02, 0.16, shS) * (1.0 - smoothstep(0.88, 1.04, shS)) * 0.26;
    }

    // ---- STAGE 2: RIGID WOODEN PIER ----
    highp vec2 pierLocal = (fgUv - PIER_RECT.xy) / PIER_SIZE;
    if (pierLocal.x >= 0.0 && pierLocal.x <= 1.0 && pierLocal.y >= 0.0 && pierLocal.y <= 1.0) {
        vec4 pierTex = texture(uTex1, pierLocal);
        if (pierTex.a > 0.004) {
            float pLum = dot(pierTex.rgb, vec3(0.2126, 0.7152, 0.0722));
            vec3 pierCol = pierTex.rgb * (0.90 + 0.14 * smoothstep(0.02, 0.16, pLum) * pMoonReflection) * expScale;
            // Luminance-gate live tail shadow so it never double-darkens over the baked cat shadow on left planks
            float shadowGate = smoothstep(0.03, 0.14, pLum);
            pierCol *= (1.0 - tailShadow * shadowGate);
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
        // SKY BRANCH: zero ocean math; seamless zenith extension all the way to y = 0
        highp vec2 skyShift = vec2(-gyro.x * 0.008 + scrollX * 0.4, bgShiftY);
        highp vec2 skyUvRaw = baseArtUv + skyShift;

        // Circular moon + halo exclusion mask (100% rock-steady crescent moon, zero pulsing or star pop)
        vec2 mDiff = vec2(skyUvRaw - MOON_CENTER) * vec2(float(ART_ASPECT), 1.0);
        float moonProtect = smoothstep(float(MOON_INNER_R), float(MOON_OUTER_R), length(mDiff));

        // Analytical deep midnight-blue zenith gradient + soft diagonal Milky Way continuation (0 loops, 0 FBM)
        // Matched to bg.webp upper flank linear RGB so transition is strictly monotonic with zero dip/seam
        float bgBlend = smoothstep(0.205, 0.285, float(skyUvRaw.y));
        vec3 zenithSky = vec3(0.0);
        if (bgBlend < 0.998) {
            float zT = clamp(float(skyUvRaw.y) / 0.285, 0.0, 1.0);
            vec3 zenithGrad = mix(vec3(0.00055, 0.00130, 0.00380), vec3(0.00078, 0.00185, 0.00530), zT * zT);
            float mwAxisU = 0.7868 * float(skyUvRaw.y) + 0.2208;
            float mwDist = (float(skyUvRaw.x) - mwAxisU) * float(ART_ASPECT);
            float mwOuter = exp(-(mwDist * mwDist) / (0.145 * 0.145));
            float mwCore  = exp(-(mwDist * mwDist) / (0.058 * 0.058));
            float mwFadeY = smoothstep(-0.06, 0.285, float(skyUvRaw.y));
            vec3 mwGlow = (vec3(0.0018, 0.0029, 0.0062) * mwOuter
                         + vec3(0.0026, 0.0033, 0.0054) * mwCore) * mwFadeY;
            zenithSky = (zenithGrad + mwGlow) * pSkyBrightness;
        }

        // Skip uTex0 fetch completely in pure zenith zone (skyUvRaw.y <= 0.205 -> 0 texture taps)
        if (bgBlend > 0.002) {
            highp vec2 skyUv = clamp(skyUvRaw, vec2(0.0, BG_TOP_V), vec2(1.0, HORIZON_V - 0.001));
            highp vec2 texUv = vec2(skyUv.x, (skyUv.y - BG_TOP_V) * BG_INV_H);
            vec4 bgTex = texture(uTex0, texUv);
            // Gentle +-12% shimmer strictly on pinpoint painted stars (moon excluded, Milky Way clouds steady)
            float sLum = max(bgTex.r, max(bgTex.g, bgTex.b));
            float starMask = smoothstep(0.24, 0.62, sLum) * moonProtect;
            float twWave = sin(starPhases.y + dot(vec2(skyUv), vec2(93.1, 141.7)));
            float twinkleBoost = 1.0 + starMask * twWave * 0.12 * clamp(pStarTwinkle, 0.0, 1.6) * (0.35 + 0.65 * motionAmt);
            bgCol = bgTex.rgb * twinkleBoost * pSkyBrightness + zenithSky * (1.0 - bgBlend);
        } else {
            bgCol = zenithSky;
        }

        // Continuous steady-scintillating procedural stars from y = 0 to horizon (0 Battery, 1 Balanced, 2 Ultra)
        float skyFade = (0.45 + 0.55 * smoothstep(0.0, 0.22, float(bgY)))
                      * (1.0 - smoothstep(float(HORIZON_V) - 0.035, float(HORIZON_V), float(bgY)))
                      * moonProtect;
        if (skyFade > 0.005 && pStarDensity > 0.01 && uQuality >= 1) {
            float thresh = clamp(0.955 - 0.042 * pStarDensity, 0.85, 0.992);
            float twAmt = pStarTwinkle * (0.35 + 0.65 * motionAmt);
            highp vec2 starUv = baseArtUv + vec2(-gyro.x * 0.016 + scrollX * 0.7, gyro.y * 0.010);
            vec3 sCol = starLayer(starUv, 86.0, thresh, starPhases, twAmt);
            if (uQuality >= 2) {
                highp vec2 starUv2 = baseArtUv + vec2(-gyro.x * 0.026 + scrollX, gyro.y * 0.015);
                sCol += starLayer(starUv2 + vec2(3.7, 1.9), 132.0, clamp(thresh + 0.016, 0.87, 0.995), starPhases.zxy, twAmt) * 0.60;
            }
            bgCol += sCol * (skyFade * 0.62 * pSkyBrightness);
        }

        // Tiny 1-LSB triangular screen-space dither prevents 8-bit AMOLED banding in deep midnight zenith
        if (float(bgY) < 0.34) {
            vec2 dp = vec2(mod(gl_FragCoord.xy, 64.0));
            float d1 = hash21(dp);
            float d2 = hash21(dp + vec2(37.1, 19.3));
            bgCol = max(bgCol + vec3((d1 + d2 - 1.0) * 0.00085), vec3(0.0));
        }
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
