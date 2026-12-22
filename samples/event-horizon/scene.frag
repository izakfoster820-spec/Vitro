#version 300 es
precision highp float;
precision highp int;

// ---- Vitro engine uniforms ----
uniform float uTime;
uniform vec2  uResolution;
uniform vec2  uGyro;
uniform float uScroll;
uniform float uLockState;
uniform float uUnlockPulse;
uniform int   uQuality;

// ---- Package params ----
uniform float pMass;
uniform float pLensing;
uniform float pSpin;
uniform int   pPalette;
uniform vec3  pCoreColor;
uniform vec3  pOuterColor;
uniform float pDiskDensity;
uniform float pDiskBrightness;
uniform float pDoppler;
uniform float pDistance;
uniform float pInclination;
uniform float pStarDensity;
uniform float pNebula;
uniform bool  pUnlockSweep;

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

// Fast dot-product hashes (zero sin calls for high mobile GPU occupancy)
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

float noise3(vec3 p) {
    vec3 i = floor(p);
    vec3 f = fract(p);
    vec3 u = f * f * (3.0 - 2.0 * f);
    float n00 = mix(hash31(i), hash31(i + vec3(1.0, 0.0, 0.0)), u.x);
    float n10 = mix(hash31(i + vec3(0.0, 1.0, 0.0)), hash31(i + vec3(1.0, 1.0, 0.0)), u.x);
    float n01 = mix(hash31(i + vec3(0.0, 0.0, 1.0)), hash31(i + vec3(1.0, 0.0, 1.0)), u.x);
    float n11 = mix(hash31(i + vec3(0.0, 1.0, 1.0)), hash31(i + vec3(1.0, 1.0, 1.0)), u.x);
    return mix(mix(n00, n10, u.y), mix(n01, n11, u.y), u.z);
}

// Palette tonal bias (preserves full user pCoreColor / pOuterColor authority)
vec3 applyMoodBias(vec3 c, int palette, float temp) {
    if (palette == 1) {
        return c * mix(vec3(0.90, 0.98, 1.14), vec3(0.95, 1.02, 1.08), temp);
    } else if (palette == 2) {
        vec3 deep = pow(max(c, vec3(1e-4)), vec3(1.12)) * vec3(1.12, 0.88, 0.80);
        return mix(deep, c * vec3(1.06, 0.97, 0.90), temp);
    } else if (palette == 3) {
        float luma = dot(c, vec3(0.2126, 0.7152, 0.0722));
        return mix(c, vec3(luma) * vec3(0.95, 0.98, 1.05), 0.34);
    }
    return c * mix(vec3(1.05, 0.96, 0.88), vec3(1.02, 1.00, 0.96), temp);
}

vec4 shadeDiskHit(
    vec3 hitPos,
    vec3 rayDir,
    float rs,
    float rIn,
    float rOut,
    int fbmOctaves,
    float lockedCalm
) {
    float r = length(hitPos.xz);
    float uRad = clamp((r - rIn) / max(rOut - rIn, 1e-4), 0.0, 1.0);
    // Tight plunging-region edge anchored directly against the photon sphere (zero detached gap)
    float innerEdge = smoothstep(0.0, 0.025, uRad);
    float outerEdge = pow(max(1.0 - smoothstep(0.32, 1.0, uRad), 0.0), 1.55);
    float radialMask = innerEdge * outerEdge;
    if (radialMask <= 1e-4) {
        return vec4(0.0);
    }

    // Seamless logarithmic spiral Keplerian shear (zero atan seam, stable at large uTime)
    float rNorm = max(r / max(rs, 1e-4), 1.0);
    float spiral = log(rNorm) * 3.55;
    vec2 diskCoord = hitPos.xz / max(rs, 1e-4);

    float slowAngle = mod(uTime * 0.22 * pSpin, TAU);
    float fastAngle = mod(uTime * 0.56 * pSpin, TAU);
    vec2 qOuter = rot2(slowAngle + spiral) * diskCoord;
    vec2 qInner = rot2(fastAngle + spiral * 1.40) * diskCoord;

    float plasma = fbm2(qOuter * 1.45 + vec2(0.0, rNorm * 0.55), fbmOctaves);
    float fine = noise2(qInner * 3.6 - vec2(rNorm * 1.35, 0.0));
    float innerBlend = pow(max(1.0 - uRad, 0.0), 1.20);
    float swirl = mix(plasma, plasma * 0.56 + fine * 0.44, innerBlend);

    // Crisp fibrous plasma streaks, hot knots, and bright plunging-region corona
    float ridgeA = 1.0 - abs(sin(rNorm * 8.6 - swirl * 6.2));
    float ridgeB = 1.0 - abs(sin(rNorm * 16.0 + fine * 4.8 - plasma * 3.2));
    float strands = pow(max(ridgeA, 0.0), 1.65) * 0.62 + pow(max(ridgeB, 0.0), 2.1) * 0.38;
    float filament = mix(0.22, 1.12, smoothstep(0.16, 0.86, swirl));
    float hotKnots = pow(max(plasma * fine * 1.55, 0.0), 2.45) * (1.0 - uRad * 0.72);
    float plungingCorona = exp(-uRad * 7.5) * 1.05;
    float density = radialMask * (filament * (0.48 + 0.68 * strands) + hotKnots * 0.68 + plungingCorona) * pDiskDensity;

    // Relativistic Doppler beaming
    vec3 tangent = safeNorm(vec3(-hitPos.z, 0.0, hitPos.x));
    float vLos = dot(tangent, -rayDir);
    float beta = clamp(0.46 * sqrt(max(rs / max(r, rs), 0.0)) * pDoppler, 0.0, 0.64);
    float dopplerGain = pow(clamp((1.0 + beta * vLos) / max(1.0 - beta * vLos, 0.24), 0.26, 3.3), 0.90);

    // Direct user pCoreColor -> pOuterColor gradient + subtle mood bias
    float temp = pow(max(1.0 - uRad, 0.0), 1.48);
    vec3 col = applyMoodBias(mix(pOuterColor, pCoreColor, smoothstep(0.06, 0.90, temp)), pPalette, temp);
    col = mix(col, pCoreColor * vec3(1.10, 1.14, 1.24), clamp(vLos * pDoppler * 0.28, 0.0, 0.36));
    col = mix(col, pOuterColor * vec3(0.95, 0.62, 0.44), clamp(-vLos * pDoppler * 0.34, 0.0, 0.44));

    // Unlock pulse outward relativistic ripple
    float pulseWave = 0.0;
    if (uUnlockPulse > 0.001) {
        float waveR = mix(0.04, 0.95, clamp(1.0 - uUnlockPulse, 0.0, 1.0));
        pulseWave = uUnlockPulse * (0.28 + 0.72 * exp(-pow((uRad - waveR) * 6.5, 2.0)));
    }

    float gain = pDiskBrightness * dopplerGain * (0.32 + 2.35 * temp + hotKnots * 1.40 + plungingCorona * 0.78)
               * lockedCalm * (1.0 + pulseWave * 0.55);
    float alpha = clamp(density * 0.78 + plungingCorona * radialMask * 0.35, 0.0, 0.97);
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
    float mag = pow(max((rnd.x - threshold) / max(1.0 - threshold, 1e-4), 0.0), 2.3);
    vec3 starCol = (rnd.y < 0.30) ? vec3(0.74, 0.87, 1.00)
                 : ((rnd.y > 0.74) ? vec3(1.00, 0.83, 0.64) : vec3(1.00, 0.98, 0.95));
    return starCol * mix(0.20, 2.5, mag) * star;
}

vec3 sampleDeepSpace(vec3 escDir, float starOcc) {
    vec3 col = vec3(0.0022, 0.0026, 0.0044);

    if (pNebula > 0.001) {
        vec3 gDir = safeNorm(mat3(0.84, 0.34, -0.42, -0.28, 0.92, 0.27, 0.47, -0.11, 0.88) * escDir);
        float n1 = noise3(gDir * 2.8 + vec3(1.4, -0.7, 2.1));
        float n2 = noise3(gDir * 5.8 - vec3(2.3, 1.1, -1.8));
        float cloud = n1 * 0.67 + n2 * 0.33;
        float band = exp(-abs(gDir.y) * 4.4);
        float dustLane = smoothstep(0.32, 0.74, n2);

        vec3 nebA = vec3(0.042, 0.048, 0.088);
        vec3 nebB = vec3(0.072, 0.040, 0.024);
        if (pPalette == 1) {
            nebA = vec3(0.032, 0.072, 0.145);
            nebB = vec3(0.015, 0.038, 0.078);
        } else if (pPalette == 2) {
            nebA = vec3(0.105, 0.024, 0.018);
            nebB = vec3(0.045, 0.014, 0.028);
        } else if (pPalette == 3) {
            nebA = vec3(0.028, 0.034, 0.046);
            nebB = vec3(0.016, 0.020, 0.028);
        }

        vec3 nebCol = mix(nebB, nebA, smoothstep(0.25, 0.80, cloud));
        float nebAmt = band * smoothstep(0.22, 0.84, cloud) * (1.0 - 0.56 * dustLane);
        float wideGlow = (0.14 + 0.34 * cloud) * exp(-abs(gDir.y) * 1.9);
        col += nebCol * (nebAmt * 1.45 + wideGlow * 0.42) * pNebula * mix(0.25, 1.0, starOcc);
    }

    if (pStarDensity > 0.001 && starOcc > 0.005) {
        float df = clamp(pStarDensity, 0.0, 2.0);
        float t0 = clamp(0.952 - 0.032 * df, 0.85, 0.992);
        float t1 = clamp(0.966 - 0.028 * df, 0.88, 0.995);
        vec3 d1 = safeNorm(mat3(0.36, -0.80, 0.48, 0.80, 0.00, -0.60, 0.48, 0.60, 0.64) * escDir);
        vec3 stars = starLayer3D(escDir, 58.0, t0, 155.0, 11.3)
                   + starLayer3D(d1, 108.0, t1, 235.0, 37.7) * 0.85;
        col += stars * clamp(0.55 + 0.45 * df, 0.0, 1.8) * starOcc;
    }

    return col;
}

void main() {
    vec2 res = max(uResolution, vec2(1.0));
    vec2 p = (vUv - 0.5) * (res / max(min(res.x, res.y), 1.0));

    float rs = 0.78 * pMass;
    float gravCoeff = 1.5 * rs * pLensing;
    float rPhoton = max(rs * 1.05, gravCoeff);
    // Anchor inner luminous plasma tightly against the photon sphere to eliminate any hollow star gap
    float rIn = max(rs * 1.12, rPhoton * 1.02);
    float rOut = rs * 6.20;

    // Dramatic Lock-to-Home 3D camera sweep + Studio Simulate Unlock camera arc
    float lockEase = smoothstep(0.0, 1.0, clamp(uLockState, 0.0, 1.0));
    float sweepOn = pUnlockSweep ? 1.0 : 0.0;
    float lockedAmt = (1.0 - lockEase) * sweepOn;
    float pulseArc = clamp(uUnlockPulse, 0.0, 1.0) * sweepOn;
    float lockedCalm = 1.0 - 0.20 * lockedAmt;

    float scrollOffset = uScroll - 0.5;
    // Lock Screen: rotated yaw (-42 deg), steeper vantage (+25 deg), counter-tilted roll (-6 deg), closer framing
    // Home Screen: iconic low edge-on Interstellar angle with heroic ~21 deg diagonal cinema roll
    float yaw = uGyro.x * 0.42 + scrollOffset * 0.65 - 0.74 * lockedAmt + 0.22 * pulseArc;
    float pitch = clamp(pInclination + uGyro.y * 0.28 + 0.44 * lockedAmt + 0.09 * pulseArc, -0.85, 0.92);
    float camDist = max(pDistance - 1.25 * lockedAmt - 0.65 * pulseArc, rs * 4.2);

    float cosP = cos(pitch);
    vec3 ro = vec3(camDist * cosP * sin(yaw), camDist * sin(pitch), camDist * cosP * cos(yaw));
    vec3 forward = safeNorm(-ro);
    vec3 baseRight = safeNorm(cross(forward, vec3(0.0, 1.0, 0.0)));
    vec3 baseUp = safeNorm(cross(baseRight, forward));

    float roll = 0.37 - 0.48 * lockedAmt - 0.12 * pulseArc - scrollOffset * 0.06;
    float cr = cos(roll);
    float sr = sin(roll);
    vec3 right = baseRight * cr + baseUp * sr;
    vec3 up = -baseRight * sr + baseUp * cr;
    vec3 rd = safeNorm(right * p.x + up * p.y + forward * 0.92);

    // Exact fast step budgets preserved from v1.1.0 (Battery = 38, Balanced = 52, Ultra = 68)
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

        // Analytical segment closest approach for razor-sharp shadow & photon ring
        vec3 seg = pos - prevPos;
        float tClose = clamp(-dot(prevPos, seg) / max(dot(seg, seg), 1e-6), 0.0, 1.0);
        vec3 closePt = prevPos + seg * tClose;
        float segMinR = length(closePt);
        if (segMinR < minR) {
            minR = segMinR;
            minDoppler = dot(safeNorm(vec3(-closePt.z, 0.0, closePt.x)), -safeNorm(vel));
        }
        if (segMinR < rs * 1.01) {
            absorbed = true;
            break;
        }

        // Exact equatorial plane crossing (zero stepping/dotted artifacts at every tier)
        if (prevPos.y * pos.y <= 0.0) {
            float denom = prevPos.y - pos.y;
            float tHit = (abs(denom) > 1e-6) ? clamp(prevPos.y / denom, 0.0, 1.0) : 0.5;
            vec3 hitPos = mix(prevPos, pos, tHit);
            float hitR = length(hitPos.xz);
            if (hitR > rIn * 0.96 && hitR < rOut * 1.04) {
                vec3 rayDir = safeNorm(vel);
                vec4 disk = shadeDiskHit(hitPos, rayDir, rs, rIn, rOut, fbmOctaves, lockedCalm);
                float crossWeight = clamp(0.50 / max(abs(rayDir.y), 0.18), 0.50, 2.2);
                accum += transmittance * disk.rgb * crossWeight * 0.86;
                transmittance *= (1.0 - clamp(disk.a * crossWeight, 0.0, 0.96));
                if (transmittance < 0.015) {
                    break;
                }
            }
        }
    }

    vec3 color = accum;

    // Razor-sharp inner double photon ring, plunging-corona bridge & occluded near-core starfield
    if (!absorbed) {
        float ringDist = max(minR - rPhoton, 0.0) / max(rs, 1e-4);
        float innerEdge = exp(-ringDist * ((uQuality >= 2) ? 32.0 : 26.0));
        float secondEdge = exp(-abs(ringDist - 0.11) * 26.0) * 0.52;
        float coronaBridge = exp(-ringDist * 4.2) * 0.34;

        float ringDoppler = clamp(1.0 + 0.30 * minDoppler * pDoppler, 0.52, 1.60);
        float pulseShimmer = 1.0 + uUnlockPulse * (pUnlockSweep ? 0.62 : 0.26);
        vec3 photonCol = applyMoodBias(pCoreColor, pPalette, 1.0);
        vec3 bridgeCol = applyMoodBias(mix(pOuterColor, pCoreColor, 0.65), pPalette, 0.8);
        float ringScale = pDiskBrightness * ringDoppler * lockedCalm * pulseShimmer;
        color += transmittance * (photonCol * (innerEdge * 2.65 + secondEdge * 1.18) + bridgeCol * coronaBridge) * ringScale;

        if (transmittance > 0.02) {
            // Attenuate stray stars tightly around the critical curve / photon ring
            float starOcc = smoothstep(0.22, 1.45, ringDist);
            color += transmittance * sampleDeepSpace(safeNorm(vel), starOcc);
        }
    }

    color = clamp(max(color, vec3(0.0)), vec3(0.0), vec3(24.0));
    fragColor = vec4(color, 1.0);
}
