#version 330
#extension GL_ARB_separate_shader_objects : require

/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

uniform sampler2D InSampler;

layout(std140) uniform SamplerInfo {
    vec2 OutSize;
    vec2 InSize;
};

layout(std140) uniform BeaconOverlayConfig {
    vec4 Params0; // x=timeSec, y=intensity(0..1), z=mode(0=active,1=paused), w=activityPulse(0..1)
    vec4 Params1; // xy=cursorUv(0..1), z=cursorStyle(0=none,1=pointer,2=reticle), w=clickRipple(0..1)
    vec4 Params2; // xy=prevCursorUv(0..1), z=mouseHeld(0..1), w=cursorScale
};

layout(location = 0) in vec2 texCoord;

layout(location = 0) out vec4 fragColor;

vec3 paletteActive(float t) {
    vec3 cyan   = vec3(0.12, 0.86, 0.98);
    vec3 azure  = vec3(0.24, 0.52, 1.00);
    vec3 violet = vec3(0.66, 0.36, 0.99);
    vec3 coral  = vec3(0.97, 0.34, 0.58);
    float s = fract(t);
    if (s < 0.25) return mix(cyan, azure, s * 4.0);
    if (s < 0.50) return mix(azure, violet, (s - 0.25) * 4.0);
    if (s < 0.75) return mix(violet, coral, (s - 0.50) * 4.0);
    return mix(coral, cyan, (s - 0.75) * 4.0);
}

// Exact signed distance to a 2D triangle
float sdTriangle(vec2 p, vec2 p0, vec2 p1, vec2 p2) {
    vec2 e0 = p1 - p0;
    vec2 e1 = p2 - p1;
    vec2 e2 = p0 - p2;
    vec2 v0 = p - p0;
    vec2 v1 = p - p1;
    vec2 v2 = p - p2;
    vec2 pq0 = v0 - e0 * clamp(dot(v0, e0) / dot(e0, e0), 0.0, 1.0);
    vec2 pq1 = v1 - e1 * clamp(dot(v1, e1) / dot(e1, e1), 0.0, 1.0);
    vec2 pq2 = v2 - e2 * clamp(dot(v2, e2) / dot(e2, e2), 0.0, 1.0);
    float s = sign(e0.x * e2.y - e0.y * e2.x);
    vec2 d = min(
        min(vec2(dot(pq0, pq0), s * (v0.x * e0.y - v0.y * e0.x)),
            vec2(dot(pq1, pq1), s * (v1.x * e1.y - v1.y * e1.x))),
        vec2(dot(pq2, pq2), s * (v2.x * e2.y - v2.y * e2.x))
    );
    return -sqrt(d.x) * sign(d.y);
}

// Exact distance to a line segment (for silky cursor motion ribbon)
float sdSegment(vec2 p, vec2 a, vec2 b, out float projT) {
    vec2 pa = p - a;
    vec2 ba = b - a;
    float denom = max(dot(ba, ba), 0.0001);
    projT = clamp(dot(pa, ba) / denom, 0.0, 1.0);
    return length(pa - ba * projT);
}

// Sleek modern notched dart pointer SDF in top-down local coords (tip at (0,0), +x right, +y down)
float sdModernCursor(vec2 q, float scale, out float finSide) {
    vec2 p = q / max(scale, 0.25);
    vec2 v0 = vec2(0.0,  0.0);    // sharp hotspot tip
    vec2 v1 = vec2(3.2,  21.5);   // left wing tip
    vec2 v2 = vec2(9.2,  14.8);   // concave inner notch
    vec2 v3 = vec2(17.8, 13.6);   // right wing tip

    float dLeft  = sdTriangle(p, v0, v1, v2);
    float dRight = sdTriangle(p, v0, v2, v3);
    // Smooth side blend across the central spine (v0 -> v2) for subtle dual-facet glass shading
    vec2 spine = normalize(v2 - v0);
    float crossSpine = p.x * spine.y - p.y * spine.x;
    finSide = smoothstep(-2.0, 2.0, crossSpine);

    // Light corner rounding keeps the dart silky while preserving a crisp tip
    return (min(dLeft, dRight) - 0.55) * scale;
}

vec3 renderCursorOverlay(vec3 baseColor, vec2 px, vec2 size, float time, float intensity) {
    float style = Params1.z;
    if (style < 0.5 || intensity <= 0.01) {
        return baseColor;
    }

    float clickProgress = clamp(Params1.w, 0.0, 1.0);
    float held = clamp(Params2.z, 0.0, 1.0);
    float baseScale = clamp(Params2.w, 0.65, 2.4);

    vec3 primaryCol = paletteActive(time * 0.22);
    vec3 secondaryCol = paletteActive(time * 0.22 + 0.30);
    if (held > 0.05) {
        primaryCol = mix(primaryCol, vec3(0.98, 0.36, 0.64), held * 0.75);
        secondaryCol = mix(secondaryCol, vec3(0.72, 0.38, 1.00), held * 0.65);
    }

    vec3 outColor = baseColor;

    if (style < 1.5) {
        // Style 1: Modern GPU SDF holographic pointer cursor (for screens & menus)
        vec2 cursorPx = Params1.xy * size;
        vec2 prevPx = Params2.xy * size;
        vec2 q = vec2(px.x - cursorPx.x, cursorPx.y - px.y);

        // 1. Silky glowing comet motion ribbon when cursor glides
        float moveDist = length(cursorPx - prevPx);
        if (moveDist > 2.0) {
            float segT;
            float segDist = sdSegment(px, prevPx, cursorPx, segT);
            float ribbonWidth = mix(1.5, 6.5, segT) * baseScale;
            float ribbonGlow = exp(-pow(segDist / max(ribbonWidth, 1.0), 1.6)) * segT * segT;
            float motionFade = clamp((moveDist - 2.0) / 14.0, 0.0, 1.0);
            vec3 ribbonCol = mix(secondaryCol, primaryCol, segT);
            outColor += ribbonCol * ribbonGlow * motionFade * 0.38 * intensity;
        }

        // 2. Smooth anti-aliased expanding click ripple ring
        if (clickProgress > 0.001 && clickProgress < 0.999) {
            float eased = 1.0 - pow(1.0 - clickProgress, 2.6);
            float ringR = (6.0 + eased * 28.0) * baseScale;
            float distTip = length(q);
            float ringBand = abs(distTip - ringR);
            float fade = (1.0 - clickProgress) * (1.0 - clickProgress);
            float crispRing = exp(-pow(ringBand / (1.4 * baseScale), 2.0));
            float softRing  = exp(-ringBand / (6.0 * baseScale)) * 0.45;
            float flashCore = exp(-distTip / (11.0 * baseScale)) * max(0.0, 1.0 - clickProgress * 2.4) * 0.55;
            outColor += mix(primaryCol, vec3(1.0), 0.40) * (crispRing * 0.85 + softRing + flashCore) * fade * intensity;
        }

        // 3. Soft ambient cursor aura (subtle luminous glow behind the dart)
        float pressScale = baseScale * mix(1.0, 0.90, held);
        vec2 auraCenter = vec2(7.5, 11.0) * pressScale;
        float auraDist = length(q - auraCenter);
        float ambientAura = exp(-auraDist / (22.0 * pressScale)) * (0.20 + 0.14 * held) * intensity;
        outColor += primaryCol * ambientAura * (1.0 - outColor * 0.35);

        // 4. Soft offset drop shadow for depth over both bright and dark UI
        float unusedSide;
        vec2 shadowQ = q - vec2(1.4, 2.4) * pressScale;
        float dShadow = sdModernCursor(shadowQ, pressScale, unusedSide);
        float shadowAlpha = exp(-max(dShadow, 0.0) / (3.8 * pressScale)) * 0.44 * intensity;
        outColor *= (1.0 - shadowAlpha);

        // 5. Crisp anti-aliased holographic glass cursor body + white rim
        float finSide;
        float d = sdModernCursor(q, pressScale, finSide);
        float aa = 1.15;

        // Subtle outer dark contrast keyline so white rim stays sharp on snow/white screens
        float outerKey = 1.0 - smoothstep(0.6, 0.6 + aa, d);
        outColor = mix(outColor, vec3(0.05, 0.08, 0.16), outerKey * 0.58 * intensity);

        // Body fill: flowing dual-facet holographic gradient matching the breathing viewport border
        float bodyMask = 1.0 - smoothstep(-0.35, -0.35 + aa, d);
        if (bodyMask > 0.001) {
            float gradT = clamp((q.x + q.y) / (28.0 * pressScale), 0.0, 1.0);
            vec3 facetGrad = mix(primaryCol, secondaryCol, gradT);
            // Left facet catches cool specular sheen, right facet deepens slightly for crisp 3D form
            vec3 fillCol = mix(facetGrad * 0.88 + vec3(0.10), facetGrad * 0.68, finSide);
            // Bright luminous inner highlight near the hotspot tip
            float tipGlow = exp(-length(q) / (9.5 * pressScale));
            fillCol = mix(fillCol, vec3(0.95, 0.99, 1.0), tipGlow * 0.52);

            // Crisp luminous white glass rim inside the silhouette edge
            float rimWidth = 1.45 * pressScale;
            float rimMask = smoothstep(-rimWidth - aa, -rimWidth, d);
            vec3 finalCursor = mix(fillCol, vec3(0.97, 0.99, 1.0), rimMask * 0.92);

            outColor = mix(outColor, finalCursor, bodyMask * intensity);
        }
    } else {
        // Style 2: Minimalist anti-aliased glowing AI reticle halo around first-person crosshair
        vec2 centerPx = size * 0.5;
        vec2 d = px - centerPx;
        float dist = length(d);
        float ang = atan(d.y, d.x);

        float breathe = 0.5 + 0.5 * sin(time * 2.2);
        float ringR = (15.5 + breathe * 1.8 - held * 2.2) * baseScale;
        float ringDiff = abs(dist - ringR);

        // 4 subtle broken arcs (gaps at cardinal crosshair axes so vanilla crosshair stays clean)
        float diagMask = smoothstep(0.28, 0.56, abs(sin(ang * 2.0)));
        float arcCrisp = exp(-pow(ringDiff / (1.15 * baseScale), 2.0)) * diagMask;
        float arcGlow  = exp(-ringDiff / (5.5 * baseScale)) * diagMask * 0.35;

        vec3 arcCol = paletteActive(ang / 6.2831853 - time * 0.20);
        if (held > 0.05) {
            arcCol = mix(arcCol, vec3(0.98, 0.36, 0.64), held * 0.75);
        }
        outColor += mix(arcCol, vec3(1.0), arcCrisp * 0.35) * (arcCrisp * 0.82 + arcGlow) * intensity;

        // Smooth click pulse wave radiating from crosshair
        if (clickProgress > 0.001 && clickProgress < 0.999) {
            float eased = 1.0 - pow(1.0 - clickProgress, 2.5);
            float pulseR = (14.0 + eased * 22.0) * baseScale;
            float pulseDiff = abs(dist - pulseR);
            float fade = (1.0 - clickProgress) * (1.0 - clickProgress);
            float pulseRing = exp(-pow(pulseDiff / (1.4 * baseScale), 2.0));
            outColor += mix(primaryCol, vec3(1.0), 0.35) * pulseRing * 0.75 * fade * intensity;
        }
    }

    return outColor;
}

void main() {
    vec2 uv = texCoord;
    vec4 orig = texture(InSampler, uv);
    float intensity = clamp(Params0.y, 0.0, 1.0);
    if (intensity <= 0.001) {
        fragColor = vec4(orig.rgb, 1.0);
        return;
    }

    float time = Params0.x;
    float mode = Params0.z;
    float pulse = clamp(Params0.w, 0.0, 1.0);

    vec2 size = max(OutSize, vec2(1.0));
    vec2 px = uv * size;
    vec2 halfSize = size * 0.5;
    vec2 centered = px - halfSize;
    float minDim = min(size.x, size.y);

    // Distance inward from a slightly rounded screen perimeter (0 at edge, >0 inside)
    float cornerRadius = clamp(minDim * 0.032, 12.0, 28.0);
    vec2 q = abs(centered) - (halfSize - vec2(cornerRadius));
    float sdf = length(max(q, vec2(0.0))) + min(max(q.x, q.y), 0.0) - cornerRadius;
    float distInward = max(-sdf, 0.0);

    vec2 normPos = centered / max(halfSize, vec2(1.0));
    float radial = length(normPos);
    float angle = atan(normPos.y, normPos.x) / 6.2831853 + 0.5;

    vec3 outColor = orig.rgb;

    if (mode < 0.5) {
        // ACTIVE_CONTROL: flowing holographic edge aura + subtle prismatic edge refraction
        float chromaMask = exp(-distInward / 14.0) * intensity;
        if (chromaMask > 0.01) {
            vec2 dir = normalize(normPos + vec2(0.0001));
            vec2 shift = dir * ((1.5 + pulse * 1.6) * chromaMask) / max(InSize, vec2(1.0));
            float r = texture(InSampler, clamp(uv + shift, vec2(0.001), vec2(0.999))).r;
            float b = texture(InSampler, clamp(uv - shift, vec2(0.001), vec2(0.999))).b;
            outColor = vec3(
                mix(outColor.r, r, 0.65 * chromaMask),
                outColor.g,
                mix(outColor.b, b, 0.65 * chromaMask)
            );
        }

        // Gentle outer cool vignette so the glowing border reads clearly on bright scenes
        float vig = smoothstep(0.72, 1.38, radial);
        outColor *= (1.0 - 0.11 * intensity * vig);

        // Multi-harmonic flowing spectral color around perimeter
        float flow1 = angle - time * 0.18 + 0.05 * sin(angle * 12.56637 + time * 1.2);
        float flow2 = angle + time * 0.11;
        vec3 auraColor = mix(paletteActive(flow1), paletteActive(flow2 + 0.35), 0.32);

        float waveMod = 0.84 + 0.16 * sin(angle * 18.84955 - time * 2.4);
        float cornerBoost = 1.0 + 0.38 * smoothstep(0.88, 1.38, radial);

        float rimWidth = 2.4 + pulse * 1.0;
        float rim = exp(-pow(distInward / rimWidth, 1.85));
        float innerGlow = exp(-distInward / (22.0 + pulse * 12.0));
        float softHalo = exp(-distInward / (52.0 + pulse * 16.0));

        float glowStrength = (rim * (0.92 + 0.25 * pulse)
                            + innerGlow * (0.28 + 0.14 * pulse)
                            + softHalo * (0.09 + 0.05 * pulse)) * waveMod * cornerBoost * intensity;

        vec3 tinted = mix(auraColor, vec3(1.0), rim * 0.32);
        outColor = outColor + tinted * glowStrength * (1.0 - outColor * 0.42);

        // Cohesive GPU SDF holographic AI cursor / reticle
        outColor = renderCursorOverlay(outColor, px, size, time, intensity);
    } else {
        // PAUSED / ABORTED: calm warm amber perimeter lock rim + subtle edge desaturation
        float edgeMask = exp(-distInward / 16.0);
        float luma = dot(outColor, vec3(0.299, 0.587, 0.114));
        outColor = mix(outColor, vec3(luma), edgeMask * 0.30 * intensity);

        float vig = smoothstep(0.76, 1.40, radial);
        outColor *= (1.0 - 0.09 * intensity * vig);

        float breathe = 0.78 + 0.22 * sin(time * 1.7 + angle * 6.2831853);
        vec3 amber = mix(vec3(0.95, 0.58, 0.06), vec3(0.99, 0.78, 0.22), 0.5 + 0.5 * sin(angle * 12.56637 - time * 0.6));

        float rim = exp(-pow(distInward / 2.2, 1.9));
        float innerGlow = exp(-distInward / 15.0);
        float glowStrength = (rim * 0.80 + innerGlow * 0.20) * breathe * intensity;

        outColor = outColor + amber * glowStrength * (1.0 - outColor * 0.45);
    }

    fragColor = vec4(clamp(outColor, 0.0, 1.0), 1.0);
}
