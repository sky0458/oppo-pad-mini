#version 450
layout(set = 0, binding = 0) uniform sampler2D desktop;
layout(location = 0) out vec4 color;
// VkSurfaceTransformFlagBitsKHR, specialized once per output owner.
layout(constant_id = 0) const uint rotation = 1u;
layout(constant_id = 1) const uint outputWidth = 1u;
layout(constant_id = 2) const uint outputHeight = 1u;
void main() {
    ivec2 size = ivec2(outputWidth, outputHeight);
    // Inverse of clockwise pre-rotation, exact integer texel selection.
    ivec2 p = ivec2(gl_FragCoord.xy);
    if (rotation != 1u) {
        if (rotation == 2u) p = ivec2(p.y, size.y - 1 - p.x);
        else if (rotation == 4u) p = size - 1 - p;
        else if (rotation == 8u) p = ivec2(size.x - 1 - p.y, p.x);
    }
    if (size == textureSize(desktop, 0)) color = texelFetch(desktop, p, 0);
    else color = textureLod(desktop, (vec2(p) + 0.5) / vec2(size), 0.0);
}
