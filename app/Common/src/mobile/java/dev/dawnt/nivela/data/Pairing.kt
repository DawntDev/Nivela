// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.data

import java.net.URLDecoder

private const val CODE_LENGTH = 6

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
    val query = Regex("^nivela://pair/?\\?(.+)$", RegexOption.IGNORE_CASE).find(text.trim())?.groupValues?.get(1) ?: return null
    val values = query.substringBefore('#').split('&').associate { part ->
        val value = runCatching { URLDecoder.decode(part.substringAfter('=', ""), "UTF-8") }.getOrNull() ?: return null
        part.substringBefore('=').lowercase() to value
    }
    if (values["role"]?.isNotBlank() == true && !values["role"].equals("phone", ignoreCase = true)) return null
    val server = normalizeServerUrl(values["server"]?.takeIf(String::isNotBlank) ?: values["url"] ?: return null) ?: return null
    return PairCode(server, normalizePairCode(values["code"] ?: return null) ?: return null)
}
