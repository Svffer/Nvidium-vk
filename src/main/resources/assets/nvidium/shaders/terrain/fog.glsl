// Fog of a terrain fragment, the same as Sodium's block_layer_opaque.fsh. With "improved fog" distant terrain
// fades into what is behind it, the sky and the clouds in front of that, instead of into the fog colour.
#define USE_FOG
#import <sodium:include/fog.glsl>

#ifdef IMPROVED_FOG
uniform sampler2D SkySampler;
#endif
#ifdef CLOUDS_IN_FOG
uniform sampler2D CloudsSampler;
uniform sampler2D CloudsDepthSampler;
#endif

#ifdef IMPROVED_FOG
vec3 sampleBackgroundColour(ivec2 pixel) {
    vec3 sky = texelFetch(SkySampler, pixel, 0).rgb;
    #ifdef CLOUDS_IN_FOG
    vec4 clouds = texelFetch(CloudsSampler, pixel, 0);
    float cloudsBehind = step(texelFetch(CloudsDepthSampler, pixel, 0).r, gl_FragCoord.z);
    return mix(sky, clouds.rgb / (clouds.a > 0.0 ? clouds.a : 1.0), clouds.a * cloudsBehind);
    #else
    return sky;
    #endif
}
#endif

vec3 foggedColour(vec3 colour, vec2 fragDistance) {
    float environmental = linear_fog_value(fragDistance.y, environmentFog.x, environmentFog.y);
    float renderDistance = linear_fog_value(fragDistance.x, renderFog.x, renderFog.y);
    vec3 target = fogColour.rgb;
    #ifdef IMPROVED_FOG
    float background = max(smoothstep(0.9, 1.0, environmental), renderDistance);
    if (background > 0.0) {
        target = mix(target, sampleBackgroundColour(ivec2(gl_FragCoord.xy)), background);
    }
    #endif
    return mix(colour, target, max(environmental, renderDistance));
}
