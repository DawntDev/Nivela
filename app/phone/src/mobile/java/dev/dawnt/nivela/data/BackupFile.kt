// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.data

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/** Cuándo se hizo un respaldo y con qué versión de la app. */
data class BackupInfo(val timeMs: Long, val version: String)

enum class BackupProblem {
    /** Ya no se puede escribir en la carpeta elegida. */
    Folder,
    Offline,
    /** El servidor es anterior a los respaldos. */
    OldServer,
    Unauthorized,
    Failed,
    /** Al restaurar: el archivo no es un respaldo o está incompleto. */
    NotABackup,
    /** Al restaurar: lo hizo una versión posterior de la app. */
    NewerApp,
}

class BackupException(val problem: BackupProblem, cause: Throwable? = null) : IOException(problem.name, cause)

/**
 * El respaldo: un zip con los archivos de la app, los del motor incluidos, y sus ajustes.
 *
 * Restaurar va en dos pasos. [stage] comprueba el archivo y lo deja preparado; [applyPending] lo pone en su sitio al
 * arrancar, antes de que el motor abra los suyos.
 */
object BackupFile {
    private const val FORMAT = 1
    private const val INDEX = "nivela.json"
    private const val FILES = "files/"
    private const val MAX_FILES = 20_000
    private const val MAX_BYTES = 1L shl 30

    /** Ajustes que son de este teléfono y de ahora: dónde se guardan los respaldos y la alarma que está sonando. */
    const val OWN_PREFS = "nivela.backup"
    private fun skipPrefs(name: String) = name == OWN_PREFS || name == "nivela.alarm" || name.startsWith("com.google.")

    /** Registros para buscar fallos, escrituras a medias y bibliotecas, que dependen del procesador. */
    private fun skipFile(path: String) = path.startsWith("logs/") || path.endsWith(".tmp") || path.endsWith(".so") || path.startsWith("profile")

    private fun downloaded(context: Context) = File(context.noBackupFilesDir, "restore.zip")
    private fun staging(context: Context) = File(context.noBackupFilesDir, "restore.partial")
    private fun staged(context: Context) = File(context.noBackupFilesDir, "restore")
    private fun replaced(context: Context) = File(context.noBackupFilesDir, "before-restore")

    fun write(context: Context, target: File, version: String, versionCode: Int, nowMs: Long = System.currentTimeMillis()) {
        // El motor escribe en sus archivos mientras se copian: si algo cambió entre medias, se repite
        repeat(ATTEMPTS) { attempt ->
            try {
                val before = checksums(context)
                ZipOutputStream(target.outputStream().buffered()).use { zip ->
                    zip.putNextEntry(ZipEntry(INDEX))
                    val index = JSONObject().put("format", FORMAT).put("time", nowMs).put("version", version).put("versionCode", versionCode).put("prefs", encodePrefs(context))
                        // La carpeta hay que elegirla otra vez, pero en el servidor puede seguir solo
                        .put("server", context.getSharedPreferences(OWN_PREFS, Context.MODE_PRIVATE).getBoolean("server", false))
                    zip.write(index.toString().toByteArray())
                    zip.closeEntry()
                    for (path in before.keys) {
                        zip.putNextEntry(ZipEntry(FILES + path))
                        File(context.filesDir, path).inputStream().use { it.copyTo(zip) }
                        zip.closeEntry()
                    }
                }
                if (attempt == ATTEMPTS - 1 || checksums(context) == before) return
            } catch (e: IOException) {
                // Un archivo borrado a mitad de la copia
                if (attempt == ATTEMPTS - 1) throw e
            }
            Thread.sleep(500)
        }
    }

    /** Ruta y suma de cada archivo que se respalda. */
    private fun checksums(context: Context): Map<String, Long> {
        val root = context.filesDir
        val buffer = ByteArray(64 * 1024)
        return root.walkTopDown().filter(File::isFile).map { it.relativeTo(root).invariantSeparatorsPath to it }.filterNot { skipFile(it.first) }.sortedBy { it.first }
            .associate { (path, file) ->
                val sum = CRC32()
                file.inputStream().use { input ->
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        sum.update(buffer, 0, n)
                    }
                }
                path to sum.value
            }
    }

    /** Comprueba el respaldo y lo deja listo para [confirm]. Hasta entonces no cambia nada. */
    fun stage(context: Context, versionCode: Int, open: () -> InputStream?): BackupInfo {
        val zipFile = downloaded(context)
        val folder = staging(context)
        discard(context)
        try {
            // A un archivo propio: leído al vuelo, a uno cortado podrían faltarle archivos sin que se note
            (open() ?: throw BackupException(BackupProblem.NotABackup)).use { input ->
                zipFile.outputStream().use { out ->
                    val buffer = ByteArray(64 * 1024)
                    var size = 0L
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        size += n
                        if (size > MAX_BYTES) throw BackupException(BackupProblem.NotABackup)
                        out.write(buffer, 0, n)
                    }
                }
            }
            return ZipFile(zipFile).use { zip -> extract(zip, folder, versionCode) }
        } catch (e: BackupException) {
            folder.deleteRecursively()
            throw e
        } catch (e: Exception) {
            folder.deleteRecursively()
            throw BackupException(BackupProblem.NotABackup, e)
        } finally {
            zipFile.delete()
        }
    }

    private fun extract(zip: ZipFile, folder: File, versionCode: Int): BackupInfo {
        val index = zip.getEntry(INDEX)?.let { entry -> JSONObject(zip.getInputStream(entry).use { it.readBytes() }.decodeToString()) }
            ?: throw BackupException(BackupProblem.NotABackup)
        if (index.getInt("format") > FORMAT || index.getInt("versionCode") > versionCode) throw BackupException(BackupProblem.NewerApp)
        decodePrefs(index.getJSONObject("prefs"))
        folder.mkdirs()
        File(folder, INDEX).writeText(index.toString())
        val files = File(folder, FILES).apply { mkdirs() }
        val inside = files.canonicalPath + File.separator
        var count = 0
        var size = 0L
        val buffer = ByteArray(64 * 1024)
        for (entry in zip.entries()) {
            if (entry.isDirectory || entry.name == INDEX) continue
            val path = entry.name.removePrefix(FILES)
            val target = File(files, path)
            // Un nombre con ../ escribiría fuera de la carpeta
            if (path == entry.name || !target.canonicalPath.startsWith(inside) || ++count > MAX_FILES) throw BackupException(BackupProblem.NotABackup)
            if (skipFile(path)) continue
            target.parentFile?.mkdirs()
            zip.getInputStream(entry).use { input ->
                target.outputStream().use { out ->
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        size += n
                        if (size > MAX_BYTES) throw BackupException(BackupProblem.NotABackup)
                        out.write(buffer, 0, n)
                    }
                }
            }
        }
        if (count == 0) throw BackupException(BackupProblem.NotABackup)
        return BackupInfo(index.getLong("time"), index.getString("version"))
    }

    /** Lo preparado se aplicará en el siguiente arranque. */
    fun confirm(context: Context): Boolean {
        // Si quedara algo de otra restauración, se tomaría por lo de ahora
        replaced(context).deleteRecursively()
        staged(context).deleteRecursively()
        return staging(context).renameTo(staged(context))
    }

    fun discard(context: Context) {
        staging(context).deleteRecursively()
        downloaded(context).delete()
    }

    /**
     * Pone en su sitio el respaldo confirmado. Se llama antes de abrir ningún archivo. Si la app se cierra a la mitad, el
     * siguiente arranque sigue donde se quedó; si algo falla, vuelve lo que había.
     */
    @JvmStatic
    fun applyPending(context: Context) {
        val ready = staged(context)
        if (!ready.isDirectory) return
        val files = context.filesDir
        val old = replaced(context)
        val new = File(ready, FILES)
        val own = context.getSharedPreferences(OWN_PREFS, Context.MODE_PRIVATE)
        try {
            val index = JSONObject(File(ready, INDEX).readText())
            val prefs = decodePrefs(index.getJSONObject("prefs"))
            if (new.isDirectory) {
                if (!old.exists() && !files.renameTo(old)) throw IOException("cannot set the current files aside")
                // Si la app se cerró justo aquí, Android volvió a crear la carpeta, vacía
                files.deleteRecursively()
                if (!new.renameTo(files)) throw IOException("cannot put the backup in place")
                old.listFiles { file -> file.name.endsWith(".so") }?.forEach { it.renameTo(File(files, it.name)) }
            }
            writePrefs(context, prefs)
            own.edit().putString("restored", "ok").putBoolean("server", index.optBoolean("server") || own.getBoolean("server", false)).commit()
        } catch (e: Exception) {
            Log.e("Nivela", "backup not restored", e)
            if (old.isDirectory) {
                files.deleteRecursively()
                old.renameTo(files)
            }
            own.edit().putString("restored", "failed").commit()
        }
        ready.deleteRecursively()
        old.deleteRecursively()
    }

    private fun prefNames(context: Context): List<String> =
        File(context.applicationInfo.dataDir, "shared_prefs").list().orEmpty().filter { it.endsWith(".xml") }.map { it.removeSuffix(".xml") }.filterNot(::skipPrefs).sorted()

    private fun encodePrefs(context: Context) = JSONObject().apply {
        for (name in prefNames(context)) put(name, encodeValues(context.getSharedPreferences(name, Context.MODE_PRIVATE).all))
    }

    private fun writePrefs(context: Context, saved: Map<String, Map<String, Any>>) {
        for (name in saved.keys + prefNames(context)) {
            val edit = context.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear()
            saved[name]?.forEach { (key, value) -> edit.putAny(key, value) }
            if (!edit.commit()) throw IOException("cannot save $name")
        }
    }

    /** Cada valor lleva su tipo: un entero leído como largo cerraría la app. */
    internal fun encodeValues(values: Map<String, *>) = JSONObject().apply {
        for ((key, value) in values) when (value) {
            is Boolean -> put(key, JSONArray().put("b").put(value))
            is Int -> put(key, JSONArray().put("i").put(value))
            is Long -> put(key, JSONArray().put("l").put(value))
            is Float -> put(key, JSONArray().put("f").put(value.toDouble()))
            is String -> put(key, JSONArray().put("s").put(value))
            is Set<*> -> put(key, JSONArray().put("z").put(JSONArray(value.toList())))
        }
    }

    internal fun decodePrefs(json: JSONObject): Map<String, Map<String, Any>> = json.keys().asSequence().filterNot(::skipPrefs).associateWith { name ->
        // El nombre acaba siendo el de un archivo
        if (name.contains('/') || name.startsWith(".")) throw JSONException("bad name")
        val values = json.getJSONObject(name)
        values.keys().asSequence().associateWith { key ->
            val pair = values.getJSONArray(key)
            when (pair.getString(0)) {
                "b" -> pair.getBoolean(1)
                "i" -> pair.getInt(1)
                "l" -> pair.getLong(1)
                "f" -> pair.getDouble(1).toFloat()
                "s" -> pair.getString(1)
                "z" -> pair.getJSONArray(1).let { all -> List(all.length(), all::getString).toSet() }
                else -> throw JSONException("unknown type")
            }
        }
    }

    private fun SharedPreferences.Editor.putAny(key: String, value: Any) {
        when (value) {
            is Boolean -> putBoolean(key, value)
            is Int -> putInt(key, value)
            is Long -> putLong(key, value)
            is Float -> putFloat(key, value)
            is String -> putString(key, value)
            is Set<*> -> putStringSet(key, value.filterIsInstance<String>().toSet())
        }
    }

    private const val ATTEMPTS = 5
}
