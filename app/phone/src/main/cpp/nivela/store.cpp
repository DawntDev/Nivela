// SPDX-License-Identifier: GPL-3.0-or-later
// Lo que nivela-core necesita leer del motor para copiar las lecturas y seguir un sensor AiDEX X. Solo lee.

#include <jni.h>
#include <algorithm>
#include <vector>
#include "SensorGlucoseData.hpp"
#include "sensoren.hpp"
#include "fromjava.h"

extern Sensoren *sensors;

static_assert(sizeof(ScanData)==20,"core/src/store.rs lee registros de 20 bytes");

static jbyteArray bytes(JNIEnv *env,const void *data,jsize len) {
    jbyteArray out=env->NewByteArray(len);
    if(out&&len>0)
        env->SetByteArrayRegion(out,0,len,reinterpret_cast<const jbyte*>(data));
    return out;
    }

/** Todos los sensores guardados, también los terminados, del más nuevo al más viejo. */
extern "C" JNIEXPORT jlongArray JNICALL fromjava(allSensorPtrs)(JNIEnv *env,jclass cl) {
    std::vector<jlong> found;
    if(sensors)
        sensors->onallsensors([&found](SensorGlucoseData *sens) {
            found.push_back(reinterpret_cast<jlong>(sens));
            });
    jlongArray out=env->NewLongArray(found.size());
    if(out)
        env->SetLongArrayRegion(out,0,found.size(),found.data());
    return out;
    }

/** Las lecturas por minuto sin calibrar, desde `from`, tal como están en polls.dat. */
extern "C" JNIEXPORT jbyteArray JNICALL fromjava(rawPolls)(JNIEnv *env,jclass cl,jlong sensorptr,jint from) {
    if(!sensorptr)
        return nullptr;
    const auto *sens=reinterpret_cast<const SensorGlucoseData*>(sensorptr);
    const int first=std::max(from,0);
    const int count=std::max(sens->pollcount()-first,0);
    return bytes(env,sens->beginpolls()+first,count*sizeof(ScanData));
    }

/** En segundos; 0 si no se sabe. */
extern "C" JNIEXPORT jlong JNICALL fromjava(sensorStart)(JNIEnv *env,jclass cl,jlong sensorptr) {
    return sensorptr?reinterpret_cast<const SensorGlucoseData*>(sensorptr)->getinfo()->starttime:0LL;
    }

/** La clave que dio el sensor al emparejar. Vacía si no es un AiDEX X o si aún no la dio. */
extern "C" JNIEXPORT jbyteArray JNICALL fromjava(aidexXkey)(JNIEnv *env,jclass cl,jlong sensorptr) {
    const auto *sens=reinterpret_cast<const SensorGlucoseData*>(sensorptr);
    if(!sens||!sens->isAidexX())
        return bytes(env,nullptr,0);
    const auto &key=sens->getinfo()->aidexXdat.keys[0].key;
    static_assert(sizeof(key)==16);
    const bool empty=std::all_of(std::begin(key),std::end(key),[](auto b) { return !b; });
    return bytes(env,key,empty?0:sizeof(key));
    }

/** Inicio, minutos y segundos añadidos, si la hora vale, último minuto seguido, último anunciado y cuántos guardados. */
extern "C" JNIEXPORT jlongArray JNICALL fromjava(aidexXstate)(JNIEnv *env,jclass cl,jlong sensorptr) {
    const auto *sens=reinterpret_cast<const SensorGlucoseData*>(sensorptr);
    if(!sens||!sens->isAidexX())
        return nullptr;
    const auto *info=sens->getinfo();
    const jlong state[]{info->starttime,info->starthistory,info->patchState,info->aidexXdat.hasTime,info->lastLifeCountReceived,info->lastHistoricLifeCountReceivedPos,sens->pollcount()};
    constexpr jsize len=sizeof(state)/sizeof(state[0]);
    jlongArray out=env->NewLongArray(len);
    if(out)
        env->SetLongArrayRegion(out,0,len,state);
    return out;
    }
