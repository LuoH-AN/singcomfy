package com.singcomfy.app.recorder

/**
 * Shared GLSL ES 3.00 shader suite for Android OpenGL ES 3.0 Recorder Mode camera effects.
 * Mirrors Desktop's cameraShaders.ts so both platforms share the exact same GPU beauty,
 * YCbCr skin-color gate, landmark polish, joint-bilateral matte, disc bokeh, and 3D LUT pipeline.
 */
internal object CameraShaders {
    const val QUAD_VERT = """#version 300 es
precision highp float;

const vec2 POS[4] = vec2[4](
  vec2(-1.0, -1.0),
  vec2( 1.0, -1.0),
  vec2(-1.0,  1.0),
  vec2( 1.0,  1.0)
);

uniform float uFlipY;
out vec2 vUv;

void main() {
  vec2 p = POS[gl_VertexID];
  vec2 uv = p * 0.5 + 0.5;
  if (uFlipY > 0.5) uv.y = 1.0 - uv.y;
  vUv = uv;
  gl_Position = vec4(p, 0.0, 1.0);
}
"""

    const val BEAUTY_FRAG = """#version 300 es
precision highp float;

in vec2 vUv;
out vec4 fragColor;

uniform sampler2D uCamera;
uniform sampler2D uFaceMask; // R: skin oval-(eyes/brows/lips), G: eyes, B: lips, A: inner mouth/teeth
uniform vec2 uTexelSize;     // 1.0 / vec2(width, height)
uniform float uAspect;       // width / height

uniform float uHasFace;
uniform float uBeautify;     // Master 0..1
uniform float uSmooth;       // 0..1
uniform float uTone;         // 0..1
uniform float uLighting;     // 0..1
uniform float uEyes;         // 0..1
uniform float uGlow;         // 0..1
uniform float uLipTint;      // 0..1
uniform float uTeeth;        // 0..1
uniform float uSlim;         // 0..1

uniform vec2 uFaceCenter;
uniform vec2 uFaceSize;
uniform vec2 uLeftEye;
uniform vec2 uRightEye;
uniform vec2 uLeftJaw;
uniform vec2 uRightJaw;
uniform vec2 uChin;

const vec2 POISSON[12] = vec2[12](
  vec2(-0.326, -0.406), vec2(-0.840, -0.074), vec2(-0.696,  0.457),
  vec2(-0.203,  0.621), vec2( 0.962, -0.195), vec2( 0.473, -0.480),
  vec2( 0.519,  0.767), vec2( 0.185, -0.893), vec2( 0.507,  0.064),
  vec2( 0.896,  0.412), vec2(-0.322, -0.933), vec2(-0.792, -0.598)
);

float luma(vec3 c) {
  return dot(c, vec3(0.2126, 0.7152, 0.0722));
}

float skinColorGate(vec3 c) {
  float y  = 0.299 * c.r + 0.587 * c.g + 0.114 * c.b;
  float cb = -0.168736 * c.r - 0.331264 * c.g + 0.5 * c.b + 0.5;
  float cr =  0.5 * c.r - 0.418688 * c.g - 0.081312 * c.b + 0.5;
  float cbW = smoothstep(0.27, 0.35, cb) * (1.0 - smoothstep(0.48, 0.54, cb));
  float crW = smoothstep(0.50, 0.55, cr) * (1.0 - smoothstep(0.68, 0.76, cr));
  float yW  = smoothstep(0.05, 0.14, y);
  return cbW * crW * yW;
}

vec2 applySlimWarp(vec2 uv, float amount) {
  if (amount <= 0.001) return uv;
  float radius = max(uFaceSize.x * 0.52, 0.05);
  vec2 aspectVec = vec2(uAspect, 1.0);
  vec2 target = mix(uFaceCenter, uChin, 0.45);
  vec2 outUv = uv;

  vec2 dL = (uv - uLeftJaw) * aspectVec;
  float distL = length(dL) / (radius * uAspect);
  if (distL < 1.0) {
    float k = 1.0 - distL;
    float w = k * k * (3.0 - 2.0 * k) * amount * 0.042;
    outUv -= (target - uLeftJaw) * w;
  }

  vec2 dR = (uv - uRightJaw) * aspectVec;
  float distR = length(dR) / (radius * uAspect);
  if (distR < 1.0) {
    float k = 1.0 - distR;
    float w = k * k * (3.0 - 2.0 * k) * amount * 0.042;
    outUv -= (target - uRightJaw) * w;
  }
  return clamp(outUv, vec2(0.001), vec2(0.999));
}

void main() {
  vec2 uv = vUv;
  if (uHasFace > 0.5 && uBeautify > 0.001 && uSlim > 0.001) {
    uv = applySlimWarp(uv, uBeautify * uSlim);
  }

  vec3 src = texture(uCamera, uv).rgb;
  if (uHasFace < 0.5 || uBeautify <= 0.001) {
    fragColor = vec4(src, 1.0);
    return;
  }

  vec4 mask = texture(uFaceMask, uv);
  float faceSkin = mask.r;
  float eyeMask = mask.g;
  float lipMask = mask.b;
  float teethMask = mask.a;

  if (faceSkin + eyeMask + lipMask + teethMask < 0.003) {
    fragColor = vec4(src, 1.0);
    return;
  }

  float skinGate = faceSkin * skinColorGate(src);

  vec3 col = src;
  float blurRadiusPx = clamp(uFaceSize.x / max(uTexelSize.x, 1e-5) * 0.032, 3.0, 12.0);
  vec2 stepUv = uTexelSize * blurRadiusPx;

  if (skinGate > 0.004 && (uSmooth > 0.001 || uTone > 0.001 || uGlow > 0.001)) {
    vec3 sum = src * 1.4;
    float wSum = 1.4;
    float srcLum = luma(src);
    float invTwoSigmaR2 = 1.0 / (2.0 * 0.068 * 0.068);

    for (int i = 0; i < 12; i++) {
      vec3 s = texture(uCamera, uv + POISSON[i] * stepUv).rgb;
      vec3 diff = s - src;
      float dLum = luma(s) - srcLum;
      float rangeDist2 = dot(diff, diff) * 0.55 + dLum * dLum * 0.85;
      float w = exp(-rangeDist2 * invTwoSigmaR2);
      sum += s * w;
      wSum += w;
    }
    vec3 bilateral = sum / wSum;

    vec3 highPass = clamp(src - bilateral, vec3(-0.045), vec3(0.045));
    float textureKeep = mix(0.32, 0.22, uSmooth);
    vec3 naturalSmooth = clamp(bilateral + highPass * textureKeep, 0.0, 1.0);

    float smoothMix = clamp(uSmooth * uBeautify * 0.88, 0.0, 0.92) * skinGate;
    col = mix(col, naturalSmooth, smoothMix);

    if (uTone > 0.001) {
      float colL = luma(col);
      float biL = luma(bilateral);
      vec3 evened = col + (bilateral - col) * 0.35 + vec3(biL - colL) * 0.22;
      evened += vec3(0.014, 0.006, -0.004) * (1.0 - colL);
      col = mix(col, clamp(evened, 0.0, 1.0), uTone * uBeautify * 0.55 * skinGate);
    }

    if (uGlow > 0.001) {
      float biL = luma(bilateral);
      float glowWeight = smoothstep(0.25, 0.85, biL) * (1.0 - biL * 0.35);
      col = clamp(col + bilateral * (uGlow * uBeautify * 0.14 * glowWeight * skinGate), 0.0, 1.0);
    }
  }

  if (skinGate > 0.004 && uLighting > 0.001) {
    vec2 relCenter = (uv - (uFaceCenter - vec2(0.0, uFaceSize.y * 0.08))) / max(uFaceSize * 0.65, vec2(0.04));
    float ringRadial = clamp(1.0 - dot(relCenter, relCenter) * 0.55, 0.0, 1.0);
    float cLum = luma(col);
    float shadowRoom = pow(1.0 - cLum, 1.5) * (0.28 + 0.72 * smoothstep(0.02, 0.35, cLum));
    float relight = uLighting * uBeautify * 0.18 * ringRadial * shadowRoom * skinGate;
    col = clamp(col + vec3(relight * 1.03, relight * 1.0, relight * 0.96), 0.0, 1.0);

    vec2 eyeSpan = vec2(max(uFaceSize.x * 0.17, 0.015), max(uFaceSize.y * 0.075, 0.010));
    vec2 uL = (uv - (uLeftEye + vec2(0.0, eyeSpan.y * 1.15))) / eyeSpan;
    vec2 uR = (uv - (uRightEye + vec2(0.0, eyeSpan.y * 1.15))) / eyeSpan;
    float underEye = max(
      exp(-dot(uL, uL) * 1.45),
      exp(-dot(uR, uR) * 1.45)
    );
    float ueLift = underEye * skinGate * uLighting * uBeautify * 0.12 * pow(1.0 - cLum, 1.4);
    col = clamp(col + vec3(ueLift * 1.04, ueLift * 1.01, ueLift * 0.96), 0.0, 1.0);
  }

  if (eyeMask > 0.004 && uEyes > 0.001) {
    float eAmt = eyeMask * uEyes * uBeautify;
    vec3 blurEye = (
      texture(uCamera, uv + vec2(uTexelSize.x, 0.0)).rgb +
      texture(uCamera, uv - vec2(uTexelSize.x, 0.0)).rgb +
      texture(uCamera, uv + vec2(0.0, uTexelSize.y)).rgb +
      texture(uCamera, uv - vec2(0.0, uTexelSize.y)).rgb
    ) * 0.25;
    vec3 sharp = clamp(col + (col - blurEye) * (0.65 * eAmt), 0.0, 1.0);
    float eLum = luma(sharp);
    sharp = clamp(sharp + vec3(0.075 * eAmt * (1.0 - eLum * 0.5)), 0.0, 1.0);

    float eyeRad = max(uFaceSize.x * 0.032, 0.003);
    vec2 catchOffset = vec2(-eyeRad * 0.55, -eyeRad * 0.55);
    float dCL = length(((uv - (uLeftEye + catchOffset)) * vec2(uAspect, 1.0)) / (eyeRad * uAspect));
    float dCR = length(((uv - (uRightEye + catchOffset)) * vec2(uAspect, 1.0)) / (eyeRad * uAspect));
    float catchlight = max(exp(-dCL * dCL * 4.5), exp(-dCR * dCR * 4.5));
    sharp = clamp(sharp + vec3(0.28 * catchlight * eAmt), 0.0, 1.0);
    col = sharp;
  }

  if (lipMask > 0.004 && uLipTint > 0.001) {
    float lAmt = lipMask * uLipTint * uBeautify * 0.36;
    vec3 rose = vec3(0.84, 0.32, 0.38);
    vec3 softLip = mix(
      2.0 * col * rose + col * col * (1.0 - 2.0 * rose),
      sqrt(max(col, vec3(0.0))) * (2.0 * rose - 1.0) + 2.0 * col * (1.0 - rose),
      step(vec3(0.5), rose)
    );
    col = mix(col, clamp(softLip, 0.0, 1.0), lAmt);
  }

  if (teethMask > 0.004 && uTeeth > 0.001) {
    float cLum = luma(col);
    float redExcess = col.r - col.b;
    float toothGate = smoothstep(0.28, 0.52, cLum) * (1.0 - smoothstep(0.18, 0.38, redExcess));
    float tAmt = teethMask * toothGate * uTeeth * uBeautify * 0.55;
    vec3 whiter = mix(col, vec3(min(1.0, cLum * 1.12 + 0.04)), 0.45);
    col = mix(col, clamp(whiter, 0.0, 1.0), tAmt);
  }

  fragColor = vec4(col, 1.0);
}
"""

    const val MATTE_FRAG = """#version 300 es
precision highp float;

in vec2 vUv;
out vec4 fragColor;

uniform sampler2D uCamera;
uniform sampler2D uRawMask;
uniform vec2 uTexelSize;

void main() {
  vec3 centerRgb = texture(uCamera, vUv).rgb;
  float sum = 0.0;
  float wSum = 0.0;
  vec2 stepUv = uTexelSize * 2.2;
  float invSigmaColor2 = 1.0 / (2.0 * 0.11 * 0.11);

  for (int dy = -1; dy <= 1; dy++) {
    for (int dx = -1; dx <= 1; dx++) {
      vec2 off = vec2(float(dx), float(dy)) * stepUv;
      vec2 sampleUv = clamp(vUv + off, vec2(0.001), vec2(0.999));
      vec3 sRgb = texture(uCamera, sampleUv).rgb;
      float sMask = texture(uRawMask, sampleUv).a;
      vec3 dRgb = sRgb - centerRgb;
      float wColor = exp(-dot(dRgb, dRgb) * invSigmaColor2);
      float wSpatial = (dx == 0 && dy == 0) ? 1.5 : ((dx == 0 || dy == 0) ? 1.0 : 0.7);
      float w = wColor * wSpatial;
      sum += sMask * w;
      wSum += w;
    }
  }

  float refined = sum / max(wSum, 1e-4);
  float alpha = smoothstep(0.24, 0.76, refined);
  fragColor = vec4(alpha, alpha, alpha, alpha);
}
"""

    const val BOKEH_FRAG = """#version 300 es
precision highp float;

in vec2 vUv;
out vec4 fragColor;

uniform sampler2D uCamera;
uniform sampler2D uMatte;
uniform vec2 uTexelSize;
uniform float uRadius;

const int TAPS = 24;
const float GOLDEN_ANGLE = 2.39996323;

void main() {
  vec3 acc = vec3(0.0);
  float wSum = 0.0;

  for (int i = 0; i < TAPS; i++) {
    float fi = float(i) + 0.5;
    float r = sqrt(fi / float(TAPS)) * uRadius;
    float theta = fi * GOLDEN_ANGLE;
    vec2 offset = vec2(cos(theta), sin(theta)) * r * uTexelSize;
    vec2 sampleUv = clamp(vUv + offset, vec2(0.002), vec2(0.998));

    vec3 c = texture(uCamera, sampleUv).rgb;
    float fgMask = texture(uMatte, sampleUv).a;
    float bgWeight = 1.0 - fgMask * 0.92;
    float lum = dot(c, vec3(0.2126, 0.7152, 0.0722));
    float specBoost = 1.0 + smoothstep(0.65, 1.0, lum) * 0.55;
    float w = bgWeight * specBoost;
    acc += c * w;
    wSum += w;
  }

  vec3 bokeh = acc / max(wSum, 1e-4);
  fragColor = vec4(bokeh, 1.0);
}
"""

    const val COMPOSITE_FRAG = """#version 300 es
precision highp float;
precision highp sampler3D;

in vec2 vUv;
out vec4 fragColor;

uniform sampler2D uForeground;
uniform sampler2D uMatte;
uniform sampler2D uBokeh;
uniform sampler2D uBackdrop;
uniform sampler2D uDepthLayer;
uniform sampler3D uLut;

uniform int uBgMode;           // 0 = None, 1 = Blur, 2 = Replace
uniform float uHasMatte;
uniform float uHasBackdrop;
uniform float uHasDepthLayer;
uniform vec4 uBackdropUvRect;
uniform vec4 uDepthUvRect;
uniform vec3 uDepthHaloColor;
uniform vec3 uDepthHaloAccent;
uniform float uDepthEnergy;
uniform float uDepthTime;
uniform float uAspect;
uniform float uFillLight;
uniform float uLutStrength;
uniform float uUseLut;

vec3 applyFillLight(vec3 c, float amount) {
  if (amount <= 0.001) return c;
  float lum = dot(c, vec3(0.2126, 0.7152, 0.0722));
  float shadowMask = pow(1.0 - lum, 1.75);
  float lift = amount * 0.34 * shadowMask * (0.25 + 0.75 * smoothstep(0.0, 0.45, lum + 0.08));
  vec3 lifted = c + vec3(lift * 1.02, lift * 1.0, lift * 0.98);
  float gain = 1.0 + amount * 0.12 * (1.0 - lum * 0.75);
  return clamp(lifted * gain / (1.0 + max(vec3(0.0), lifted * gain - 0.85) * 0.45), 0.0, 1.0);
}

vec3 sampleLut3D(vec3 c) {
  const float scale = 15.0 / 16.0;
  const float offset = 0.5 / 16.0;
  return texture(uLut, clamp(c, 0.0, 1.0) * scale + offset).rgb;
}

void main() {
  vec3 fg = texture(uForeground, vUv).rgb;
  vec3 col = fg;

  if (uHasMatte > 0.5 && (uBgMode != 0 || uHasDepthLayer > 0.5)) {
    float alpha = texture(uMatte, vUv).a;
    vec3 bg = fg;
    if (uBgMode == 2 && uHasBackdrop > 0.5) {
      vec2 bgUv = vUv * uBackdropUvRect.zw + uBackdropUvRect.xy;
      bg = texture(uBackdrop, clamp(bgUv, vec2(0.0), vec2(1.0))).rgb;
    } else if (uBgMode != 0) {
      bg = texture(uBokeh, vUv).rgb;
    }

    if (uHasDepthLayer > 0.5) {
      vec2 centered = (vUv - vec2(0.5, 0.36)) * vec2(uAspect, 1.0);
      float dist = length(centered);
      float pulse = 1.0 + uDepthEnergy * 0.14 + sin(uDepthTime * 2.8) * 0.025;
      float ringR = 0.30 * pulse;
      float ringWidth = 0.012 + uDepthEnergy * 0.014;
      float ring = exp(-pow((dist - ringR) / ringWidth, 2.0));
      float glow = exp(-pow((dist - ringR) / (0.09 + uDepthEnergy * 0.05), 2.0)) * (0.28 + uDepthEnergy * 0.32);
      float aura = exp(-dist * dist * 4.5) * (0.20 + uDepthEnergy * 0.25);

      float dimBand = smoothstep(0.62, 0.0, vUv.y) * 0.32;
      bg *= (1.0 - dimBand);
      vec3 haloCol = mix(uDepthHaloAccent, uDepthHaloColor, smoothstep(0.2, 0.8, vUv.x));
      bg = clamp(bg + haloCol * (aura + glow) + mix(haloCol, vec3(1.0), 0.35) * ring * 0.72, 0.0, 1.0);

      vec2 dlUv = vUv * uDepthUvRect.zw + uDepthUvRect.xy;
      if (dlUv.x >= 0.0 && dlUv.x <= 1.0 && dlUv.y >= 0.0 && dlUv.y <= 1.0) {
        vec4 dl = texture(uDepthLayer, dlUv);
        bg = bg * (1.0 - dl.a) + dl.rgb;
      }
    }

    col = mix(bg, fg, alpha);
  }

  col = applyFillLight(col, uFillLight);

  if (uUseLut > 0.5 && uLutStrength > 0.001) {
    vec3 graded = sampleLut3D(col);
    col = mix(col, graded, uLutStrength);
  }

  fragColor = vec4(col, 1.0);
}
"""
}
