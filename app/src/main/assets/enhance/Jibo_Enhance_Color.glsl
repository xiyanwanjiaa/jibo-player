// 至臻色彩 — fused color pass (vibrance + sigmoid S-curve), one
// MAIN hook (source resolution, single pass).
//
// Clean-room implementation written for 极播 from the published
// formulas:
//  - Vibrance: CeeJay.dk's SweetFX Vibrance (MIT License,
//    Copyright (c) 2014 CeeJayDK) — saturation-weighted boost:
//    the per-pixel saturation s = max(rgb) − min(rgb) scales the
//    gain, so muted colors are lifted first and already
//    saturated colors (skin tones included) are left alone.
//    Grays are untouched by construction (zero chroma direction).
//  - S-curve: the standard smoothstep sigmoid blended by S —
//    midtone contrast up, contrast near black/white down, and
//    both endpoints fixed (no clipping of shadows/highlights).
// Parameters are compile-time presets （至臻色彩 Rank 1):
// VIBRANCE 0.22, S 0.05.

//!DESC Jibo Enhance Color (vibrance 0.22 + S-curve 0.05)
//!HOOK MAIN
//!BIND HOOKED

#define VIBRANCE 0.22
#define SCURVE_S 0.05

vec3 jibo_vibrance(vec3 c, float strength)
{
    float mx = max(c.r, max(c.g, c.b));
    float mn = min(c.r, min(c.g, c.b));
    float sat = mx - mn;
    float lum = dot(c, vec3(0.299, 0.587, 0.114));
    float boost = strength * (1.0 - sat);
    return mix(vec3(lum), c, 1.0 + boost);
}

vec3 jibo_scurve(vec3 c, float s)
{
    vec3 sig = c * c * (3.0 - 2.0 * c);
    return mix(c, sig, s);
}

vec4 hook()
{
    vec4 col = HOOKED_tex(HOOKED_pos);
    vec3 rgb = jibo_vibrance(col.rgb, VIBRANCE);
    rgb = jibo_scurve(rgb, SCURVE_S);
    return vec4(clamp(rgb, 0.0, 1.0), col.a);
}
