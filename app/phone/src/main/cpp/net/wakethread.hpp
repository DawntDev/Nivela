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

#pragma once
// Wakes an upload thread (LibreView) that waits for new readings or for a network.
#include <stdint.h>
#include <mutex>
#include <condition_variable>
#include "logs.hpp"

static constexpr const uintptr_t wakestream=1;
static constexpr const uintptr_t wakeall=8;
static constexpr const uintptr_t wakeend=64;

extern bool networkpresent;

struct  condvar_t {
    uintptr_t dobackup=0;
    std::mutex backupmutex;
    std::condition_variable backupcond; 

    void wakebackup(uintptr_t kind){
            {
              std::lock_guard<std::mutex> lck(backupmutex);
              auto wasdo=dobackup;
              dobackup=dobackup|kind;
            if(wasdo) {
                       LOGGER("wakebackup %lx  no-notify\n",(unsigned long)kind);
                return;
                }

            LOGGER("wakebackup %lx notify\n",(unsigned long)kind);
            }
            backupcond.notify_one();                        
          }
    };
