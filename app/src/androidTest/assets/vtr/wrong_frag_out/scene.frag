#version 300 es
precision highp float;
in vec2 vUv;
out vec4 otherColor;
void main() {
    otherColor = vec4(vUv, 0.5, 1.0);
}
