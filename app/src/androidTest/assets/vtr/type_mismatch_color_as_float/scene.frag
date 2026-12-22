#version 300 es
precision highp float;
uniform float pTint;
in vec2 vUv;
out vec4 fragColor;
void main() {
    fragColor = vec4(vec3(pTint), 1.0);
}
