#ifndef UPMIX_DSP_H
#define UPMIX_DSP_H

#include <cmath>
#include <vector>

class UpmixDsp {
public:
  UpmixDsp();
  ~UpmixDsp();

  void setSampleRate(int rate);
  void setIntensity(float value);
  void reset();

  void processFloat(const float *input, float *output, int numFrames);
  void processShort(const short *input, short *output, int numFrames);

private:
  int sampleRate;
  float intensity;

  // LFE Filter
  float lpfState;
  float lpfCoeff;
  static constexpr float LPF_CUTOFF = 120.0f;

  // Delay Buffer
  std::vector<float> delayBufferL;
  std::vector<float> delayBufferR;
  int surroundDelaySamples;
  int delayWriteIndex;
  static constexpr float SURROUND_DELAY_MS = 15.0f;

  // Gains
  static constexpr float SURROUND_GAIN = 0.7f;
  static constexpr float CENTER_GAIN = 0.5f;
  static constexpr float LFE_GAIN = 0.3f;

  void updateDelayBufferSize();
};

#endif // UPMIX_DSP_H
