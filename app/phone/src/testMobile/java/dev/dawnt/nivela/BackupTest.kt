// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela

import android.content.Context
import dev.dawnt.nivela.data.BackupException
import dev.dawnt.nivela.data.BackupFile
import dev.dawnt.nivela.data.BackupProblem
import dev.dawnt.nivela.data.HttpNivelaServer
import dev.dawnt.nivela.data.ServerConfig
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.net.ServerSocket
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.concurrent.thread

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class BackupTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val files get() = context.filesDir
    private val zip by lazy { File(folder.root, "respaldo.zip") }

    private fun prefs(name: String) = context.getSharedPreferences(name, Context.MODE_PRIVATE)
    private fun file(path: String, text: String) = File(files, path).apply { parentFile?.mkdirs() }.writeText(text)
    private fun text(path: String) = File(files, path).takeIf(File::isFile)?.readText()
    private fun stage(from: File = zip, code: Int = 10) = BackupFile.stage(context, code) { from.inputStream() }

    private fun problem(from: File = zip, code: Int = 10) = try {
        stage(from, code)
        null
    } catch (e: BackupException) {
        e.problem
    }

    @Before
    fun data() {
        file("sensors/sensors.dat", "sensor de antes")
        file("nivela-events.json", "[1]")
        file("logs/trace.log", "ruido")
        file("libre.so", "biblioteca")
        prefs("nivela").edit().putString("unit", "mg").putInt("low", 70).putLong("since", 5).putFloat("factor", 1.5f).putBoolean("dark", true).putStringSet("wifi", setOf("casa")).commit()
        prefs("nivela.alarm").edit().putLong("until.Low", 99).commit()
        prefs("nivela.backup").edit().putString("folder", "content://una").putBoolean("server", true).commit()
        BackupFile.write(context, zip, "1.0", 10, nowMs = 1234)
    }

    @Test
    fun `al restaurar vuelve lo guardado y se va lo de despues`() {
        file("sensors/sensors.dat", "sensor nuevo")
        file("nuevo.dat", "de otra instalacion")
        file("libre.so", "biblioteca de este telefono")
        prefs("nivela").edit().clear().putString("otra", "cosa").commit()
        prefs("nivela.sensor").edit().putString("serie", "nueva").commit()
        prefs("nivela.backup").edit().putString("folder", "content://otra").putBoolean("server", false).commit()

        val info = stage()
        assertEquals(1234, info.timeMs)
        assertEquals("1.0", info.version)
        // Hasta confirmar, nada cambia
        BackupFile.applyPending(context)
        assertEquals("sensor nuevo", text("sensors/sensors.dat"))

        assertTrue(BackupFile.confirm(context))
        BackupFile.applyPending(context)
        assertEquals("sensor de antes", text("sensors/sensors.dat"))
        assertEquals("[1]", text("nivela-events.json"))
        assertEquals(null, text("nuevo.dat"))
        // Las bibliotecas dependen del procesador: se quedan las de este teléfono
        assertEquals("biblioteca de este telefono", text("libre.so"))
        assertEquals(mapOf("unit" to "mg", "low" to 70, "since" to 5L, "factor" to 1.5f, "dark" to true, "wifi" to setOf("casa")), prefs("nivela").all)
        assertTrue(prefs("nivela.sensor").all.isEmpty())
        // Dónde guarda este teléfono y su alarma no vienen en el respaldo
        assertEquals("content://otra", prefs("nivela.backup").getString("folder", null))
        assertTrue(prefs("nivela.backup").getBoolean("server", false))
        assertEquals("ok", prefs("nivela.backup").getString("restored", null))
        assertEquals(99, prefs("nivela.alarm").getLong("until.Low", 0))
        assertTrue(context.noBackupFilesDir.list().orEmpty().none { "restore" in it })
    }

    @Test
    fun `el respaldo no lleva registros ni bibliotecas`() {
        val names = ZipFile(zip).use { z -> z.entries().asSequence().map { it.name }.toSet() }
        assertEquals(setOf("nivela.json", "files/nivela-events.json", "files/sensors/sensors.dat"), names)
    }

    @Test
    fun `si se corta a mitad de la restauracion la siguiente vez termina`() {
        file("sensors/sensors.dat", "sensor nuevo")
        stage()
        BackupFile.confirm(context)
        // Apartó los archivos y la app se cerró; Android vuelve a crear la carpeta vacía
        assertTrue(files.renameTo(File(context.noBackupFilesDir, "before-restore")))
        File(context.applicationInfo.dataDir, "files").mkdirs()
        BackupFile.applyPending(context)
        assertEquals("sensor de antes", text("sensors/sensors.dat"))
        assertEquals("ok", prefs("nivela.backup").getString("restored", null))
    }

    @Test
    fun `si lo preparado esta mal se queda todo como estaba`() {
        file("sensors/sensors.dat", "sensor nuevo")
        stage()
        BackupFile.confirm(context)
        File(context.noBackupFilesDir, "restore/nivela.json").writeText("{")
        BackupFile.applyPending(context)
        assertEquals("sensor nuevo", text("sensors/sensors.dat"))
        assertEquals("mg", prefs("nivela").getString("unit", null))
        assertEquals("failed", prefs("nivela.backup").getString("restored", null))
    }

    @Test
    fun `un archivo ajeno, cortado o mas nuevo no se acepta`() {
        fun made(name: String, vararg entries: Pair<String, String>) = File(folder.root, name).also { target ->
            ZipOutputStream(target.outputStream()).use { out -> entries.forEach { (path, body) -> out.putNextEntry(ZipEntry(path)); out.write(body.toByteArray()); out.closeEntry() } }
        }
        val index = "nivela.json" to """{"format":1,"time":1,"version":"1","versionCode":1,"prefs":{}}"""
        assertEquals(BackupProblem.NotABackup, problem(made("otro.zip", "hola.txt" to "hola")))
        assertEquals(BackupProblem.NotABackup, problem(made("fuera.zip", index, "files/../../shared_prefs/x.xml" to "malo")))
        assertEquals(BackupProblem.NotABackup, problem(made("vacio.zip", index)))
        assertEquals(BackupProblem.NotABackup, problem(File(folder.root, "texto.zip").apply { writeText("no soy un zip") }))
        assertEquals(BackupProblem.NotABackup, problem(File(folder.root, "cortado.zip").apply { writeBytes(zip.readBytes().let { it.copyOf(it.size / 2) }) }))
        assertEquals(BackupProblem.NewerApp, problem(code = 9))
        assertFalse(File(context.applicationInfo.dataDir, "shared_prefs/x.xml").exists())
        assertFalse(BackupFile.confirm(context))
        assertEquals(null, problem())
    }

    @Test
    fun `el respaldo llega entero al servidor con la clave del telefono`() {
        ServerSocket(0).use { socket ->
            val head = StringBuilder()
            var body = ByteArray(0)
            val answering = thread {
                socket.accept().use { client ->
                    val input = client.getInputStream()
                    while (!head.endsWith("\r\n\r\n")) head.append(input.read().toChar())
                    val size = Regex("(?i)content-length: (\\d+)").find(head)!!.groupValues[1].toInt()
                    body = input.readNBytes(size)
                    client.getOutputStream().write("HTTP/1.1 201 Created\r\nContent-Type: application/json\r\nContent-Length: 2\r\nConnection: close\r\n\r\n{}".toByteArray())
                }
            }
            runBlocking { HttpNivelaServer().uploadBackup(ServerConfig("http://127.0.0.1:${socket.localPort}", "niv_dev_1"), zip) }
            answering.join(5_000)
            assertTrue(head.startsWith("POST /api/nivela/backups "))
            assertTrue(head.contains("api-secret: niv_dev_1"))
            assertArrayEquals(zip.readBytes(), body)
        }
    }
}
