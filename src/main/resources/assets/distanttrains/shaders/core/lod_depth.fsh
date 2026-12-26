#version 150

//One depth buffer (Sampler0) copied into another with other planes, see TrainDepth. DepthTransform takes the first
// one's normalized device coordinates to the other's clip space.

uniform sampler2D Sampler0;
uniform mat4 DepthTransform;
uniform int ZeroToOne;
//Restore: after trains under a shader pack. Sampler0 is the depth now, Sampler1 as it was before them, Sampler2 as it
// was before the LOD terrain went into it. What no train is in front of goes back to that.
uniform sampler2D Sampler1;
uniform sampler2D Sampler2;
uniform int Restore;

in vec2 screenUv;

void main() {
    ivec2 pixel = ivec2(screenUv * vec2(textureSize(Sampler0, 0)));
    float depth = texelFetch(Sampler0, pixel, 0).r;
    if (Restore != 0) {
        if (depth < texelFetch(Sampler1, pixel, 0).r) discard;
        gl_FragDepth = texelFetch(Sampler2, pixel, 0).r;
        return;
    }
    //Nothing here. One of them is the cleared value, the other is what Voxy has where the game's own chunks are.
    if (depth <= 0.0 || depth >= 1.0) discard;
    vec4 clip = DepthTransform * vec4(screenUv * 2.0 - 1.0, ZeroToOne != 0 ? depth : depth * 2.0 - 1.0, 1.0);
    float z = clip.z / clip.w;
    //Past the far plane
    if (z > 1.0) discard;
    gl_FragDepth = max(z, -1.0) * 0.5 + 0.5;
}
