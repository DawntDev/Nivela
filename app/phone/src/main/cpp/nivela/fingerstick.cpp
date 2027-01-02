// SPDX-License-Identifier: GPL-3.0-or-later
// Las mediciones del dedo con las que el motor calibra sus sensores. El cálculo está en calibrate/calculate.cpp.

#include <jni.h>
#include <cmath>
#include "settings/settings.hpp"
#include "nums/numdata.hpp"
#include "fromjava.h"

extern Numdata *getherenums();

/** La etiqueta de las mediciones del dedo. Si la persona nunca eligió una, se agrega. -1 si ya no caben más. */
static int fingerLabel() {
    auto *data=settings->data();
    const int count=settings->getlabelcount();
    if(data->bloodvar<count)
        return data->bloodvar;
    if(count>=maxvarnr)
        return -1;
    settings->setlabel(count,"Finger",1.0f,0.0f);
    data->insulintypes[count]=Insulin::Not;
    data->librenums[count]={0,0};
    data->Nightnums[count]={0,0};
    data->bloodvar=count;
    settings->updated();
    return count;
    }

extern "C" JNIEXPORT jint JNICALL fromjava(fingerstickLabel)(JNIEnv *env,jclass cl) {
    return fingerLabel();
    }

static Num *findFingerstick(Numdata *nums,uint32_t time) {
    const int label=settings->data()->bloodvar;
    for(Num *num=nums->end()-1;num>=nums->begin();--num) {
        if(!nums->valid(num))
            continue;
        if(num->gettime()<time)
            break;
        if(num->gettime()==time&&num->type==label)
            return num;
        }
    return nullptr;
    }

/** Guarda la medición, en la unidad de la pantalla, y calibra con ella los sensores puestos a esa hora. */
extern "C" JNIEXPORT jboolean JNICALL fromjava(addFingerstick)(JNIEnv *env,jclass cl,jlong seconds,jfloat value) {
    Numdata *nums=getherenums();
    const int label=nums?fingerLabel():-1;
    if(label<0)
        return false;
    nums->numsave(seconds,value,label,0);
    return true;
    }

/** Lo que se midió a esa hora, en la unidad de la pantalla; NaN si no está guardado. */
extern "C" JNIEXPORT jfloat JNICALL fromjava(fingerstick)(JNIEnv *env,jclass cl,jlong seconds) {
    Numdata *nums=getherenums();
    const Num *num=nums?findFingerstick(nums,seconds):nullptr;
    return num?num->value:NAN;
    }

/** Borra la medición y vuelve a calcular las calibraciones que se apoyaban en ella. */
extern "C" JNIEXPORT jboolean JNICALL fromjava(removeFingerstick)(JNIEnv *env,jclass cl,jlong seconds) {
    Numdata *nums=getherenums();
    Num *num=nums?findFingerstick(nums,seconds):nullptr;
    if(!num)
        return false;
    // El cálculo va en otro hilo: sin esto podría contarla todavía
    num->exclude=true;
    nums->numremove(num);
    return true;
    }
