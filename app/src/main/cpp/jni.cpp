#include <jni.h>
#include "steady.h"

using steady::Study;

extern "C" {
JNIEXPORT jlong JNICALL Java_app_steadyvideo_Study_create(JNIEnv*, jclass, jint w, jint h) { return (jlong) new Study(w, h); }
JNIEXPORT void JNICALL Java_app_steadyvideo_Study_free(JNIEnv*, jclass, jlong s) { delete (Study*)s; }
JNIEXPORT void JNICALL Java_app_steadyvideo_Study_add(JNIEnv* env, jclass, jlong s, jobject grey, jint w, jint h, jdouble seconds) {
    ((Study*)s)->add((const uint8_t*)env->GetDirectBufferAddress(grey), w, h, seconds);
}
JNIEXPORT void JNICALL Java_app_steadyvideo_Study_finish(JNIEnv*, jclass, jlong s) { ((Study*)s)->finish(); }
JNIEXPORT jdoubleArray JNICALL Java_app_steadyvideo_Study_plan(JNIEnv* env, jclass, jlong s, jdouble crop) {
    const steady::Result r = ((Study*)s)->plan(crop);
    const double v[6] = {r.crop, r.shakeBefore, r.shakeAfter, r.readout, r.lens, r.followed};
    jdoubleArray out = env->NewDoubleArray(6);
    env->SetDoubleArrayRegion(out, 0, 6, v);
    return out;
}
JNIEXPORT void JNICALL Java_app_steadyvideo_Study_mesh(JNIEnv* env, jclass, jlong s, jint frame, jint columns, jint rows, jobject out) {
    ((const Study*)s)->mesh(frame, columns, rows, (float*)env->GetDirectBufferAddress(out));
}
}
