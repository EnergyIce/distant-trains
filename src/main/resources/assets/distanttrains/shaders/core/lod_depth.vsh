#version 150

//A quad over the whole screen, given in normalized device coordinates

in vec3 Position;

out vec2 screenUv;

void main() {
    gl_Position = vec4(Position.xy, 0.0, 1.0);
    screenUv = Position.xy * 0.5 + 0.5;
}
