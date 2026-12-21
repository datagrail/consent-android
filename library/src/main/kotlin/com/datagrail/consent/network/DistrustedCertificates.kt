package com.datagrail.consent.network

import android.annotation.SuppressLint
import android.net.http.X509TrustManagerExtensions
import android.os.Build
import androidx.annotation.RequiresApi
import java.net.Socket
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509ExtendedTrustManager
import javax.net.ssl.X509TrustManager

/**
 * CA keys the SDK never trusts, whatever the device trust store says (TRUST-3285).
 *
 * The private keys of eight eMudhra intermediate CAs are recoverable from their certificates,
 * so anyone can mint a certificate for any host that chains to emSign ECC Root CA - G3 or
 * AAA Certificate Services. Android does no revocation checking and many devices never get a
 * store update, so the SDK rejects these keys itself. Matching the key (SPKI) also covers each
 * intermediate's Sectigo cross-sign, which has the same key.
 */
internal object DistrustedSpki {
    /**
     * SHA-256 of the DER SubjectPublicKeyInfo, as hex. Source: impacted-intermediates.json and
     * roots.json at https://emudhra.we-have-a-problem.com/ (Mozilla bug 2083449).
     */
    val SHA256_HEX: Set<String> =
        setOf(
            "ebed6475c2c2d80fcb199f3fe8dd6e6b3ce60b77eb15d4e42c3dec0c6f5b5105", // EM DV TLS CA - G3B
            "43bffa19d6ef651451f6841e019931e96f6f2eaeff28ab4b6f1ce4576de2717b", // EM OV TLS CA - G3B
            "e0254c7fcdc265e2f0f8a428dabb75ab4ae039b4872d62f5ee57f0877d5a8a41", // EM EV TLS CA - G3B
            "49dd353dc2b919a3770645117d0e60c16115e7d1bc259eefe734b00ea434fe5f", // EM DV TLS CA - G3C
            "63ecefee431d49523bc1136c4e72d0206a477086caf606cd5cf025686c109cf8", // EM OV TLS CA - G3C
            "5c0660a2b164910d8ff589c18e14552e9e0ec237dcefe2cb736d41a4811f81a0", // EM EV TLS CA - G3C
            "ec4ffa1ad0ac88081314b7aaffef6a91f97cd57291bb5ba686c5415f5eb4f6b6", // EM OV CS CA - G3B
            "92c063d67e8f14db71d288e11266ffdaf69cbf115f7bab14f3bc2f68d25e0e30", // EM OV CS CA - G3C
            "c619e4780ed8e0abeda24ad732567de4383a7ea941338f6d1a7d1b49ac792fe9", // emSign Root TLS CA - G3
        )

    fun spkiSha256Hex(cert: X509Certificate): String =
        MessageDigest.getInstance("SHA-256").digest(cert.publicKey.encoded).joinToString("") { "%02x".format(it) }

    /** Throws if any certificate in [certs] has a distrusted key. */
    @Throws(CertificateException::class)
    fun check(certs: Iterable<X509Certificate>) {
        if (certs.any { spkiSha256Hex(it) in SHA256_HEX }) {
            throw CertificateException("Certificate chain uses a distrusted CA key")
        }
    }

    /**
     * Socket factory for SDK HTTPS connections: platform trust (including the host app's network
     * security config), then [check] on the served and the built chain. It runs during the handshake,
     * so no request byte is sent to a rejected server.
     */
    val socketFactory: SSLSocketFactory by lazy {
        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        tmf.init(null as KeyStore?)
        val platform = tmf.trustManagers.filterIsInstance<X509TrustManager>().first()
        val trustManager =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                DistrustingExtendedTrustManager(platform)
            } else {
                DistrustingTrustManager(platform)
            }
        SSLContext.getInstance("TLS").apply { init(null, arrayOf(trustManager), null) }.socketFactory
    }
}

/**
 * Runs the platform check and returns the chain the platform built and trusted. The built chain can hold
 * a CA the server did not send: the platform also uses CAs from its store and, on some versions, an
 * index of intermediates it saw on earlier connections.
 */
internal typealias ChainBuilder = (chain: Array<X509Certificate>, authType: String, host: String?) -> List<X509Certificate>

internal fun platformChainBuilder(platform: X509TrustManager): ChainBuilder {
    val extensions = X509TrustManagerExtensions(platform)
    return { chain, authType, host -> extensions.checkServerTrusted(chain, authType, host).orEmpty() }
}

/** API 23: there is no network security config, so no hostname is given (null skips only pin checks). */
@SuppressLint("CustomX509TrustManager")
internal class DistrustingTrustManager(
    private val platform: X509TrustManager,
    private val buildChain: ChainBuilder = platformChainBuilder(platform),
) : X509TrustManager {
    override fun checkServerTrusted(
        chain: Array<X509Certificate>,
        authType: String,
    ) {
        DistrustedSpki.check(chain.asList() + buildChain(chain, authType, null))
    }

    override fun checkClientTrusted(
        chain: Array<X509Certificate>,
        authType: String,
    ) = platform.checkClientTrusted(chain, authType)

    override fun getAcceptedIssuers(): Array<X509Certificate> = platform.acceptedIssuers
}

/**
 * API 24+: gives the hostname to the platform through [X509TrustManagerExtensions], so the host app's
 * per-domain network security config still applies, and also checks the chain the platform built.
 */
@SuppressLint("CustomX509TrustManager")
@RequiresApi(Build.VERSION_CODES.N)
internal class DistrustingExtendedTrustManager(
    private val platform: X509TrustManager,
    private val buildChain: ChainBuilder = platformChainBuilder(platform),
) : X509ExtendedTrustManager() {
    override fun checkServerTrusted(
        chain: Array<X509Certificate>,
        authType: String,
        socket: Socket?,
    ) = checkServer(chain, authType, (socket as? SSLSocket)?.handshakeSession?.peerHost)

    override fun checkServerTrusted(
        chain: Array<X509Certificate>,
        authType: String,
        engine: SSLEngine?,
    ) = checkServer(chain, authType, engine?.handshakeSession?.peerHost)

    override fun checkServerTrusted(
        chain: Array<X509Certificate>,
        authType: String,
    ) = checkServer(chain, authType, null)

    private fun checkServer(
        chain: Array<X509Certificate>,
        authType: String,
        host: String?,
    ) {
        val built =
            if (host != null) {
                buildChain(chain, authType, host)
            } else {
                platform.checkServerTrusted(chain, authType)
                emptyList()
            }
        DistrustedSpki.check(chain.asList() + built)
    }

    override fun checkClientTrusted(
        chain: Array<X509Certificate>,
        authType: String,
        socket: Socket?,
    ) = platform.checkClientTrusted(chain, authType)

    override fun checkClientTrusted(
        chain: Array<X509Certificate>,
        authType: String,
        engine: SSLEngine?,
    ) = platform.checkClientTrusted(chain, authType)

    override fun checkClientTrusted(
        chain: Array<X509Certificate>,
        authType: String,
    ) = platform.checkClientTrusted(chain, authType)

    override fun getAcceptedIssuers(): Array<X509Certificate> = platform.acceptedIssuers
}
