#ifndef AUDIO_ENGINE_H
#define AUDIO_ENGINE_H

#include "tensorflow/lite/interpreter.h"
#include "tensorflow/lite/kernels/register.h"
#include "tensorflow/lite/model.h"
#include <memory>
#include <vector>

class AudioEngine {
public:
  AudioEngine();
  ~AudioEngine();

  bool process(const float *input, float *output, int numFrames);

private:
  // DSP Filters (Simple Biquad implementation for C++)
  struct Biquad {
    float a0, a1, a2, b1, b2;
    float z1, z2;

    void setLowPass(float cutoff, float sampleRate, float q);
    float process(float input);
  };

  Biquad lfeFilter;

  // TFLite
  std::unique_ptr<tflite::FlatBufferModel> model;
  std::unique_ptr<tflite::Interpreter> interpreter;

  void initDsp();
  void initTfLite();
};

#endif // AUDIO_ENGINE_H
