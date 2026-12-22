#version 300 es
precision highp float;
uniform sampler2D tTexA;
uniform sampler2D tTexB;
uniform sampler2D tTexC;
uniform sampler2D tTexD;
uniform sampler2D tTexE;
in vec2 vUv;
out vec4 fragColor;
void main() {
    vec3 c = texture(tTexA, vUv).rgb + texture(tTexB, vUv).rgb + texture(tTexC, vUv).rgb
           + texture(tTexD, vUv).rgb + texture(tTexE, vUv).rgb;
    fragColor = vec4(c * 0.2, 1.0);
}
