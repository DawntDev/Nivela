// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela

import dev.dawnt.nivela.data.classifyBleSensor
import dev.dawnt.nivela.domain.SensorFamily
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SensorScannerTest {
    @Test
    fun detectsAidexXFamilyForDirectBle() {
        assertEquals(SensorFamily.AidexX to true, classifyBleSensor("AiDEX X-22000DEMO1"))
        assertEquals(SensorFamily.AidexX to true, classifyBleSensor("LinX-1234567890"))
        assertEquals(SensorFamily.AidexX to true, classifyBleSensor("Lumi-9876543210"))
        assertEquals(SensorFamily.AidexX to true, classifyBleSensor("Smart-00001ABCDE"))
    }

    @Test
    fun detectsOtherCgmFamiliesWithSpecificMethod() {
        assertEquals(SensorFamily.Libre to false, classifyBleSensor("ABBOTT3M00012345"))
        assertEquals(SensorFamily.Dexcom to false, classifyBleSensor("DXCM7A"))
        assertEquals(SensorFamily.Sibionics to false, classifyBleSensor("SiBionics-001"))
        assertEquals(SensorFamily.CareSens to false, classifyBleSensor("CareSens Air 123"))
        assertEquals(SensorFamily.AccuChek to false, classifyBleSensor("SmartGuide-99"))
        assertEquals(SensorFamily.ICan to false, classifyBleSensor("iCan-i3-999"))
    }

    @Test
    fun ignoresNonCgmDevices() {
        assertNull(classifyBleSensor(null))
        assertNull(classifyBleSensor(""))
        assertNull(classifyBleSensor("Galaxy Buds2 Pro"))
        assertNull(classifyBleSensor("TV Living Room"))
        assertNull(classifyBleSensor("AiDEX X-"))
    }
}
