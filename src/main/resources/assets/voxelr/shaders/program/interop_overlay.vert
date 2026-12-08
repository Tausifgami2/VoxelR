#version 330 core

// Corner-overlay quad (vertexless, driven by gl_VertexID).
uniform vec2 u_Offset; // NDC position of the quad's bottom-left corner
uniform vec2 u_Scale;  // NDC size of the quad

out vec2 v_uv;

void main() {
    vec2 corners[4] = vec2[4](vec2(0.0, 0.0), vec2(1.0, 0.0), vec2(0.0, 1.0), vec2(1.0, 1.0));
    vec2 p = corners[gl_VertexID];
    v_uv = p;
    gl_Position = vec4(u_Offset + p * u_Scale, 0.0, 1.0);
}
