#version 450
layout(set = 0, binding = 0) uniform sampler2D desktop;
layout(location = 0) out vec4 color;
void main() {
    // 1:1 exact integer texel selection, Vulkan upper-left origin.
    color = texelFetch(desktop, ivec2(gl_FragCoord.xy), 0);
}
