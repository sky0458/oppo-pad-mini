#version 450
// The table is copied once per submitted version, never per fragment.
layout(std430, set=0, binding=0) readonly buffer Arena { uint pixels[]; };
layout(std430, set=0, binding=1) readonly buffer Version { uint table[]; };
layout(location=0) out vec4 color;
layout(constant_id=0) const uint rotation = 1u;
layout(constant_id=1) const uint outputWidth = 1u;
layout(constant_id=2) const uint outputHeight = 1u;

vec4 fetchPixel(ivec2 q) {
    uvec2 p = uvec2(q) + uvec2(table[0], table[1]);
    uint tile = (p.y >> 5u) * table[5] + (p.x >> 6u);
    uint slot = table[table[6] + tile];
    uint pitch = min(64u, table[4] - (p.x & ~63u));
    uint word = slot * table[7] + (p.y & 31u) * pitch + (p.x & 63u);
    return unpackUnorm4x8(pixels[word]).bgra;
}
void main() {
    ivec2 outputSize = ivec2(outputWidth, outputHeight);
    ivec2 p = ivec2(gl_FragCoord.xy);
    if (rotation == 2u) p = ivec2(p.y, outputSize.y - 1 - p.x);
    else if (rotation == 4u) p = outputSize - 1 - p;
    else if (rotation == 8u) p = ivec2(outputSize.x - 1 - p.y, p.x);
    ivec2 size = ivec2(table[2], table[3]);
    if (size == outputSize) {
        color = fetchPixel(p);
    } else {
        // Clamp to the CROP, not to the entire desktop. Handles edge slots,
        // adjacent versions and adjacent remote displays without color bleed.
        vec2 texel = (vec2(p) + 0.5) * vec2(size) / vec2(outputSize) - 0.5;
        ivec2 lo = clamp(ivec2(floor(texel)), ivec2(0), size - 1);
        ivec2 hi = clamp(ivec2(floor(texel)) + 1, ivec2(0), size - 1);
        vec2 f = fract(texel);
        color = mix(mix(fetchPixel(lo), fetchPixel(ivec2(hi.x, lo.y)), f.x),
                    mix(fetchPixel(ivec2(lo.x, hi.y)), fetchPixel(hi), f.x), f.y);
    }
}
