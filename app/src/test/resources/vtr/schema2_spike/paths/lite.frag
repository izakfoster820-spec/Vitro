#version 300 es
precision mediump float;

in vec2 vUv;
out vec4 fragColor;

uniform float uTime;
uniform vec2 uResolution;
uniform vec3 pAccent;

void main() {
    vec2 uv = (vUv - 0.5) * vec2(uResolution.x / max(uResolution.y, 1.0), 1.0);
    float wave = 0.5 + 0.5 * sin(length(uv) * 10.0 - uTime);
    vec3 color = pAccent * (0.4 + 0.4 * wave);
    fragColor = vec4(color, 1.0);
}
