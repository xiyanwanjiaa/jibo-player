// FidelityFX Contrast Adaptive Sharpening (CAS) — 极播 single-pass
// MAIN-hook implementation.
//
// Copyright (c) 2017-2019 Advanced Micro Devices, Inc. All rights reserved.
//
// Permission is hereby granted, free of charge, to any person obtaining a copy
// of this software and associated documentation files (the "Software"), to deal
// in the Software without restriction, including without limitation the rights
// to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
// copies of the Software, and to permit persons to whom the Software is
// furnished to do so, subject to the following conditions:
//
// The above copyright notice and this permission notice shall be included in
// all copies or substantial portions of the Software.
//
// THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
// IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
// FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
// AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
// LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
// OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN
// THE SOFTWARE.
//
// Algorithm lineage: AMD FidelityFX CAS → ReShade port by SLSNe et al.
// (SweetFX CAS.fx) → mpv port by agyild (JPulowski).
//
// 极播移动端重写（0.15.58）：上游 mpv 移植版是两段 OUTPUT 钩子
// （先整帧线性化、再锐化还原）。0.15.57 真机分段定位实证：该文件
// 在本机 vo=gpu + Mali 上编译失败、整屏全黑（deband 与色彩钩子
// 两段同场编译通过，唯加此文件后 mpv 报 [e] 级编译转储）。
// 本版改为单段 MAIN 钩子：逐像素把 3×3 邻域各自做色彩空间转换
// （点式转换与取样可交换，与整帧先行转换数学等价），CAS 本体
// 数学与上游逐式一致；另加两处除零/负值保护（max 兜底），
// 上游在纯黑区域有 0×inf 的 NaN 隐患。MAIN 钩子由超分链与
// 色彩钩子在本机长期实证可用。
// 转换选择器用 step()（严格 GLSL ES 语法），不用上游的 ivec3 mix。
//
// 极播 presets （至臻色彩 Rank 1): SHARPENING 0.5, CONTRAST 0.0.

//!DESC Jibo Enhance CAS (single-pass, sharpening 0.5)
//!HOOK MAIN
//!BIND HOOKED

#define SHARPENING 0.5
#define CONTRAST 0.0

vec3 jibo_srgb_to_linear(vec3 col) {
	return mix(col * (1.0 / 12.92), pow((col + 0.055) / 1.055, vec3(2.4)), step(vec3(0.04045), col));
}

vec3 jibo_linear_to_srgb(vec3 col) {
	return mix(col * 12.92, 1.055 * pow(max(col, vec3(0.0)), vec3(1.0 / 2.4)) - 0.055, step(vec3(0.0031308), col));
}

vec4 hook()
{
	// fetch a 3x3 neighborhood around the pixel 'e',
	//  a b c
	//  d(e)f
	//  g h i
	// (fetched in display space, converted per-texel below)
	vec4 e = HOOKED_tex(HOOKED_pos);

	// If the current fragment is transparent, skip processing
	if (e.a == 0.0)
		return e;

	vec3 eL = jibo_srgb_to_linear(e.rgb);
	vec3 a = jibo_srgb_to_linear(HOOKED_texOff(vec2(-1.0, -1.0)).rgb);
	vec3 b = jibo_srgb_to_linear(HOOKED_texOff(vec2( 0.0, -1.0)).rgb);
	vec3 c = jibo_srgb_to_linear(HOOKED_texOff(vec2( 1.0, -1.0)).rgb);
	vec3 f = jibo_srgb_to_linear(HOOKED_texOff(vec2( 1.0,  0.0)).rgb);
	vec3 g = jibo_srgb_to_linear(HOOKED_texOff(vec2(-1.0,  1.0)).rgb);
	vec3 h = jibo_srgb_to_linear(HOOKED_texOff(vec2( 0.0,  1.0)).rgb);
	vec3 d = jibo_srgb_to_linear(HOOKED_texOff(vec2(-1.0,  0.0)).rgb);
	vec3 i = jibo_srgb_to_linear(HOOKED_texOff(vec2( 1.0,  1.0)).rgb);

	// Soft min and max.
	//  a b c			b
	//  d e f * 0.5	+ d e f * 0.5
	//  g h i			h
	// These are 2.0x bigger (factored out the extra multiply).
	vec3 mnRGB = min(min(min(d, eL), min(f, b)), h);
	vec3 mnRGB2 = min(mnRGB, min(min(a, c), min(g, i)));
	mnRGB += mnRGB2;

	vec3 mxRGB = max(max(max(d, eL), max(f, b)), h);
	vec3 mxRGB2 = max(mxRGB, max(max(a, c), max(g, i)));
	mxRGB += mxRGB2;

	// Smooth minimum distance to signal limit divided by smooth max.
	// (max() guard: pure-black neighborhoods would divide by zero)
	vec3 rcpMRGB = 1.0 / max(mxRGB, vec3(1e-6));
	vec3 ampRGB = clamp(min(mnRGB, 2.0 - mxRGB) * rcpMRGB, 0.0, 1.0);

	// Shaping amount of sharpening.
	ampRGB = inversesqrt(ampRGB);

	float peak = -3.0 * clamp(CONTRAST, 0.0, 1.0) + 8.0;
	vec3 wRGB = -(1.0 / (ampRGB * peak));

	vec3 rcpWeightRGB = 1.0 / (4.0 * wRGB + 1.0);

	//  Filter shape:	0 w 0
	//					w 1 w
	//					0 w 0
	vec3 window = (b + d) + (f + h);
	vec3 outColor = clamp((window * wRGB + eL) * rcpWeightRGB, 0.0, 1.0);

	// Delinearize
	return vec4(jibo_linear_to_srgb(mix(eL, outColor, SHARPENING)), e.a);
}
