#version 150

//One depth buffer (Sampler0) copied into another with other planes, see TrainDepth. DepthTransform takes the first
// one's normalized device coordinates to the other's clip space.

uniform sampler2D Sampler0;
uniform mat4 DepthTransform;
uniform int ZeroToOne;

in vec2 screenUv;

void main() {
    float depth = texelFetch(Sampler0, ivec2(screenUv * vec2(textureSize(Sampler0, 0))), 0).r;
    //Nothing here. One of them is the cleared value, the other is what Voxy has where the game's own chunks are.
    if (depth <= 0.0 || depth >= 1.0) discard;
    vec4 clip = DepthTransform * vec4(screenUv * 2.0 - 1.0, ZeroToOne != 0 ? depth : depth * 2.0 - 1.0, 1.0);
    float z = clip.z / clip.w;
    //Past the far plane
    if (z > 1.0) discard;
    gl_FragDepth = max(z, -1.0) * 0.5 + 0.5;
}
