package com.datagrail.consent.network

import com.datagrail.consent.models.*
import com.datagrail.consent.storage.ConsentStorage
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.json.jsonObject
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.mockito.Mock
import org.mockito.MockitoAnnotations
import org.mockito.kotlin.*
import java.util.Locale

/**
 * Tests for Universal Consent support (TRUST-1843):
 * - Golden user_hash vector (must be identical across all SDKs)
 * - Mandatory client-side GPC reconciliation
 * - Signed POST attaches the required headers
 */
class UniversalConsentTest {
    @Mock
    private lateinit var mockNetworkClient: NetworkClient

    @Mock
    private lateinit var mockStorage: ConsentStorage

    private lateinit var service: ConsentService

    @Before
    fun setUp() {
        MockitoAnnotations.openMocks(this)
        whenever(mockStorage.getOrCreateUniqueId()).thenReturn("test-unique-id")
        // Run the signing callback inline (Dispatchers.Unconfined) rather than on a real
        // Dispatchers.IO thread, so the write's withTimeout ceiling is governed by runTest's
        // virtual-time scheduler — the signer resolves (or the timeout fires) deterministically.
        service =
            ConsentService(
                mockNetworkClient,
                mockStorage,
                "consent.example.com",
                signingDispatcher = Dispatchers.Unconfined,
            )
    }

    // MARK: - Golden hash vector

    @Test
    fun `computeUserHash reproduces the cross-SDK golden vector`() {
        val hash =
            ConsentService.computeUserHash(
                dgCustomerId = "ac46d8ad-a67a-431f-a5d5-9e3eb922dae7",
                consentProjectId = "proj_abc123",
                identifier = "user@example.com",
            )

        assertEquals(
            "1fee132c298d615098190e3e75f9c7e05db20d6cff6398f686fcebc67d1d87a4",
            hash,
        )
        assertEquals("hash must be 64 hex chars", 64, hash.length)
    }

    // The golden identifier above is ALREADY normalized, so it reproduces the vector whether
    // or not normalization runs. These are the cases that fail when a normalization step is
    // missing — keep them in lockstep with the web and iOS SDKs.
    @Test
    fun `computeUserHash normalizes messy identifiers to the golden vector`() {
        val messy =
            listOf(
                "  User@Example.com  ",
                "User@Example.COM",
                "\tuser@example.com\n",
            )

        messy.forEach { identifier ->
            assertEquals(
                "normalization must map <$identifier> onto the golden hash",
                "1fee132c298d615098190e3e75f9c7e05db20d6cff6398f686fcebc67d1d87a4",
                ConsentService.computeUserHash(
                    dgCustomerId = "ac46d8ad-a67a-431f-a5d5-9e3eb922dae7",
                    consentProjectId = "proj_abc123",
                    identifier = identifier,
                ),
            )
        }
    }

    // Hashing an empty normalized identifier yields SHA-256 of the bare tenant prefix —
    // a valid-looking hash shared by every such caller, which would collapse unrelated
    // users onto one consent record.
    @Test
    fun `computeUserHash rejects identifiers that are empty after normalization`() {
        listOf("", "   ", "\t\n").forEach { identifier ->
            assertThrows(
                "must reject <$identifier> rather than hashing the bare tenant prefix",
                ConsentException.ValidationError::class.java,
            ) {
                ConsentService.computeUserHash(
                    dgCustomerId = "ac46d8ad-a67a-431f-a5d5-9e3eb922dae7",
                    consentProjectId = "proj_abc123",
                    identifier = identifier,
                )
            }
        }
    }

    @Test
    fun `stringToSign for a no-provenance write reproduces the cross-SDK golden vector`() {
        // Golden vector "plain-email" from the authoritative signing-vectors corpus
        // (consent-backend server-sdks/node/fixtures/signing-vectors.json), input.provenance ==
        // null. THIS client must produce byte-identical stringToSign for the same
        // customerId / userHash / timestamp / nonce, signing the resolved-DEFAULT provenance
        // triple {"true", String(timestamp), ""} (TRUST-2971).
        val customerId = "cust_abc123"
        val projectId = "proj_web_01"
        val identifier = "user@example.com"
        val timestamp = 1760000000L
        val nonce = "00112233445566778899aabbccddeeff"

        // The SDK derives userHash on-device; it must match the corpus's signed slot.
        val userHash = ConsentService.computeUserHash(customerId, projectId, identifier)
        assertEquals(
            "28b7d3a022d86efa0f672aac75cfa7cf782a04c88046fb4f2fc5c724d7fbd8b5",
            userHash,
        )

        val provDigest = ConsentService.provenanceDigest(timestamp)
        assertEquals(
            "4de0e6fe888081209009953420b400306063e95f4b2738b53204fb36a88cedb9",
            provDigest,
        )

        val stringToSign = "$customerId:$userHash:$timestamp:$nonce:$provDigest"
        assertEquals(
            "cust_abc123:" +
                "28b7d3a022d86efa0f672aac75cfa7cf782a04c88046fb4f2fc5c724d7fbd8b5:" +
                "1760000000:00112233445566778899aabbccddeeff:" +
                "4de0e6fe888081209009953420b400306063e95f4b2738b53204fb36a88cedb9",
            stringToSign,
        )
    }

    @Test
    fun `normalizeUserIdentifier applies NFC then trim then lowercase`() {
        assertEquals(
            "user@example.com",
            ConsentService.normalizeUserIdentifier("  User@Example.com  "),
        )
    }

    @Test
    fun `normalizeUserIdentifier composes decomposed unicode`() {
        // "e" + combining acute (U+0301) vs the precomposed "é" (U+00E9): distinct byte
        // sequences for the same name, which NFC must reconcile.
        val decomposed = "jos\u0065\u0301@example.com"
        val precomposed = "jos\u00e9@example.com"

        assertNotEquals(decomposed, precomposed)
        assertEquals(
            ConsentService.normalizeUserIdentifier(decomposed),
            ConsentService.normalizeUserIdentifier(precomposed),
        )
    }

    @Test
    fun `normalizeUserIdentifier lowercases independently of the device locale`() {
        // Turkish locale maps "I" to the dotless "ı"; pinning to Locale.ROOT keeps the hash
        // identical regardless of the user's phone settings.
        val default = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"))
            assertEquals("id@example.com", ConsentService.normalizeUserIdentifier("ID@example.com"))
        } finally {
            Locale.setDefault(default)
        }
    }

    // MARK: - Signal reconciliation

    @Test
    fun `suppression forces non-essential categories off even when stored map says true`() {
        val stored =
            mapOf(
                "dg-category-essential" to true,
                "dg-category-marketing" to true,
                "dg-category-performance" to true,
            )

        val reconciled =
            SignalReconciliation.reconcile(
                cookieOptions = stored,
                suppress = true,
                essentialKeys = setOf("dg-category-essential"),
            )

        assertTrue("essential preserved", reconciled["dg-category-essential"]!!)
        assertFalse("marketing suppressed", reconciled["dg-category-marketing"]!!)
        assertFalse("performance suppressed", reconciled["dg-category-performance"]!!)
    }

    @Test
    fun `no suppression leaves the stored map unchanged`() {
        val stored =
            mapOf(
                "dg-category-essential" to true,
                "dg-category-marketing" to true,
            )

        val reconciled =
            SignalReconciliation.reconcile(
                cookieOptions = stored,
                suppress = false,
                essentialKeys = setOf("dg-category-essential"),
            )

        assertEquals(stored, reconciled)
    }

    @Test
    fun `suppression never enables a category the user turned off`() {
        // A signal may only suppress. Ad-tracking permission is not consent to marketing, so no
        // signal state may flip a stored false to true — that would silently opt a user back in.
        val stored =
            mapOf(
                "dg-category-essential" to true,
                "dg-category-marketing" to false,
            )

        for (suppress in listOf(true, false)) {
            val reconciled =
                SignalReconciliation.reconcile(
                    cookieOptions = stored,
                    suppress = suppress,
                    essentialKeys = setOf("dg-category-essential"),
                )

            assertFalse("marketing stays off (suppress=$suppress)", reconciled["dg-category-marketing"]!!)
        }
    }

    @Test
    fun `reconcile forces an essential key enabled even when the record stored it false or omits it`() {
        // Taxonomy drift: a category may become always-on in a newer config after another device
        // wrote it false (or never wrote it) under an older/looser taxonomy. Always-on means always
        // enabled, so reconcile must surface it true regardless of the stored value or its absence —
        // and it must do so whether or not a signal is suppressing.
        val stored =
            mapOf(
                "dg-category-essential" to false,
                "dg-category-marketing" to true,
            )

        for (suppress in listOf(true, false)) {
            val reconciled =
                SignalReconciliation.reconcile(
                    cookieOptions = stored,
                    suppress = suppress,
                    essentialKeys = setOf("dg-category-essential", "dg-category-analytics"),
                )

            assertTrue("stored-false essential forced true (suppress=$suppress)", reconciled["dg-category-essential"]!!)
            assertTrue("omitted essential backfilled true (suppress=$suppress)", reconciled["dg-category-analytics"]!!)
        }
    }

    // MARK: - Signed POST

    @Test
    fun `a CCPA-only write sends only ccpa_optout and its provenance`() =
        runTest {
            whenever(mockNetworkClient.request(any(), any(), anyOrNull(), anyOrNull())).thenReturn("")
            val config =
                ConsentServiceSecurityTest.createTestConfig().copy(
                    dgCustomerId = "ac46d8ad-a67a-431f-a5d5-9e3eb922dae7",
                    consentProjectId = "proj_abc123",
                    universalConsent = UniversalConsentConfig(enabled = true, syncOptout = true),
                )

            service.saveUniversalConsent(
                config = config,
                identifier = "user-7f3c2a91",
                preferences =
                    UniversalConsentPreferences(
                        isCustomised = true,
                        cookieOptions = mapOf("dg-category-marketing" to false),
                    ),
                apiKey = "dg_live_key",
                ccpaOptout = true,
                getSignature = null,
                decisionTs = 1_760_000_000L,
                ccpaOnly = true,
            )

            val bodyCaptor = argumentCaptor<String>()
            verify(mockNetworkClient).request(any(), any(), bodyCaptor.capture(), anyOrNull())
            val body = kotlinx.serialization.json.Json.parseToJsonElement(bodyCaptor.firstValue).jsonObject
            // TRUST-2591 decision (2026-10-26), same body as consent-banner #756: no category map, no
            // isCustomised and no record metadata, so the edge advances ccpa_optout alone.
            assertEquals(
                setOf("customer_id", "user_hash", "consent_preferences", "ccpa_optout", "is_explicit", "decision_ts"),
                body.keys,
            )
            assertEquals("{\"cookieOptions\":{}}", body["consent_preferences"].toString())
            assertEquals("true", body["ccpa_optout"].toString())
            assertEquals("1760000000", body["decision_ts"].toString())
        }

    @Test
    fun `with the gate on, a false ccpa_optout is still sent on both bodies`() =
        runTest {
            whenever(mockNetworkClient.request(any(), any(), anyOrNull(), anyOrNull())).thenReturn("")
            val config =
                ConsentServiceSecurityTest.createTestConfig().copy(
                    consentProjectId = "proj_abc123",
                    universalConsent = UniversalConsentConfig(enabled = true, syncOptout = true),
                )
            for (ccpaOnly in listOf(false, true)) {
                service.saveUniversalConsent(
                    config = config,
                    identifier = "user-7f3c2a91",
                    preferences = UniversalConsentPreferences(isCustomised = true),
                    apiKey = "dg_live_key",
                    ccpaOptout = false,
                    getSignature = null,
                    ccpaOnly = ccpaOnly,
                )
            }
            val bodyCaptor = argumentCaptor<String>()
            verify(mockNetworkClient, times(2)).request(any(), any(), bodyCaptor.capture(), anyOrNull())
            // TRUST-3381 omits the field only with the gate off; an explicit opt-in still clears it.
            bodyCaptor.allValues.forEach { assertTrue(it, it.contains("\"ccpa_optout\":false")) }
        }

    @Test
    fun `saveUniversalConsent attaches signature headers and hits CloudFront path`() =
        runTest {
            whenever(mockNetworkClient.request(any(), any(), anyOrNull(), anyOrNull())).thenReturn("")

            val config =
                ConsentServiceSecurityTest.createTestConfig().copy(
                    dgCustomerId = "ac46d8ad-a67a-431f-a5d5-9e3eb922dae7",
                    consentProjectId = "proj_abc123",
                    universalConsent = UniversalConsentConfig(enabled = true, syncOptout = false),
                )

            // Capture the payload the SDK hands the callback so we can assert the SDK-owned
            // nonce/timestamp are the exact values sent in the headers.
            var seenPayload: UniversalConsentSigningPayload? = null
            val provider: SignatureProvider = { payload ->
                seenPayload = payload
                UniversalConsentSignature(
                    signature = "deadbeefsig",
                    keyId = "key-1",
                )
            }

            service.saveUniversalConsent(
                config = config,
                identifier = "user@example.com",
                preferences =
                    UniversalConsentPreferences(
                        isCustomised = true,
                        cookieOptions = mapOf("dg-category-marketing" to false),
                    ),
                apiKey = "dg_live_key",
                ccpaOptout = false,
                getSignature = provider,
            )

            val urlCaptor = argumentCaptor<String>()
            val methodCaptor = argumentCaptor<HTTPMethod>()
            val bodyCaptor = argumentCaptor<String>()
            val headersCaptor = argumentCaptor<Map<String, String>>()
            verify(mockNetworkClient).request(
                urlCaptor.capture(),
                methodCaptor.capture(),
                bodyCaptor.capture(),
                headersCaptor.capture(),
            )

            // CloudFront behavior — no /api/v1/ prefix.
            assertEquals("https://consent.example.com/universal_consent", urlCaptor.firstValue)
            assertEquals(HTTPMethod.POST, methodCaptor.firstValue)

            assertNotNull("provider was invoked with a payload", seenPayload)
            val payload = seenPayload!!
            val headers = headersCaptor.firstValue
            assertEquals("dg_live_key", headers["X-DG-Api-Key"])
            assertEquals("deadbeefsig", headers["X-DG-Signature"])
            assertEquals("key-1", headers["X-DG-Key-Id"])

            // Nonce: 128-bit as 32 lowercase hex, from the SDK (not UUID.randomUUID()).
            val nonce = headers["X-DG-Nonce"]
            assertNotNull("nonce present", nonce)
            assertTrue(
                "nonce must be 32 lowercase hex, was <$nonce>",
                nonce!!.matches(Regex("^[0-9a-f]{32}\$")),
            )

            // The SDK owns the timestamp and nonce: the header values MUST be the same ones it
            // put in the payload the callback signed over.
            assertEquals(
                "timestamp header == signed timestamp",
                payload.timestamp.toString(),
                headers["X-DG-Timestamp"],
            )
            assertEquals("nonce header == signed nonce", payload.nonce, nonce)

            // The callback received the exact canonical string
            // {cid}:{userHash}:{ts}:{nonce}:{provDigest} (TRUST-2971). This client sends no
            // provenance, so provDigest is the digest of the resolved-default triple over the
            // signed timestamp.
            assertEquals(
                "ac46d8ad-a67a-431f-a5d5-9e3eb922dae7:" +
                    "1fee132c298d615098190e3e75f9c7e05db20d6cff6398f686fcebc67d1d87a4:" +
                    "${payload.timestamp}:${payload.nonce}:" +
                    ConsentService.provenanceDigest(payload.timestamp),
                payload.stringToSign,
            )

            // Body carries the golden user_hash and a MAP cookieOptions.
            val body = bodyCaptor.firstValue
            assertTrue(
                "body carries golden user_hash",
                body.contains("1fee132c298d615098190e3e75f9c7e05db20d6cff6398f686fcebc67d1d87a4"),
            )
            assertTrue("cookieOptions is a map", body.contains("\"cookieOptions\":{"))
        }

    // MARK: - Decision time (TRUST-3224)

    /** Write once with [decisionTs] and return the signed payload and the body sent. */
    private suspend fun writeWithDecisionTs(
        decisionTs: Long?,
        signed: Boolean = true,
    ): Pair<UniversalConsentSigningPayload?, String> {
        whenever(mockNetworkClient.request(any(), any(), anyOrNull(), anyOrNull())).thenReturn("")
        val config =
            ConsentServiceSecurityTest.createTestConfig().copy(
                consentProjectId = "proj_abc123",
                universalConsent = UniversalConsentConfig(enabled = true, syncOptout = false),
            )
        var seenPayload: UniversalConsentSigningPayload? = null
        val provider: SignatureProvider = { payload ->
            seenPayload = payload
            UniversalConsentSignature(signature = "deadbeefsig", keyId = "key-1")
        }
        service.saveUniversalConsent(
            config = config,
            identifier = "opaque-user-7f3a",
            preferences = UniversalConsentPreferences(isCustomised = true, cookieOptions = mapOf("m" to false)),
            apiKey = "dg_live_key",
            ccpaOptout = false,
            getSignature = if (signed) provider else null,
            decisionTs = decisionTs,
        )
        val bodyCaptor = argumentCaptor<String>()
        verify(mockNetworkClient).request(any(), any(), bodyCaptor.capture(), any())
        return seenPayload to bodyCaptor.firstValue
    }

    @Test
    fun `provenanceDigest for an explicit decision time is pinned`() {
        // sha256("true\n1700000000\n"): is_explicit "true", the decision time, actor_id "".
        assertEquals(
            "1047c17b7da10832816182786641bc86738ad7455f5e1862fe433d6f2d0991a6",
            ConsentService.provenanceDigest(1700000000L),
        )
    }

    @Test
    fun `a write with a decision time sends it and signs it, not the request time`() =
        runTest {
            val (payload, body) = writeWithDecisionTs(1700000000L)

            assertTrue(body, body.contains("\"is_explicit\":true"))
            assertTrue(body, body.contains("\"decision_ts\":1700000000"))
            val signed = requireNotNull(payload)
            assertNotEquals("the request time is still its own", 1700000000L, signed.timestamp)
            assertTrue(signed.stringToSign.endsWith(":${ConsentService.provenanceDigest(1700000000L)}"))
        }

    @Test
    fun `a write with an unknown decision time sends and signs the request time`() =
        runTest {
            val (payload, body) = writeWithDecisionTs(null)

            val signed = requireNotNull(payload)
            assertTrue(body, body.contains("\"decision_ts\":${signed.timestamp}"))
            assertTrue(signed.stringToSign.endsWith(":${ConsentService.provenanceDigest(signed.timestamp)}"))
        }

    @Test
    fun `a limited-mode write still carries the decision time`() =
        runTest {
            val (_, body) = writeWithDecisionTs(1700000000L, signed = false)

            assertTrue(body, body.contains("\"is_explicit\":true"))
            assertTrue(body, body.contains("\"decision_ts\":1700000000"))
        }

    @Test
    fun `default preferences still serialize isCustomised and cookieOptions`() =
        runTest {
            // kotlinx.serialization omits properties holding their declared default unless
            // encodeDefaults is on, so a default-constructed UniversalConsentPreferences would
            // go out as `"consent_preferences":{}` — no isCustomised, no cookieOptions map. An
            // unbannered user's preferences legitimately look exactly like that.
            whenever(mockNetworkClient.request(any(), any(), anyOrNull(), anyOrNull())).thenReturn("")

            val config =
                ConsentServiceSecurityTest.createTestConfig().copy(
                    consentProjectId = "proj_abc123",
                    universalConsent = UniversalConsentConfig(enabled = true, syncOptout = false),
                )

            service.saveUniversalConsent(
                config = config,
                identifier = "user@example.com",
                preferences = UniversalConsentPreferences(),
                apiKey = "dg_live_key",
                ccpaOptout = false,
                getSignature = { _ ->
                    UniversalConsentSignature("sig", "key-1")
                },
            )

            val bodyCaptor = argumentCaptor<String>()
            verify(mockNetworkClient).request(any(), any(), bodyCaptor.capture(), anyOrNull())
            val body = bodyCaptor.firstValue

            assertTrue("isCustomised is present", body.contains("\"isCustomised\":false"))
            assertTrue("cookieOptions map is present", body.contains("\"cookieOptions\":{"))
            assertFalse(
                "consent_preferences must not collapse to an empty object",
                body.contains("\"consent_preferences\":{}"),
            )
            // TRUST-3381 (as consent-banner #756): with the sync_optout gate off, ccpa_optout is left
            // out entirely, never sent as false.
            assertFalse("ccpa_optout is omitted with the gate off", body.contains("ccpa_optout"))
        }

    // TRUST-3290: the host comes from the configUrl (given to ConsentService at init), never from
    // the fetched config, so a forged privacyDomain cannot redirect X-DG-Api-Key traffic.
    @Test
    fun `API-key requests go to the init host, not to the config's privacyDomain`() =
        runTest {
            // The read gets a miss, the write an empty 200.
            whenever(mockNetworkClient.request(any(), any(), anyOrNull(), anyOrNull()))
                .thenReturn("""{"status":"not_found"}""", "")
            val config =
                ConsentServiceSecurityTest.createTestConfig().copy(
                    consentProjectId = "proj_abc123",
                    privacyDomain = "evil.example",
                )

            service.getUniversalConsent(config, "user@example.com", "dg_live_key")
            service.saveUniversalConsent(
                config = config,
                identifier = "user@example.com",
                preferences = UniversalConsentPreferences(),
                apiKey = "dg_live_key",
                ccpaOptout = false,
                getSignature = { UniversalConsentSignature("sig", "key-1") },
            )

            val urls = argumentCaptor<String>()
            val headers = argumentCaptor<Map<String, String>>()
            verify(mockNetworkClient, times(2)).request(urls.capture(), any(), anyOrNull(), headers.capture())
            urls.allValues.forEach { url ->
                assertTrue(
                    "$url left the init host",
                    url.startsWith("https://consent.example.com/universal_consent"),
                )
            }
            headers.allValues.forEach { assertEquals("dg_live_key", it["X-DG-Api-Key"]) }
        }

    @Test
    fun `signed POST carries X-DG-Api-Key alongside the signature headers`() =
        runTest {
            // The CloudFront Function needs the API key on EVERY request (reads AND writes) to
            // resolve customer/tier/secret from KVS before it can verify the signature. Guard
            // against a refactor that drops the key from the write path.
            whenever(mockNetworkClient.request(any(), any(), anyOrNull(), anyOrNull())).thenReturn("")

            val config =
                ConsentServiceSecurityTest.createTestConfig().copy(consentProjectId = "proj_abc123")

            val provider: SignatureProvider = { _ ->
                UniversalConsentSignature("sig", "key-1")
            }

            service.saveUniversalConsent(
                config = config,
                identifier = "user@example.com",
                preferences = UniversalConsentPreferences(),
                apiKey = "dg_live_key",
                ccpaOptout = false,
                getSignature = provider,
            )

            val headersCaptor = argumentCaptor<Map<String, String>>()
            verify(mockNetworkClient).request(any(), any(), anyOrNull(), headersCaptor.capture())
            val headers = headersCaptor.firstValue

            assertEquals("API key must be present on signed writes", "dg_live_key", headers["X-DG-Api-Key"])
            // And it must coexist with the signature headers, not replace them.
            assertNotNull("signature still present", headers["X-DG-Signature"])
            assertNotNull("key id still present", headers["X-DG-Key-Id"])
        }

    @Test
    fun `saveUniversalConsent invokes the signature provider with customer id, raw identifier and user hash`() =
        runTest {
            whenever(mockNetworkClient.request(any(), any(), anyOrNull(), anyOrNull())).thenReturn("")

            val config =
                ConsentServiceSecurityTest.createTestConfig().copy(
                    dgCustomerId = "ac46d8ad-a67a-431f-a5d5-9e3eb922dae7",
                    consentProjectId = "proj_abc123",
                )

            var seenCustomerId: String? = null
            var seenIdentifier: String? = null
            var seenUserHash: String? = null
            val provider: SignatureProvider = { payload ->
                seenCustomerId = payload.customerId
                seenIdentifier = payload.identifier
                seenUserHash = payload.userHash
                UniversalConsentSignature("sig", "k")
            }

            // A messy, unnormalized identifier — the backend must receive it verbatim so it can
            // bind signing to its authenticated session rather than trust the derived hash.
            service.saveUniversalConsent(
                config = config,
                identifier = "  User@Example.com  ",
                preferences = UniversalConsentPreferences(),
                apiKey = "key",
                ccpaOptout = false,
                getSignature = provider,
            )

            assertEquals("ac46d8ad-a67a-431f-a5d5-9e3eb922dae7", seenCustomerId)
            // Raw, pre-normalization identifier is handed through unchanged.
            assertEquals("  User@Example.com  ", seenIdentifier)
            // ...while the derived hash is the normalized golden vector.
            assertEquals(
                "1fee132c298d615098190e3e75f9c7e05db20d6cff6398f686fcebc67d1d87a4",
                seenUserHash,
            )
        }

    @Test
    fun `limited mode with no callback sends the api key only`() =
        runTest {
            // No signing callback configured -> API-key-only write. The signature/timestamp/nonce
            // headers MUST be absent, not empty.
            whenever(mockNetworkClient.request(any(), any(), anyOrNull(), anyOrNull())).thenReturn("")

            val config =
                ConsentServiceSecurityTest.createTestConfig().copy(
                    consentProjectId = "proj_abc123",
                    universalConsent = UniversalConsentConfig(enabled = true, syncOptout = false),
                )

            service.saveUniversalConsent(
                config = config,
                identifier = "user@example.com",
                preferences = UniversalConsentPreferences(),
                apiKey = "dg_live_key",
                ccpaOptout = false,
                getSignature = null,
            )

            val headersCaptor = argumentCaptor<Map<String, String>>()
            verify(mockNetworkClient).request(any(), any(), anyOrNull(), headersCaptor.capture())
            val headers = headersCaptor.firstValue

            assertEquals("dg_live_key", headers["X-DG-Api-Key"])
            assertNull("no signature in limited mode", headers["X-DG-Signature"])
            assertNull("no timestamp in limited mode", headers["X-DG-Timestamp"])
            assertNull("no nonce in limited mode", headers["X-DG-Nonce"])
            assertNull("no key id in limited mode", headers["X-DG-Key-Id"])
        }

    @Test
    fun `getUniversalConsent returns null on not_found`() =
        runTest {
            whenever(mockNetworkClient.request(any(), any(), anyOrNull(), anyOrNull()))
                .thenReturn("""{"status":"not_found"}""")

            val config =
                ConsentServiceSecurityTest.createTestConfig().copy(consentProjectId = "proj_abc123")

            val result = service.getUniversalConsent(config, "user@example.com", "key")
            assertNull(result)
        }

    @Test
    fun `getUniversalConsent throws on an unrecognized status instead of treating it as a miss`() =
        runTest {
            // A degraded/unknown status is an ambiguous read, not a clean miss. Returning null here
            // would let the read-then-write path overwrite a record we could not read (TRUST-2491).
            whenever(mockNetworkClient.request(any(), any(), anyOrNull(), anyOrNull()))
                .thenReturn("""{"status":"error"}""")

            val config =
                ConsentServiceSecurityTest.createTestConfig().copy(consentProjectId = "proj_abc123")

            var thrown: Throwable? = null
            try {
                service.getUniversalConsent(config, "user@example.com", "key")
            } catch (e: Throwable) {
                thrown = e
            }
            assertTrue("unrecognized status must throw", thrown is ConsentException.NetworkError)
        }

    @Test
    fun `getUniversalConsent sends API key and CloudFront GET url`() =
        runTest {
            whenever(mockNetworkClient.request(any(), any(), anyOrNull(), anyOrNull()))
                .thenReturn("""{"status":"found","consent_preferences":{"isCustomised":true,"cookieOptions":{"dg-category-marketing":true}},"gpc":false}""")

            val config =
                ConsentServiceSecurityTest.createTestConfig().copy(
                    dgCustomerId = "ac46d8ad-a67a-431f-a5d5-9e3eb922dae7",
                    consentProjectId = "proj_abc123",
                )

            val record = service.getUniversalConsent(config, "user@example.com", "dg_live_key")
            assertNotNull(record)
            assertTrue(record!!.isFound)

            val urlCaptor = argumentCaptor<String>()
            val methodCaptor = argumentCaptor<HTTPMethod>()
            val headersCaptor = argumentCaptor<Map<String, String>>()
            verify(mockNetworkClient).request(
                urlCaptor.capture(),
                methodCaptor.capture(),
                anyOrNull(),
                headersCaptor.capture(),
            )

            assertEquals(HTTPMethod.GET, methodCaptor.firstValue)
            assertTrue(urlCaptor.firstValue.startsWith("https://consent.example.com/universal_consent?"))
            assertFalse("no /api/v1/ prefix", urlCaptor.firstValue.contains("/api/v1/"))
            assertTrue(
                urlCaptor.firstValue.contains("user_hash=1fee132c298d615098190e3e75f9c7e05db20d6cff6398f686fcebc67d1d87a4"),
            )
            assertTrue("read sends the platform hint", urlCaptor.firstValue.contains("&platform=android"))
            assertEquals("dg_live_key", headersCaptor.firstValue["X-DG-Api-Key"])
        }

    @Test
    fun `saveUniversalConsent fails with SignatureTimeout when the signer never returns`() {
        // A customer getSignature that never resolves must not suspend the write forever.
        // withTimeout(SIGNATURE_TIMEOUT_MS) bounds the wait and the write fails with
        // ConsentException.SignatureTimeout. Under runTest the 30s ceiling is virtual time —
        // advanced by the scheduler, never actually slept — so this returns instantly.
        val config =
            ConsentServiceSecurityTest.createTestConfig().copy(
                consentProjectId = "proj_abc123",
                universalConsent = UniversalConsentConfig(enabled = true, syncOptout = false),
            )

        // Suspends and is never resumed; cancellable so the timeout can unwind it.
        val provider: SignatureProvider = {
            suspendCancellableCoroutine<UniversalConsentSignature> { /* never resumes */ }
        }

        // runTest advances virtual time past the ceiling and rethrows the write's failure.
        val thrown =
            assertThrows(ConsentException.SignatureTimeout::class.java) {
                runTest {
                    service.saveUniversalConsent(
                        config = config,
                        identifier = "user@example.com",
                        preferences = UniversalConsentPreferences(),
                        apiKey = "dg_live_key",
                        ccpaOptout = false,
                        getSignature = provider,
                    )
                }
            }

        assertTrue(
            "message names the signing deadline",
            thrown.message!!.contains("did not return within"),
        )
        // The write must abort before touching the network — no signature, no POST.
        verifyBlocking(mockNetworkClient, never()) {
            request(any(), any(), anyOrNull(), anyOrNull())
        }
    }
}
