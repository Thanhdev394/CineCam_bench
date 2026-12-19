#version 310 es
precision highp float;
precision highp int;
precision highp usampler2D;
uniform highp usampler2D uRawTex;
uniform sampler2D uLensShading;
uniform bool uUseLensShading;
uniform int uCfaPattern; // 0 RGGB, 1 GRBG, 2 GBRG, 3 BGGR
uniform vec4 uBlackLevel; // raster parity: (0,0), (1,0), (0,1), (1,1)
uniform float uWhiteLevel;
uniform vec3 uWbGains;
uniform mat3 uForwardMatrixD50; // column-major upload; maps RGB to XYZ D50
uniform float uExposureStops;
layout(location=0) out vec4 outColor;
// Column constructors, not row constructors.
const mat3 D50_D65 = mat3(0.9555766,-0.0282895,0.0122982,
                         -0.0230393,1.0099416,-0.0204830,
                          0.0631636,0.0210077,1.3299098);
const mat3 XYZ_AWG4 = mat3(1.509216,-0.491545,0.0,
                           -0.250597,1.361245,0.0,
                           -0.168811,0.097283,0.918225);
// Returns channel index R=0 G=1 B=2.
int channelAt(ivec2 p) {
    int x=(p.x & 1) ^ (uCfaPattern & 1);
    int y=(p.y & 1) ^ ((uCfaPattern >> 1) & 1);
    return y==0 ? (x==0 ? 0 : 1) : (x==0 ? 1 : 2);
}
float sampleRaw(ivec2 p) {
    ivec2 size=textureSize(uRawTex,0);
    p=clamp(p,ivec2(0),size-1);
    int parity=(p.x & 1)+2*(p.y & 1);
    float black=uBlackLevel[parity];
    float v=max(float(texelFetch(uRawTex,p,0).r)-black,0.0)/max(uWhiteLevel-black,1e-6);
    if (uUseLensShading) {
        vec2 uv=(vec2(p)+0.5)/vec2(size);
        v*=texture(uLensShading,uv)[channelAt(p)];
    }
    return v;
}
float s(ivec2 p,int x,int y) { return sampleRaw(p+ivec2(x,y)); }
void main() {
    ivec2 p=ivec2(gl_FragCoord.xy);
    float c=s(p,0,0);
    float axial1=s(p,-1,0)+s(p,1,0)+s(p,0,-1)+s(p,0,1);
    float axial2=s(p,-2,0)+s(p,2,0)+s(p,0,-2)+s(p,0,2);
    float diagonal=s(p,-1,-1)+s(p,1,-1)+s(p,-1,1)+s(p,1,1);
    // Malvar-He-Cutler filters: coefficients represented with denominator 16.
    float green=(8.0*c+4.0*axial1-2.0*axial2)/16.0;
    float opposite=(12.0*c+4.0*diagonal-3.0*axial2)/16.0;
    float horizontal=(10.0*c+8.0*(s(p,-1,0)+s(p,1,0))-2.0*diagonal
                      -2.0*(s(p,-2,0)+s(p,2,0))+(s(p,0,-2)+s(p,0,2)))/16.0;
    float vertical=(10.0*c+8.0*(s(p,0,-1)+s(p,0,1))-2.0*diagonal
                    -2.0*(s(p,0,-2)+s(p,0,2))+(s(p,-2,0)+s(p,2,0)))/16.0;
    int ch=channelAt(p); vec3 rgb;
    if (ch==0) rgb=vec3(c,green,opposite);
    else if (ch==2) rgb=vec3(opposite,green,c);
    else if (channelAt(p+ivec2(1,0))==0) rgb=vec3(horizontal,c,vertical);
    else rgb=vec3(vertical,c,horizontal);
    vec3 awg=XYZ_AWG4*D50_D65*uForwardMatrixD50*(rgb*uWbGains)*exp2(uExposureStops);
    const float A=(262144.0-16.0)/117.45;
    const float B=(1023.0-95.0)/1023.0;
    const float C=95.0/1023.0;
    const float S=0.1135972086105891;
    const float T=-0.01805699611991131;
    // Avoid evaluating log2 on a negative input, even on implementations that evaluate both branches.
    vec3 logpart=(log2(max(A*awg+64.0,vec3(1e-20)))-6.0)*(B/14.0)+C;
    vec3 logc=mix(logpart,(awg-T)/S,lessThan(awg,vec3(T)));
    outColor=vec4(clamp(logc,0.0,1.0),1.0);
}
