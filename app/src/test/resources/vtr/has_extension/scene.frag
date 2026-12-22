#version 300 es
#extension GL_OES_standard_derivatives : enable
precision highp float;
in vec2 vUv;
out vec4 fragColor;
void main() {
    fragColor = vec4(vUv, 0.0, 1.0);
}
