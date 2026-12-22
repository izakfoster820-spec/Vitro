#version 300 es
precision highp float;
precision highp int;

// ---- Vitro engine uniforms (declare only the ones you use) ----
uniform float uTime;        // visible seconds, [0, 14400); wraps only while invisible
uniform vec2  uResolution;  // scene buffer size in px (already tier-scaled)
uniform vec2  uGyro;        // [-1,1]^2  x=yaw(right +), y=pitch(up +)
uniform float uScroll;      // [0,1]; 0.5 when unavailable/disabled/preview
uniform float uLockState;   // 0 = locked ... 1 = unlocked
uniform float uUnlockPulse; // 0->1->0 over 1.5 s on unlock, else 0
uniform int   uQuality;     // 0 Battery, 1 Balanced, 2 Ultra

// ---- Package params: names must match manifest.json ----
uniform float pRingGlow;
uniform vec3  pAccent;      // linear RGB
uniform bool  pPulseReact;
uniform int   pPalette;

in vec2 vUv;                // [0,1]^2, origin bottom-left
out vec4 fragColor;         // rgb = linear HDR radiance >= 0

void main() {
    float aspect = uResolution.x / max(uResolution.y, 1.0);
    vec2 p = (vUv - 0.5) * vec2(aspect, 1.0);
    p += uGyro * 0.08 + vec2((uScroll - 0.5) * 0.12, 0.0);

    float dist = length(p);
    float angle = atan(p.y, p.x);

    float pulseBoost = pPulseReact ? (1.0 + uUnlockPulse * 0.85) : 1.0;
    float radius = 0.28 + 0.02 * sin(angle * 3.0 + uTime * 0.6) + 0.04 * (1.0 - uLockState);
    float width = (uQuality >= 1) ? 0.012 : 0.018;
    float ring = exp(-abs(dist - radius) / width) * pRingGlow * pulseBoost;

    vec3 bgBase = vec3(0.012, 0.013, 0.018);
    if (pPalette == 1) {
        bgBase = vec3(0.008, 0.018, 0.032);
    } else if (pPalette == 2) {
        bgBase = vec3(0.026, 0.010, 0.009);
    }

    vec3 halo = pAccent * exp(-dist * 3.5) * 0.18 * (0.6 + 0.4 * uLockState);
    vec3 color = bgBase + halo + pAccent * ring;
    fragColor = vec4(max(color, vec3(0.0)), 1.0);
}
