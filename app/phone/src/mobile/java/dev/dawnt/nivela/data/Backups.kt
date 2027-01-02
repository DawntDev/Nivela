// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import androidx.core.content.edit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Un sitio donde se guardan los respaldos. */
data class BackupPlace(val on: Boolean = false, val lastMs: Long = 0, val problem: BackupProblem? = null)

data class BackupState(
    val folder: BackupPlace = BackupPlace(),
    /** Nombre de la carpeta elegida; null si no hay. */
    val folderName: String? = null,
    val server: BackupPlace = BackupPlace(),
    val working: Boolean = false,
    /** Respaldo ya comprobado, a la espera de que la persona confirme. */
    val found: BackupInfo? = null,
    val restoreProblem: BackupProblem? = null,
)

/** Hace un respaldo al día en la carpeta elegida, en el servidor de casa o en los dos. */
class Backups(
    private val context: Context,
    private val scope: CoroutineScope,
    private val api: NivelaServer,
    private val server: () -> ServerConfig?,
    private val version: String,
    private val versionCode: Int,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val prefs = context.getSharedPreferences(BackupFile.OWN_PREFS, Context.MODE_PRIVATE)
    private val working = Mutex()
    private val current = MutableStateFlow(read())
    val state: StateFlow<BackupState> = current.asStateFlow()

    private val folder: Uri? get() = prefs.getString("folder", null)?.let(Uri::parse)
    private var triedMs = 0L

    private fun read() = BackupState(
        folder = BackupPlace(prefs.contains("folder"), prefs.getLong("folder.last", 0)),
        folderName = prefs.getString("folder.name", null),
        server = BackupPlace(prefs.getBoolean("server", false), prefs.getLong("server.last", 0)),
    )

    /** Con la app abierta o el servicio en marcha. Además se llama a [poke] con cada lectura: dormido, el teléfono no cuenta el tiempo. */
    fun start() {
        scope.launch {
            while (true) {
                poke()
                delay(30 * 60_000)
            }
        }
    }

    fun poke() {
        val now = clock()
        if (now - triedMs in 0 until RETRY_MS) return
        val s = current.value
        val due = { place: BackupPlace -> place.on && now - place.lastMs !in 0 until DAY_MS }
        val toFolder = due(s.folder)
        val toServer = due(s.server) && server() != null
        if (toFolder || toServer) scope.launch { run(toFolder, toServer) }
    }

    fun now() {
        scope.launch { current.value.let { run(it.folder.on, it.server.on && server() != null) } }
    }

    fun useFolder(tree: Uri?) {
        val old = folder
        if (tree == old && tree != null) return now()
        if (old != null) runCatching { context.contentResolver.releasePersistableUriPermission(old, ACCESS) }
        if (tree == null) {
            prefs.edit { remove("folder").remove("folder.name").remove("folder.last").remove("folder.files") }
        } else {
            try {
                context.contentResolver.takePersistableUriPermission(tree, ACCESS)
            } catch (e: SecurityException) {
                Log.w("Nivela", "backup folder not allowed", e)
                current.update { it.copy(folder = it.folder.copy(problem = BackupProblem.Folder)) }
                return
            }
            prefs.edit { putString("folder", tree.toString()).putString("folder.name", nameOf(tree)).remove("folder.last").remove("folder.files") }
        }
        val saved = read()
        current.update { it.copy(folder = saved.folder, folderName = saved.folderName) }
        if (tree != null) now(folderOnly = true)
    }

    fun useServer(on: Boolean) {
        prefs.edit { putBoolean("server", on) }
        current.update { it.copy(server = it.server.copy(on = on, problem = null)) }
        if (on) scope.launch { run(toFolder = false, toServer = server() != null) }
    }

    private fun now(folderOnly: Boolean) {
        scope.launch { run(toFolder = true, toServer = !folderOnly && current.value.server.on && server() != null) }
    }

    private suspend fun run(toFolder: Boolean, toServer: Boolean) {
        if (!(toFolder || toServer) || !working.tryLock()) return
        current.update { it.copy(working = true) }
        val file = File(context.cacheDir, "nivela-backup.zip")
        try {
            triedMs = clock()
            val made = attempt { withContext(Dispatchers.IO) { BackupFile.write(context, file, version, versionCode, clock()) } }
            if (toFolder) {
                val problem = made ?: attempt { withContext(Dispatchers.IO) { copyToFolder(file) } }
                finish("folder", problem) { s, place -> s.copy(folder = place(s.folder)) }
            }
            if (toServer) {
                val problem = made ?: attempt { server()?.let { api.uploadBackup(it, file) } }
                finish("server", problem) { s, place -> s.copy(server = place(s.server)) }
            }
        } finally {
            file.delete()
            current.update { it.copy(working = false) }
            working.unlock()
        }
    }

    private fun finish(key: String, problem: BackupProblem?, set: (BackupState, (BackupPlace) -> BackupPlace) -> BackupState) {
        val now = clock()
        if (problem == null) prefs.edit { putLong("$key.last", now) }
        current.update { state -> set(state) { if (problem == null) it.copy(lastMs = now, problem = null) else it.copy(problem = problem) } }
    }

    private suspend fun attempt(step: suspend () -> Unit): BackupProblem? = try {
        step()
        null
    } catch (e: BackupException) {
        e.problem
    } catch (e: ServerException) {
        when (e.problem) {
            ServerProblem.Unreachable -> BackupProblem.Offline
            ServerProblem.Unauthorized -> BackupProblem.Unauthorized
            ServerProblem.NotNivela -> BackupProblem.OldServer
            else -> BackupProblem.Failed
        }
    } catch (e: IOException) {
        Log.e("Nivela", "backup failed", e)
        BackupProblem.Failed
    }

    /** Solo borra los que hizo esta instalación: al empezar de cero, los de antes son los que valen. */
    private fun copyToFolder(file: File) {
        val tree = folder ?: throw BackupException(BackupProblem.Folder)
        val resolver = context.contentResolver
        val name = "nivela-respaldo-${SimpleDateFormat("yyyy-MM-dd-HHmm", Locale.US).format(Date(clock()))}.zip"
        try {
            val parent = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
            val target = DocumentsContract.createDocument(resolver, parent, "application/zip", name) ?: throw BackupException(BackupProblem.Folder)
            try {
                (resolver.openOutputStream(target, "w") ?: throw BackupException(BackupProblem.Folder)).use { out -> file.inputStream().use { it.copyTo(out) } }
            } catch (e: Exception) {
                runCatching { DocumentsContract.deleteDocument(resolver, target) }
                throw e
            }
            val mine = prefs.getString("folder.files", "").orEmpty().split('\n').filter(String::isNotEmpty) + target.toString()
            for (old in mine.dropLast(KEEP)) runCatching { DocumentsContract.deleteDocument(resolver, Uri.parse(old)) }
            prefs.edit { putString("folder.files", mine.takeLast(KEEP).joinToString("\n")) }
        } catch (e: BackupException) {
            throw e
        } catch (e: Exception) {
            // La carpeta se borró, se retiró el permiso o no queda espacio
            Log.w("Nivela", "backup folder", e)
            throw BackupException(BackupProblem.Folder, e)
        }
    }

    private fun nameOf(tree: Uri): String {
        val id = DocumentsContract.getTreeDocumentId(tree)
        val shown = runCatching {
            context.contentResolver.query(DocumentsContract.buildDocumentUriUsingTree(tree, id), arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)
                ?.use { if (it.moveToFirst()) it.getString(0) else null }
        }.getOrNull()
        return shown ?: id.substringAfterLast('/').substringAfterLast(':')
    }

    /** Comprueba el archivo elegido. El resultado llega en [state]. */
    fun open(file: Uri) {
        scope.launch {
            current.update { it.copy(working = true, found = null, restoreProblem = null) }
            try {
                val info = withContext(Dispatchers.IO) { BackupFile.stage(context, versionCode) { context.contentResolver.openInputStream(file) } }
                current.update { it.copy(working = false, found = info) }
            } catch (e: BackupException) {
                Log.w("Nivela", "not a backup", e)
                current.update { it.copy(working = false, restoreProblem = e.problem) }
            }
        }
    }

    fun cancelRestore() {
        current.update { it.copy(found = null) }
        scope.launch(Dispatchers.IO) { BackupFile.discard(context) }
    }

    /** Falso si no se pudo dejar preparado. Si es verdadero hay que reiniciar la app. */
    fun confirmRestore(): Boolean = BackupFile.confirm(context).also { ok ->
        current.update { it.copy(found = null, restoreProblem = if (ok) null else BackupProblem.Failed) }
    }

    /** Cómo salió la última restauración, una sola vez; null si no hubo. */
    fun takeRestored(): Boolean? = prefs.getString("restored", null)?.let { result ->
        prefs.edit { remove("restored") }
        result == "ok"
    }

    companion object {
        const val KEEP = 7
        private const val DAY_MS = 24 * 3_600_000L
        private const val RETRY_MS = 3_600_000L
        private const val ACCESS = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
    }
}
