// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.data

import java.net.URLDecoder
import java.net.URLEncoder

private const val CODE_LENGTH = 6

/** Lo que puede ser un teléfono: normal o con permisos de administrador. Qué puede hacer lo decide el servidor. */
private val PHONE_ROLES = setOf("phone", "phone-admin")

/** Lo que trae el QR de la web: a qué servidor conectarse y con qué código de un solo uso. */
data class PairCode(val server: String, val code: String) {
    /** Sin el código, para que nunca acabe en un registro. */
    override fun toString() = "PairCode($server)"
}

/** Cómo terminó una vinculación. Con [paired], el teléfono ya tiene su clave aunque [problem] no sea null. */
class PairResult(val paired: Boolean, val problem: ServerProblem?)

/** El código tal como lo espera el servidor, o null si está a medias. Admite espacios, guiones y minúsculas. */
fun normalizePairCode(input: String): String? {
    val code = input.filterNot { it.isWhitespace() || it == '-' }.uppercase()
    return code.takeIf { it.length == CODE_LENGTH && it.all { c -> c in 'A'..'Z' || c in '0'..'9' } }
}

/**
 * Lee `nivela://pair?server=https%3A%2F%2F…&code=ES5XPY&role=phone`; `url` vale como `server`. Devuelve null
 * con cualquier otra cosa, incluidos los QR para nodos: su código no sirve para un teléfono.
 */
fun parsePairUri(text: String): PairCode? {
    val values = parseQuery(text, "pair") ?: return null
    val role = values["role"].orEmpty().trim().lowercase()
    if (role.isNotEmpty() && role !in PHONE_ROLES) return null
    val server = normalizeServerUrl(values["server"]?.takeIf(String::isNotBlank) ?: values["url"] ?: return null) ?: return null
    return PairCode(server, normalizePairCode(values["code"] ?: return null) ?: return null)
}

/** URI para compartir el servidor embebido de este teléfono mediante QR. */
fun embeddedConnectUri(serverUrl: String, secret: String): String {
    val encUrl = URLEncoder.encode(serverUrl, "UTF-8")
    val encSecret = URLEncoder.encode(secret, "UTF-8")
    return "nivela://connect?server=$encUrl&secret=$encSecret"
}

/** Lee `nivela://connect?server=http%3A%2F%2F192.168.1.34%3A17580&secret=…` (QR del servidor embebido). */
fun parseConnectUri(text: String): ServerConfig? {
    val values = parseQuery(text, "connect") ?: return null
    val server = normalizeServerUrl(values["server"]?.takeIf(String::isNotBlank) ?: values["url"] ?: return null) ?: return null
    val secret = values["secret"]?.trim().orEmpty()
    return ServerConfig(server, secret)
}

private fun parseQuery(text: String, action: String): Map<String, String>? {
    val query = Regex("^nivela://$action/?\\?(.+)$", RegexOption.IGNORE_CASE).find(text.trim())?.groupValues?.get(1) ?: return null
    return query.substringBefore('#').split('&').associate { part ->
        val value = runCatching { URLDecoder.decode(part.substringAfter('=', ""), "UTF-8") }.getOrNull() ?: return null
        part.substringBefore('=').lowercase() to value
    }
}
