// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela

import android.net.Uri
import dev.dawnt.nivela.data.CLARITY_BACKFILL_MS
import dev.dawnt.nivela.data.ClarityConnection
import dev.dawnt.nivela.data.EventStore
import dev.dawnt.nivela.data.Settings
import dev.dawnt.nivela.data.clarityRetryMs
import dev.dawnt.nivela.data.clientTls
import dev.dawnt.nivela.data.toClarity
import dev.dawnt.nivela.domain.DiaryEvent
import dev.dawnt.nivela.domain.EventKind
import dev.dawnt.nivela.ui.withClarity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import uniffi.nivela_core.ClarityClientCertificate
import uniffi.nivela_core.ClarityEventKind
import java.net.Socket
import java.nio.ByteBuffer
import java.security.KeyFactory
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLEngineResult.HandshakeStatus
import javax.net.ssl.X509ExtendedTrustManager

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class ClarityTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val phone = identity(PHONE, CA, PHONE_KEY)

    private fun event(kind: EventKind, amount: Double?, name: String? = null) =
        DiaryEvent("id", 90_000, kind, amount, name).toClarity { it.name }?.let { Triple(it.kind, it.amount, it.text) }

    @Test
    fun `lo registrado llega con el tipo que entiende Clarity`() {
        assertEquals(Triple(ClarityEventKind.RAPID_INSULIN, 4.5, "Insulin"), event(EventKind.Insulin, 4.5))
        assertEquals(Triple(ClarityEventKind.LONG_INSULIN, 12.0, "Basal noche"), event(EventKind.Insulin, 12.0, "Basal noche"))
        assertEquals(Triple(ClarityEventKind.CARBS, 45.0, "Pan"), event(EventKind.Carbs, 45.0, "Pan"))
        assertEquals(Triple(ClarityEventKind.FINGERSTICK, 110.0, "Fingerstick"), event(EventKind.Fingerstick, 110.0))
        assertEquals(Triple(ClarityEventKind.NOTE, 30.0, "Exercise 30 min"), event(EventKind.Exercise, 30.0))
        assertNull(event(EventKind.Note, null, " "))
        assertNull(event(EventKind.Carbs, null))
    }

    @Test
    fun `apagar y encender no cambia desde cuando se sube`() {
        val first = Settings().withClarity(true, CLARITY_BACKFILL_MS + 5)
        assertEquals(5L, first.claritySinceMs)
        assertEquals(first, first.withClarity(false, 9_999_999_999).withClarity(true, 9_999_999_999))
    }

    @Test
    fun `cada fallo espera mas, hasta media hora`() =
        assertEquals(listOf(30L, 60L, 120L, 1800L, 1800L), listOf(1, 2, 3, 7, 90).map { clarityRetryMs(it) / 1000 })

    @Test
    fun `un diario danado no cuenta como borrado, ni al volver a abrir`() = runBlocking {
        val scope = CoroutineScope(Dispatchers.IO)
        val file = folder.newFile("events.json").apply { writeText("[{roto") }
        assertFalse(EventStore(file, scope).complete())
        assertFalse(EventStore(file, scope).complete())
        assertTrue(EventStore(java.io.File(folder.root, "nuevo.json"), scope).complete())
    }

    @Test
    fun `solo se abren paginas de Dexcom`() {
        for (good in listOf("https://global.dexcom.com/identity", "https://dexcom.eu/x")) assertTrue(isDexcomPage(Uri.parse(good)))
        for (bad in listOf("http://global.dexcom.com/", "https://dexcom.com.evil.example/", "https://notdexcom.com/", "https://a@dexcom.com/", "https://dexcom.com:99/", "javascript:alert(1)")) {
            assertFalse(bad, isDexcomPage(Uri.parse(bad)))
        }
    }

    @Test
    fun `solo vale un certificado firmado por quien dice y con su clave`() {
        val connection = ClarityConnection()
        val validity = connection.check(phone)
        assertNotNull(validity)
        assertTrue(validity!!.from < validity.until)
        assertNull("otro emisor", connection.check(identity(PHONE, OTHER, PHONE_KEY)))
        assertNull("otra clave", connection.check(identity(PHONE, CA, SERVER_KEY)))
        assertNull("es de servidor", connection.check(identity(SERVER, CA, SERVER_KEY)))
        assertNull("no es un certificado", connection.check(ClarityClientCertificate(byteArrayOf(1), byteArrayOf(2), byteArrayOf(3))))
    }

    /** En memoria y no por la red: el TLS de Android no puede hacer de servidor con sockets en la JVM. */
    @Test
    fun `presenta su certificado aunque el servidor no nombre a quien lo firmo`() {
        val trust = object : X509ExtendedTrustManager() {
            override fun checkClientTrusted(chain: Array<X509Certificate>, type: String) = Unit
            override fun checkServerTrusted(chain: Array<X509Certificate>, type: String) = Unit
            override fun checkClientTrusted(chain: Array<X509Certificate>, type: String, socket: Socket?) = Unit
            override fun checkServerTrusted(chain: Array<X509Certificate>, type: String, socket: Socket?) = Unit
            override fun checkClientTrusted(chain: Array<X509Certificate>, type: String, engine: SSLEngine?) = Unit
            override fun checkServerTrusted(chain: Array<X509Certificate>, type: String, engine: SSLEngine?) = Unit
            override fun getAcceptedIssuers() = emptyArray<X509Certificate>()
        }
        val store = KeyStore.getInstance("PKCS12").apply {
            load(null)
            val key = KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(bytes(SERVER_KEY)))
            setKeyEntry("server", key, CharArray(0), arrayOf(CertificateFactory.getInstance("X.509").generateCertificate(bytes(SERVER).inputStream())))
        }
        val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(store, CharArray(0)) }
        val server = SSLContext.getInstance("TLS").apply { init(keys.keyManagers, arrayOf(trust), null) }.createSSLEngine()
        server.useClientMode = false
        server.needClientAuth = true
        val client = clientTls(phone, arrayOf(trust)).createSSLEngine("localhost", 443).apply { useClientMode = true }
        handshake(client, server)
        assertEquals("CN=phone", (server.session.peerCertificates.first() as X509Certificate).subjectX500Principal.name)
    }
}

private fun handshake(client: SSLEngine, server: SSLEngine) {
    val toServer = ByteBuffer.allocate(64 * 1024)
    val toClient = ByteBuffer.allocate(64 * 1024)
    val plain = ByteBuffer.allocate(64 * 1024)
    client.beginHandshake()
    server.beginHandshake()
    repeat(50) {
        for ((engine, input, output) in listOf(Triple(client, toClient, toServer), Triple(server, toServer, toClient))) {
            while (true) engine.delegatedTask?.run() ?: break
            if (engine.handshakeStatus == HandshakeStatus.NEED_WRAP) engine.wrap(ByteBuffer.allocate(0), output)
            input.flip()
            if (input.hasRemaining() && engine.handshakeStatus != HandshakeStatus.NEED_WRAP) engine.unwrap(input, plain.apply { clear() })
            input.compact()
        }
        if (listOf(client, server).all { it.handshakeStatus == HandshakeStatus.NOT_HANDSHAKING } && toServer.position() == 0) return
    }
    error("handshake did not finish: ${client.handshakeStatus} ${server.handshakeStatus}")
}

private fun bytes(text: String): ByteArray = Base64.getDecoder().decode(text)
private fun identity(certificate: String, issuer: String, key: String) = ClarityClientCertificate(bytes(certificate), bytes(issuer), bytes(key))

// Certificados inventados para estas pruebas; no abren nada
private const val CA = "MIIBUDCB9qADAgECAhQ95GWx0cHybpNpEbTQiOTkqnqoVTAKBggqhkjOPQQDAjANMQswCQYDVQQDDAJjYTAgFw0yNzAxMDEwMjM1MjhaGA8yMTI2MTIwODAyMzUyOFowDTELMAkGA1UEAwwCY2EwWTATBgcqhkjOPQIBBggqhkjOPQMBBwNCAATnkRkhABN2l4SVH6AebWVagr99U8sb2VHdWAK2S2hvqDZYVhtVwOe2Odzf90Osh9hlITUb2r+lwu6pTTPlIdz9ozIwMDAdBgNVHQ4EFgQUkUtS9Zyhnf4qeOcn3XMMExAxI7MwDwYDVR0TAQH/BAUwAwEB/zAKBggqhkjOPQQDAgNJADBGAiEAmwEFLsmJ7NllSfHeDNV49rh6jPEQcaH2ik50WRxjCxECIQDQw7Viwokczade9fehOr0nZYambaXZsgiaKwObYqfPpQ=="
private const val OTHER = "MIIBVjCB/KADAgECAhQCMg8NpHi2S2nKOAL9dbL+jndGhDAKBggqhkjOPQQDAjAQMQ4wDAYDVQQDDAVvdGhlcjAgFw0yNzAxMDEwMjM1MjhaGA8yMTI2MTIwODAyMzUyOFowEDEOMAwGA1UEAwwFb3RoZXIwWTATBgcqhkjOPQIBBggqhkjOPQMBBwNCAAQPDw/8Yju0Uo7p47zdLPfrQEWGaAsRFqJeEOHHwzrIgByt9Pvh5I+jkujgEIPmHjJcvhqez2qP1mfw6VyM4tEyozIwMDAdBgNVHQ4EFgQUzlmUhX5Z4bM7oK/hVai5EJJtYZIwDwYDVR0TAQH/BAUwAwEB/zAKBggqhkjOPQQDAgNJADBGAiEA8/lr+cWvUZL8bVZV6VYyjCLKwt5+mqMBBWx9Q4ZraBUCIQDx8i11/T/4GwkplCPkPNOYwdc+5Jwj9lRimuWmAdy0Jw=="
private const val PHONE = "MIIBTTCB9KADAgECAhRlYxixnvXqINke5kOLviI6i3nVFjAKBggqhkjOPQQDAjANMQswCQYDVQQDDAJjYTAgFw0yNzAxMDEwMjM1MjhaGA8yMTI2MTIwODAyMzUyOFowEDEOMAwGA1UEAwwFcGhvbmUwWTATBgcqhkjOPQIBBggqhkjOPQMBBwNCAAQBc1aOCcv4QOv/pkIv17TKO8QkbQ/0dJ1v64zVovfPhmh4fLAS81XThnvN/M/uGIZ94/ZJrrhgsgmYIRPYiuchoy0wKzATBgNVHSUEDDAKBggrBgEFBQcDAjAUBgNVHREEDTALgglsb2NhbGhvc3QwCgYIKoZIzj0EAwIDSAAwRQIgEIsfI1S40HefNtUQf4jYZLKaw8ayce80Pg7GFmZIXx4CIQDr47IenHLYz79/Fp95++rdptgJ3v9mQqqMy2ARXvD9AQ=="
private const val PHONE_KEY = "MIGHAgEAMBMGByqGSM49AgEGCCqGSM49AwEHBG0wawIBAQQgCiwBLDNPIEz6XOg+6QJg1pi6r13TA66q+2oygUSuC8WhRANCAAQBc1aOCcv4QOv/pkIv17TKO8QkbQ/0dJ1v64zVovfPhmh4fLAS81XThnvN/M/uGIZ94/ZJrrhgsgmYIRPYiuch"
private const val SERVER = "MIIBTzCB9aADAgECAhQar15b0ULlL+e4mTVfFXXjb0XNNzAKBggqhkjOPQQDAjANMQswCQYDVQQDDAJjYTAgFw0yNzAxMDEwMjM1MjhaGA8yMTI2MTIwODAyMzUyOFowETEPMA0GA1UEAwwGc2VydmVyMFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEffRZChntDmhvFN4aVeCz27jInufHujOGEsEs48zKAq7Xig3udVtKjSipghDNHx+HKjZGYsKYx0XIGtlk+B/usKMtMCswEwYDVR0lBAwwCgYIKwYBBQUHAwEwFAYDVR0RBA0wC4IJbG9jYWxob3N0MAoGCCqGSM49BAMCA0kAMEYCIQCdlGxkK36GFNAjXZQs7xb49yUeUF+hDqGaH86Zx2dnGQIhAIYuiDLaSCAAJ+9SJDEBIvB3hImRzsNLqStslPz/vUwL"
private const val SERVER_KEY = "MIGHAgEAMBMGByqGSM49AgEGCCqGSM49AwEHBG0wawIBAQQgQOiEr+fH6hgZjLK5UFKSmxh6aL72npQ3/Y1QP0IIV8+hRANCAAR99FkKGe0OaG8U3hpV4LPbuMie58e6M4YSwSzjzMoCrteKDe51W0qNKKmCEM0fH4cqNkZiwpjHRcga2WT4H+6w"
