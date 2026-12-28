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

// ---- Package params ----
uniform vec3  pCoreColor;
uniform vec3  pPetalColor;
uniform vec3  pFilamentColor;
uniform int   pPalette;
uniform float pCoreIntensity;
uniform float pBloomScale;
uniform float pMotion;
uniform float pPetalOpen;
uniform bool  pUnlockSweep;
uniform int   pDetail;
uniform float pParticleDensity;
uniform float pFilaments;
uniform bool  pCrystalSheen;
uniform bool  pAtmosphere;

in vec2 vUv;
out vec4 fragColor;

const float PI  = 3.14159265;
const float TAU = 6.28318531;

vec3 safeNorm(vec3 v) {
    float l2 = dot(v, v);
    return (l2 > 1e-10) ? (v * inversesqrt(l2)) : vec3(0.0, 1.0, 0.0);
}

mat2 rot2(float a) {
    float c = cos(a);
    float s = sin(a);
    return mat2(c, -s, s, c);
}

// Fast dot-product hashes (zero sin calls for mobile GPU occupancy)
float hash21(vec2 p) {
    vec3 p3 = fract(vec3(p.xyx) * 0.1031);
    p3 += dot(p3, p3.yzx + 33.33);
    return fract((p3.x + p3.y) * p3.z);
}

vec3 hash23(vec2 p) {
    vec3 p3 = fract(vec3(p.xyx) * vec3(0.1031, 0.1030, 0.0973));
    p3 += dot(p3, p3.yxz + 33.33);
    return fract((p3.xxy + p3.yzz) * p3.zyx);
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

// Secondary mood bias preserving full user color authority
vec3 applyMoodBias(vec3 c, int mood, float energy) {
    if (mood == 1) {
        return c * mix(vec3(1.08, 0.88, 1.14), vec3(1.05, 0.96, 1.08), energy);
    } else if (mood == 2) {
        return c * mix(vec3(0.90, 1.05, 1.14), vec3(0.97, 1.05, 1.08), energy);
    } else if (mood == 3) {
        return pow(max(c, vec3(1e-4)), vec3(1.10)) * mix(vec3(0.86, 0.86, 1.04), vec3(1.02, 1.00, 1.05), energy);
    }
    return c * mix(vec3(0.96, 0.98, 1.08), vec3(1.02, 1.02, 1.05), energy);
}

// 5 staggered concentric crystal petal whorls
// Returns: x = petalCount, y = rMin, z = rMax, w = widthFill
vec4 whorlGeom(int w) {
    if (w == 0) return vec4(5.0, 0.04, 1.12, 0.94);
    if (w == 1) return vec4(6.0, 0.08, 1.78, 0.95);
    if (w == 2) return vec4(7.0, 0.14, 2.48, 0.94);
    if (w == 3) return vec4(7.0, 0.20, 3.12, 0.90);
    return vec4(9.0, 0.28, 3.68, 0.80);
}

// Returns: x = y0, y = paraboloid k, z = tipReflex, w = phaseOffset
vec4 whorlShape(int w, float openAmt, float breathe, float rawBreathe) {
    float openScale = mix(1.42, 0.72, openAmt);
    float bWave = sin(mod(rawBreathe, TAU) - float(w) * 0.74) * breathe;
    if (w == 0) return vec4(-0.02, (1.10 * openScale) * (1.0 - 0.10 * bWave), 0.12, 0.18 + mod(rawBreathe * 0.04, TAU));
    if (w == 1) return vec4(-0.12, (0.50 * openScale) * (1.0 - 0.12 * bWave), 0.22, 0.72 - mod(rawBreathe * 0.03, TAU));
    if (w == 2) return vec4(-0.22, (0.24 * openScale) * (1.0 - 0.14 * bWave), 0.36, 0.34 + mod(rawBreathe * 0.025, TAU));
    if (w == 3) return vec4(-0.34, (0.125 * openScale) * (1.0 - 0.16 * bWave), 0.46, 0.82 - mod(rawBreathe * 0.02, TAU));
    return vec4(-0.48, (0.058 * openScale) * (1.0 - 0.18 * bWave), 0.50, 0.12 + mod(rawBreathe * 0.015, TAU));
}

float evalPetalOffset(float u, float count, float ang, float reflex, float cupAmp) {
    float u3 = u * u * u;
    float cup = cupAmp * sin(u * PI) * (0.5 - 0.5 * cos(count * ang));
    return -reflex * u3 + cup;
}

// Refine analytical paraboloid hit onto curved petal surface; returns vec4(t, u, vNorm, mask)
vec4 testPetalHit(
    vec3 ro,
    vec3 rd,
    float tInit,
    int w,
    vec4 geom,
    vec4 shape,
    vec2 swayXZ,
    float minDim,
    int effDetail
) {
    if (tInit <= 0.25) return vec4(-1.0);

    float count = geom.x;
    float rMin = geom.y;
    float rMax = geom.z;
    float rSpan = max(rMax - rMin, 1e-4);
    float widthFill = geom.w;
    float y0 = shape.x;
    float k = shape.y;
    float reflex = shape.z;
    float phi0 = shape.w;
    float cupAmp = 0.075 + 0.025 * float(w);

    float t = tInit;
    int refineSteps = (effDetail >= 2) ? 2 : 1;
    for (int it = 0; it < 2; it++) {
        if (it >= refineSteps) break;
        vec3 q = ro + rd * t;
        vec2 qxz = q.xz - swayXZ * clamp(length(q.xz) * 0.26, 0.0, 1.0);
        float r = length(qxz);
        float u = clamp((r - rMin) / rSpan, 0.0, 1.0);
        float ang = atan(qxz.y, qxz.x) - phi0;
        float h = y0 + k * r * r + evalPetalOffset(u, count, ang, reflex, cupAmp);
        float f = q.y - h;
        float drdt = dot(qxz, rd.xz) / max(r, 1e-3);
        float dhdr = 2.0 * k * r - (3.0 * reflex * u * u) / rSpan;
        float dfdt = rd.y - dhdr * drdt;
        if (abs(dfdt) > 0.12) {
            t -= clamp(f / dfdt, -0.32, 0.32);
        }
    }

    if (t <= 0.25) return vec4(-1.0);

    vec3 q = ro + rd * t;
    vec2 qxz = q.xz - swayXZ * clamp(length(q.xz) * 0.26, 0.0, 1.0);
    float r = length(qxz);
    float u = (r - rMin) / rSpan;
    if (u <= -0.02 || u >= 1.03) return vec4(-1.0);

    float uClamped = clamp(u, 0.0, 1.0);
    float ang = atan(qxz.y, qxz.x) - phi0;
    float sectorSize = TAU / count;
    float sectorIdx = floor(ang / sectorSize + 0.5);
    float localAng = ang - sectorIdx * sectorSize;
    float vRaw = localAng / (0.5 * sectorSize);

    // Sculpted lotus/orchid crystal blade with sealed root anchor and pointed acuminate tip
    float belly = sin(pow(max(uClamped, 0.0), 0.62) * PI);
    float rootFill = (1.0 - smoothstep(0.0, 0.16, uClamped)) * 0.92;
    float halfW = max(widthFill * pow(max(belly, 0.0), 0.72) * mix(1.06, 0.84, uClamped), rootFill);

    float aa = clamp(2.0 / max(minDim * max(r * 0.18, 0.12), 1.0), 0.012, 0.070);
    float sideMask = smoothstep(-aa, aa, halfW - abs(vRaw));
    float tipMask = smoothstep(-0.01, 0.025, u) * smoothstep(1.01, 0.96, u);
    float mask = sideMask * tipMask;
    if (mask <= 0.004) return vec4(-1.0);

    float vNorm = clamp(vRaw / max(halfW, 0.025), -1.0, 1.0);
    return vec4(t, uClamped, vNorm, mask);
}

// Translucent jewel-crystal petal shading with Beer-Lambert contrast & internal bioluminescent veins
// Returns vec4(premultipliedHdrEmission, effectiveAlpha)
vec4 shadePetal(
    vec3 ro,
    vec3 rd,
    vec4 hit,
    int w,
    vec4 geom,
    vec4 shape,
    vec3 corePos,
    float corePulse,
    float rawAnim,
    float detailGain,
    float lockedCalm,
    int effDetail
) {
    float t = hit.x;
    float u = hit.y;
    float v = hit.z;
    float mask = hit.w;
    float absV = abs(v);

    vec3 q = ro + rd * t;
    float r = max(length(q.xz), 1e-4);
    float rSpan = max(geom.z - geom.y, 1e-4);

    vec3 radialDir = vec3(q.x / r, 0.0, q.z / r);
    vec3 tangDir = vec3(-q.z / r, 0.0, q.x / r);
    float slope = 2.0 * shape.y * r - (3.0 * shape.z * u * u) / rSpan;
    vec3 nBase = safeNorm(vec3(-slope * radialDir.x, 1.0, -slope * radialDir.z));

    // Faceted crystalline keel ridge along spine + curved concave margins
    float keelTilt = tanh(v * 4.2) * (0.38 - 0.14 * u) + v * 0.24 * sin(u * PI);
    vec3 N = safeNorm(nBase + tangDir * keelTilt);

    float facetSpark = 0.0;
    if (pCrystalSheen) {
        float chev = (u * 8.5 - absV * 3.4) * PI;
        float bevel = sin(chev) * (0.16 * (1.0 - 0.42 * u));
        N = safeNorm(N + radialDir * bevel + tangDir * (cos(chev) * 0.08 * sign(v)));
        facetSpark = pow(max(0.5 + 0.5 * cos(chev * 2.0), 0.0), 7.0) * (0.40 + 0.60 * (1.0 - absV));
    }

    vec3 V = -rd;
    if (dot(N, V) < 0.0) N = -N;

    float ndotv = clamp(dot(N, V), 0.0, 1.0);
    float fresnel = pow(max(1.0 - ndotv, 0.0), 2.8);

    vec3 toCore = corePos - q;
    float coreDist = max(length(toCore), 0.10);
    vec3 Lcore = toCore / coreDist;
    vec3 Lkey = safeNorm(vec3(0.42, 0.84, 0.35));

    float wrapDiff = clamp(dot(N, Lcore) * 0.55 + 0.45, 0.0, 1.0);
    float backLit = clamp(dot(-N, Lcore) * 0.5 + 0.5, 0.0, 1.0);
    float coreAtten = exp(-coreDist * 0.88) * (0.76 + 0.24 * corePulse);

    vec3 Hcore = safeNorm(Lcore + V);
    vec3 Hkey = safeNorm(Lkey + V);
    float specCore = pow(max(dot(N, Hcore), 0.0), 34.0) * coreAtten;
    float specKey = pow(max(dot(N, Hkey), 0.0), 48.0) * (pCrystalSheen ? 0.90 : 0.32);

    // Internal glowing central spine & branching bioluminescent veins
    float spine = exp(-absV * 16.5) * smoothstep(0.99, 0.10, u);
    float energyFlow = 0.72 + 0.28 * sin(u * 5.8 - mod(rawAnim * 1.15, TAU) - float(w) * 0.88);

    float veinMask = 0.0;
    if (effDetail >= 1) {
        float vPhase = u * 12.5 - absV * 5.4;
        float primaryVein = pow(max(0.5 + 0.5 * cos(vPhase * PI), 0.0), 12.0);
        float fineRib = pow(max(0.5 + 0.5 * cos(absV * 9.0 * PI), 0.0), 8.0) * 0.30;
        veinMask = (primaryVein * 0.78 + fineRib) * smoothstep(0.06, 0.22, u) * smoothstep(0.98, 0.32, u) * detailGain;
    } else {
        float simpleVein = pow(max(0.5 + 0.5 * cos((u * 8.0 - absV * 3.5) * PI), 0.0), 10.0);
        veinMask = simpleVein * 0.55 * smoothstep(0.08, 0.25, u) * smoothstep(0.96, 0.38, u) * detailGain;
    }

    // Crisp glass Fresnel rim outline and pointed crystalline tip spark
    float rimEdge = exp(-pow(max(1.0 - absV, 0.0) * 9.2, 2.0)) * smoothstep(0.05, 0.20, u);
    float tipGlow = exp(-pow((1.0 - u) * 5.8, 2.0)) * (1.0 - absV * 0.55);

    float unlockWave = 0.0;
    if (uUnlockPulse > 0.001) {
        float waveU = clamp(1.0 - uUnlockPulse, 0.0, 1.0);
        unlockWave = uUnlockPulse * (0.22 + 0.85 * exp(-pow((u - waveU) * 5.8, 2.0)));
    }

    // Deep saturated jewel palette under ACES:
    // Dark amethyst/indigo crystal interior -> vivid cyan veins -> electric violet body -> luminous magenta tips & rims
    float whorlFrac = float(w) * 0.25;
    vec3 coreCol = max(pCoreColor, vec3(0.02));
    vec3 petalCol = max(pPetalColor, vec3(0.02));
    vec3 accentCol = max(pFilamentColor, vec3(0.02));

    // Jewel-dark translucent base so overlapping layers keep razor-sharp depth separation
    vec3 deepCrystal = pow(petalCol, vec3(1.65)) * mix(0.32, 0.14, whorlFrac);
    vec3 midCrystal = mix(coreCol * 0.55, petalCol * 0.72, smoothstep(0.08, 0.52, u));
    vec3 tipTint = mix(petalCol * 0.78, accentCol * 0.95, smoothstep(0.42, 0.94, u));
    vec3 bodyCol = mix(deepCrystal, mix(midCrystal, tipTint, smoothstep(0.30, 0.85, u)), 0.32 + 0.38 * coreAtten);

    // Controlled internal core scatter (rich cyan-violet near heart, never milky white wash)
    vec3 scatterCol = mix(coreCol * 0.88, mix(petalCol, accentCol, 0.42), smoothstep(0.18, 0.82, u + whorlFrac * 0.25));
    vec3 internalLight = scatterCol * (coreAtten * (0.44 * wrapDiff + 0.54 * backLit) * (1.0 - 0.36 * u));

    // Crisp luminous cyan-to-magenta vein network
    vec3 veinCol = mix(coreCol * 1.15, mix(coreCol, accentCol, 0.60), smoothstep(0.38, 0.92, u));
    vec3 veins = veinCol * (spine * (0.72 + 0.58 * coreAtten) + veinMask * (0.52 + 0.45 * coreAtten)) * energyFlow;

    // Electric Fresnel crystal outline separating every overlapping petal silhouette
    vec3 rimCol = mix(mix(coreCol, petalCol, 0.28), mix(accentCol, coreCol, 0.22), smoothstep(0.18, 0.84, u + whorlFrac * 0.38));
    vec3 rimLight = rimCol * (fresnel * 1.05 + rimEdge * 1.55 + tipGlow * 1.10);

    // Sharp specular crystal bevel highlights
    vec3 specCol = mix(vec3(0.95, 0.98, 1.0), coreCol, 0.55);
    vec3 specular = specCol * (specCore * 1.45 + specKey * 0.88 + facetSpark * coreAtten * 0.38);

    // Depth-layered optical opacity (stronger absorption in center keeps inner petals deeply sculpted)
    float baseAlpha = mix(0.62, 0.38, whorlFrac) * (1.0 - 0.24 * u);
    float alpha = clamp((baseAlpha + fresnel * 0.24 + rimEdge * 0.30 + spine * 0.14) * mask, 0.0, 0.88);

    float intensityScale = (0.50 + 0.50 * pCoreIntensity) * lockedCalm * (1.0 + unlockWave * 0.65);
    // Premultiply interior crystal body by alpha while preserving sharp specular/rim transmission
    vec3 interior = (bodyCol * 0.72 + internalLight * 0.82) * alpha;
    vec3 highlights = (veins * 0.76 + rimLight * 0.72 + specular * 0.85) * mask;
    vec3 emission = applyMoodBias((interior + highlights) * intensityScale, pPalette, clamp(coreAtten + rimEdge * 0.35, 0.0, 1.0));

    return vec4(emission, alpha);
}

// Analytical tilted ellipsoid ray intersection
vec2 intersectEllipsoid(vec3 ro, vec3 rd, vec3 center, vec3 invRad, mat3 rotMat) {
    vec3 o = (rotMat * (ro - center)) * invRad;
    vec3 d = (rotMat * rd) * invRad;
    float a = dot(d, d);
    float b = dot(o, d);
    float c = dot(o, o) - 1.0;
    float disc = b * b - a * c;
    if (disc <= 0.0 || a < 1e-6) return vec2(-1.0);
    float s = sqrt(max(disc, 0.0));
    return vec2((-b - s) / a, (-b + s) / a);
}

// Continuous 3D braided plasma filaments on an invisible tilted orbital shell
vec3 evalFilamentOnShell(
    vec3 hitPt,
    vec3 rd,
    vec3 center,
    vec3 invRad,
    mat3 rotMat,
    float shellIdx,
    float rawAnim,
    float physShift,
    float minDim
) {
    vec3 s = (rotMat * (hitPt - center)) * invRad;
    vec3 sn = safeNorm(s);
    vec3 rdLocal = safeNorm((rotMat * rd) * invRad);

    // Broad smooth grazing fade keeps orbital shell completely invisible while filaments glide smoothly
    float nd = abs(dot(sn, rdLocal));
    float grazing = pow(smoothstep(0.10, 0.48, nd), 1.35);
    if (grazing <= 0.002) return vec3(0.0);

    float lat = asin(clamp(sn.y, -1.0, 1.0));
    float lon = atan(sn.z, sn.x);

    float m1 = (shellIdx < 0.5) ? 3.0 : 2.0;
    float m2 = (shellIdx < 0.5) ? 2.0 : 3.0;
    float speed = (shellIdx < 0.5) ? 0.58 : ((shellIdx < 1.5) ? -0.42 : 0.32);

    // Wrap each independent angular phase to [0, TAU) right before sin/cos (never scale after mod)
    float tBase = rawAnim * speed + physShift;
    float t1    = mod(tBase, TAU);
    float t07   = mod(tBase * 0.7, TAU);
    float t085  = mod(tBase * 0.85, TAU);
    float t05   = mod(tBase * 0.5, TAU);
    float t04   = mod(tBase * 0.4, TAU);

    float curveA = 0.40 * sin(m1 * lon - t1 + shellIdx * 1.4) + 0.14 * cos(m2 * lon + t07);
    float curveB = -0.36 * sin(m1 * lon + t085 + 2.1) + 0.12 * sin(m2 * lon - t1);

    float dA = abs(lat - curveA);
    float dB = abs(lat - curveB);

    float baseW = max(0.013, 9.5 / max(minDim, 1.0));
    float coreA = exp(-pow(dA / baseW, 2.0));
    float haloA = exp(-pow(dA / (baseW * 2.8), 2.0)) * 0.22;
    float coreB = exp(-pow(dB / (baseW * 1.1), 2.0)) * 0.72;
    float haloB = exp(-pow(dB / (baseW * 3.0), 2.0)) * 0.16;

    float pulsePhaseA = mod(rawAnim * 1.50, TAU);
    float pulsePhaseB = mod(rawAnim * 1.18, TAU);
    float pulseA = 0.40 + 0.60 * pow(0.5 + 0.5 * sin(lon * 2.0 - pulsePhaseA + shellIdx * 2.0), 2.4);
    float pulseB = 0.40 + 0.60 * pow(0.5 + 0.5 * sin(lon * 2.0 + pulsePhaseB - shellIdx * 1.3), 2.4);
    float latFade = smoothstep(1.32, 0.62, abs(lat));

    vec3 colA = mix(pCoreColor, pFilamentColor, 0.5 + 0.5 * sin(lon - t05));
    vec3 colB = mix(pFilamentColor, pPetalColor, 0.5 + 0.5 * cos(lon + t04));

    vec3 fil = colA * (coreA * 2.05 + haloA) * pulseA
             + colB * (coreB * 1.75 + haloB) * pulseB;

    float innerBoost = (shellIdx < 0.5) ? 1.05 : ((shellIdx < 1.5) ? 0.95 : 0.76);
    return fil * grazing * latFade * innerBoost * pFilaments;
}

// Concentrated luminous energy core + sculpted crystalline receptacle heart
vec3 shadeEnergyCore(
    vec3 ro,
    vec3 rd,
    vec3 corePos,
    float corePulse,
    float rawAnim,
    float lockedCalm,
    float wakeEase
) {
    vec3 rel = corePos - ro;
    float tProj = dot(rel, rd);
    if (tProj <= 0.1) return vec3(0.0);

    vec3 closest = ro + rd * tProj - corePos;
    float d = length(closest);

    // Concentrated incandescent crystal-plasma pearl with crisp jewel falloff
    float rCore = 0.19 + 0.022 * corePulse;
    float pearl = exp(-pow(d / max(rCore * 0.58, 1e-3), 2.0));
    float innerHalo = exp(-d * 4.4);
    float midAura = exp(-d * 1.85);

    // Rotating 3D crystalline energy lattice inside the core
    vec3 localDir = safeNorm(closest);
    vec2 rXZ = rot2(mod(rawAnim * 0.58, TAU)) * localDir.xz;
    vec2 rXY = rot2(mod(-rawAnim * 0.40, TAU)) * vec2(rXZ.x, localDir.y);
    float lattice = pow(max(abs(rXY.x * rXY.y * rXZ.y) * 5.8, 0.0), 1.7);
    float coreLattice = lattice * exp(-d * 5.0) * 1.25;

    // Subtle glowing lower calyx receptacle anchoring petal roots (eliminates any central gap)
    vec3 calyxPos = corePos - vec3(0.0, 0.30, 0.0);
    float dCalyx = length(cross(calyxPos - ro, rd));
    float calyxGlow = exp(-dCalyx * 4.6) * 0.48;

    // Delicate luminous stamen spark hovering right above the core
    vec3 stamenPos = corePos + vec3(0.0, 0.25 + 0.035 * sin(mod(rawAnim * 1.25, TAU)), 0.0);
    float dStamen = length(cross(stamenPos - ro, rd));
    float stamenGlow = exp(-dStamen * 9.5) * 0.58;

    vec3 hotWhite = mix(pCoreColor, vec3(1.0, 0.99, 1.0), 0.70);
    vec3 coreTint = mix(pCoreColor, pPetalColor, 0.36);
    vec3 outerTint = mix(pPetalColor, pFilamentColor, 0.58);

    vec3 col = hotWhite * (pearl * 3.15 + coreLattice + stamenGlow)
             + coreTint * (innerHalo * 1.25 + calyxGlow)
             + outerTint * (midAura * 0.28);

    float unlockBoost = 1.0 + uUnlockPulse * 0.72;
    float gain = pCoreIntensity * (0.86 + 0.16 * corePulse) * lockedCalm * mix(0.65, 1.0, wakeEase) * unlockBoost;
    return applyMoodBias(col * gain, pPalette, 1.0);
}

// Single-cell bounded-jitter 3D parallax cosmic particle plane (zero cell-edge clipping)
vec3 particlePlaneLayer(
    vec3 ro,
    vec3 rd,
    vec3 camRight,
    vec3 camUp,
    vec3 camFwd,
    float planeDist,
    float gridScale,
    float threshold,
    float sizeFactor,
    vec2 driftVel,
    float seed,
    float minDim
) {
    float denom = dot(rd, camFwd);
    if (denom <= 0.05) return vec3(0.0);
    float t = planeDist / denom;
    vec3 worldPt = ro + rd * t;

    vec2 uv = vec2(dot(worldPt, camRight), dot(worldPt, camUp)) * gridScale + driftVel;
    vec2 cell = floor(uv);
    vec2 f = fract(uv) - 0.5;
    vec3 rnd = hash23(cell + seed);
    if (rnd.x < threshold) return vec3(0.0);

    vec2 off = (rnd.yz - 0.5) * 0.52;
    vec2 d = f - off;
    float r2 = dot(d, d);

    float pxScale = gridScale * planeDist / max(minDim, 1.0);
    float sigma = max(sizeFactor, pxScale * 0.62);
    float dotGlow = exp(-r2 / max(2.0 * sigma * sigma, 1e-5));
    float mag = pow(max((rnd.x - threshold) / max(1.0 - threshold, 1e-4), 0.0), 1.85);
    float twinkle = 0.78 + 0.22 * sin(mod(uTime * (0.85 + 1.05 * rnd.y), TAU) + rnd.z * TAU);

    vec3 col = (rnd.y < 0.42) ? pCoreColor : ((rnd.y < 0.76) ? mix(pPetalColor, vec3(0.9, 0.92, 1.0), 0.42) : pFilamentColor);
    return col * mix(0.28, 2.25, mag) * dotGlow * twinkle;
}

// Sub-pixel anti-aliased 3D deep-space starfield layer
vec3 starLayer3D(vec3 dir, float scale, float threshold, float baseSigma2, float seed, float twPhase, float minDim) {
    vec3 p = dir * scale;
    vec3 cell = floor(p);
    vec3 f = fract(p) - 0.5;
    vec3 rnd = hash33(cell + seed);
    if (rnd.x < threshold) return vec3(0.0);

    vec3 d = f - (rnd - 0.5) * 0.62;
    float r2 = dot(d, d);
    float pxCell = scale / max(minDim * 1.05, 1.0);
    float effSigma2 = baseSigma2 + (pxCell * 0.58) * (pxCell * 0.58);
    float energyNorm = baseSigma2 / max(effSigma2, 1e-5);
    float star = exp(-r2 / max(2.0 * effSigma2, 1e-5)) * energyNorm;
    float mag = pow(max((rnd.x - threshold) / max(1.0 - threshold, 1e-4), 0.0), 2.1);
    float tw = 0.86 + 0.14 * sin(twPhase + rnd.z * TAU);
    vec3 tint = mix(mix(vec3(0.76, 0.88, 1.0), pCoreColor, 0.24), mix(vec3(0.96, 0.84, 1.0), pFilamentColor, 0.20), rnd.y);
    return tint * mix(0.26, 2.15, mag) * star * tw;
}

vec3 sampleBackground(vec3 rd, vec2 p, float minDim, float rawAnim, int effDetail) {
    // Near-black obsidian space void
    vec3 bg = vec3(0.0009, 0.0008, 0.0024);

    if (pAtmosphere) {
        // Concentrated atmospheric separation halo directly behind the blossom (outer corners remain deep obsidian)
        float radial = length(p * vec2(0.95, 0.90));
        float halo = exp(-radial * radial * 4.4);
        float softMist = exp(-radial * radial * 1.85) * 0.22;

        vec2 nCoord = rd.xy * 2.6 + vec2(rawAnim * 0.016, -rawAnim * 0.012);
        float mist = noise2(nCoord) * 0.65 + noise2(nCoord * 2.2 + vec2(7.3, 13.1)) * 0.35;

        vec3 atmInner = mix(pPetalColor, pCoreColor, 0.28) * 0.14;
        vec3 atmOuter = mix(pPetalColor, pFilamentColor, 0.42) * 0.055;
        vec3 atm = mix(atmOuter, atmInner, halo) * (0.50 + 0.70 * mist) * (halo * 0.85 + softMist);
        bg += applyMoodBias(atm, pPalette, 0.32);
    }

    if (pParticleDensity > 0.001) {
        float df = clamp(pParticleDensity, 0.0, 2.0);
        float tw0 = mod(rawAnim * 0.85, TAU);
        float t0 = clamp(0.936 - 0.035 * df, 0.83, 0.99);
        vec3 stars = starLayer3D(rd, 46.0, t0, 0.0020, 11.7, tw0, minDim) * 1.05;
        if (effDetail >= 1) {
            vec3 d1 = safeNorm(mat3(0.36, -0.80, 0.48, 0.80, 0.00, -0.60, 0.48, 0.60, 0.64) * rd);
            float t1 = clamp(0.948 - 0.030 * df, 0.86, 0.992);
            float tw1 = mod(rawAnim * (0.85 * 1.2), TAU);
            stars += starLayer3D(d1, 92.0, t1, 0.0015, 43.3, tw1, minDim) * 0.72;
        }
        if (effDetail >= 2) {
            vec3 d2 = safeNorm(mat3(-0.60, 0.48, 0.64, 0.80, 0.36, 0.48, 0.00, 0.80, -0.60) * rd);
            float t2 = clamp(0.958 - 0.024 * df, 0.89, 0.994);
            float tw2 = mod(rawAnim * (0.85 * 0.78), TAU);
            stars += starLayer3D(d2, 148.0, t2, 0.0012, 89.1, tw2, minDim) * 0.48;
        }
        bg += stars * clamp(0.45 + 0.55 * df, 0.0, 1.8);
    }

    return bg;
}

void main() {
    vec2 res = max(uResolution, vec2(1.0));
    float minDim = max(min(res.x, res.y), 1.0);
    vec2 p = (vUv - 0.5) * (res / minDim);

    int effDetail = clamp(pDetail + (uQuality - 1), 0, 2);
    float detailGain = 0.88 + 0.12 * float(pDetail);

    float animRate = max(pMotion, 0.0);
    // Unwrapped continuous base clocks; each independent angular oscillator wraps right before sin/cos/rot2
    float rawAnim = uTime * (0.45 + 0.55 * animRate);
    float rawBreathe = uTime * (0.42 * animRate + 0.06);
    float breathePhase = mod(rawBreathe, TAU);
    float wakeEase = smoothstep(0.0, 2.2, clamp(uScreenOnTime, 0.0, 10.0));

    float corePulse = 0.5 + 0.5 * sin(mod(uTime * (0.95 * animRate + 0.25), TAU));
    float breatheAmp = 0.16 * (0.25 + 0.75 * clamp(animRate, 0.0, 1.5));
    float openAmt = clamp(pPetalOpen + 0.045 * sin(breathePhase) * clamp(animRate, 0.0, 1.5) - 0.05 * (1.0 - wakeEase), 0.0, 1.0);

    float lockEase = smoothstep(0.0, 1.0, clamp(uLockState, 0.0, 1.0));
    float sweepOn = pUnlockSweep ? 1.0 : 0.0;
    float lockedAmt = (1.0 - lockEase) * sweepOn;
    float pulseArc = clamp(uUnlockPulse, 0.0, 1.0) * sweepOn;
    float lockedCalm = 1.0 - 0.18 * lockedAmt;

    // Aspect-adaptive hero pitch & framing: monumental sculptural presence on phones and tablets
    float aspectRatio = res.x / res.y;
    float landscapeBlend = smoothstep(0.65, 1.35, aspectRatio);
    float basePitch = mix(0.69, 0.56, landscapeBlend);
    float aspectPad = mix(1.06, 0.99, landscapeBlend);

    float scrollOff = uScroll - 0.5;
    float idleOrbit = sin(mod(uTime * 0.08 * animRate, TAU)) * 0.16;
    float yaw = idleOrbit + uGyro.x * 0.44 + scrollOff * 0.58 - 0.62 * lockedAmt + 0.18 * pulseArc;
    float pitch = clamp(basePitch + uGyro.y * 0.28 + 0.22 * lockedAmt - 0.08 * pulseArc + 0.03 * cos(breathePhase), 0.14, 1.22);

    float camDist = (9.15 * aspectPad / max(pBloomScale, 0.4)) - 0.72 * lockedAmt - 0.40 * pulseArc;
    camDist = max(camDist, 5.2);

    vec3 target = vec3(0.0, 0.26, 0.0);
    float cosP = cos(pitch);
    vec3 ro = target + vec3(camDist * cosP * sin(yaw), camDist * sin(pitch), camDist * cosP * cos(yaw));
    vec3 forward = safeNorm(target - ro);
    vec3 baseRight = safeNorm(cross(forward, vec3(0.0, 1.0, 0.0)));
    vec3 baseUp = safeNorm(cross(baseRight, forward));

    float roll = 0.15 - 0.26 * lockedAmt - 0.08 * pulseArc - scrollOff * 0.05;
    float cr = cos(roll);
    float sr = sin(roll);
    vec3 right = baseRight * cr + baseUp * sr;
    vec3 up = -baseRight * sr + baseUp * cr;
    vec3 rd = safeNorm(right * p.x + up * p.y + forward * 1.16);

    vec3 corePos = vec3(0.0, 0.42 + 0.035 * sin(breathePhase + 0.6), 0.0);
    vec2 physClamped = clamp(uPhysics, vec2(-1.0), vec2(1.0));
    vec2 swayXZ = physClamped * 0.16;
    float physShift = (physClamped.x - physClamped.y) * 0.14;

    // Conservative bounding-sphere cull (R = 4.25): outer deep-space pixels skip all petal, filament, and core math
    vec3 toBound = target - ro;
    float bProj = dot(toBound, rd);
    float d2Bound = dot(toBound, toBound) - bProj * bProj;
    bool inFlowerBounds = (bProj > 0.0) && (d2Bound < 18.0625);

    vec3 accum = vec3(0.0);
    float T = 1.0;

    // 1. Subtle foreground cosmic bokeh particles
    if (pParticleDensity > 0.001 && effDetail >= 1) {
        float fgThresh = clamp(0.954 - 0.022 * pParticleDensity, 0.88, 0.992);
        vec2 fgDrift = vec2(rawAnim * 0.042, -rawAnim * 0.072);
        vec3 fgParts = particlePlaneLayer(
            ro, rd, right, up, forward,
            max(camDist - 2.9, 1.8), 0.74, fgThresh, 0.032, fgDrift, 19.3, minDim
        );
        accum += fgParts * 0.44 * clamp(pParticleDensity, 0.0, 2.0);
    }

    if (inFlowerBounds) {
        // Collect up to 6 depth-sorted front-to-back crystalline petal hits across 4-5 concentric whorls
        vec4 hitData[6];
        int  hitWhorl[6];
        int  hitCount = 0;

        int whorlCount = (effDetail >= 1) ? 5 : 4;
        for (int w = 0; w < 5; w++) {
            if (w >= whorlCount) break;
            vec4 geom = whorlGeom(w);
            vec4 shape = whorlShape(w, openAmt, breatheAmp, rawBreathe);

            float k = shape.y;
            float y0 = shape.x;

            float A = k * (rd.x * rd.x + rd.z * rd.z);
            float B = 2.0 * k * (ro.x * rd.x + ro.z * rd.z) - rd.y;
            float C = k * (ro.x * ro.x + ro.z * ro.z) - ro.y + y0;

            float roots[2];
            roots[0] = -1.0;
            roots[1] = -1.0;

            if (abs(A) < 1e-5) {
                if (abs(B) > 1e-5) roots[0] = -C / B;
            } else {
                float disc = B * B - 4.0 * A * C;
                if (disc >= 0.0) {
                    float sq = sqrt(max(disc, 0.0));
                    float inv2A = 0.5 / A;
                    roots[0] = (-B - sq) * inv2A;
                    roots[1] = (-B + sq) * inv2A;
                }
            }

            for (int rIdx = 0; rIdx < 2; rIdx++) {
                float tCand = roots[rIdx];
                if (tCand > 0.25) {
                    vec4 h = testPetalHit(ro, rd, tCand, w, geom, shape, swayXZ, minDim, effDetail);
                    if (h.w > 0.004) {
                        if (hitCount < 6) {
                            int pos = hitCount;
                            for (int kSlot = 5; kSlot > 0; kSlot--) {
                                if (kSlot <= hitCount && h.x < hitData[kSlot - 1].x) {
                                    hitData[kSlot] = hitData[kSlot - 1];
                                    hitWhorl[kSlot] = hitWhorl[kSlot - 1];
                                    pos = kSlot - 1;
                                }
                            }
                            hitData[pos] = h;
                            hitWhorl[pos] = w;
                            hitCount++;
                        } else if (h.x < hitData[5].x) {
                            int pos = 5;
                            for (int kSlot = 5; kSlot > 0; kSlot--) {
                                if (h.x < hitData[kSlot - 1].x) {
                                    hitData[kSlot] = hitData[kSlot - 1];
                                    hitWhorl[kSlot] = hitWhorl[kSlot - 1];
                                    pos = kSlot - 1;
                                }
                            }
                            hitData[pos] = h;
                            hitWhorl[pos] = w;
                        }
                    }
                }
            }
        }

        // Analytical intersections for orbiting 3D plasma filament shells
        bool useFilaments = (pFilaments > 0.005);
        int shellCount = (effDetail >= 1) ? 3 : 2;
        vec2 fSpan0 = vec2(-1.0);
        vec2 fSpan1 = vec2(-1.0);
        vec2 fSpan2 = vec2(-1.0);
        mat3 fRot0 = mat3(1.0);
        mat3 fRot1 = mat3(1.0);
        mat3 fRot2 = mat3(1.0);
        vec3 fInv0 = vec3(1.0 / 1.32, 1.0 / 1.52, 1.0 / 1.32);
        vec3 fInv1 = vec3(1.0 / 2.58, 1.0 / 1.48, 1.0 / 2.58);
        vec3 fInv2 = vec3(1.0 / 3.45, 1.0 / 1.92, 1.0 / 3.45);

        if (useFilaments) {
            float c0 = cos(0.24); float s0 = sin(0.24);
            fRot0 = mat3(1.0, 0.0, 0.0, 0.0, c0, -s0, 0.0, s0, c0);
            fSpan0 = intersectEllipsoid(ro, rd, corePos, fInv0, fRot0);

            float c1 = cos(0.48); float s1 = sin(0.48);
            fRot1 = mat3(c1, -s1, 0.0, s1, c1, 0.0, 0.0, 0.0, 1.0);
            fSpan1 = intersectEllipsoid(ro, rd, corePos, fInv1, fRot1);

            if (shellCount >= 3) {
                float c2 = cos(-0.52); float s2 = sin(-0.52);
                fRot2 = mat3(c2, 0.0, s2, 0.0, 1.0, 0.0, -s2, 0.0, c2)
                      * mat3(1.0, 0.0, 0.0, 0.0, 0.86, 0.51, 0.0, -0.51, 0.86);
                fSpan2 = intersectEllipsoid(ro, rd, corePos, fInv2, fRot2);
            }
        }

        // 2. Front-half plasma filament crossings
        float tCore = dot(corePos - ro, rd);
        if (useFilaments) {
            if (fSpan2.x > 0.25 && fSpan2.x < tCore) {
                accum += T * evalFilamentOnShell(ro + rd * fSpan2.x, rd, corePos, fInv2, fRot2, 2.0, rawAnim, physShift, minDim) * lockedCalm;
            }
            if (fSpan1.x > 0.25 && fSpan1.x < tCore) {
                accum += T * evalFilamentOnShell(ro + rd * fSpan1.x, rd, corePos, fInv1, fRot1, 1.0, rawAnim, physShift, minDim) * lockedCalm;
            }
        }

        // 3. Sorted translucent crystal petals interleaved with inner filaments & central energy core
        bool coreInjected = false;
        bool innerFrontDone = false;
        for (int i = 0; i < 6; i++) {
            if (i >= hitCount || T < 0.02) break;

            vec4 h = hitData[i];
            int w = hitWhorl[i];

            if (useFilaments && !innerFrontDone && fSpan0.x > 0.25 && h.x >= fSpan0.x) {
                accum += T * evalFilamentOnShell(ro + rd * fSpan0.x, rd, corePos, fInv0, fRot0, 0.0, rawAnim, physShift, minDim) * lockedCalm;
                innerFrontDone = true;
            }

            if (!coreInjected && h.x >= tCore) {
                accum += T * shadeEnergyCore(ro, rd, corePos, corePulse, rawAnim, lockedCalm, wakeEase);
                coreInjected = true;
            }

            vec4 geom = whorlGeom(w);
            vec4 shape = whorlShape(w, openAmt, breatheAmp, rawBreathe);
            vec4 pShade = shadePetal(ro, rd, h, w, geom, shape, corePos, corePulse, rawAnim, detailGain, lockedCalm, effDetail);

            accum += T * pShade.rgb;
            T *= (1.0 - pShade.a);
        }

        if (useFilaments && !innerFrontDone && fSpan0.x > 0.25 && T > 0.02) {
            accum += T * evalFilamentOnShell(ro + rd * fSpan0.x, rd, corePos, fInv0, fRot0, 0.0, rawAnim, physShift, minDim) * lockedCalm;
        }

        if (!coreInjected && T > 0.02) {
            accum += T * shadeEnergyCore(ro, rd, corePos, corePulse, rawAnim, lockedCalm, wakeEase);
        }

        // 4. Back-half plasma filament crossings shining softly through translucent petals
        if (useFilaments && T > 0.02) {
            if (fSpan0.y > tCore) {
                accum += T * evalFilamentOnShell(ro + rd * fSpan0.y, rd, corePos, fInv0, fRot0, 0.0, rawAnim, physShift, minDim) * lockedCalm * 0.85;
            }
            if (fSpan1.y > tCore) {
                accum += T * evalFilamentOnShell(ro + rd * fSpan1.y, rd, corePos, fInv1, fRot1, 1.0, rawAnim, physShift, minDim) * lockedCalm * 0.85;
            }
            if (shellCount >= 3 && fSpan2.y > tCore) {
                accum += T * evalFilamentOnShell(ro + rd * fSpan2.y, rd, corePos, fInv2, fRot2, 2.0, rawAnim, physShift, minDim) * lockedCalm * 0.80;
            }
        }
    }

    // 5. Mid-field parallax cosmic particles & obsidian deep-space backdrop
    if (T > 0.015) {
        if (pParticleDensity > 0.001) {
            float midThresh = clamp(0.920 - 0.038 * pParticleDensity, 0.82, 0.988);
            vec2 midDrift = vec2(-rawAnim * 0.024, -rawAnim * 0.042);
            vec3 midParts = particlePlaneLayer(
                ro, rd, right, up, forward,
                camDist + 1.8, 1.35, midThresh, 0.019, midDrift, 57.1, minDim
            );
            accum += T * midParts * 0.70 * clamp(pParticleDensity, 0.0, 2.0);
        }
        accum += T * sampleBackground(rd, p, minDim, rawAnim, effDetail);
    }

    // Subtle atmospheric depth separation veil around core
    if (pAtmosphere) {
        float coreScreenD = length(cross(corePos - ro, rd));
        float veil = exp(-coreScreenD * 0.95) * 0.042 * (0.78 + 0.22 * corePulse) * lockedCalm;
        accum += mix(pPetalColor, pCoreColor, 0.45) * veil;
    }

    vec3 color = clamp(max(accum, vec3(0.0)), vec3(0.0), vec3(24.0));
    fragColor = vec4(color, 1.0);
}
