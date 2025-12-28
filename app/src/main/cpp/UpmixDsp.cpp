#include "UpmixDsp.h"
#include <algorithm>
#include <cmath>

#ifndef M_PI
#define M_PI 3.14159265358979323846
#endif

UpmixDsp::UpmixDsp()
    : sampleRate(48000), intensity(0.7f), lpfState(0.0f), delayWriteIndex(0) {
  updateDelayBufferSize();
  // Initialize LPF coeff
  lpfCoeff =
      1.0f - std::exp(-2.0f * (float)M_PI * LPF_CUTOFF / (float)sampleRate);
}

UpmixDsp::~UpmixDsp() {}

void UpmixDsp::setSampleRate(int rate) {
  if (sampleRate != rate) {
    sampleRate = rate;
    updateDelayBufferSize();
    lpfCoeff =
        1.0f - std::exp(-2.0f * (float)M_PI * LPF_CUTOFF / (float)sampleRate);
    reset();
  }
}

void UpmixDsp::setIntensity(float value) {
  intensity = std::max(0.0f, std::min(value, 1.0f));
}

void UpmixDsp::reset() {
  lpfState = 0.0f;
  delayWriteIndex = 0;
  std::fill(delayBufferL.begin(), delayBufferL.end(), 0.0f);
  std::fill(delayBufferR.begin(), delayBufferR.end(), 0.0f);
}

void UpmixDsp::updateDelayBufferSize() {
  surroundDelaySamples = (int)(SURROUND_DELAY_MS * sampleRate / 1000.0f);
  delayBufferL.resize(surroundDelaySamples, 0.0f);
  delayBufferR.resize(surroundDelaySamples, 0.0f);
  delayWriteIndex = 0;
}

void UpmixDsp::processFloat(const float *input, float *output, int numFrames) {
  // Input: Stereo (L, R)
  // Output: 5.1 (FL, FR, C, LFE, RL, RR)

  for (int i = 0; i < numFrames; ++i) {
    float left = input[i * 2];
    float right = input[i * 2 + 1];

    // Mid/Side
    float mid = (left + right) * 0.5f;
    float side = (left - right) * 0.5f;

    // Front L/R
    float fl = left * 0.9f + mid * 0.1f;
    float fr = right * 0.9f + mid * 0.1f;

    // Center
    float center = mid * CENTER_GAIN * intensity;

    // LFE
    lpfState += lpfCoeff * (mid - lpfState);
    float lfe = lpfState * LFE_GAIN * intensity;

    // Surround (Rear)
    float delayedL = 0.0f;
    float delayedR = 0.0f;

    if (surroundDelaySamples > 0) {
      int readIdx = (delayWriteIndex + 1) % surroundDelaySamples;
      delayedL = delayBufferL[readIdx];
      delayedR = delayBufferR[readIdx];

      // Write to delay buffer
      delayBufferL[delayWriteIndex] = side + left * 0.2f;
      delayBufferR[delayWriteIndex] = -side + right * 0.2f;

      delayWriteIndex++;
      if (delayWriteIndex >= surroundDelaySamples) {
        delayWriteIndex = 0;
      }
    }

    float rl = delayedL * SURROUND_GAIN * intensity;
    float rr = delayedR * SURROUND_GAIN * intensity;

    // Output
    int outIdx = i * 6;
    output[outIdx + 0] = fl;
    output[outIdx + 1] = fr;
    output[outIdx + 2] = center;
    output[outIdx + 3] = lfe;
    output[outIdx + 4] = rl;
    output[outIdx + 5] = rr;
  }
}

void UpmixDsp::processShort(const short *input, short *output, int numFrames) {
  // Process using floats internally for quality, but optimize conversion
  // Ideally we would use fixed point or vectorized float conversion

  // For simplicity and correctness, we do per-sample conversion here.
  // In a production engine, we might process in chunks to keep cache locality
  // for the float buffer.

  // Using a small stack buffer for chunks to avoid large allocations
  constexpr int CHUNK_SIZE = 64;
  float inFloat[CHUNK_SIZE * 2];
  float outFloat[CHUNK_SIZE * 6];

  int framesRemaining = numFrames;
  int inputOffset = 0;
  int outputOffset = 0;

  while (framesRemaining > 0) {
    int framesToProcess = std::min(framesRemaining, CHUNK_SIZE);

    // Short -> Float
    for (int i = 0; i < framesToProcess * 2; ++i) {
      inFloat[i] = input[inputOffset + i] / 32768.0f;
    }

    // Process
    processFloat(inFloat, outFloat, framesToProcess);

    // Float -> Short
    for (int i = 0; i < framesToProcess * 6; ++i) {
      float val = outFloat[i];
      // Hard clipping
      if (val > 1.0f)
        val = 1.0f;
      if (val < -1.0f)
        val = -1.0f;
      output[outputOffset + i] = (short)(val * 32767.0f);
    }

    framesRemaining -= framesToProcess;
    inputOffset += framesToProcess * 2;
    outputOffset += framesToProcess * 6;
  }
}
