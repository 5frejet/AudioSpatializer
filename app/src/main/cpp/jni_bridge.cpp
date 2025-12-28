#include "AudioEngine.h"
#include "UpmixDsp.h"
#include <jni.h>

extern "C" {

// ========================================================
// AiUpmixEngine (AudioEngine)
// ========================================================

JNIEXPORT jlong JNICALL
Java_com_example_audiospatializer_audio_AiUpmixEngine_createEngine(
    JNIEnv *env, jobject thiz) {
  return reinterpret_cast<jlong>(new AudioEngine());
}

JNIEXPORT void JNICALL
Java_com_example_audiospatializer_audio_AiUpmixEngine_deleteEngine(
    JNIEnv *env, jobject thiz, jlong engineHandle) {
  delete reinterpret_cast<AudioEngine *>(engineHandle);
}

JNIEXPORT jboolean JNICALL
Java_com_example_audiospatializer_audio_AiUpmixEngine_process(
    JNIEnv *env, jobject thiz, jlong engineHandle, jfloatArray input,
    jfloatArray output, jint numFrames) {
  auto *engine = reinterpret_cast<AudioEngine *>(engineHandle);
  if (!engine)
    return false;

  jfloat *inputData = env->GetFloatArrayElements(input, nullptr);
  jfloat *outputData = env->GetFloatArrayElements(output, nullptr);

  bool result = engine->process(inputData, outputData, numFrames);

  env->ReleaseFloatArrayElements(input, inputData, 0);
  env->ReleaseFloatArrayElements(output, outputData, 0);

  return result;
}

// ========================================================
// UpmixProcessor (UpmixDsp)
// ========================================================

JNIEXPORT jlong JNICALL
Java_com_example_audiospatializer_audio_UpmixProcessor_createNativeEngine(
    JNIEnv *env, jobject thiz) {
  return reinterpret_cast<jlong>(new UpmixDsp());
}

JNIEXPORT void JNICALL
Java_com_example_audiospatializer_audio_UpmixProcessor_deleteNativeEngine(
    JNIEnv *env, jobject thiz, jlong handle) {
  delete reinterpret_cast<UpmixDsp *>(handle);
}

JNIEXPORT void JNICALL
Java_com_example_audiospatializer_audio_UpmixProcessor_setSampleRate(
    JNIEnv *env, jobject thiz, jlong handle, jint rate) {
  auto *engine = reinterpret_cast<UpmixDsp *>(handle);
  if (engine)
    engine->setSampleRate(rate);
}

JNIEXPORT void JNICALL
Java_com_example_audiospatializer_audio_UpmixProcessor_setIntensity(
    JNIEnv *env, jobject thiz, jlong handle, jfloat intensity) {
  auto *engine = reinterpret_cast<UpmixDsp *>(handle);
  if (engine)
    engine->setIntensity(intensity);
}

JNIEXPORT void JNICALL
Java_com_example_audiospatializer_audio_UpmixProcessor_reset(JNIEnv *env,
                                                             jobject thiz,
                                                             jlong handle) {
  auto *engine = reinterpret_cast<UpmixDsp *>(handle);
  if (engine)
    engine->reset();
}

JNIEXPORT void JNICALL
Java_com_example_audiospatializer_audio_UpmixProcessor_processFloat(
    JNIEnv *env, jobject thiz, jlong handle, jfloatArray input,
    jfloatArray output) {
  auto *engine = reinterpret_cast<UpmixDsp *>(handle);
  if (!engine)
    return;

  jfloat *inData = env->GetFloatArrayElements(input, nullptr);
  jfloat *outData = env->GetFloatArrayElements(output, nullptr);
  jsize inSize = env->GetArrayLength(input);

  // Stereo input -> frames = size / 2
  int frames = inSize / 2;

  engine->processFloat(inData, outData, frames);

  env->ReleaseFloatArrayElements(input, inData, 0);
  env->ReleaseFloatArrayElements(output, outData, 0);
}

JNIEXPORT void JNICALL
Java_com_example_audiospatializer_audio_UpmixProcessor_processShort(
    JNIEnv *env, jobject thiz, jlong handle, jshortArray input,
    jshortArray output) {
  auto *engine = reinterpret_cast<UpmixDsp *>(handle);
  if (!engine)
    return;

  jshort *inData = env->GetShortArrayElements(input, nullptr);
  jshort *outData = env->GetShortArrayElements(output, nullptr);
  jsize inSize = env->GetArrayLength(input);

  int frames = inSize / 2;

  engine->processShort(inData, outData, frames);

  env->ReleaseShortArrayElements(input, inData, 0);
  env->ReleaseShortArrayElements(output, outData, 0);
}
}
}
