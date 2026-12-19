#version 310 es
precision highp float;
precision highp int;
uniform sampler2D uLogC4Tex;
// Set to the actual output framebuffer size, normally (3088,2160).
uniform vec2 uOutputSize;
layout(location=0) out vec4 outColor;
float weight(float x) {
    x=abs(x);
    if (x<1.0) return 1.5*x*x*x-2.5*x*x+1.0;
    if (x<2.0) return -0.5*x*x*x+2.5*x*x-4.0*x+2.0;
    return 0.0;
}
void main() {
    ivec2 size=textureSize(uLogC4Tex,0);
    float cropHeight=float(size.x)*(2160.0/3088.0);
    // Require cropHeight <= source height; runner must reject incompatible sources.
    vec2 uv=gl_FragCoord.xy/uOutputSize;
    vec2 src=vec2(uv.x*float(size.x), (float(size.y)-cropHeight)*0.5+uv.y*cropHeight)-0.5;
    ivec2 base=ivec2(floor(src)); vec2 f=fract(src);
    vec4 sum=vec4(0.0);
    for (int y=-1;y<=2;++y) for (int x=-1;x<=2;++x) {
        ivec2 p=clamp(base+ivec2(x,y),ivec2(0),size-1);
        sum+=texelFetch(uLogC4Tex,p,0)*weight(float(x)-f.x)*weight(float(y)-f.y);
    }
    outColor=clamp(sum,0.0,1.0);
}
