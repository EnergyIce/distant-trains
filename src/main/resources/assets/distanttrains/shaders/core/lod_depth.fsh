#version 150

//Distant Horizons' terrain depth (Sampler0) moved into the game's depth buffer, see DistantHorizonsCompat.
// DepthTransform takes Distant Horizons' normalized device coordinates to the game's clip space.

uniform sampler2D Sampler0;
uniform mat4 DepthTransform;
uniform int ReverseZ;
uniform int ZeroToOne;

in vec2 screenUv;

void main() {
    float depth = texelFetch(Sampler0, ivec2(screenUv * vec2(textureSize(Sampler0, 0))), 0).r;
    //Still the cleared value: no terrain here
    if (ReverseZ != 0 ? depth <= 0.0 : depth >= 1.0) discard;
    vec4 clip = DepthTransform * vec4(screenUv * 2.0 - 1.0, ZeroToOne != 0 ? depth : depth * 2.0 - 1.0, 1.0);
    float z = clip.z / clip.w;
    //Past the game's far plane
    if (z > 1.0) discard;
    gl_FragDepth = max(z, -1.0) * 0.5 + 0.5;
}
