#version 450
layout(set = 0, binding = 0) uniform sampler2D desktop;
layout(location = 0) out vec4 color;
// VkSurfaceTransformFlagBitsKHR, specialized once per output owner.
layout(constant_id = 0) const uint rotation = 1u;
void main() {
    // Inverse of clockwise pre-rotation, exact integer texel selection.
    ivec2 p = ivec2(gl_FragCoord.xy);
    if (rotation != 1u) {
        ivec2 size = textureSize(desktop, 0);
        if (rotation == 2u) p = ivec2(p.y, size.y - 1 - p.x);
        else if (rotation == 4u) p = size - 1 - p;
        else if (rotation == 8u) p = ivec2(size.x - 1 - p.y, p.x);
    }
    color = texelFetch(desktop, p, 0);
}
