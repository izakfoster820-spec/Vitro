#version 300 es
precision highp float;
uniform sampler2D tBomb;
in vec2 vUv;
out vec4 fragColor;
void main() {
    fragColor = vec4(texture(tBomb, vUv).rgb, 1.0);
}
