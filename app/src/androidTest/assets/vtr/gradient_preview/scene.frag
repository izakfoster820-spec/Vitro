#version 300 es
precision highp float;
in vec2 vUv;
out vec4 fragColor;
void main() {
    if (vUv.y > 0.5) {
        fragColor = vec4(1.8, 0.02, 0.02, 1.0);
    } else {
        fragColor = vec4(0.02, 0.02, 1.8, 1.0);
    }
}
