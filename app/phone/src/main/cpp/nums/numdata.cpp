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
/*      Fri Jan 27 12:36:44 CET 2023                                                 */


#include "nums/numdata.hpp"
#include <vector>
std::vector<Numdata*> numdatas;

#include "net/makerandom.hpp"
namespace ja=juggluco::activity;

// Bind exact mirrored signatures to this clone's databases. Copied numeric
// indices alone never own an activity, and ordinary Amounts are not scanned.
extern void makenightswitch();
void prunenums() {
    for(auto *num:numdatas) {
        num->prunenums();
        }
    }
void makenightswitch() {
  LOGAR("makenightswitch");
       if(settings->data()->initVersion<28) {
          if(settings->data()->initVersion<26) {
             if(settings->data()->initVersion<25) {
                if(settings->data()->initVersion<24) {
                   if(settings->data()->initVersion<23) {
          //            LOGAR("makenightswitch");
                      settings->data()->postTreatments=false;
                      for(auto *num:numdatas) {
                         num->getnightSwitch() =num->getlastpos();
                         }
                      }
                   makerandom(&settings->data()->jugglucoID,sizeof(settings->data()->jugglucoID));
                   for(auto *num:numdatas) {
                      num->getnightIDstart() =num->getlastpos();
                      }

                   }
                  }
    //           settings->data()->threshold=0.8f;
                }
    //     settings->data()->initVersion=28;
            }

     //prunenums();
#if !defined(NOLOG) && defined(JUGGLUCO_APP) 
extern void checker();
   checker();
#endif
   }
//bool update(int sock,int &len, struct numspan *ch) 
   /*
void remakenums() {
   for(auto*el:numdatas) 
      el->remake();
   } */

bool happened(uint32_t stime,int type,float value)  {
   for(auto*el:numdatas) 
      if(el->happened(stime,type,value))
         return true;
   return false;
   }





uint32_t getnumlasttime() {
   uint32_t last=0u;
   for(auto el:numdatas)  {
      auto mog=el->getlasttime();
      if(mog>last)
         last=mog;   
      }
   return last;
   }

#ifdef LIBRENUMBERS
extern pathconcat numbasedir;
Mmap<Num> librenumsdeleted;
void initlibreview() {
        const auto elsize=sizeof(Num);
        librenumsdeleted=Mmap<Num>(numbasedir,"librenumsdeleted",4096*elsize);
        }
void setlibrenum3(bool libre3) {
   if(libre3==settings->data()->libre3nums)
      return;
   settings->data()->libre3nums=libre3;
   for(auto*el:numdatas) 
      el->changeDevice();
   }
#endif
