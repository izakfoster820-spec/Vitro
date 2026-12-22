#version 300 es
precision highp float;
in vec2 vUv;
layout(location = 1) out vec4 fragColor;
void main() {
    fragColor = vec4(vUv, 0.5, 1.0);
}
