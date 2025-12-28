#include "AudioEngine.h"
#include <algorithm>
#include <android/log.h>
#include <cmath>

#define TAG "AudioEngine"

AudioEngine::AudioEngine() {
  initDsp();
  // initTfLite(); // Placeholder: TFLite init will be added when model is
  // available
}

AudioEngine::~AudioEngine() {}

void AudioEngine::initDsp() {
  // LFE Low-pass at 120Hz
  lfeFilter.setLowPass(120.0f, 44100.0f, 0.707f);
}

bool AudioEngine::process(const float *input, float *output, int numFrames) {
  // Input: Stereo (L, R)
  // Output: 5.1 (FL, FR, C, LFE, BL, BR)

  for (int i = 0; i < numFrames; ++i) {
    float l = input[i * 2];
    float r = input[i * 2 + 1];

    // 1. Center (Vocal) - Placeholder for AI
    // For now, simple sum
    float center = (l + r) * 0.5f;

    // 2. Front L/R
    // Subtract some center to widen
    float fl = l;
    float fr = r;

    // 3. LFE
    float lfe = lfeFilter.process((l + r) * 0.5f);

    // 4. Surround (Rear)
    // Difference signal for ambience
    float surround = (l - r) * 0.7f;
    float bl = surround;
    float br = -surround;

    // Interleaved Output
    output[i * 6 + 0] = fl;     // FL
    output[i * 6 + 1] = fr;     // FR
    output[i * 6 + 2] = center; // C
    output[i * 6 + 3] = lfe;    // LFE
    output[i * 6 + 4] = bl;     // BL
    output[i * 6 + 5] = br;     // BR
  }
  return true;
}

// Biquad Implementation
void AudioEngine::Biquad::setLowPass(float cutoff, float sampleRate, float q) {
  float omega = 2.0f * M_PI * cutoff / sampleRate;
  float alpha = sin(omega) / (2.0f * q);
  float cosOmega = cos(omega);

  float a0_tmp = 1.0f + alpha;
  a0 = (1.0f - cosOmega) / 2.0f / a0_tmp;
  a1 = (1.0f - cosOmega) / a0_tmp;
  a2 = (1.0f - cosOmega) / 2.0f / a0_tmp;
  b1 = -2.0f * cosOmega / a0_tmp;
  b2 = (1.0f - alpha) / a0_tmp;

  z1 = 0.0f;
  z2 = 0.0f;
}

float AudioEngine::Biquad::process(float input) {
  float output = input * a0 + z1;
  z1 = input * a1 + z2 - output * b1;
  z2 = input * a2 - output * b2;
  return output;
}
