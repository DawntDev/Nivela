// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.data

import android.util.Log
import uniffi.nivela_core.ClarityClientCertificate
import uniffi.nivela_core.ClarityHeader
import uniffi.nivela_core.ClarityPlatform
import uniffi.nivela_core.ClarityResponse
import uniffi.nivela_core.ClarityValidity
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.Socket
import java.net.URL
import java.security.KeyFactory
import java.security.Principal
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.util.TimeZone
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.TrustManager
import javax.net.ssl.X509ExtendedKeyManager

private const val CLIENT_AUTH = "1.3.6.1.5.5.7.3.2"
private const val MAX_RESPONSE = 8 * 1024 * 1024

/** Las conexiones y los certificados de Clarity, con lo que trae Android. Lo demás vive en `core/src/clarity.rs`. */
class ClarityConnection : ClarityPlatform {
    override fun post(url: String, headers: List<ClarityHeader>, body: String, client: ClarityClientCertificate?): ClarityResponse {
        var conn: HttpsURLConnection? = null
        return try {
            conn = (URL(url).openConnection() as HttpsURLConnection).apply {
                requestMethod = "POST"
                // Las redirecciones las decide el núcleo: el certificado no puede acabar en otro servidor
                instanceFollowRedirects = false
                connectTimeout = 15_000
                readTimeout = 60_000
                useCaches = false
                doOutput = true
                if (client != null) sslSocketFactory = clientTls(client).socketFactory
                for (h in headers) setRequestProperty(h.name, h.value)
                outputStream.use { it.write(body.toByteArray()) }
            }
            val status = conn.responseCode
            val stream = if (status < 400) conn.inputStream else conn.errorStream
            ClarityResponse(status.toUShort(), stream?.use { it.readUpTo(MAX_RESPONSE) }.orEmpty(), conn.getHeaderField("Location"))
        } catch (e: Exception) {
            // Solo el tipo: el mensaje puede llevar la dirección con datos de la cuenta
            Log.w("Nivela", "Clarity not reached: ${e.javaClass.simpleName}")
            ClarityResponse(0u, "", null)
        } finally {
            conn?.disconnect()
        }
    }

    override fun check(client: ClarityClientCertificate): ClarityValidity? = runCatching {
        val (chain, key) = client.open()
        val (certificate, issuer) = chain
        certificate.verify(issuer.publicKey)
        require(certificate.extendedKeyUsage?.contains(CLIENT_AUTH) != false)
        require(certificate.keyUsage?.get(0) != false)
        val sample = ByteArray(32).also(SecureRandom()::nextBytes)
        val signed = Signature.getInstance("SHA256withECDSA").run { initSign(key); update(sample); sign() }
        require(Signature.getInstance("SHA256withECDSA").run { initVerify(certificate.publicKey); update(sample); verify(signed) })
        ClarityValidity(chain.maxOf { it.notBefore.time } / 1000, chain.minOf { it.notAfter.time } / 1000)
    }.getOrNull()

    override fun utcOffset(time: Long): Int = TimeZone.getDefault().getOffset(time * 1000) / 1000
}

private fun InputStream.readUpTo(limit: Int): String {
    val out = ByteArrayOutputStream()
    val buffer = ByteArray(16 * 1024)
    while (true) {
        val n = read(buffer)
        if (n < 0) return out.toString("UTF-8")
        out.write(buffer, 0, n)
        if (out.size() > limit) throw IOException("response too large")
    }
}

private fun ClarityClientCertificate.open(): Pair<Array<X509Certificate>, PrivateKey> {
    val factory = CertificateFactory.getInstance("X.509")
    val chain = arrayOf(certificate, issuer).map { factory.generateCertificate(it.inputStream()) as X509Certificate }.toTypedArray()
    return chain to KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(privateKey))
}

/** Presenta siempre ese certificado: el almacén de Android lo callaría si el servidor no nombra a quien lo firmó. */
internal fun clientTls(client: ClarityClientCertificate, trust: Array<TrustManager>? = null): SSLContext {
    val (chain, key) = client.open()
    val manager = object : X509ExtendedKeyManager() {
        override fun chooseClientAlias(types: Array<String>?, issuers: Array<Principal>?, socket: Socket?) = "nivela"
        override fun chooseEngineClientAlias(types: Array<String>?, issuers: Array<Principal>?, engine: SSLEngine?) = "nivela"
        override fun getClientAliases(type: String?, issuers: Array<Principal>?) = arrayOf("nivela")
        override fun getCertificateChain(alias: String?) = chain
        override fun getPrivateKey(alias: String?) = key
        override fun chooseServerAlias(type: String?, issuers: Array<Principal>?, socket: Socket?): String? = null
        override fun getServerAliases(type: String?, issuers: Array<Principal>?): Array<String>? = null
    }
    return SSLContext.getInstance("TLS").apply { init(arrayOf(manager), trust, null) }
}
