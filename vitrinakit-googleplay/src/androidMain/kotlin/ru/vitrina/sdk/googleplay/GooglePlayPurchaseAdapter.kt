@file:OptIn(ru.vitrina.sdk.purchase.VitrinaKitPurchaseAdapterApi::class)

package ru.vitrina.sdk.googleplay

import android.content.Context
import java.security.MessageDigest
import java.util.WeakHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import ru.vitrina.sdk.purchase.VitrinaKitAdapterError
import ru.vitrina.sdk.purchase.VitrinaKitAdapterPurchaseResult
import ru.vitrina.sdk.purchase.VitrinaKitPurchaseAdapter
import ru.vitrina.sdk.purchase.VitrinaKitPurchaseAdapterException
import ru.vitrina.sdk.purchase.VitrinaKitPurchaseCapability
import ru.vitrina.sdk.purchase.VitrinaKitPurchaseInstruction
import ru.vitrina.sdk.purchase.VitrinaKitPurchaseResumeData
import ru.vitrina.sdk.purchase.VitrinaKitRestorablePurchase
import ru.vitrina.sdk.purchase.VitrinaKitStorePrice
import ru.vitrina.sdk.purchase.VitrinaKitStorePriceQuery
import ru.vitrina.sdk.purchase.VitrinaKitStoreProductRef

/**
 * Google Play Billing adapter for the provider-neutral VitrinaKit purchase boundary.
 *
 * Construct this type in the application composition root and register it as the single purchase
 * adapter. The adapter sends raw purchase tokens only through the redacted core proof wrapper. It
 * never validates, acknowledges, consumes, logs, or exposes a purchase token to feature code.
 *
 */
class GooglePlayPurchaseAdapter internal constructor(
    private val packageName: String,
    private val activityHandleProvider: () -> BillingActivityHandle?,
    private val gatewayFactory: () -> GooglePlayBillingGateway,
    private val emptyCallbackTimeoutMillis: Long = DefaultEmptyCallbackTimeoutMillis,
    private val launchDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val foregroundQueryIntervalMillis: Long = DefaultForegroundQueryIntervalMillis,
    private val clockMillis: () -> Long = { System.nanoTime() / NanosPerMillisecond },
    private val isSaleAllowed: (() -> Boolean)? = null,
) : VitrinaKitPurchaseAdapter {
    /**
     * Creates a Google Play adapter backed by BillingClient 9.1.0.
     *
     * @param context Android context used only through its application context.
     * @param activityProvider Supplies a resumed activity only at launch time.
     */
    constructor(
        context: Context,
        activityProvider: GooglePlayActivityProvider,
    ) : this(activityProvider, context.applicationContext, null)

    /**
     * Enables guarded launches. A new sale requires a matching price from the latest store price
     * query, fresh Google Play eligibility and a live application check. Recovery is unaffected.
     *
     * @param context Android context used only through its application context.
     * @param activityProvider Supplies a resumed activity only at launch time.
     * @param isSaleAllowed Non-blocking main-thread check that the original sale is still allowed
     * for the same account, foreground session and current application policy.
     */
    constructor(
        context: Context,
        activityProvider: GooglePlayActivityProvider,
        isSaleAllowed: () -> Boolean,
    ) : this(activityProvider, context.applicationContext, isSaleAllowed)

    private constructor(
        provider: GooglePlayActivityProvider,
        application: Context,
        guard: (() -> Boolean)?,
    ) : this(
        packageName = application.packageName,
        activityHandleProvider = { provider.currentActivity()?.let(::BillingActivityHandle) },
        gatewayFactory = { RealGooglePlayBillingGateway(context = application) },
        isSaleAllowed = guard,
    )

    /** Google Play capability registered with the provider-neutral core. */
    override val capability: VitrinaKitPurchaseCapability = VitrinaKitPurchaseCapability.GOOGLE_PLAY

    private val recoveryStateLock = Any()
    private val proofFingerprints = WeakHashMap<ru.vitrina.sdk.purchase.VitrinaKitProviderProof, String>()
    private val acceptedProofFingerprints = mutableSetOf<String>()
    private var lastForegroundQuery: ForegroundQuery? = null
    private var activeWaiter: ActivePurchaseWaiter? = null
    private var billingResources: BillingResources? = createResources()

    /**
     * Reads Google Play's current billing configuration without opening UI or storing the result.
     * Returns [VitrinaKitPurchaseCapability.YOOKASSA_HOSTED] for Russia,
     * [VitrinaKitPurchaseCapability.GOOGLE_PLAY] for other valid ISO markets, or `null` when
     * unavailable, superseded or timed out. Cancellation propagates. This does not change the
     * registered adapter or authorize a sale.
     */
    suspend fun resolveBillingCapability(): VitrinaKitPurchaseCapability? =
        resources().resolveCurrentCapability()

    private suspend fun BillingResources.resolveCurrentCapability(): VitrinaKitPurchaseCapability? {
        val request = synchronized(recoveryStateLock) {
            if (billingResources !== this) return null
            ++configRevision
        }
        var result: VitrinaKitPurchaseCapability? = null
        try {
            result = connection.resolveBillingCapability()
        } finally {
            synchronized(recoveryStateLock) {
                if (configRevision == request && result != VitrinaKitPurchaseCapability.GOOGLE_PLAY) {
                    invalidatePrices()
                }
            }
        }
        return synchronized(recoveryStateLock) {
            result.takeIf { billingResources === this && configRevision == request }
        }
    }

    /** Returns recurring base-plan prices verbatim, without launching billing UI. */
    override suspend fun queryStorePrices(
        products: List<VitrinaKitStoreProductRef>,
    ): VitrinaKitStorePriceQuery = resources().queryPrices(products)

    private suspend fun BillingResources.queryPrices(
        products: List<VitrinaKitStoreProductRef>,
    ): VitrinaKitStorePriceQuery = presentationMutex.withLock {
        val revision = synchronized(recoveryStateLock) {
            if (billingResources !== this) return@withLock priceFailure(BillingResponseCode.SERVICE_DISCONNECTED)
            invalidatePrices()
            priceRevision
        }
        val prices = buildMap {
            for ((productId, references) in products.groupBy { it.productId }) {
                val result = connection.queryProductDetails(productId = productId)
                if (result.responseCode != BillingResponseCode.OK) {
                    return@withLock priceFailure(result.responseCode)
                }
                val product = result.values.singleOrNull { it.productId == productId } ?: continue
                for (reference in references) {
                    val basePlanId = reference.priceId ?: continue
                    val offer = selectBasePlanOffer(product = product, basePlanId = basePlanId) ?: continue
                    val price = offer.price ?: continue
                    if (isSaleAllowed != null && !offer.hasUsablePrice()) continue
                    put(reference, price)
                }
            }
        }
        synchronized(recoveryStateLock) {
            if (billingResources !== this || (isSaleAllowed != null && priceRevision != revision)) {
                return@withLock priceFailure(BillingResponseCode.SERVICE_DISCONNECTED)
            }
            if (isSaleAllowed != null) quotedPrices = prices
        }
        VitrinaKitStorePriceQuery.Priced(prices)
    }

    private fun priceFailure(responseCode: BillingResponseCode) = VitrinaKitStorePriceQuery.Failure(
        adapterError(responseCode, "Google Play store prices are unavailable."),
    )

    /** Presents a fresh server instruction or recovers an already visible matching purchase. */
    override suspend fun present(
        instruction: VitrinaKitPurchaseInstruction,
    ): VitrinaKitAdapterPurchaseResult = resources().presentPurchase(instruction)

    private suspend fun BillingResources.presentPurchase(
        instruction: VitrinaKitPurchaseInstruction,
    ): VitrinaKitAdapterPurchaseResult = presentationMutex.withLock {
        validateInstruction(instruction)?.let { failure -> return@withLock failure }
        if (synchronized(recoveryStateLock) { billingResources !== this }) return@withLock disconnected()
        recoverForInstruction(instruction, connection = connection)?.let { recovered -> return@withLock recovered }

        val productResult = connection.queryProductDetails(productId = instruction.productId)
        if (productResult.responseCode != BillingResponseCode.OK) {
            return@withLock failure(
                responseCode = productResult.responseCode,
                message = "Google Play product details are unavailable.",
            )
        }
        val product = productResult.values.singleOrNull { details ->
            details.productId == instruction.productId
        } ?: return@withLock failure(
            responseCode = BillingResponseCode.ITEM_UNAVAILABLE,
            message = "The Google Play product does not match the purchase instruction.",
        )
        val basePlanId = instruction.priceId
            ?: return@withLock failure(
                responseCode = BillingResponseCode.DEVELOPER_ERROR,
                message = "The Google Play base plan is missing.",
            )
        val offer = selectBasePlanOffer(product = product, basePlanId = basePlanId)
            ?: return@withLock failure(
                responseCode = BillingResponseCode.DEVELOPER_ERROR,
                message = "The Google Play base plan is unavailable or ambiguous.",
            )

        if (isSaleAllowed != null) {
            val ref = VitrinaKitStoreProductRef(instruction.productId, basePlanId)
            synchronized(recoveryStateLock) {
                if (!offer.hasUsablePrice() || quotedPrices[ref] != offer.price) {
                    invalidatePrices()
                    return@withLock failure(
                        responseCode = BillingResponseCode.ITEM_UNAVAILABLE,
                        message = "The Google Play price is unavailable or has changed.",
                    )
                }
            }
        }

        val waiter = ActivePurchaseWaiter(
            attemptReference = instruction.attemptReference,
            productId = instruction.productId,
            result = CompletableDeferred(),
            emptyOkCallback = CompletableDeferred(),
        )
        synchronized(recoveryStateLock) {
            if (billingResources !== this) return@withLock disconnected()
            activeWaiter = waiter
        }
        try {
            val launchCode = launchBillingFlow(
                waiter = waiter,
                request = BillingFlowRequest(
                    details = product.details,
                    productId = instruction.productId,
                    offerToken = offer.offerToken,
                    obfuscatedAccountId = instruction.accountBinding,
                    obfuscatedProfileId = instruction.accountBinding,
                ),
            ) ?: return@withLock failure(
                responseCode = BillingResponseCode.SERVICE_UNAVAILABLE,
                message = "No foreground activity is available for Google Play Billing.",
            )

            if (launchCode != BillingResponseCode.OK) {
                if (launchCode == BillingResponseCode.ITEM_ALREADY_OWNED) {
                    recoverForInstruction(instruction, connection = connection)?.let { return@withLock it }
                }
                return@withLock mapResponse(
                    responseCode = launchCode,
                    instruction = instruction,
                )
            }

            val update = awaitPurchaseUpdate(waiter)
            if (update == null) {
                return@withLock failure(
                    responseCode = BillingResponseCode.ERROR,
                    message = "Google Play did not return a matching purchase in time.",
                )
            }
            mapUpdate(update = update, instruction = instruction)
        } finally {
            clearWaiter(waiter)
        }
    }

    /** Queries every purchased subscription visible to the current Play account for restore. */
    override suspend fun queryRestorablePurchases(): List<VitrinaKitRestorablePurchase> {
        val query = resources().connection.queryPurchases()
        if (query.responseCode != BillingResponseCode.OK) {
            throw VitrinaKitPurchaseAdapterException(
                error = adapterError(
                    responseCode = query.responseCode,
                    message = "Google Play purchase recovery is unavailable.",
                ),
            )
        }
        val purchases = deduplicateQueried(
            queried = query.values,
            includeStates = setOf(BillingPurchaseState.PURCHASED),
        )
        return purchases.map { purchase -> purchase.toRestorablePurchase(proof = proofFor(purchase)) }
    }

    /** Queries Play for an interrupted attempt without relaunching billing UI. */
    override suspend fun resume(
        instruction: VitrinaKitPurchaseInstruction,
        resumeData: VitrinaKitPurchaseResumeData,
    ): VitrinaKitAdapterPurchaseResult {
        validateInstruction(instruction)?.let { failure -> return failure }
        if (resumeData.value != instruction.attemptReference) {
            return failure(
                responseCode = BillingResponseCode.DEVELOPER_ERROR,
                message = "The Google Play resume state does not match the purchase attempt.",
            )
        }
        return recoverForInstruction(instruction) ?: failure(
            responseCode = BillingResponseCode.ITEM_UNAVAILABLE,
            message = "The Google Play purchase is not visible for recovery.",
        )
    }

    /** Queries Play for one core-tracked attempt without launching billing UI. */
    override suspend fun recover(
        instruction: VitrinaKitPurchaseInstruction,
        resumeData: VitrinaKitPurchaseResumeData?,
    ): VitrinaKitAdapterPurchaseResult? {
        validateInstruction(instruction)?.let { failure -> return failure }
        if (resumeData != null && resumeData.value != instruction.attemptReference) {
            return failure(
                responseCode = BillingResponseCode.DEVELOPER_ERROR,
                message = "The Google Play resume state does not match the purchase attempt.",
            )
        }
        val now = clockMillis()
        val throttled = synchronized(recoveryStateLock) {
            lastForegroundQuery?.let { query ->
                query.attemptReference == instruction.attemptReference &&
                    now - query.timestampMillis < foregroundQueryIntervalMillis
            } ?: false
        }
        if (throttled) {
            return null
        }
        val recovered = recoverForInstruction(
            instruction = instruction,
            completeActiveWaiter = true,
        )
        if (recovered !is VitrinaKitAdapterPurchaseResult.Failure) {
            synchronized(recoveryStateLock) {
                lastForegroundQuery = ForegroundQuery(
                    attemptReference = instruction.attemptReference,
                    timestampMillis = now,
                )
            }
        }
        return recovered
    }

    /** Suppresses a token fingerprint after core reports server acceptance of its proof. */
    override fun onProofAccepted(proof: ru.vitrina.sdk.purchase.VitrinaKitProviderProof) {
        synchronized(recoveryStateLock) {
            val fingerprint = proofFingerprints.remove(proof) ?: return
            acceptedProofFingerprints += fingerprint
            proofFingerprints.entries.removeAll { entry -> entry.value == fingerprint }
        }
    }

    /** Disconnects current BillingClient resources; the next operation initializes a fresh client. */
    override fun close() {
        val (waiter, resources) = synchronized(recoveryStateLock) {
            proofFingerprints.clear()
            acceptedProofFingerprints.clear()
            lastForegroundQuery = null
            val waiter = activeWaiter.also { activeWaiter = null }
            val resources = billingResources.also { billingResources = null }
            resources?.invalidatePrices()
            waiter to resources
        }
        waiter?.result?.complete(
            BillingPurchaseUpdate(
                responseCode = BillingResponseCode.SERVICE_DISCONNECTED,
                purchases = emptyList(),
            ),
        )
        resources?.gateway?.setPurchaseUpdateListener(null)
        resources?.connection?.close()
    }

    private suspend fun recoverForInstruction(
        instruction: VitrinaKitPurchaseInstruction,
        completeActiveWaiter: Boolean = false,
        connection: BillingClientConnection = resources().connection,
    ): VitrinaKitAdapterPurchaseResult? {
        val claimedWaiter = if (completeActiveWaiter) {
            synchronized(recoveryStateLock) {
                activeWaiter?.takeIf { waiter ->
                    waiter.attemptReference == instruction.attemptReference &&
                        waiter.productId == instruction.productId
                }
            }
        } else {
            null
        }
        val query = connection.queryPurchases()
        if (query.responseCode != BillingResponseCode.OK) {
            return failure(
                responseCode = query.responseCode,
                message = "Google Play purchase recovery is unavailable.",
            )
        }
        val waiterMatches = claimedWaiter?.let { waiter ->
            query.values
                .filter { purchase -> waiter.productId in purchase.productIds && !isAccepted(purchase) }
                .distinctBy { purchase -> purchase.purchaseToken }
        }.orEmpty()
        if (claimedWaiter != null && waiterMatches.isNotEmpty()) {
            if (deliverRecoveredToPresentation(waiter = claimedWaiter, purchases = waiterMatches)) {
                return null
            }
        }
        val matching = deduplicateQueried(
            queried = query.values,
            includeStates = setOf(BillingPurchaseState.PURCHASED, BillingPurchaseState.PENDING),
        ).filter { purchase -> instruction.productId in purchase.productIds }
        val purchased = matching.singleOrNull { purchase ->
            purchase.state == BillingPurchaseState.PURCHASED
        }
        if (purchased != null) {
            return VitrinaKitAdapterPurchaseResult.ProofReady(proof = proofFor(purchased))
        }
        if (matching.any { purchase -> purchase.state == BillingPurchaseState.PENDING }) {
            return pending(instruction)
        }
        return null
    }

    private suspend fun deliverRecoveredToPresentation(
        waiter: ActivePurchaseWaiter,
        purchases: List<BillingPurchase>,
    ): Boolean {
        val update = BillingPurchaseUpdate(
            responseCode = BillingResponseCode.OK,
            purchases = purchases,
        )
        if (waiter.result.complete(update)) {
            return true
        }
        val completed = runCatching { waiter.result.await() }.getOrElse {
            currentCoroutineContext().ensureActive()
            return false
        }
        if (completed.responseCode != BillingResponseCode.OK) {
            return false
        }
        return completed.purchases.any { completedPurchase ->
            purchases.any { recoveredPurchase ->
                completedPurchase.purchaseToken == recoveredPurchase.purchaseToken &&
                    completedPurchase.state.owns(recovered = recoveredPurchase.state)
            }
        }
    }

    private fun deduplicateQueried(
        queried: List<BillingPurchase>,
        includeStates: Set<BillingPurchaseState>,
    ): List<BillingPurchase> = synchronized(recoveryStateLock) {
        queried
            .filter { purchase -> purchase.state in includeStates }
            .filterNot(::isAccepted)
            .distinctBy { purchase -> purchase.purchaseToken }
    }

    private fun handlePurchaseUpdate(source: BillingResources, update: BillingPurchaseUpdate) {
        val waiter = synchronized(recoveryStateLock) {
            if (billingResources !== source) return
            if (update.responseCode == BillingResponseCode.SERVICE_DISCONNECTED) {
                source.configRevision++
                source.invalidatePrices()
            }
            activeWaiter
        } ?: return
        if (waiter.result.isCompleted) {
            return
        }
        if (update.responseCode != BillingResponseCode.OK) {
            waiter.result.complete(update)
            return
        }
        if (update.purchases.isEmpty()) {
            waiter.emptyOkCallback.complete(Unit)
            return
        }
        val matching = update.purchases
            .filter { purchase -> waiter.productId in purchase.productIds && !isAccepted(purchase) }
            .distinctBy { purchase -> purchase.purchaseToken }
        if (matching.isNotEmpty()) {
            waiter.result.complete(
                BillingPurchaseUpdate(
                    responseCode = BillingResponseCode.OK,
                    purchases = matching,
                ),
            )
        }
    }

    private fun mapUpdate(
        update: BillingPurchaseUpdate,
        instruction: VitrinaKitPurchaseInstruction,
    ): VitrinaKitAdapterPurchaseResult {
        if (update.responseCode != BillingResponseCode.OK) {
            return mapResponse(responseCode = update.responseCode, instruction = instruction)
        }
        val matching = update.purchases
            .filter { purchase -> instruction.productId in purchase.productIds && !isAccepted(purchase) }
            .distinctBy { purchase -> purchase.purchaseToken }
        val purchased = matching.singleOrNull { purchase ->
            purchase.state == BillingPurchaseState.PURCHASED
        }
        if (purchased != null) {
            return VitrinaKitAdapterPurchaseResult.ProofReady(proof = proofFor(purchased))
        }
        if (matching.any { purchase -> purchase.state == BillingPurchaseState.PENDING }) {
            return pending(instruction)
        }
        return failure(
            responseCode = BillingResponseCode.ERROR,
            message = "Google Play returned no completed or pending purchase.",
        )
    }

    private fun mapResponse(
        responseCode: BillingResponseCode,
        instruction: VitrinaKitPurchaseInstruction,
    ): VitrinaKitAdapterPurchaseResult = when (responseCode) {
        BillingResponseCode.USER_CANCELED -> VitrinaKitAdapterPurchaseResult.Cancelled
        BillingResponseCode.OK -> pending(instruction)
        else -> failure(
            responseCode = responseCode,
            message = "Google Play Billing could not complete the purchase.",
        )
    }

    private fun validateInstruction(
        instruction: VitrinaKitPurchaseInstruction,
    ): VitrinaKitAdapterPurchaseResult.Failure? {
        if (instruction.packageName != packageName) {
            return failure(
                responseCode = BillingResponseCode.DEVELOPER_ERROR,
                message = "The Google Play package does not match this application.",
            )
        }
        if (
            instruction.productId.isBlank() ||
            instruction.priceId.isNullOrBlank() ||
            instruction.accountBinding.isBlank()
        ) {
            return failure(
                responseCode = BillingResponseCode.DEVELOPER_ERROR,
                message = "The Google Play purchase instruction is incomplete.",
            )
        }
        return null
    }

    private fun selectBasePlanOffer(product: BillingProduct, basePlanId: String): BillingOffer? =
        product.offers.singleOrNull { offer ->
            offer.basePlanId == basePlanId && offer.offerId == null
        }

    private fun pending(instruction: VitrinaKitPurchaseInstruction): VitrinaKitAdapterPurchaseResult.Pending =
        VitrinaKitAdapterPurchaseResult.Pending(
            resumeData = VitrinaKitPurchaseResumeData(instruction.attemptReference),
        )

    private fun failure(
        responseCode: BillingResponseCode,
        message: String,
    ): VitrinaKitAdapterPurchaseResult.Failure = VitrinaKitAdapterPurchaseResult.Failure(
        error = adapterError(responseCode = responseCode, message = message),
    )

    private fun adapterError(
        responseCode: BillingResponseCode,
        message: String,
    ): VitrinaKitAdapterError = VitrinaKitAdapterError(
            message = message,
            retryable = responseCode.isRetryable(),
            supportReference = "GPB-${responseCode.providerCode}",
    )

    private fun clearWaiter(waiter: ActivePurchaseWaiter) {
        synchronized(recoveryStateLock) {
            if (activeWaiter === waiter) {
                activeWaiter = null
            }
        }
        waiter.result.cancel()
        waiter.emptyOkCallback.cancel()
    }

    private suspend fun awaitPurchaseUpdate(waiter: ActivePurchaseWaiter): BillingPurchaseUpdate? =
        when (
            val firstSignal = select<PurchaseWaitSignal> {
                waiter.result.onAwait { update -> PurchaseWaitSignal.Update(update) }
                waiter.emptyOkCallback.onAwait { PurchaseWaitSignal.EmptyOk }
            }
        ) {
            is PurchaseWaitSignal.Update -> firstSignal.update
            PurchaseWaitSignal.EmptyOk -> withTimeoutOrNull(emptyCallbackTimeoutMillis) {
                waiter.result.await()
            }
        }

    private fun proofFor(purchase: BillingPurchase): ru.vitrina.sdk.purchase.VitrinaKitProviderProof {
        val proof = purchase.toProof()
        synchronized(recoveryStateLock) {
            proofFingerprints[proof] = tokenFingerprint(purchase.purchaseToken)
        }
        return proof
    }

    private fun isAccepted(purchase: BillingPurchase): Boolean = synchronized(recoveryStateLock) {
        tokenFingerprint(purchase.purchaseToken) in acceptedProofFingerprints
    }

    private fun disconnected() = failure(
        responseCode = BillingResponseCode.SERVICE_DISCONNECTED,
        message = "The Google Play connection has changed.",
    )

    private suspend fun BillingResources.launchBillingFlow(
        waiter: ActivePurchaseWaiter,
        request: BillingFlowRequest,
    ): BillingResponseCode? = withContext(launchDispatcher) {
        val guard = isSaleAllowed
        val eligible = guard == null || resolveCurrentCapability() == VitrinaKitPurchaseCapability.GOOGLE_PLAY
        val activity = if (eligible) activityHandleProvider() else null
        val allowed = eligible && (guard == null || guard.allowsLaunch())
        val context = currentCoroutineContext()
        // The last identity check and the synchronous launch must be atomic with respect to close().
        synchronized(recoveryStateLock) {
            context.ensureActive()
            when {
                billingResources !== this@launchBillingFlow || activeWaiter !== waiter ->
                    BillingResponseCode.SERVICE_DISCONNECTED
                waiter.result.isCompleted -> BillingResponseCode.OK
                !allowed || (guard != null && quotedPrices.isEmpty()) -> {
                    invalidatePrices()
                    BillingResponseCode.BILLING_UNAVAILABLE
                }
                activity == null -> null
                else -> connection.launch(activity = activity, request = request)
            }
        }
    }

    private fun (() -> Boolean).allowsLaunch(): Boolean = try {
        invoke()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: RuntimeException) {
        false
    }

    private fun resources(): BillingResources = synchronized(recoveryStateLock) {
        billingResources ?: createResources().also { created -> billingResources = created }
    }

    private fun createResources(): BillingResources {
        val resources = BillingResources(gatewayFactory())
        resources.gateway.setPurchaseUpdateListener { update -> handlePurchaseUpdate(resources, update) }
        return resources
    }

    private companion object {
        const val DefaultEmptyCallbackTimeoutMillis = 30_000L
        const val DefaultForegroundQueryIntervalMillis = 30_000L
    }
}

private data class ActivePurchaseWaiter(
    val attemptReference: String,
    val productId: String,
    val result: CompletableDeferred<BillingPurchaseUpdate>,
    val emptyOkCallback: CompletableDeferred<Unit>,
)

private sealed interface PurchaseWaitSignal {
    data class Update(val update: BillingPurchaseUpdate) : PurchaseWaitSignal

    data object EmptyOk : PurchaseWaitSignal
}

private class BillingResources(val gateway: GooglePlayBillingGateway) {
    val connection = BillingClientConnection(gateway)
    val presentationMutex = Mutex()

    // Protected by recoveryStateLock. No provider configuration or native product details are cached.
    var configRevision = 0L
    var priceRevision = 0L
    var quotedPrices = emptyMap<VitrinaKitStoreProductRef, VitrinaKitStorePrice>()

    fun invalidatePrices() {
        priceRevision++
        quotedPrices = emptyMap()
    }
}

private fun BillingOffer.hasUsablePrice(): Boolean =
    offerToken.isNotBlank() && price != null && price.formattedPrice.isNotBlank() &&
        price.currencyCode.isNotBlank() && price.amountMicros > 0

private data class ForegroundQuery(
    val attemptReference: String,
    val timestampMillis: Long,
)

private fun BillingPurchaseState.owns(recovered: BillingPurchaseState): Boolean = when (this) {
    BillingPurchaseState.PURCHASED ->
        recovered == BillingPurchaseState.PURCHASED || recovered == BillingPurchaseState.PENDING

    BillingPurchaseState.PENDING -> recovered == BillingPurchaseState.PENDING
    BillingPurchaseState.UNSPECIFIED -> false
}

private fun BillingResponseCode.isRetryable(): Boolean = when (this) {
    BillingResponseCode.SERVICE_TIMEOUT,
    BillingResponseCode.SERVICE_DISCONNECTED,
    BillingResponseCode.SERVICE_UNAVAILABLE,
    BillingResponseCode.ERROR,
    BillingResponseCode.NETWORK_ERROR,
    BillingResponseCode.UNKNOWN,
    -> true

    else -> false
}

private fun tokenFingerprint(token: String): String = MessageDigest.getInstance("SHA-256")
    .digest(token.encodeToByteArray())
    .joinToString(separator = "") { byte ->
        (byte.toInt() and UnsignedByteMask).toString(radix = HexRadix).padStart(2, '0')
    }

private const val UnsignedByteMask = 0xff
private const val HexRadix = 16
private const val NanosPerMillisecond = 1_000_000L
