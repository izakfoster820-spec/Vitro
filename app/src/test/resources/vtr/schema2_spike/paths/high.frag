#version 300 es
precision highp float;

in vec2 vUv;
out vec4 fragColor;

uniform float uTime;
uniform vec2 uResolution;
uniform vec3 pAccent;

void main() {
    vec2 uv = (vUv - 0.5) * vec2(uResolution.x / max(uResolution.y, 1.0), 1.0);
    float ringA = sin(length(uv) * 18.0 - uTime * 1.4);
    float ringB = cos(atan(uv.y, uv.x) * 6.0 + uTime * 0.8);
    float band = 0.5 + 0.25 * ringA + 0.25 * ringB;
    vec3 color = pAccent * (0.35 + 0.65 * band);
    fragColor = vec4(color, 1.0);
}
