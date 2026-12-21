package com.datagrail.consent.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import java.io.File
import java.net.Socket
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLSession
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager

/**
 * TRUST-3285. The chains under tls/emudhra are the advisory's chains.zip
 * (https://emudhra.we-have-a-problem.com/): the 14 chains its test hosts serve plus the 2 key-rollover
 * chains, real public certificates. tls/api.consentjs.datagrail.io.pem is the chain our real endpoint
 * served on 2026-12-21.
 */
class DistrustedCertificatesTest {
    private fun resource(path: String) = File(javaClass.classLoader!!.getResource(path)!!.file)

    private fun loadChain(file: File): Array<X509Certificate> =
        file.inputStream().use { input ->
            CertificateFactory.getInstance("X.509").generateCertificates(input).map { it as X509Certificate }
        }.toTypedArray()

    private val emudhraChains: Map<String, Array<X509Certificate>> =
        resource("tls/emudhra").listFiles()!!.filter { it.name.endsWith(".pem") }.associate { it.name to loadChain(it) }

    private val normalChain = loadChain(resource("tls/api.consentjs.datagrail.io.pem"))

    private val g3bChain get() = emudhraChains.getValue("dv-g3b-emudhra.we-have-a-problem.com.pem")

    /** Stands in for a device trust store that still trusts every chain (an unpatched device). */
    private val trustingPlatform =
        object : X509TrustManager {
            override fun checkServerTrusted(
                chain: Array<X509Certificate>,
                authType: String,
            ) {}

            override fun checkClientTrusted(
                chain: Array<X509Certificate>,
                authType: String,
            ) {}

            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }

    /** Stands in for X509TrustManagerExtensions: runs [platform], records the host, returns [built] or the served chain. */
    private fun builder(
        platform: X509TrustManager,
        built: List<X509Certificate>? = null,
        seenHosts: MutableList<String?> = mutableListOf(),
    ): ChainBuilder =
        { chain, authType, host ->
            seenHosts += host
            platform.checkServerTrusted(chain, authType)
            built ?: chain.toList()
        }

    private fun trustManagers(
        platform: X509TrustManager,
        built: List<X509Certificate>? = null,
    ): List<X509TrustManager> =
        listOf(
            DistrustingTrustManager(platform, builder(platform, built)),
            DistrustingExtendedTrustManager(platform, builder(platform, built)),
        )

    private fun socketFor(peer: String): SSLSocket {
        val session = mock<SSLSession> { on { peerHost } doReturn peer }
        return mock { on { handshakeSession } doReturn session }
    }

    private fun engineFor(peer: String): SSLEngine {
        val session = mock<SSLSession> { on { peerHost } doReturn peer }
        return mock { on { handshakeSession } doReturn session }
    }

    private fun assertRejected(
        message: String,
        call: () -> Unit,
    ) {
        try {
            call()
            fail(message)
        } catch (_: CertificateException) {
        }
    }

    @Test
    fun `all published eMudhra chains are loaded`() {
        assertEquals(16, emudhraChains.size)
    }

    @Test
    fun `check rejects every published eMudhra chain`() {
        emudhraChains.forEach { (name, chain) ->
            assertRejected("$name was not rejected") { DistrustedSpki.check(chain.asList()) }
        }
    }

    /** Checks the hashes against the real intermediate certificates, so a wrong hash fails here. */
    @Test
    fun `the compromised intermediate itself is blocked in every chain, not only the root`() {
        emudhraChains.forEach { (name, chain) ->
            val intermediates = chain.drop(1).filter { it.subjectX500Principal.name.startsWith("CN=EM ") }
            assertTrue(name, intermediates.any { DistrustedSpki.spkiSha256Hex(it) in DistrustedSpki.SHA256_HEX })
        }
    }

    @Test
    fun `trust managers reject eMudhra chains even when the platform trusts them`() {
        trustManagers(trustingPlatform).forEach { tm ->
            emudhraChains.forEach { (name, chain) ->
                assertRejected("${tm.javaClass.simpleName} accepted $name") { tm.checkServerTrusted(chain, "ECDHE_ECDSA") }
            }
        }
    }

    @Test
    fun `trust managers accept the real DataGrail endpoint chain`() {
        DistrustedSpki.check(normalChain.asList())
        trustManagers(trustingPlatform).forEach { it.checkServerTrusted(normalChain, "ECDHE_RSA") }
    }

    @Test
    fun `a blocked CA only in the platform-built chain is rejected`() {
        // The server sends a clean chain, but the platform completed the path with a cached G3B intermediate.
        val built = listOf(normalChain[0], g3bChain[1])
        val api23 = DistrustingTrustManager(trustingPlatform, builder(trustingPlatform, built))
        assertRejected("API 23 manager ignored the built chain") { api23.checkServerTrusted(normalChain, "ECDHE_RSA") }
        val api24 = DistrustingExtendedTrustManager(trustingPlatform, builder(trustingPlatform, built))
        val socket = socketFor("api.consentjs.datagrail.io")
        assertRejected("API 24 manager ignored the built chain") { api24.checkServerTrusted(normalChain, "ECDHE_RSA", socket) }
    }

    @Test
    fun `trust managers keep the platform rejection`() {
        val rejectingPlatform =
            object : X509TrustManager by trustingPlatform {
                override fun checkServerTrusted(
                    chain: Array<X509Certificate>,
                    authType: String,
                ): Unit = throw CertificateException("untrusted")
            }
        trustManagers(rejectingPlatform).forEach {
            try {
                it.checkServerTrusted(normalChain, "ECDHE_RSA")
                fail("${it.javaClass.simpleName} ignored the platform rejection")
            } catch (e: CertificateException) {
                assertEquals("untrusted", e.message)
            }
        }
    }

    @Test
    fun `API 24 socket and engine overloads pass the peer host to the platform and reject eMudhra chains`() {
        val seenHosts = mutableListOf<String?>()
        val tm = DistrustingExtendedTrustManager(trustingPlatform, builder(trustingPlatform, seenHosts = seenHosts))
        tm.checkServerTrusted(normalChain, "ECDHE_RSA", socketFor("api.consentjs.datagrail.io"))
        tm.checkServerTrusted(normalChain, "ECDHE_RSA", engineFor("consent.datagrail.io"))
        assertEquals(listOf("api.consentjs.datagrail.io", "consent.datagrail.io"), seenHosts)

        val attackHost = "dv-g3b-emudhra.we-have-a-problem.com"
        assertRejected("socket path accepted G3B") { tm.checkServerTrusted(g3bChain, "ECDHE_ECDSA", socketFor(attackHost)) }
        assertRejected("engine path accepted G3B") { tm.checkServerTrusted(g3bChain, "ECDHE_ECDSA", engineFor(attackHost)) }
    }

    @Test
    fun `API 24 manager without a peer host uses the platform check and still rejects`() {
        val seenHosts = mutableListOf<String?>()
        val tm = DistrustingExtendedTrustManager(trustingPlatform, builder(trustingPlatform, seenHosts = seenHosts))
        tm.checkServerTrusted(normalChain, "ECDHE_RSA", null as Socket?)
        assertTrue(seenHosts.isEmpty())
        assertRejected("G3B accepted without a host") { tm.checkServerTrusted(g3bChain, "ECDHE_ECDSA", null as Socket?) }
    }

    @Test
    fun `SDK socket factory builds`() {
        DistrustedSpki.socketFactory
    }
}
