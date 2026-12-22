package com.datagrail.consent

import android.content.Context
import com.datagrail.consent.models.CategoryConsent
import com.datagrail.consent.models.ConsentConfig
import com.datagrail.consent.models.ConsentException
import com.datagrail.consent.models.ConsentPreferences
import com.datagrail.consent.models.SignatureProvider
import com.datagrail.consent.models.TrackingSignal
import com.datagrail.consent.models.TrackingSignalReader
import com.datagrail.consent.models.UniversalConsentRecord
import com.datagrail.consent.models.UniversalConsentSignature
import com.datagrail.consent.network.ConfigService
import com.datagrail.consent.network.ConsentService
import com.datagrail.consent.network.NetworkClient
import com.datagrail.consent.storage.ConsentStorage
import com.datagrail.consent.ui.BannerDisplayStyle
import com.datagrail.consent.ui.BannerTextStyleConfig
import com.datagrail.consent.utils.ConsentLogger
import com.datagrail.consent.utils.LogLevel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Main entry point for DataGrail Consent SDK
 *
 * ## Java Interoperability
 *
 * This SDK provides two versions of each async method:
 * - **Kotlin version**: Uses lambda callbacks with `Result<T>` (e.g., `callback: (Result<Unit>) -> Unit`)
 * - **Java version**: Uses callback interfaces with explicit success/failure methods (e.g., `ConsentCallback`)
 *
 * Kotlin developers should use the lambda-based methods as usual.
 * Java developers should use the callback interface methods for clearer, more idiomatic code.
 *
 * Both versions are functionally identical - the callback interface methods are thin adapters
 * over the lambda-based implementations. See [JAVA_INTEGRATION.md] for Java usage examples.
 */
class DataGrailConsent private constructor() {
    // Assigned from a background coroutine during initialize() and read from public API
    // methods on arbitrary threads; @Volatile guarantees the assignment is visible across
    // threads once initialization completes.
    @Volatile
    private var manager: ConsentManager? = null

    @Volatile
    private var configUrl: String? = null

    // Application context, retained from initialize() so the SDK can read the device's live
    // ad-tracking signal on the caller's behalf. Application context only — never an Activity,
    // which would leak.
    @Volatile
    private var appContext: Context? = null
    private var onConsentChangedCallback: ((ConsentPreferences) -> Unit)? = null
    private val scope = CoroutineScope(Dispatchers.Main)

    // Monotonic token bumped on each initialize() and reset() call: the one answer to "is this init
    // still current?". A background init coroutine only commits its manager/configUrl, and only
    // reports a config fetch failure to its onConfigError, while its token is still current. So
    // overlapping/re-entrant initialize() calls resolve deterministically to the last caller ("last
    // wins") instead of whichever coroutine happens to finish last, and a reset() supersedes an
    // init still in flight: that init neither commits nor reports (TRUST-3254).
    private val initGeneration = AtomicInteger(0)

    // The initGeneration value reset() last set. Not a second currency token: it only tells a
    // superseded init whether the reset (not a newer initialize) superseded it, to pick its result.
    // Guarded by generationLock, with reset()'s increment, so a superseded init never reads the
    // generation reset() just took before reset() has recorded it.
    private var resetGeneration = 0

    // A wipe a reset() owes the storage file: set when reset() found no committed manager to wipe
    // through (an init was still building its storage). The next init to commit, or the superseded
    // init that reset() overtook, pays it before anything else uses the file. Every manager uses the
    // same file, so a reset() that did wipe owes nothing, and nothing wipes again later (a late
    // second wipe would erase what the host stored after its reset()). Guarded by generationLock,
    // as are the commit and reset()'s read of the committed manager. In process memory only: a
    // reset() with no manager has no context to persist it with, so a debt the process dies before
    // paying is lost, and that reset() is best-effort.
    private var pendingWipe = false

    // Inits still building their storage (not yet committed or given up). A reset() owes a wipe only
    // while one is. The debt stays until an init pays it: one that fails or is cancelled leaves it
    // for the next init that commits in this process.
    // Guarded by generationLock.
    private var uncommittedInits = 0
    private val generationLock = Any()

    /** One init stopped being uncommitted. */
    private fun leaveUncommitted() {
        uncommittedInits -= 1
    }

    // Builds an init's storage + services off the main thread. A seam so tests can hold an init in
    // flight; production always uses the default.
    internal var managerFactory: (Context, String) -> ConsentManager = { context, privacyDomain ->
        val storage = ConsentStorage.create(context)
        val networkClient = NetworkClient()
        val configService = ConfigService(networkClient, storage)
        val consentService = ConsentService(networkClient, storage, privacyDomain)
        ConsentManager(storage, configService, consentService)
    }

    companion object {
        @Volatile
        private var instance: DataGrailConsent? = null

        /**
         * How long to wait for the device ad-tracking signal before giving up on it. Generous
         * enough for a cold Play Services binder connection, short enough that a wedged one does
         * not hold a consent call open indefinitely.
         */
        private const val TRACKING_SIGNAL_TIMEOUT_MS = 3_000L

        /**
         * Set the SDK log level. Default is NONE (no logging).
         * @param level The desired log level
         */
        @JvmStatic
        fun setLogLevel(level: LogLevel) {
            ConsentLogger.level = level
        }

        /**
         * Get the shared singleton instance
         */
        @JvmStatic
        fun getInstance(): DataGrailConsent {
            return instance ?: synchronized(this) {
                instance ?: DataGrailConsent().also { instance = it }
            }
        }

        /**
         * Convert a Result callback to a ConsentCallback invocation.
         * Maps non-ConsentException errors to ConsentException.NetworkError.
         */
        /**
         * Bridge the Java-friendly [SignatureProviderCallback] onto the `suspend`
         * [SignatureProvider] the universal-consent write expects.
         *
         * Both arms of [SignatureResult] must resume the continuation. Without the failure arm a
         * signing request that fails has no way to report back, the write stays suspended
         * forever, and the caller's [ConsentCallback] never fires.
         */
        internal fun asSignatureProvider(callback: SignatureProviderCallback): SignatureProvider =
            { payload ->
                suspendCancellableCoroutine { continuation ->
                    // A customer signing implementation may invoke onSignature and onFailure from
                    // two different threads at nearly the same time (a success racing a timeout
                    // handler). A check-then-act on continuation.isActive is not atomic across the
                    // two arms, so both could observe active and the second resume would throw
                    // IllegalStateException on its thread. This CAS lets exactly one arm resume; the
                    // loser is silently ignored, which is what the "resumed at most once" contract
                    // promises — for concurrent duplicates, not just sequential ones.
                    val settled = AtomicBoolean(false)
                    callback.getSignature(
                        payload,
                        object : SignatureResult {
                            override fun onSignature(signature: UniversalConsentSignature) {
                                if (settled.compareAndSet(false, true)) continuation.resume(signature)
                            }

                            override fun onFailure(error: ConsentException) {
                                if (settled.compareAndSet(false, true)) continuation.resumeWithException(error)
                            }
                        },
                    )
                }
            }

        /**
         * Map any throwable onto a [ConsentException], preserving one that already is and wrapping
         * anything else as [ConsentException.NetworkError] with the cause attached. Single source
         * for the mapping every universal-consent entry point and callback arm applies, so a future
         * change to how non-ConsentException errors are wrapped happens in one place.
         */
        internal fun toConsentException(error: Throwable): ConsentException =
            error as? ConsentException ?: ConsentException.NetworkError(error.message ?: "Unknown error", error)

        internal fun adaptResult(
            result: Result<Unit>,
            callback: ConsentCallback,
        ) {
            result.fold(
                onSuccess = { callback.onSuccess() },
                onFailure = { error ->
                    callback.onFailure(
                        toConsentException(error),
                    )
                },
            )
        }
    }

    // MARK: - Initialization

    /**
     * Initialize the DataGrail Consent SDK (Java-friendly)
     * @param context Android application context
     * @param configUrl URL to fetch consent configuration from
     * @param callback Callback interface for success/failure
     */
    fun initialize(
        context: Context,
        configUrl: String,
        callback: ConsentCallback,
    ) {
        initialize(context, configUrl) { result -> adaptResult(result, callback) }
    }

    /**
     * Initialize the DataGrail Consent SDK and be told when the cached config masked a config fetch
     * failure (Java-friendly). See the Kotlin overload with `onConfigError`.
     * @param context Android application context
     * @param configUrl URL to fetch consent configuration from
     * @param onConfigError Listener for a fetch failure the cached config masked
     * @param callback Callback interface for success/failure
     */
    fun initialize(
        context: Context,
        configUrl: String,
        onConfigError: ConfigErrorListener,
        callback: ConsentCallback,
    ) {
        initialize(context, configUrl, { error -> onConfigError.onConfigError(error) }) { result ->
            adaptResult(result, callback)
        }
    }

    /**
     * Initialize the DataGrail Consent SDK (Kotlin-friendly)
     * @param context Android application context
     * @param configUrl URL to fetch consent configuration from
     * @param callback Callback with result
     */
    fun initialize(
        context: Context,
        configUrl: String,
        callback: (Result<Unit>) -> Unit,
    ) {
        startInitialize(context, configUrl, onConfigError = null, callback)
    }

    /**
     * Initialize the DataGrail Consent SDK, and be told when a config fetch fails but the SDK
     * carries on with the cached config (TRUST-3254). Same shape as the iOS SDK's
     * `initialize(configUrl:onConfigError:completion:)` and consent-react's `onConfigError` option:
     * the handler belongs to this call only. Unlike iOS, a [reset] during an in-flight initialize
     * fails that init with `NotInitialized` and keeps its config from being restored.
     *
     * Every [initialize] fetches the config from the network. When that fetch fails and a config
     * cached by an earlier launch exists, initialization succeeds on the cached config, and
     * [onConfigError] receives the failure with the same exception [initialize] reports when there
     * is no cache: [ConsentException.ConfigNotPublished] (a definite 4xx, e.g. the config was
     * unpublished), [ConsentException.NetworkError] (transport failure, timeout, 5xx),
     * [ConsentException.ParseError] (the response is not a config) or
     * [ConsentException.ValidationError] (it decodes but fails validation). It is for logging and
     * monitoring only: the SDK carries on with the cached config. The handler runs while the fetch
     * is still in progress, before that config is made current, so SDK state is not ready yet inside
     * it: on a first init, [getConfig] returns null and [shouldDisplayBanner] returns false (the
     * manager is committed but has no config yet, so it reports no consent needed), which does not
     * mean the SDK is initialized.
     *
     * Fires at most once per call, on the main thread, before [callback]. Not on a successful fetch,
     * and not when there is no cache (that failure is [callback]'s own result). Never once a newer
     * [initialize] or a [reset] has superseded this call. A handler that throws is logged and ignored.
     * @param context Android application context
     * @param configUrl URL to fetch consent configuration from
     * @param onConfigError Receives a fetch failure the cached config masked
     * @param callback Callback with result
     */
    fun initialize(
        context: Context,
        configUrl: String,
        onConfigError: (ConsentException) -> Unit,
        callback: (Result<Unit>) -> Unit,
    ) {
        startInitialize(context, configUrl, onConfigError, callback)
    }

    private fun startInitialize(
        context: Context,
        configUrl: String,
        onConfigError: ((ConsentException) -> Unit)?,
        callback: (Result<Unit>) -> Unit,
    ) {
        // Validate URL format and scheme
        val url =
            try {
                URL(configUrl)
            } catch (e: Exception) {
                scope.launch {
                    callback(
                        Result.failure(
                            ConsentException.InvalidConfiguration("Invalid config URL format: ${e.message}"),
                        ),
                    )
                }
                return
            }

        // Validate URL scheme — HTTPS required
        if (url.protocol != "https") {
            scope.launch {
                callback(
                    Result.failure(ConsentException.InvalidConfiguration("Config URL must use HTTPS")),
                )
            }
            return
        }

        // Validate URL host
        if (url.host.isNullOrEmpty()) {
            scope.launch {
                callback(Result.failure(ConsentException.InvalidConfiguration("Config URL must have a valid host")))
            }
            return
        }

        // Extract privacy domain from config URL (already validated non-empty above)
        val privacyDomain = url.host

        // Token for this init call. Any earlier in-flight init is now superseded and must not
        // commit its manager/configUrl (see the generation check after storage setup below), nor
        // report a config fetch failure.
        // Taken in the same critical section as reset()'s, so a reset() can never supersede this init
        // without also seeing it as uncommitted (and owing it a wipe).
        val generation =
            synchronized(generationLock) {
                uncommittedInits += 1
                initGeneration.incrementAndGet()
            }
        val reportConfigError = onConfigError?.let { configErrorReporter(generation, it) }

        // Build storage + services and load configuration off the calling thread.
        //
        // ConsentStorage.create() creates EncryptedSharedPreferences, which on first launch
        // triggers Tink/Android Keystore keyset generation — a synchronous, potentially slow
        // operation (~hundreds of ms). Doing it on the caller's thread (typically the main
        // thread during app cold start) blocks UI and can contribute to ANRs. We move it onto
        // Dispatchers.IO so initialize() never blocks the caller; the public API is already
        // fully async via the callback, so callers see no behavior change beyond this.
        scope.launch {
            val manager =
                try {
                    withContext(Dispatchers.IO) { managerFactory(context, privacyDomain) }
                } catch (e: CancellationException) {
                    // Never swallow cancellation — let it propagate so the coroutine unwinds
                    // normally rather than being reported as a storage-init failure.
                    synchronized(generationLock) { leaveUncommitted() }
                    throw e
                } catch (e: Exception) {
                    synchronized(generationLock) { leaveUncommitted() }
                    // Storage initialization failed (e.g. encrypted storage could not be set up
                    // even after keyset recovery). Report through the callback rather than
                    // throwing synchronously, consistent with the async contract. configUrl is
                    // intentionally left unset here since init did not complete.
                    callback(
                        Result.failure(
                            if (e is ConsentException) {
                                e
                            } else {
                                ConsentException.InvalidConfiguration(
                                    "Failed to initialize consent storage: ${e.message}",
                                    e,
                                )
                            },
                        ),
                    )
                    return@launch
                }

            val isCurrent = { initGeneration.get() == generation }

            // A newer initialize() or a reset() superseded this call. Still fire this caller's
            // callback so it isn't left hanging. [loadResult] is this init's config load, when it ran.
            fun finishSuperseded(
                uncommitted: Boolean,
                loadResult: Result<*>? = null,
            ) {
                val (resetSupersededIt, owesWipe) =
                    synchronized(generationLock) {
                        // A reset() ran after this init started (whatever followed it), the same
                        // predicate as keepsConfig below, so the two never disagree.
                        val resetWon = resetGeneration > generation
                        if (resetWon) {
                            // reset() ran over this init and no newer init followed: the SDK is not
                            // initialized, so it must not stay committed either (every API would
                            // otherwise keep working against a manager with no config).
                            if (this@DataGrailConsent.manager === manager) {
                                this@DataGrailConsent.manager = null
                                this@DataGrailConsent.configUrl = null
                                this@DataGrailConsent.appContext = null
                            }
                        }
                        // Pay a wipe reset() owes, whether or not a newer init followed: the file is
                        // shared, and this init's manager is the one in hand.
                        (resetWon to pendingWipe).also {
                            pendingWipe = false
                            if (uncommitted) leaveUncommitted()
                        }
                    }
                if (owesWipe) manager.reset()
                val failure = loadResult?.exceptionOrNull()
                when {
                    resetSupersededIt -> callback(Result.failure(ConsentException.NotInitialized()))
                    // Overtaken by a newer initialize(): report this init's own outcome. Its manager
                    // may stay committed (if the newer one fails storage setup), so on success it
                    // also resends the queued events, as a current init does.
                    failure != null -> callback(Result.failure(failure))
                    else -> {
                        if (loadResult != null && this@DataGrailConsent.manager === manager) {
                            scope.launch { manager.retryPendingRequests() }
                        }
                        callback(Result.success(Unit))
                    }
                }
            }

            // Commit shared state only after successful storage setup and once we've confirmed
            // this is still the current init — so a failed init never leaves a stale configUrl. The
            // check and the commit are one critical section with reset(), which reads the committed
            // manager under the same lock, so it either sees this commit (and wipes through it) or
            // supersedes this init before it (and this init does not commit).
            val (committed, owesWipe) =
                synchronized(generationLock) {
                    if (!isCurrent()) {
                        false to false
                    } else {
                        this@DataGrailConsent.manager = manager
                        this@DataGrailConsent.configUrl = configUrl
                        // applicationContext, not the caller's context: an Activity held here would
                        // leak for the process lifetime, and the ad-id lookup only needs an
                        // application context.
                        this@DataGrailConsent.appContext = context.applicationContext
                        (true to pendingWipe).also {
                            pendingWipe = false
                            leaveUncommitted()
                        }
                    }
                }
            // If superseded during storage setup, don't commit our state.
            if (!committed) {
                finishSuperseded(uncommitted = true)
                return@launch
            }
            // A reset() that ran while this init built its storage had nothing to wipe through.
            if (owesWipe) manager.reset()

            // Load configuration
            manager.loadConfig(
                configUrl,
                onConfigError = reportConfigError,
                // Only a reset() withholds the config: an init a newer initialize() superseded still
                // reports success below, so its committed manager must not be left config-less.
                keepsConfig = { synchronized(generationLock) { resetGeneration < generation } },
            ) { result ->
                when {
                    // Superseded while the config loaded, including by a reset() from this init's
                    // own onConfigError: no success, no pending-request retry (TRUST-3254).
                    !isCurrent() -> finishSuperseded(uncommitted = false, loadResult = result)
                    result.isSuccess -> {
                        // Retry any pending requests on initialization
                        scope.launch {
                            manager.retryPendingRequests()
                        }
                        callback(Result.success(Unit))
                    }
                    else -> callback(Result.failure(result.exceptionOrNull()!!))
                }
            }
        }
    }

    // MARK: - Consent Status

    /**
     * Check if consent banner should be shown based on config and user state.
     * This is the recommended API for determining whether to display the banner.
     * @return true if banner should be displayed, false otherwise
     * @throws ConsentException.NotInitialized if SDK not initialized
     */
    fun shouldDisplayBanner(): Boolean {
        val mgr = manager ?: throw ConsentException.NotInitialized()
        return mgr.needsConsent()
    }

    /**
     * Check if user has previously given consent (accepted or rejected).
     * This differs from shouldDisplayBanner() - a user may have consent saved
     * but the banner could still need to be shown (e.g., config version changed).
     * @return true if user has previously made a consent decision
     * @throws ConsentException.NotInitialized if SDK not initialized
     */
    fun hasUserConsent(): Boolean {
        val mgr = manager ?: throw ConsentException.NotInitialized()
        return mgr.getUserPreferences() != null
    }

    /**
     * @deprecated Use shouldDisplayBanner() instead
     * Check if consent banner should be shown
     * @return true if consent is needed, false otherwise
     * @throws ConsentException.NotInitialized if SDK not initialized
     */
    @Deprecated("Use shouldDisplayBanner() instead", ReplaceWith("shouldDisplayBanner()"))
    fun needsConsent(): Boolean {
        return shouldDisplayBanner()
    }

    /**
     * Get the current consent configuration
     * @return The config if initialized, null otherwise
     */
    fun getConfig(): ConsentConfig? {
        return manager?.currentConfig
    }

    /**
     * Get user's saved consent preferences
     * @return Saved preferences, or null if user hasn't saved consent yet
     * @throws ConsentException.NotInitialized if SDK not initialized
     */
    fun getUserPreferences(): ConsentPreferences? {
        val mgr = manager ?: throw ConsentException.NotInitialized()
        return mgr.getUserPreferences()
    }

    /**
     * Get categories with their current consent state
     * Returns saved preferences if available, otherwise returns default preferences from initialCategories
     * Use this to always get category status regardless of whether the user has saved consent
     * @return Consent preferences representing the current category state
     * @throws ConsentException.NotInitialized if SDK not initialized
     */
    fun getCategories(): ConsentPreferences? {
        val mgr = manager ?: throw ConsentException.NotInitialized()
        return mgr.getCategories()
    }

    /**
     * Check if a specific category is enabled
     * @param category The category GTM key (e.g., "category_marketing")
     * @return true if enabled, false otherwise
     * @throws ConsentException.NotInitialized if SDK not initialized
     */
    fun isCategoryEnabled(category: String): Boolean {
        val mgr = manager ?: throw ConsentException.NotInitialized()
        return mgr.isCategoryEnabled(category)
    }

    // MARK: - Consent Management

    /**
     * Save consent preferences (Java-friendly)
     * @param preferences The preferences to save
     * @param callback Callback interface for success/failure
     */
    fun savePreferences(
        preferences: ConsentPreferences,
        callback: ConsentCallback,
    ) {
        savePreferences(preferences) { result -> adaptResult(result, callback) }
    }

    /**
     * Save consent preferences (Kotlin-friendly)
     * @param preferences The preferences to save
     * @param callback Callback with result
     */
    fun savePreferences(
        preferences: ConsentPreferences,
        callback: (Result<Unit>) -> Unit,
    ) {
        val mgr = manager
        if (mgr == null) {
            callback(Result.failure(ConsentException.NotInitialized()))
            return
        }

        scope.launch {
            mgr.savePreferences(preferences) { result ->
                if (result.isSuccess) {
                    // Notify callback
                    onConsentChangedCallback?.invoke(preferences)
                }
                callback(result)
            }
        }
    }

    /**
     * Accept all categories (Java-friendly)
     * @param callback Callback interface for success/failure
     */
    fun acceptAll(callback: ConsentCallback) {
        acceptAll { result -> adaptResult(result, callback) }
    }

    /**
     * Accept all categories (Kotlin-friendly)
     * @param callback Callback with result
     */
    fun acceptAll(callback: (Result<Unit>) -> Unit) {
        val mgr = manager
        if (mgr == null) {
            callback(Result.failure(ConsentException.NotInitialized()))
            return
        }

        val defaultPreferences = mgr.getDefaultPreferences()
        if (defaultPreferences == null) {
            callback(Result.failure(ConsentException.NotInitialized()))
            return
        }

        // Enable all categories
        val allEnabled =
            ConsentPreferences(
                isCustomised = true,
                cookieOptions =
                    defaultPreferences.cookieOptions.map {
                        CategoryConsent(gtmKey = it.gtmKey, isEnabled = true)
                    },
            )

        savePreferences(allEnabled, callback)
    }

    /**
     * Reject all non-essential categories (Java-friendly)
     * @param callback Callback interface for success/failure
     */
    fun rejectAll(callback: ConsentCallback) {
        rejectAll { result -> adaptResult(result, callback) }
    }

    /**
     * Reject all non-essential categories (Kotlin-friendly)
     * @param callback Callback with result
     */
    fun rejectAll(callback: (Result<Unit>) -> Unit) {
        val mgr = manager
        if (mgr == null) {
            callback(Result.failure(ConsentException.NotInitialized()))
            return
        }

        val defaultPreferences = mgr.getDefaultPreferences()
        if (defaultPreferences == null) {
            callback(Result.failure(ConsentException.NotInitialized()))
            return
        }

        // Only enable essential/always-on categories
        val essentialCategories = mgr.getEssentialCategories()
        val onlyEssential =
            ConsentPreferences(
                isCustomised = true,
                cookieOptions =
                    defaultPreferences.cookieOptions.map {
                        CategoryConsent(
                            gtmKey = it.gtmKey,
                            isEnabled = essentialCategories.contains(it.gtmKey),
                        )
                    },
            )

        savePreferences(onlyEssential, callback)
    }

    /**
     * Reset all consent data. Destructive: wipes every stored value (preferences, unique id, config
     * cache, pending events, identity binding, CCPA opt-out flag). To log a user out without wiping
     * the device, use [clearUserIdentifier].
     */
    fun reset() {
        // Supersede an init still in flight: it neither commits nor reports a config fetch failure
        // to its onConfigError (TRUST-3254), and its callback fails with NotInitialized.
        val current =
            synchronized(generationLock) {
                resetGeneration = initGeneration.incrementAndGet()
                manager.also { if (it == null && uncommittedInits > 0) pendingWipe = true }
            }
        current?.reset()
    }

    /**
     * Log out of universal consent and return this device to NEUTRAL (TRUST-2902).
     *
     * Clears the identity binding recorded by [setUserIdentifier] and removes the stored explicit
     * consent choice, so reads return the config's defaults exactly as a fresh install on this
     * device would see: [needsConsent]/[shouldDisplayBanner] report the banner should show again and
     * [hasUserConsent] is false. The CCPA opt-out flag ([getCcpaOptout]) is cleared to false. The
     * consent-changed listener fires with the now-effective default preferences so you can re-gate
     * your SDKs.
     *
     * Non-destructive, unlike [reset]: makes no network call, does NOT delete or modify the user's
     * server-side universal consent record, and does not clear the device unique id, config cache,
     * config version, locale or pending event queue. The SDK stays initialized. Idempotent and safe
     * to call when no identity is bound; a no-op when the SDK is not initialized (as [reset]).
     *
     * You MUST call this on logout: the SDK cannot detect a logout it is not told about, and the
     * next [setUserIdentifier] would otherwise treat the device as still bound to the previous user.
     */
    fun clearUserIdentifier() {
        manager?.clearUserIdentifier { prefs -> onConsentChangedCallback?.invoke(prefs) }
    }

    /**
     * Record the user's explicit CCPA/CPRA "Do Not Sell or Share My Personal Information" (DNSMPI)
     * choice for this device (TRUST-2591).
     *
     * Call this from your app's own DNSMPI control. On Android the host app is the ONLY source of
     * this value: there is no OS or browser do-not-sell signal on a native device, and the SDK does
     * not auto-detect one (it does not read the deprecated IAB `IABUSPrivacy_String` key, the device
     * ad-tracking signal, or anything else). The SDK never derives it from a category choice either.
     *
     * The choice is persisted locally and changes no category preference; the consent-changed
     * listener does not fire. It is written to the user's universal consent record as `ccpa_optout`
     * only when universal consent is enabled, the container's `universalConsent.sync_optout` flag is
     * on, [setUserIdentifier] has succeeded in this process for the bound identity, and the user has
     * an explicit consent choice stored. Otherwise it is kept locally and sent with the next
     * universal consent write. A ccpa-only change does not count as an explicit consent choice, so
     * on a login with no existing record it is not written on its own. A login that finds a record
     * replaces this value with the record's whatever `sync_optout` says (as on web and iOS). With
     * `sync_optout` on, a re-sync that finds a record does too, except while a choice made while
     * signed in (or during a login) has not reached the record yet. [clearUserIdentifier] clears it to false; [reset]
     * wipes it.
     *
     * @param optedOut true when the user opted out of the sale/sharing of their personal information.
     * @param callback Result of the (possible) write-through; the local flag is kept on failure.
     */
    fun setCcpaOptout(
        optedOut: Boolean,
        callback: (Result<Unit>) -> Unit,
    ) {
        // Persist synchronously so getCcpaOptout() reflects the choice immediately; the
        // write-through (if any) then runs on the SDK scope like the other universal consent calls.
        val persisted = manager?.let { it.saveCcpaOptout(optedOut) } != null
        // Capture the identity-operation generation NOW, before the write-through is launched. A
        // clearUserIdentifier()/reset() can land between this call and the launched coroutine running;
        // passing the pre-launch generation lets setCcpaOptout detect it and skip BOTH the local
        // re-persist and the POST, so a logout isn't silently undone by the trailing write-through.
        val opGeneration = manager?.identityOperationGenerationSnapshot()
        launchUniversalConsentOperation(callback, readSignal = false) { mgr, _ ->
            // When already persisted above, persisting the captured value again here could revert a
            // newer toggle made since.
            mgr.setCcpaOptout(
                optedOut,
                opGeneration ?: mgr.identityOperationGenerationSnapshot(),
                persistsLocally = !persisted,
            )
        }
    }

    /**
     * Java-friendly [setCcpaOptout].
     *
     * @param optedOut true when the user opted out of the sale/sharing of their personal information.
     * @param callback Callback interface for success/failure of the (possible) write-through.
     */
    fun setCcpaOptout(
        optedOut: Boolean,
        callback: ConsentCallback,
    ) {
        setCcpaOptout(optedOut) { result -> adaptResult(result, callback) }
    }

    /**
     * [setCcpaOptout] without a callback; a write-through failure is logged.
     *
     * @param optedOut true when the user opted out of the sale/sharing of their personal information.
     */
    fun setCcpaOptout(optedOut: Boolean) {
        setCcpaOptout(optedOut) { result ->
            result.exceptionOrNull()?.let { ConsentLogger.w("setCcpaOptout write-through failed: ${it.message}") }
        }
    }

    /**
     * The user's CCPA/CPRA "Do Not Sell or Share" choice as last recorded on this device by
     * [setCcpaOptout] or adopted from a found universal consent record (TRUST-2591).
     *
     * @return true when the user opted out; false when they did not or nothing is recorded.
     * @throws ConsentException.NotInitialized if SDK not initialized
     */
    fun getCcpaOptout(): Boolean {
        val mgr = manager ?: throw ConsentException.NotInitialized()
        return mgr.getCcpaOptout()
    }

    /**
     * Reset the unique tracking identifier.
     * A new ID will be generated on the next API call.
     */
    fun resetIdentifier() {
        manager?.resetIdentifier()
    }

    // MARK: - Banner Display

    /**
     * Track that the banner was shown (Java-friendly)
     * @param callback Callback interface for success/failure
     */
    fun trackBannerShown(callback: ConsentCallback) {
        trackBannerShown { result -> adaptResult(result, callback) }
    }

    /**
     * Track that the banner was shown (Kotlin-friendly)
     * @param callback Callback with result
     */
    fun trackBannerShown(callback: (Result<Unit>) -> Unit) {
        val mgr = manager
        if (mgr == null) {
            callback(Result.failure(ConsentException.NotInitialized()))
            return
        }

        scope.launch {
            mgr.trackBannerOpen(callback)
        }
    }

    // MARK: - Universal Consent

    /**
     * Read this device's ad-tracking signal, bounded.
     *
     * The lookup is a binder call into Play Services, so it runs on [Dispatchers.IO] rather than
     * the main thread. It is also bounded: `getAdvertisingIdInfo` blocks on a service connection
     * that can hang indefinitely when Play Services is wedged or being updated, and every universal
     * consent call sits behind this read. A timeout falls back to [TrackingSignal.NOT_DETERMINED],
     * which is the same fallback the reader itself uses for an unreadable signal — an unknown
     * signal is not a refusal, so nothing is suppressed on its account.
     */
    private suspend fun readTrackingSignal(context: Context?): TrackingSignal =
        readTrackingSignalBounded { TrackingSignalReader.read(context) }

    /**
     * Bound a blocking tracking-signal read so a wedged Play Services cannot hang the universal
     * consent entry points forever.
     *
     * The read runs inside [runInterruptible] on [Dispatchers.IO]. `withTimeoutOrNull` enforces its
     * deadline by cancelling the coroutine, and cancellation is COOPERATIVE — a thread parked in the
     * reflective `getAdvertisingIdInfo` binder call (which has no suspension points) would never
     * observe it, so structured concurrency would keep `withContext` from returning until that
     * blocking call finished on its own and the bound would not actually fire. [runInterruptible]
     * turns the cancellation into a THREAD INTERRUPT, so the blocking call is interrupted at the
     * deadline. On timeout we fall back to [TrackingSignal.NOT_DETERMINED] — the same value an
     * unreadable signal produces — so a timeout suppresses nothing.
     *
     * Internal (not private) and timeout-parameterised so a test with a blocking reader can assert
     * the bound fires without waiting the full production timeout.
     */
    internal suspend fun readTrackingSignalBounded(
        timeoutMs: Long = TRACKING_SIGNAL_TIMEOUT_MS,
        read: () -> TrackingSignal,
    ): TrackingSignal =
        withTimeoutOrNull(timeoutMs) {
            withContext(Dispatchers.IO) { runInterruptible { read() } }
        } ?: TrackingSignal.NOT_DETERMINED.also {
            ConsentLogger.w("Timed out reading the device ad-tracking signal; treating it as undetermined")
        }

    /**
     * Sync the current effective consent preferences to the DataGrail Universal Consent store
     * for the given user identifier, for cross-device retrieval (Java-friendly).
     *
     * Thin adapter over the Kotlin lambda overload. The [getSignature] provider receives a
     * [SignatureResult] sink to hand back the signature material computed by the customer backend.
     *
     * @param identifier The user identifier (e.g. email). Normalized (Unicode NFC → trim →
     *   lowercase) before hashing, per the canonical cross-SDK contract.
     * @param apiKey The customer's DataGrail edge API key. Optional (TRUST-2603): pass `null` to
     *   fall back to `universalConsent.apiKey` from config.json, which lets the key rotate
     *   server-side with no client release. An explicit value takes precedence; the call fails with
     *   a ValidationError if neither is present.
     * @param getSignature Java-friendly signature provider (calls the customer's backend).
     * @param callback Callback interface for success/failure.
     */
    fun setUserIdentifier(
        identifier: String,
        apiKey: String?,
        getSignature: SignatureProviderCallback,
        callback: ConsentCallback,
    ) {
        setUserIdentifier(identifier, apiKey, asSignatureProvider(getSignature)) { result ->
            adaptResult(result, callback)
        }
    }

    /**
     * Sync the current effective consent preferences to the DataGrail Universal Consent store
     * for the given user identifier, for cross-device retrieval (Kotlin-friendly).
     *
     * This READS before it WRITES. Any stored record for this identifier is rehydrated onto the
     * device first (honoring a choice made on the web or another device). A read failure blocks the
     * write and surfaces as a failure result, so a record we could not read is never overwritten;
     * retry to re-read first. Any write carries the user's local choice and never re-POSTs the
     * fetched record.
     *
     * Login vs re-sync (TRUST-2902). The SDK records which identity this device is bound to (a hash
     * only, never the raw identifier); the binding is set only once the read and any write of the
     * user's choice succeed, and cleared by [clearUserIdentifier] and [reset]. One exception: when a
     * re-sync flushes a pending CCPA choice ([setCcpaOptout]) and that write fails, the device stays
     * bound, the session is set (so a later [setCcpaOptout] writes through at once), and then the
     * call fails. A failure that surfaces as a retryable [ConsentException.NetworkError] is treated as
     * transient and does not fail the call: a transport failure, a retryable HTTP status (408, 429,
     * 5xx), or a signer that reports a NetworkError itself. A definite 4xx, a rejected body, a
     * [ConsentException.SignatureTimeout] or a signer failure of any other type does. If
     * [clearUserIdentifier] or [reset] lands during the flush, the call succeeds instead, as any sync a
     * logout overtakes. The flush runs only on a re-sync that writes nothing else, with a stored choice,
     * `sync_optout` on and a found record with a choice that does not hold the flag yet, so an edge
     * that keeps refusing it (for example a bad API key) can fail each such re-sync until the flag is
     * sent (by a later flush, or a [setCcpaOptout] write-through) or cleared by [clearUserIdentifier]
     * or [reset].
     * - LOGIN (the device is unbound or bound to a different identity): a found record wins and
     *   nothing is written, even if the device holds a pre-login choice. A record carrying a choice
     *   REPLACES local state: its categories take the record's value, every other category its
     *   config default (never the prior local value), and essential stays on. A found record with no
     *   choice (signal-only or empty) returns local state to the defaults if anything is stored. With no
     *   record, only an EXPLICIT local choice (one the user saved on this device through the banner,
     *   [savePreferences], [acceptAll] or [rejectAll] while not bound to someone else) is written to
     *   the new identity. Otherwise nothing is written; if the device was bound to a different
     *   identity its local state returns to the defaults so that user's consent does not carry over.
     * - RE-SYNC (already bound to this identity) with no local change since the last sync: the
     *   record is adopted and nothing is written, also after a process restart (the SDK persists what
     *   the last sync left: consent maps and the identity hash, never the identifier). A device signal
     *   is never a change, so a view GPC or the ad-tracking signal suppressed is never written. After
     *   a local change (any [savePreferences], [acceptAll] or [rejectAll], including one made while a
     *   sync was in flight) that choice is written; with no record, only an explicit local choice is
     *   written. Config defaults are never seeded.
     * "Nothing written" still reports success.
     *
     * CCPA opt-out (TRUST-2591): every write carries this device's [getCcpaOptout] flag as
     * `ccpa_optout` when the container's `universalConsent.sync_optout` flag is on (otherwise
     * `false`). A login that finds a record sets the local flag to the record's value whatever
     * `sync_optout` says, as on web and iOS; a re-sync that writes the local choice through keeps the local flag. A
     * ccpa-only change never triggers a write on its own.
     *
     * What the SDK cannot detect: a logout it is not told about (call [clearUserIdentifier] on
     * logout); whether a pre-login choice was made by the person now logging in or by a previous
     * user of a shared device (an explicit choice on an unbound device is attached on a no-record
     * login by design); and two people sharing one account. It does no heuristic shared-device or
     * shared-account detection.
     *
     * The raw identifier is kept in memory only, for the [setCcpaOptout] write-through, and is
     * cleared by [clearUserIdentifier] and [reset]; it is never persisted (only its hash is). Later
     * calls such as [fetchUniversalConsent] and [rehydrateFromUniversalConsent] still require it to
     * be passed again.
     *
     * The SDK does NOT hold or compute the HMAC secret. It builds the canonical string-to-sign
     * (with its own per-write timestamp and nonce) and invokes the customer-provided
     * [getSignature] provider — which calls the customer's own backend — attaching the returned
     * signature/keyId plus the SDK's own timestamp and nonce as request headers.
     *
     * The read applies this device's ad-tracking signal to LOCAL state; the write carries the
     * user's RAW preferences. The SDK reads the signal itself — you do not pass it in. A device
     * signal never changes what is stored cross-device: otherwise opening the app with ad tracking
     * limited would erase a marketing opt-in the user made on the web, for every device on their
     * identifier. A signal never enables a category either.
     *
     * @param identifier The user identifier (e.g. email). Normalized (Unicode NFC → trim →
     *   lowercase) before hashing, per the canonical cross-SDK contract.
     * @param apiKey The customer's DataGrail edge API key. Optional (TRUST-2603): pass `null` to
     *   fall back to `universalConsent.apiKey` from config.json, which lets the key rotate
     *   server-side with no client release. An explicit value takes precedence; the call fails with
     *   a ValidationError if neither is present.
     * @param getSignature Suspend provider that signs the SDK-built payload and returns
     *   { signature, keyId }.
     * @param callback Callback with the result.
     */
    fun setUserIdentifier(
        identifier: String,
        apiKey: String?,
        getSignature: SignatureProvider,
        callback: (Result<Unit>) -> Unit,
    ) {
        launchSetUserIdentifier(identifier, apiKey, getSignature, callback)
    }

    /**
     * Sync the current effective consent preferences to the DataGrail Universal Consent store
     * for the given user identifier, without a signature (limited, API-key-only) (Kotlin-friendly).
     *
     * Same READ-then-WRITE flow as the signed overload, but omits [getSignature]: the write carries
     * only the customer's API key, with no X-DG-Signature / X-DG-Timestamp / X-DG-Nonce / X-DG-Key-Id
     * headers. Per the shared cross-SDK contract, omitting getSignature performs a limited,
     * API-key-only write. Use the signed overloads when you have a signing backend; this exists for
     * customers who do not yet.
     *
     * @param identifier The user identifier (e.g. email). Normalized (Unicode NFC → trim →
     *   lowercase) before hashing, per the canonical cross-SDK contract.
     * @param apiKey The customer's DataGrail edge API key. Optional (TRUST-2603): pass `null` to
     *   fall back to `universalConsent.apiKey` from config.json, which lets the key rotate
     *   server-side with no client release. An explicit value takes precedence; the call fails with
     *   a ValidationError if neither is present.
     * @param callback Callback with the result.
     */
    fun setUserIdentifier(
        identifier: String,
        apiKey: String?,
        callback: (Result<Unit>) -> Unit,
    ) {
        launchSetUserIdentifier(identifier, apiKey, getSignature = null, callback = callback)
    }

    /**
     * Sync the current effective consent preferences to the DataGrail Universal Consent store
     * for the given user identifier, without a signature (limited, API-key-only) (Java-friendly).
     *
     * Thin adapter over the Kotlin lambda overload. Performs an API-key-only write with no signature
     * headers — the limited mode of the shared cross-SDK contract.
     *
     * @param identifier The user identifier (e.g. email). Normalized (Unicode NFC → trim →
     *   lowercase) before hashing, per the canonical cross-SDK contract.
     * @param apiKey The customer's DataGrail edge API key. Optional (TRUST-2603): pass `null` to
     *   fall back to `universalConsent.apiKey` from config.json, which lets the key rotate
     *   server-side with no client release. An explicit value takes precedence; the call fails with
     *   a ValidationError if neither is present.
     * @param callback Callback interface for success/failure.
     */
    fun setUserIdentifier(
        identifier: String,
        apiKey: String?,
        callback: ConsentCallback,
    ) {
        setUserIdentifier(identifier, apiKey) { result -> adaptResult(result, callback) }
    }

    /**
     * The one place every universal-consent entry point ([launchSetUserIdentifier],
     * [fetchUniversalConsent], [rehydrateFromUniversalConsent]) shares: the not-initialized guard,
     * the device tracking-signal read, the `scope.launch`, and the cancellation-passthrough /
     * [toConsentException] error mapping. Only [block] — the manager call each entry point runs
     * under that signal — differs. Centralizing it means a future change to how cancellation or
     * errors are handled happens once, not three times, and the three paths can never drift apart.
     *
     * The manager null-check runs synchronously (before the launch) so a not-initialized call
     * reports immediately, exactly as before. [block] is suspending; any 30s signer timeout it
     * relies on continues to live inside the manager call, untouched by this wrapper.
     */
    private fun <T> launchUniversalConsentOperation(
        callback: (Result<T>) -> Unit,
        readSignal: Boolean = true,
        block: suspend (manager: ConsentManager, trackingSignal: TrackingSignal) -> T,
    ) {
        val mgr = manager
        if (mgr == null) {
            callback(Result.failure(ConsentException.NotInitialized()))
            return
        }

        val context = appContext

        scope.launch {
            try {
                // Only the paths that apply the device signal (setUserIdentifier/fetch/rehydrate) pay
                // the up-to-3s tracking-signal binder read. setCcpaOptout ignores the signal entirely,
                // so reading it there would add latency to every opt-out toggle for a value never used
                // (and widen the window a logout can race the write-through in). NOT_DETERMINED is the
                // same neutral value a timed-out read yields.
                val trackingSignal = if (readSignal) readTrackingSignal(context) else TrackingSignal.NOT_DETERMINED
                callback(Result.success(block(mgr, trackingSignal)))
            } catch (e: CancellationException) {
                // Never swallow cancellation — let it propagate so the coroutine unwinds normally
                // rather than being reported to the caller as a NetworkError. Matches initialize().
                throw e
            } catch (e: Exception) {
                callback(
                    Result.failure(
                        toConsentException(e),
                    ),
                )
            }
        }
    }

    /**
     * Shared READ-then-WRITE launcher for every [setUserIdentifier] overload. A null [getSignature]
     * selects the limited, API-key-only write (no signature headers); a non-null one signs the
     * write. Reads this device's live signal (the manager applies it only to the local rehydration),
     * then hands the whole READ-then-WRITE sequence to the manager, which owns the invariant. Stays
     * a thin scope.launch wrapper like its siblings; the compound flow and its read-failure handling
     * live in ConsentManager where they are unit-tested.
     */
    private fun launchSetUserIdentifier(
        identifier: String,
        apiKey: String?,
        getSignature: SignatureProvider?,
        callback: (Result<Unit>) -> Unit,
    ) {
        launchUniversalConsentOperation(callback) { mgr, trackingSignal ->
            mgr.setUserIdentifier(
                identifier = identifier,
                apiKey = apiKey,
                trackingSignal = trackingSignal,
                getSignature = getSignature,
                onRehydrated = { prefs -> onConsentChangedCallback?.invoke(prefs) },
            )
        }
    }

    /**
     * Fetch the user's universal consent record for cross-device rehydration (Kotlin-friendly).
     *
     * The returned record has signal reconciliation already applied on-device: when the stored
     * record's `gpc` signal is true, or this device's ad-tracking signal indicates an opt-out,
     * non-essential categories are reported as suppressed. The SDK reads the device signal itself.
     *
     * @param identifier The user identifier. Normalized (Unicode NFC → trim → lowercase)
     *   before hashing, per the canonical cross-SDK contract.
     * @param apiKey The customer's DataGrail edge API key. Optional (TRUST-2603): pass `null` to
     *   fall back to `universalConsent.apiKey` from config.json, which lets the key rotate
     *   server-side with no client release. An explicit value takes precedence; the call fails with
     *   a ValidationError if neither is present.
     * @param callback Callback with the record (null if no record exists) or a failure.
     */
    fun fetchUniversalConsent(
        identifier: String,
        apiKey: String?,
        callback: (Result<UniversalConsentRecord?>) -> Unit,
    ) {
        launchUniversalConsentOperation(callback) { mgr, trackingSignal ->
            mgr.fetchUniversalConsent(identifier, apiKey, trackingSignal)
        }
    }

    /**
     * Fetch the user's universal consent record for cross-device rehydration (Java-friendly).
     *
     * Thin adapter over the Kotlin lambda overload. The record passed to
     * [UniversalConsentCallback.onSuccess] is null when no record exists.
     *
     * @param identifier The user identifier. Normalized (Unicode NFC → trim → lowercase)
     *   before hashing, per the canonical cross-SDK contract.
     * @param apiKey The customer's DataGrail edge API key. Optional (TRUST-2603): pass `null` to
     *   fall back to `universalConsent.apiKey` from config.json, which lets the key rotate
     *   server-side with no client release. An explicit value takes precedence; the call fails with
     *   a ValidationError if neither is present.
     * @param callback Callback interface for success (record, possibly null) / failure.
     */
    fun fetchUniversalConsent(
        identifier: String,
        apiKey: String?,
        callback: UniversalConsentCallback,
    ) {
        fetchUniversalConsent(identifier, apiKey) { result ->
            result.fold(
                onSuccess = { record -> callback.onSuccess(record) },
                onFailure = { error ->
                    callback.onFailure(
                        toConsentException(error),
                    )
                },
            )
        }
    }

    /**
     * Rehydrate local consent state from the DataGrail Universal Consent store (Kotlin-friendly).
     *
     * Call this after [initialize] and BEFORE [needsConsent] when you know who the user is. Where
     * [fetchUniversalConsent] only hands the record back, this applies it: the effective state is
     * persisted locally, so [needsConsent], [getCategories] and [isCategoryEnabled] all reflect
     * the consent the user gave on another device and the banner does not re-prompt them.
     *
     * A read miss leaves local state untouched and writes nothing — "no record" is the absence of
     * a signal, not a denial, so the banner still shows.
     *
     * For the signed-in user it also records what it stored as the last sync, as [setUserIdentifier]
     * does, so a later re-sync or [setCcpaOptout] never writes the GPC/ad-tracking-suppressed view
     * over the user's cross-device opt-ins.
     *
     * While signed in as a DIFFERENT user, the call fails with [ConsentException.ValidationError] and
     * changes nothing (TRUST-3387). Call [clearUserIdentifier] or [setUserIdentifier] first, or use
     * [fetchUniversalConsent] to read another user's record without touching local state.
     *
     * The returned flag reports whether CATEGORY preferences were rehydrated. A found record that
     * carries no category choice (a signal-only record, e.g. a `ccpa_optout` set on the web before
     * any category was chosen) returns false — the banner must still show, as no categories were
     * restored — yet, when `universalConsent.syncOptout` is on, that record's `ccpa_optout` is still
     * adopted into the local flag ([getCcpaOptout]). So a false return does not guarantee the CCPA
     * flag was untouched; it guarantees only that no category preferences were applied.
     *
     * @param identifier The user identifier. Normalized (Unicode NFC → trim → lowercase) before
     *   hashing, per the canonical cross-SDK contract.
     * @param apiKey The customer's DataGrail edge API key. Optional (TRUST-2603): pass `null` to
     *   fall back to `universalConsent.apiKey` from config.json, which lets the key rotate
     *   server-side with no client release. An explicit value takes precedence; the call fails with
     *   a ValidationError if neither is present.
     * @param callback Callback with true when category preferences were rehydrated from a stored
     *   record (see above: a signal-only record returns false but may still adopt its `ccpa_optout`).
     */
    fun rehydrateFromUniversalConsent(
        identifier: String,
        apiKey: String?,
        callback: (Result<Boolean>) -> Unit,
    ) {
        launchUniversalConsentOperation(callback) { mgr, trackingSignal ->
            val rehydrated = mgr.rehydrateFromUniversalConsent(identifier, apiKey, trackingSignal)
            if (rehydrated) {
                mgr.getCategories()?.let { onConsentChangedCallback?.invoke(it) }
            }
            rehydrated
        }
    }

    /**
     * Rehydrate local consent state from the DataGrail Universal Consent store (Java-friendly).
     *
     * Thin adapter over the Kotlin lambda overload. [RehydrateCallback.onSuccess] receives false
     * when no category preferences were rehydrated — a genuine miss (local state untouched), or a
     * found signal-only record that carries no category choice (its `ccpa_optout` may still have
     * been adopted when `universalConsent.syncOptout` is on; see the Kotlin overload).
     *
     * @param identifier The user identifier. Normalized (Unicode NFC → trim → lowercase) before
     *   hashing, per the canonical cross-SDK contract.
     * @param apiKey The customer's DataGrail edge API key. Optional (TRUST-2603): pass `null` to
     *   fall back to `universalConsent.apiKey` from config.json, which lets the key rotate
     *   server-side with no client release. An explicit value takes precedence; the call fails with
     *   a ValidationError if neither is present.
     * @param callback Callback interface for success (rehydrated true/false) / failure.
     */
    fun rehydrateFromUniversalConsent(
        identifier: String,
        apiKey: String?,
        callback: RehydrateCallback,
    ) {
        rehydrateFromUniversalConsent(identifier, apiKey) { result ->
            result.fold(
                onSuccess = { rehydrated -> callback.onSuccess(rehydrated) },
                onFailure = { error ->
                    callback.onFailure(
                        toConsentException(error),
                    )
                },
            )
        }
    }

    // MARK: - Callbacks

    /**
     * Set callback to be notified when consent changes (Java-friendly)
     * @param listener Listener interface to invoke with new preferences
     */
    fun onConsentChanged(listener: ConsentChangeListener) {
        this.onConsentChangedCallback = { preferences ->
            listener.onConsentChanged(preferences)
        }
    }

    /**
     * Set callback to be notified when consent changes (Kotlin-friendly)
     * @param callback Callback to invoke with new preferences
     */
    fun onConsentChanged(callback: (ConsentPreferences) -> Unit) {
        this.onConsentChangedCallback = callback
    }

    /**
     * A reporter for one [initialize]'s config fetch: it delivers to [handler] only while
     * [generation] is still current, i.e. until a newer [initialize] or a [reset] supersedes it.
     */
    private fun configErrorReporter(
        generation: Int,
        handler: (ConsentException) -> Unit,
    ): (ConsentException) -> Unit = { error -> if (initGeneration.get() == generation) handler(error) }

    // MARK: - Utility

    /**
     * Retry any pending API requests (Java-friendly)
     * @param callback Callback interface with retry results
     */
    fun retryPendingRequests(callback: RetryCallback) {
        retryPendingRequests { successCount, failureCount ->
            callback.onRetryComplete(successCount, failureCount)
        }
    }

    /**
     * Retry any pending API requests (Kotlin-friendly)
     * @param callback Callback with (successCount, failureCount)
     */
    fun retryPendingRequests(callback: (Int, Int) -> Unit) {
        val mgr = manager
        if (mgr == null) {
            callback(0, 0)
            return
        }

        scope.launch {
            val (success, failure) = mgr.retryPendingRequests()
            callback(success, failure)
        }
    }

    // MARK: - UI Methods

    /**
     * Show the consent banner dialog with MODAL style (Java-friendly convenience overload)
     * @param activity The activity to show the dialog on
     * @param callback Callback interface for banner result
     */
    fun showBanner(
        activity: androidx.fragment.app.FragmentActivity,
        callback: PreferencesCallback,
    ) {
        showBanner(activity, BannerDisplayStyle.MODAL, callback)
    }

    /**
     * Show the consent banner dialog with specified display style (Java-friendly)
     * @param activity The activity to show the dialog on
     * @param style The display style for the banner (MODAL or FULL_SCREEN)
     * @param callback Callback interface for banner result
     */
    fun showBanner(
        activity: androidx.fragment.app.FragmentActivity,
        style: BannerDisplayStyle,
        callback: PreferencesCallback,
    ) {
        showBanner(activity, style) { preferences ->
            if (preferences != null) {
                callback.onPreferencesSaved(preferences)
            } else {
                callback.onDismissed()
            }
        }
    }

    /**
     * Show the consent banner dialog with specified display style (Kotlin-friendly)
     * @param activity The activity to show the dialog on
     * @param style The display style for the banner (MODAL or FULL_SCREEN)
     * @param textStyleConfig Optional font size/style overrides for banner text elements
     * @param callback Called when the dialog is dismissed with updated preferences (null if dismissed without saving)
     */
    @JvmOverloads
    fun showBanner(
        activity: androidx.fragment.app.FragmentActivity,
        style: BannerDisplayStyle = BannerDisplayStyle.MODAL,
        textStyleConfig: BannerTextStyleConfig = BannerTextStyleConfig(),
        callback: ((ConsentPreferences?) -> Unit)? = null,
    ) {
        val mgr = manager
        if (mgr == null) {
            callback?.invoke(null)
            return
        }

        // Get current config and preferences
        val cfg = mgr.currentConfig
        if (cfg == null) {
            callback?.invoke(null)
            return
        }

        // Use getCategories() to get effective preferences (saved or default from initialCategories)
        val prefs = mgr.getCategories()

        // Create and show dialog
        val dialog =
            com.datagrail.consent.ui.BannerDialog.newInstance(
                config = cfg,
                preferences = prefs,
                displayStyle = style,
                textStyleConfig = textStyleConfig,
            ) { updatedPreferences ->
                if (updatedPreferences != null) {
                    // Save preferences if user made changes
                    savePreferences(updatedPreferences) { result ->
                        result.fold(
                            onSuccess = { callback?.invoke(updatedPreferences) },
                            onFailure = {
                                // Still report success even if network call fails,
                                // since preferences are saved locally
                                callback?.invoke(updatedPreferences)
                            },
                        )
                    }
                } else {
                    callback?.invoke(null)
                }
            }

        dialog.show(activity.supportFragmentManager, "ConsentBannerDialog")
    }
}
