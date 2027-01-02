/*      This file is part of Juggluco, an Android app to receive and display         */
/*      glucose values from Freestyle Libre 2 and 3 sensors.                         */
/*                                                                                   */
/*      Copyright (C) 2021 Jaap Korthals Altes <jaapkorthalsaltes@gmail.com>         */
/*                                                                                   */
/*      Juggluco is free software: you can redistribute it and/or modify             */
/*      it under the terms of the GNU General Public License as published            */
/*      by the Free Software Foundation, either version 3 of the License, or         */
/*      (at your option) any later version.                                          */
/*                                                                                   */
/*      Juggluco is distributed in the hope that it will be useful, but              */
/*      WITHOUT ANY WARRANTY; without even the implied warranty of                   */
/*      MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.                         */
/*      See the GNU General Public License for more details.                         */
/*                                                                                   */
/*      You should have received a copy of the GNU General Public License            */
/*      along with Juggluco. If not, see <https://www.gnu.org/licenses/>.            */
/*                                                                                   */
/*      Fri Jan 27 12:35:35 CET 2023                                                 */


#include "settings/settings.hpp"
#include "secs.h"
#include "sensoren.hpp"



    
string_view getpreviousstate(string_view sbasedir ) ; // delete[] should be called on result



//    int histend=sendStream?getStreamendhistory():getendhistory(); 
template <typename It,typename T>
It    find_last(It beg, It en,T el) {
        for(It it=en-1;it>=beg;it--)    
            if(*it==el)
                return it;
    return en;
    }

void removestatelnk(string_view sbasedir ) { 
    constexpr const char start[]="/state.lnk";
    int baselen= sbasedir.length();
    if(sbasedir[baselen-1]=='/')
        baselen--;
    const int buflen=baselen+sizeof(start);
    char filename[buflen]; 
    memcpy(filename,&sbasedir[0],baselen);
    char *ptr=filename+baselen;
    memcpy(ptr,start,sizeof(start));
    LOGGER("unlink(%s)\n",filename);
   unlink(filename);
    }
string_view getpreviousstate(string_view sbasedir ) { // delete[] should be called on result
    LOGGER("get previous state %s\n",sbasedir.data());
    constexpr const char start[]="/state.lnk";
    int baselen= sbasedir.length();
    if(sbasedir[baselen-1]=='/')
        baselen--;
    const int buflen=baselen+sizeof(start);
    char filename[buflen]; 
    memcpy(filename,&sbasedir[0],baselen);
    char *ptr=filename+baselen;
    memcpy(ptr,start,sizeof(start));
    struct stat st;
    if(stat(filename,&st)==0&&st.st_size!=0) {
        const string_view::size_type filesize=st.st_size;
        auto alllen=baselen+filesize+1;
        char *all=new char[alllen+1]; //*****
        char *startfile=all+baselen+1;
        if(readfile(filename,startfile,filesize)==filesize) {
        /*
            if(*startfile=='/') { //TODO remove after first use
                char *end=startfile+filesize;
                char *name=find_last(startfile+1,end,'/');
                if(name==end) {
                    LOGGER("getprevious NO more / in %s\n",startfile);
                    name=startfile;
                    }
                name++;
                int endlen= end-name;
                memmove(startfile,name,endlen);
                alllen=baselen+endlen+1;
                } */
            memcpy(all,sbasedir.data(),baselen);
            all[baselen]='/';
            all[alllen]='\0';
            return {all,alllen};
            }
        else
            delete[] all;
        }
    return {nullptr,0};
    }

void Sensoren::removeoldstates()  {
/*
    uint32_t nu=time(nullptr);
    if(nu<settings->data()->unlinkstatestime) {
        return;
        } */
    for(int i=0;i<=last();i++) {
        if(SensorGlucoseData *hist=getSensorData(i))
            hist->removeoldstates(); 
        }
      //prunenums();
//    constexpr const uint32_t period=60*60*24;
//    settings->data()->unlinkstatestime=nu+period;
    }



extern int getdeltaindex(float rate);
#define NOT_DETERMINED ""
#ifdef XDRIPARROWS
#define DOUBLETHRESHOLD 3.5f
#else
#define DOUBLETHRESHOLD 3.0f
#endif
int getdeltaindex(float rate) {
    if(rate>=DOUBLETHRESHOLD)
                return 1;
    if(rate>=2.0f)
                return 2;
    if(rate>=1.0f)
                return 3;
    if(rate>-1.0f)
                return 4;
    if(rate>-2.0f)
                return 5;
    if(rate>DOUBLETHRESHOLD)
                return 6;
    if(isnan(rate))
        return 0;
    return 7;
       }
#define NOT_DETERMINED ""
extern std::string_view getdeltanamefromindex(int index) ;
std::string_view getdeltanamefromindex(int index) {
    static constexpr const std::string_view deltanames[]={NOT_DETERMINED, "DoubleUp", "SingleUp","FortyFiveUp","Flat", "FortyFiveDown", "SingleDown", "DoubleDown",NOT_DETERMINED};
    return deltanames[index];
    }

extern std::string_view getdeltaname(float rate);
std::string_view getdeltaname(float rate) {
    return getdeltanamefromindex(getdeltaindex(rate));
    }


std::vector<int> usedsensors;
void setusedsensors(uint32_t nu) {
    uint32_t recent=nu-daysecs;    
    usedsensors=sensors->bluetoothactive(recent,nu);
    }

extern void setusedsensors() ;
void setusedsensors() {
    uint32_t nu=time(nullptr);    
    setusedsensors(nu);
    }
    extern std::vector<int> usedsensors;
/*
std::string_view getdeltaname(float rate) {
    if(rate>=3.5f)
                return "DoubleUp";
    if(rate>=2.0f)
                return "SingleUp";
    if(rate>=1.0f)
                return "FortyFiveUp";
    if(rate>-1.0f)
                return "Flat";
    if(rate>-2.0f)
                return "FortyFiveDown";
    if(rate>-3.5f)
                return "SingleDown";
    if(isnan(rate))
        return NOT_DETERMINED;
    return "DoubleDown";
       }

*/
void SensorGlucoseData::resetSiIndex() {
                getinfo()->redoAll=true;
                setSiIndex(1);
                }

#define VISIBLE __attribute__((__visibility__("default")))
extern "C" void VISIBLE A_library_belonging_to_Juggluco_by_Jaap_Korthals_Altes() {
    };

int  Sensoren::deletedit=-1;
SensorGlucoseData *Sensoren::isdeleted=nullptr;
