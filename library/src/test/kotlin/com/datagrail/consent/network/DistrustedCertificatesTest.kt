package com.datagrail.consent.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import javax.net.ssl.X509TrustManager

/**
 * TRUST-3285. The chains under tls/emudhra are the advisory's chains.zip
 * (https://emudhra.we-have-a-problem.com/): the 14 chains its test hosts serve plus the 2 key-rollover
 * chains. tls/api.consentjs.datagrail.io.pem is the chain our real endpoint served on 2026-12-21.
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

    private val trustManagers: List<X509TrustManager> =
        listOf(DistrustingTrustManager(trustingPlatform), DistrustingExtendedTrustManager(trustingPlatform))

    @Test
    fun `all published eMudhra chains are loaded`() {
        assertEquals(16, emudhraChains.size)
    }

    @Test
    fun `check rejects every published eMudhra chain`() {
        emudhraChains.forEach { (name, chain) ->
            try {
                DistrustedSpki.check(chain.asList())
                fail("$name was not rejected")
            } catch (_: CertificateException) {
            }
        }
    }

    @Test
    fun `the compromised intermediate itself is blocked in every chain, not only the root`() {
        emudhraChains.forEach { (name, chain) ->
            val intermediates = chain.drop(1).filter { it.subjectX500Principal.name.startsWith("CN=EM ") }
            assertTrue(name, intermediates.any { DistrustedSpki.spkiSha256Hex(it) in DistrustedSpki.SHA256_HEX })
        }
    }

    @Test
    fun `trust managers reject eMudhra chains even when the platform trusts them`() {
        trustManagers.forEach { tm ->
            emudhraChains.forEach { (name, chain) ->
                try {
                    tm.checkServerTrusted(chain, "ECDHE_ECDSA")
                    fail("${tm.javaClass.simpleName} accepted $name")
                } catch (_: CertificateException) {
                }
            }
        }
    }

    @Test
    fun `trust managers accept the real DataGrail endpoint chain`() {
        DistrustedSpki.check(normalChain.asList())
        trustManagers.forEach { it.checkServerTrusted(normalChain, "ECDHE_RSA") }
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
        listOf(DistrustingTrustManager(rejectingPlatform), DistrustingExtendedTrustManager(rejectingPlatform)).forEach {
            try {
                it.checkServerTrusted(normalChain, "ECDHE_RSA")
                fail("${it.javaClass.simpleName} ignored the platform rejection")
            } catch (e: CertificateException) {
                assertEquals("untrusted", e.message)
            }
        }
    }

    @Test
    fun `SDK socket factory builds`() {
        DistrustedSpki.socketFactory
    }
}
