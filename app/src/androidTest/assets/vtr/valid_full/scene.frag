#version 300 es
precision highp float;
precision highp int;

uniform float uTime;
uniform vec2 uResolution;
uniform vec2 uGyro;
uniform float uScroll;
uniform float uLockState;
uniform float uUnlockPulse;
uniform int uQuality;

uniform float pDiskGlow;
uniform vec3 pDiskTint;
uniform bool pLensing;
uniform int pStyle;
uniform sampler2D tPlasma;
uniform sampler2D tNoise;

in vec2 vUv;
out vec4 fragColor;

void main() {
    vec2 uv = vUv + uGyro * 0.02 + vec2(uScroll * 0.01, 0.0);
    vec3 plasma = texture(tPlasma, uv).rgb;
    float noise = texture(tNoise, uv).r;
    float mode = float(pStyle) * 0.1 + float(uQuality) * 0.05;
    float lens = pLensing ? 1.0 : 0.5;
    float pulse = 1.0 + uUnlockPulse * 0.5;
    vec3 col = plasma * pDiskTint * pDiskGlow * lens * pulse * (0.5 + 0.5 * noise)
        + vec3(0.01 * sin(uTime) + mode + 0.0001 * uResolution.x + 0.1 * uLockState);
    fragColor = vec4(max(col, vec3(0.0)), 1.0);
}
