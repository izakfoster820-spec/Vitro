#version 300 es
precision highp float;
precision highp int;

uniform float uTime;
uniform vec2 uResolution;

in vec2 vUv;
out vec4 fragColor;

void main() {
    vec3 col = undeclaredIdentifier * 0.5;
    fragColor = vec4(col, 1.0);
}
