#version 460 core
out vec2 v_ScreenPos;
void main() {
    uint vid = uint(gl_VertexID);
    float x, y;
    if (vid == 0u) { x = -1.0; y = -1.0; }
    else if (vid == 1u) { x = 1.0; y = -1.0; }
    else if (vid == 2u) { x = -1.0; y = 1.0; }
    else { x = 1.0; y = 1.0; }
    gl_Position = vec4(x, y, 0.0, 1.0);
    v_ScreenPos = vec2(x, y);
}
