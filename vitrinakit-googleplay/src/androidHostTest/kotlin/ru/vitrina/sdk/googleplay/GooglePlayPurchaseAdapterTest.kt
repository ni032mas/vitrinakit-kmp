@file:OptIn(
    kotlinx.coroutines.ExperimentalCoroutinesApi::class,
    ru.vitrina.sdk.purchase.VitrinaKitPurchaseAdapterApi::class,
)

package ru.vitrina.sdk.googleplay

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import java.util.concurrent.Executors
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.coroutines.CoroutineContext
import ru.vitrina.sdk.purchase.VitrinaKitAdapterPurchaseResult
import ru.vitrina.sdk.purchase.VitrinaKitPurchaseCapability
import ru.vitrina.sdk.purchase.VitrinaKitPurchaseCapability.GOOGLE_PLAY
import ru.vitrina.sdk.purchase.VitrinaKitPurchaseCapability.YOOKASSA_HOSTED
import ru.vitrina.sdk.purchase.VitrinaKitPurchaseInstruction
import ru.vitrina.sdk.purchase.VitrinaKitPurchaseResumeData
import ru.vitrina.sdk.purchase.VitrinaKitStorePrice
import ru.vitrina.sdk.purchase.VitrinaKitStorePriceQuery
import ru.vitrina.sdk.purchase.VitrinaKitStoreProductRef
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GooglePlayPurchaseAdapterTest {
    @Test
    fun onlySuccessfulOfficialMarketCodesResolve() {
        assertEquals(YOOKASSA_HOSTED, billingCapability(BillingResponseCode.OK, "RU"))
        for (market in listOf("CA", "JP", "BR", "GB")) {
            assertEquals(GOOGLE_PLAY, billingCapability(BillingResponseCode.OK, market))
        }
        for (invalid in listOf(null, "", " ", "ru", "Ru", " US", "RU ", "RUS", "ZZ", "XX", "12")) {
            assertNull(billingCapability(BillingResponseCode.OK, invalid))
        }
        for (error in BillingResponseCode.entries.filterNot { it == BillingResponseCode.OK }) {
            assertNull(billingCapability(error, "RU"))
            assertNull(billingCapability(error, "US"))
        }
    }

    @Test
    fun configurationIsFreshAndTimeoutOrProviderErrorNeverReusesAnEarlierDecision() = runTest {
        val gateway = FakeBillingGateway(emptyList())
        val adapter = adapter(gateway)
        var calls = 0
        gateway.config = {
            when (++calls) {
                1 -> GOOGLE_PLAY
                2 -> awaitCancellation()
                3 -> error("Unavailable")
                else -> YOOKASSA_HOSTED
            }
        }

        assertEquals(GOOGLE_PLAY, adapter.resolveBillingCapability())
        assertNull(adapter.resolveBillingCapability())
        assertTrue(testScheduler.currentTime in 1..10_000L)
        assertNull(adapter.resolveBillingCapability())
        assertEquals(YOOKASSA_HOSTED, adapter.resolveBillingCapability())
        assertEquals(GOOGLE_PLAY, adapter.capability)
        assertEquals(4, calls)
        assertTrue(gateway.launches.isEmpty())
    }

    @Test
    fun failedSetupDoesNotRetryForConfigurationOrRequestItOnADisconnectedClient() = runTest {
        val gateway = FakeBillingGateway(
            products = emptyList(),
            connectCodes = ArrayDeque(listOf(BillingResponseCode.SERVICE_DISCONNECTED, BillingResponseCode.OK)),
        )
        val adapter = adapter(gateway)
        assertNull(adapter.resolveBillingCapability())
        gateway.config = { GOOGLE_PLAY }
        assertEquals(GOOGLE_PLAY, adapter.resolveBillingCapability())
    }

    @Test
    fun cancelledConfigurationPropagatesAndDoesNotBlockRecovery() = runTest {
        val gateway = FakeBillingGateway(emptyList())
        gateway.purchases = listOf(purchasedPurchase(TOKEN_ONE))
        gateway.config = { awaitCancellation() }
        val adapter = adapter(gateway)
        var returned = false
        val lookup = async {
            adapter.resolveBillingCapability()
            returned = true
        }
        runCurrent()
        assertEquals(TOKEN_ONE, proofValue(adapter.queryRestorablePurchases().single()))
        lookup.cancelAndJoin()
        assertFalse(returned)
        assertEquals(0L, testScheduler.currentTime)
    }

    @Test
    fun supersededOrClosedConfigurationCannotReturnAStaleCapability() = runTest {
        val first = FakeBillingGateway(emptyList())
        val next = FakeBillingGateway(emptyList())
        val gateways = ArrayDeque(listOf(first, next))
        val adapter = GooglePlayPurchaseAdapter(
            packageName = PACKAGE_NAME,
            activityHandleProvider = { null },
            gatewayFactory = { gateways.removeFirst() },
            launchDispatcher = StandardTestDispatcher(testScheduler),
        )
        val stale = CompletableDeferred<VitrinaKitPurchaseCapability>()
        first.config = { stale.await() }
        val old = async { adapter.resolveBillingCapability() }
        runCurrent()
        first.config = { YOOKASSA_HOSTED }
        assertEquals(YOOKASSA_HOSTED, adapter.resolveBillingCapability())
        stale.complete(GOOGLE_PLAY)
        assertNull(old.await())

        val pending = CompletableDeferred<VitrinaKitPurchaseCapability>()
        first.config = { pending.await() }
        val closed = async { adapter.resolveBillingCapability() }
        runCurrent()
        adapter.close()
        next.config = { GOOGLE_PLAY }
        assertEquals(GOOGLE_PLAY, adapter.resolveBillingCapability())
        pending.complete(YOOKASSA_HOSTED)
        assertNull(closed.await())
    }

    @Test
    fun guardedLaunchRechecksAfterPriceRefreshAndKeepsPendingWhenPolicyChangesAfterLaunch() = runTest {
        val gateway = FakeBillingGateway(listOf(pricedProduct()))
        var allowed = true
        var priceQueriesAtConfig = -1
        gateway.config = {
            priceQueriesAtConfig = gateway.productQueries.size
            GOOGLE_PLAY
        }
        val adapter = guardedAdapter(gateway) { allowed }
        assertEquals(GOOGLE_PLAY, adapter.resolveBillingCapability())
        adapter.queryStorePrices(listOf(storeRef()))
        val purchase = async { adapter.present(instruction()) }
        runCurrent()
        assertEquals(2, priceQueriesAtConfig)
        assertEquals("base-token", gateway.launches.single().offerToken)
        allowed = false
        gateway.emit(BillingPurchaseUpdate(BillingResponseCode.OK, listOf(pending(TOKEN_ONE))))
        assertIs<VitrinaKitAdapterPurchaseResult.Pending>(purchase.await())
    }

    @Test
    fun changedUnknownOrTimedOutLaunchConfigurationBlocksSaleAndInvalidatesPrices() = runTest {
        val denied: List<suspend () -> VitrinaKitPurchaseCapability?> = listOf(
            { YOOKASSA_HOSTED }, { null }, { awaitCancellation() }, { error("Unavailable") },
        )
        for (decision in denied) {
            val gateway = FakeBillingGateway(listOf(pricedProduct()), launchCode = BillingResponseCode.USER_CANCELED)
            val adapter = guardedAdapter(gateway)
            gateway.config = { GOOGLE_PLAY }
            assertEquals(GOOGLE_PLAY, adapter.resolveBillingCapability())
            adapter.queryStorePrices(listOf(storeRef()))
            gateway.config = decision
            assertIs<VitrinaKitAdapterPurchaseResult.Failure>(adapter.present(instruction()))
            gateway.config = { GOOGLE_PLAY }
            assertEquals(GOOGLE_PLAY, adapter.resolveBillingCapability())
            assertIs<VitrinaKitAdapterPurchaseResult.Failure>(adapter.present(instruction()))
            assertTrue(gateway.launches.isEmpty())
        }
    }

    @Test
    fun priceQueryFinishingAfterMarketChangeCannotRestoreTheOldPrice() = runTest {
        val gateway = FakeBillingGateway(listOf(pricedProduct()), launchCode = BillingResponseCode.USER_CANCELED)
        val adapter = guardedAdapter(gateway)
        val release = CompletableDeferred<Unit>()
        gateway.beforeProductQuery = { release.await() }
        val prices = async { adapter.queryStorePrices(listOf(storeRef())) }
        runCurrent()
        gateway.config = { YOOKASSA_HOSTED }
        assertEquals(YOOKASSA_HOSTED, adapter.resolveBillingCapability())
        gateway.config = { GOOGLE_PLAY }
        assertEquals(GOOGLE_PLAY, adapter.resolveBillingCapability())
        release.complete(Unit)
        assertIs<VitrinaKitStorePriceQuery.Failure>(prices.await())
        assertIs<VitrinaKitAdapterPurchaseResult.Failure>(adapter.present(instruction()))
        assertTrue(gateway.launches.isEmpty())
    }

    @Test
    fun guardedLaunchRequiresTheSameUsablePriceForTheExactBasePlan() = runTest {
        val product = pricedProduct()
        val offer = product.offers.single()
        val gateway = FakeBillingGateway(listOf(product), launchCode = BillingResponseCode.USER_CANCELED)
        gateway.config = { GOOGLE_PLAY }
        val adapter = guardedAdapter(gateway)
        assertIs<VitrinaKitAdapterPurchaseResult.Failure>(adapter.present(instruction()))
        for (changed in listOf(
            offer.copy(price = null),
            offer.copy(price = VitrinaKitStorePrice("\$4.99", 4_990_000L, "CAD")),
            offer.copy(price = VitrinaKitStorePrice("\$5.99", 5_990_000L, "USD")),
            offer.copy(offerToken = ""),
            offer.copy(basePlanId = "yearly"),
        )) {
            gateway.products = listOf(product)
            adapter.queryStorePrices(listOf(storeRef()))
            gateway.products = listOf(product.copy(offers = listOf(changed)))
            assertIs<VitrinaKitAdapterPurchaseResult.Failure>(adapter.present(instruction()))
        }
        assertTrue(gateway.launches.isEmpty())
    }

    @Test
    fun livePolicyIsCheckedAfterConfigurationEvenWhenThePriceAndMarketStillMatch() = runTest {
        val gateway = FakeBillingGateway(listOf(pricedProduct()), launchCode = BillingResponseCode.USER_CANCELED)
        var allowed = true
        val adapter = guardedAdapter(gateway) { allowed }
        val release = CompletableDeferred<Unit>()
        gateway.config = { release.await(); GOOGLE_PLAY }
        adapter.queryStorePrices(listOf(storeRef()))
        val purchase = async { adapter.present(instruction()) }
        runCurrent()
        allowed = false
        release.complete(Unit)
        assertIs<VitrinaKitAdapterPurchaseResult.Failure>(purchase.await())
        assertTrue(gateway.launches.isEmpty())
    }

    @Test
    fun cancellationDuringLaunchConfigurationDoesNotStartBillingOrPreventRecovery() = runTest {
        val gateway = FakeBillingGateway(listOf(pricedProduct()))
        val adapter = guardedAdapter(gateway)
        val entered = CompletableDeferred<Unit>()
        gateway.config = {
            entered.complete(Unit)
            awaitCancellation()
        }
        adapter.queryStorePrices(listOf(storeRef()))
        val purchase = async { adapter.present(instruction()) }
        entered.await()
        purchase.cancelAndJoin()
        gateway.purchases = listOf(purchasedPurchase(TOKEN_ONE))
        assertIs<VitrinaKitAdapterPurchaseResult.ProofReady>(adapter.recover(instruction(), null))
        assertTrue(gateway.launches.isEmpty())
    }

    @Test
    fun disconnectDuringLaunchConfigurationRejectsALatePositiveAnswerAndClearsPrices() = runTest {
        val gateway = FakeBillingGateway(listOf(pricedProduct()), launchCode = BillingResponseCode.USER_CANCELED)
        val adapter = guardedAdapter(gateway)
        val release = CompletableDeferred<Unit>()
        gateway.config = { release.await(); GOOGLE_PLAY }
        adapter.queryStorePrices(listOf(storeRef()))
        val purchase = async { adapter.present(instruction()) }
        runCurrent()
        gateway.emit(BillingPurchaseUpdate(BillingResponseCode.SERVICE_DISCONNECTED, emptyList()))
        release.complete(Unit)
        assertIs<VitrinaKitAdapterPurchaseResult.Failure>(purchase.await())
        assertIs<VitrinaKitAdapterPurchaseResult.Failure>(adapter.present(instruction()))
        assertTrue(gateway.launches.isEmpty())
    }

    @Test
    fun closeAtTheLastPolicyCheckCannotLaunchOrReuseAPriceOnTheNextClient() = runTest {
        val first = FakeBillingGateway(listOf(pricedProduct()), launchCode = BillingResponseCode.USER_CANCELED)
        val next = FakeBillingGateway(listOf(pricedProduct()), launchCode = BillingResponseCode.USER_CANCELED)
        val gateways = ArrayDeque(listOf(first, next))
        first.config = { GOOGLE_PLAY }
        next.config = { GOOGLE_PLAY }
        lateinit var adapter: GooglePlayPurchaseAdapter
        adapter = GooglePlayPurchaseAdapter(
            packageName = PACKAGE_NAME,
            activityHandleProvider = { BillingActivityHandle(ActivityMarker) },
            gatewayFactory = { gateways.removeFirst() },
            launchDispatcher = StandardTestDispatcher(testScheduler),
            isSaleAllowed = {
                if (first.closeCount == 0) adapter.close()
                true
            },
        )
        adapter.queryStorePrices(listOf(storeRef()))
        assertIs<VitrinaKitAdapterPurchaseResult.Failure>(adapter.present(instruction()))
        assertTrue(first.launches.isEmpty())
        assertIs<VitrinaKitAdapterPurchaseResult.Failure>(adapter.present(instruction()))
        assertTrue(next.launches.isEmpty())
        adapter.queryStorePrices(listOf(storeRef()))
        assertIs<VitrinaKitAdapterPurchaseResult.Cancelled>(adapter.present(instruction()))
        assertEquals(1, next.launches.size)
    }

    @Test
    fun guardedRecoveryDoesNotNeedASalePolicyPriceOrBillingConfiguration() = runTest {
        val gateway = FakeBillingGateway(emptyList())
        val adapter = guardedAdapter(gateway) { throw AssertionError("Policy queried during recovery") }
        gateway.purchases = listOf(pendingPurchase(TOKEN_ONE))
        val pending = assertIs<VitrinaKitAdapterPurchaseResult.Pending>(adapter.present(instruction()))
        gateway.purchases = listOf(purchasedPurchase(TOKEN_ONE))
        assertIs<VitrinaKitAdapterPurchaseResult.ProofReady>(adapter.resume(instruction(), pending.resumeData))
        assertIs<VitrinaKitAdapterPurchaseResult.ProofReady>(adapter.recover(instruction(), pending.resumeData))
        assertEquals(TOKEN_ONE, proofValue(adapter.queryRestorablePurchases().single()))
        assertTrue(gateway.launches.isEmpty())
    }

    @Test
    fun recoveryDuringRecheckOwnsThePendingPurchaseEvenIfTheMarketChanges() = runTest {
        val gateway = FakeBillingGateway(listOf(pricedProduct()))
        val adapter = guardedAdapter(gateway)
        val release = CompletableDeferred<Unit>()
        gateway.config = { release.await(); YOOKASSA_HOSTED }
        adapter.queryStorePrices(listOf(storeRef()))
        val purchase = async { adapter.present(instruction()) }
        runCurrent()
        gateway.purchases = listOf(pendingPurchase(TOKEN_ONE))
        assertNull(adapter.recover(instruction(), null))
        release.complete(Unit)
        assertIs<VitrinaKitAdapterPurchaseResult.Pending>(purchase.await())
        assertTrue(gateway.launches.isEmpty())
    }

    private fun TestScope.guardedAdapter(
        gateway: FakeBillingGateway,
        allowed: () -> Boolean = { true },
    ) = GooglePlayPurchaseAdapter(
        packageName = PACKAGE_NAME,
        activityHandleProvider = { BillingActivityHandle(ActivityMarker) },
        gatewayFactory = { gateway },
        launchDispatcher = StandardTestDispatcher(testScheduler),
        isSaleAllowed = allowed,
    )

    @Test
    fun priceQueryCannotReplaceDetailsSelectedForPendingLaunch() = runTest {
        val gateway = FakeBillingGateway(products = listOf(pricedProduct()))
        val launchDispatcher = HoldingDispatcher()
        val adapter = GooglePlayPurchaseAdapter(
            packageName = PACKAGE_NAME,
            activityHandleProvider = { BillingActivityHandle(ActivityMarker) },
            gatewayFactory = { gateway },
            launchDispatcher = launchDispatcher,
        )
        val purchase = async { adapter.present(instruction()) }
        runCurrent()
        launchDispatcher.awaitDispatch()
        gateway.products = listOf(pricedProduct().let { product ->
            product.copy(offers = product.offers.map { it.copy(offerToken = "refreshed-token") })
        })
        val prices = async { adapter.queryStorePrices(listOf(storeRef())) }
        runCurrent()
        launchDispatcher.runAll()
        runCurrent()
        gateway.emit(purchased(TOKEN_ONE))

        assertIs<VitrinaKitAdapterPurchaseResult.ProofReady>(purchase.await())
        assertIs<VitrinaKitStorePriceQuery.Priced>(prices.await())
        adapter.close()
    }

    @Test
    fun basePlanPriceIsReturnedVerbatim() = runTest {
        val gateway = FakeBillingGateway(products = listOf(pricedProduct()))
        val result = assertIs<VitrinaKitStorePriceQuery.Priced>(
            adapter(gateway).queryStorePrices(listOf(storeRef())),
        )

        assertEquals(VitrinaKitStorePrice("\$4.99", 4_990_000L, "USD"), result.prices[storeRef()])
        assertTrue(gateway.launches.isEmpty())
    }

    @Test
    fun productMissingInPlayIsAbsentFromPrices() = runTest {
        val gateway = FakeBillingGateway(products = emptyList())
        val result = assertIs<VitrinaKitStorePriceQuery.Priced>(
            adapter(gateway).queryStorePrices(listOf(storeRef())),
        )

        assertEquals(emptyMap(), result.prices)
    }

    @Test
    fun promotionalOnlyBasePlanIsAbsentFromPrices() = runTest {
        val promotional = pricedProduct().let { product ->
            product.copy(offers = product.offers.map { it.copy(offerId = "intro") })
        }
        val result = assertIs<VitrinaKitStorePriceQuery.Priced>(
            adapter(FakeBillingGateway(products = listOf(promotional)))
                .queryStorePrices(listOf(storeRef())),
        )

        assertEquals(emptyMap(), result.prices)
    }

    @Test
    fun billingUnavailableReturnsRetryableFailure() = runTest {
        val gateway = FakeBillingGateway(
            products = listOf(pricedProduct()),
            connectCodes = ArrayDeque(listOf(BillingResponseCode.SERVICE_UNAVAILABLE)),
        )
        val result = assertIs<VitrinaKitStorePriceQuery.Failure>(
            adapter(gateway).queryStorePrices(listOf(storeRef())),
        )

        assertTrue(result.error.retryable)
        assertEquals("GPB-2", result.error.supportReference)
        assertTrue(gateway.productQueries.isEmpty())
    }

    @Test
    fun priceQueryReconnectsAfterServiceDisconnect() = runTest {
        val gateway = FakeBillingGateway(
            products = listOf(pricedProduct()),
            productQueryCodes = ArrayDeque(listOf(BillingResponseCode.SERVICE_DISCONNECTED, BillingResponseCode.OK)),
        )
        val result = assertIs<VitrinaKitStorePriceQuery.Priced>(
            adapter(gateway).queryStorePrices(listOf(storeRef())),
        )

        assertEquals(VitrinaKitStorePrice("\$4.99", 4_990_000L, "USD"), result.prices[storeRef()])
        assertEquals(2, gateway.connectCount)
    }

    @Test
    fun productDetailsAreQueriedOncePerProduct() = runTest {
        val yearly = VitrinaKitStoreProductRef(PRODUCT_ID, "yearly")
        val product = pricedProduct().let { product ->
            product.copy(
                offers = product.offers + product.offers.single().copy(
                    basePlanId = "yearly",
                    price = VitrinaKitStorePrice("\$49.99", 49_990_000L, "USD"),
                ),
            )
        }
        val gateway = FakeBillingGateway(products = listOf(product))
        val result = assertIs<VitrinaKitStorePriceQuery.Priced>(
            adapter(gateway).queryStorePrices(listOf(storeRef(), yearly, storeRef())),
        )

        assertEquals(VitrinaKitStorePrice("\$4.99", 4_990_000L, "USD"), result.prices[storeRef()])
        assertEquals(VitrinaKitStorePrice("\$49.99", 49_990_000L, "USD"), result.prices[yearly])
        assertEquals(listOf(PRODUCT_ID), gateway.productQueries)
    }

    @Test
    fun missingOrAmbiguousBasePlanDoesNotGuessAPrice() = runTest {
        val product = pricedProduct().let { it.copy(offers = it.offers + it.offers) }
        val result = assertIs<VitrinaKitStorePriceQuery.Priced>(
            adapter(FakeBillingGateway(products = listOf(product)))
                .queryStorePrices(listOf(storeRef(), VitrinaKitStoreProductRef(PRODUCT_ID, null))),
        )

        assertEquals(emptyMap(), result.prices)
    }

    private fun storeRef() = VitrinaKitStoreProductRef(PRODUCT_ID, BASE_PLAN_ID)

    private fun pricedProduct(): BillingProduct = BillingProduct(
        productId = PRODUCT_ID,
        offers = listOf(
            BillingOffer(
                basePlanId = BASE_PLAN_ID,
                offerId = null,
                offerToken = "base-token",
                price = VitrinaKitStorePrice("\$4.99", 4_990_000L, "USD"),
            ),
        ),
    )

    @Test
    fun backgroundCallerLooksUpActivityAndLaunchesOnConfiguredMainContext() = runTest {
        val mainExecutor = Executors.newSingleThreadExecutor { task ->
            Thread(task, "billing-main-test")
        }
        val mainDispatcher = mainExecutor.asCoroutineDispatcher()
        val activityLookupThreads = Channel<String>(capacity = Channel.UNLIMITED)
        val gateway = FakeBillingGateway(products = listOf(baseProduct()))
        val adapter = GooglePlayPurchaseAdapter(
            packageName = PACKAGE_NAME,
            activityHandleProvider = {
                activityLookupThreads.trySend(Thread.currentThread().name)
                BillingActivityHandle(ActivityMarker)
            },
            gatewayFactory = { gateway },
            launchDispatcher = mainDispatcher,
        )

        try {
            val cancelled = async(Dispatchers.Default) { adapter.present(instruction()) }
            assertTrue(activityLookupThreads.receive().startsWith("billing-main-test"))
            assertTrue(gateway.launchThreads.receive().startsWith("billing-main-test"))
            cancelled.cancelAndJoin()

            val completed = async(Dispatchers.Default) { adapter.present(instruction()) }
            assertTrue(activityLookupThreads.receive().startsWith("billing-main-test"))
            assertTrue(gateway.launchThreads.receive().startsWith("billing-main-test"))
            gateway.emit(purchased(TOKEN_ONE))

            assertEquals(
                TOKEN_ONE,
                proofValue(assertIs<VitrinaKitAdapterPurchaseResult.ProofReady>(completed.await())),
            )
            assertEquals(2, gateway.launches.size)
        } finally {
            adapter.close()
            mainDispatcher.close()
            mainExecutor.shutdownNow()
        }
    }

    @Test
    fun cancellationBeforeMainLaunchClearsWaiterWithoutLaunchingUi() = runTest {
        val gateway = FakeBillingGateway(products = listOf(baseProduct()))
        val launchDispatcher = HoldingDispatcher()
        val adapter = GooglePlayPurchaseAdapter(
            packageName = PACKAGE_NAME,
            activityHandleProvider = { BillingActivityHandle(ActivityMarker) },
            gatewayFactory = { gateway },
            launchDispatcher = launchDispatcher,
        )
        val purchase = async(Dispatchers.Default) { adapter.present(instruction()) }
        launchDispatcher.awaitDispatch()

        purchase.cancel()
        launchDispatcher.runAll()
        purchase.join()

        assertFalse(hasActiveWaiter(adapter))
        assertTrue(gateway.launches.isEmpty())
    }

    @Test
    fun purchaseQueriesFreshDetailsAndSelectsOnlyBasePlanOffer() = runTest {
        val gateway = FakeBillingGateway(
            products = listOf(
                BillingProduct(
                    productId = PRODUCT_ID,
                    offers = listOf(
                        BillingOffer(BASE_PLAN_ID, "intro-offer", "promo-token"),
                        BillingOffer(BASE_PLAN_ID, null, "base-plan-token"),
                    ),
                ),
            ),
        )
        val adapter = adapter(gateway)

        val first = async { adapter.present(instruction()) }
        runCurrent()
        gateway.emit(purchased(TOKEN_ONE))
        assertIs<VitrinaKitAdapterPurchaseResult.ProofReady>(first.await())

        val second = async { adapter.present(instruction()) }
        runCurrent()
        gateway.emit(purchased(TOKEN_TWO))
        assertIs<VitrinaKitAdapterPurchaseResult.ProofReady>(second.await())

        assertEquals(listOf(PRODUCT_ID, PRODUCT_ID), gateway.productQueries)
        assertEquals(listOf("base-plan-token", "base-plan-token"), gateway.launches.map { it.offerToken })
        assertEquals(listOf(ACCOUNT_BINDING, ACCOUNT_BINDING), gateway.launches.map { it.obfuscatedAccountId })
        assertEquals(listOf(ACCOUNT_BINDING, ACCOUNT_BINDING), gateway.launches.map { it.obfuscatedProfileId })
        assertFalse(gateway.launches.first().toString().contains(ACCOUNT_BINDING))
        assertFalse(purchasedPurchase(TOKEN_ONE).toString().contains(TOKEN_ONE))
    }

    @Test
    fun promotionalOnlyOrAmbiguousBasePlanIsRejectedWithoutLaunch() = runTest {
        val promoOnly = FakeBillingGateway(
            products = listOf(
                BillingProduct(PRODUCT_ID, listOf(BillingOffer(BASE_PLAN_ID, "intro", "promo"))),
            ),
        )
        val ambiguous = FakeBillingGateway(
            products = listOf(
                BillingProduct(
                    PRODUCT_ID,
                    listOf(
                        BillingOffer(BASE_PLAN_ID, null, "one"),
                        BillingOffer(BASE_PLAN_ID, null, "two"),
                    ),
                ),
            ),
        )

        val promoFailure = assertIs<VitrinaKitAdapterPurchaseResult.Failure>(
            adapter(promoOnly).present(instruction()),
        )
        val ambiguousFailure = assertIs<VitrinaKitAdapterPurchaseResult.Failure>(
            adapter(ambiguous).present(instruction()),
        )

        assertFalse(promoFailure.error.retryable)
        assertFalse(ambiguousFailure.error.retryable)
        assertTrue(promoOnly.launches.isEmpty())
        assertTrue(ambiguous.launches.isEmpty())
    }

    @Test
    fun packageAndProductMustMatchExactly() = runTest {
        val gateway = FakeBillingGateway(products = listOf(baseProduct()))

        val packageFailure = assertIs<VitrinaKitAdapterPurchaseResult.Failure>(
            adapter(gateway).present(instruction(packageName = "example.wrong")),
        )
        val productFailure = assertIs<VitrinaKitAdapterPurchaseResult.Failure>(
            adapter(gateway).present(instruction(productId = "subscription.WRONG")),
        )

        assertFalse(packageFailure.error.retryable)
        assertFalse(productFailure.error.retryable)
        assertTrue(gateway.launches.isEmpty())
    }

    @Test
    fun launchAndCallbackCodesMapWithoutProviderPayloads() = runTest {
        val cancelledLaunch = FakeBillingGateway(
            products = listOf(baseProduct()),
            launchCode = BillingResponseCode.USER_CANCELED,
        )
        assertIs<VitrinaKitAdapterPurchaseResult.Cancelled>(
            adapter(cancelledLaunch).present(instruction()),
        )

        val disconnected = FakeBillingGateway(
            products = listOf(baseProduct()),
            launchCode = BillingResponseCode.SERVICE_DISCONNECTED,
        )
        val disconnectedFailure = assertIs<VitrinaKitAdapterPurchaseResult.Failure>(
            adapter(disconnected).present(instruction()),
        )
        assertTrue(disconnectedFailure.error.retryable)
        assertFalse(disconnectedFailure.toString().contains("debug"))

        val callbackGateway = FakeBillingGateway(products = listOf(baseProduct()))
        val callbackAdapter = adapter(callbackGateway)
        val pending = async { callbackAdapter.present(instruction()) }
        runCurrent()
        callbackGateway.emit(
            BillingPurchaseUpdate(
                responseCode = BillingResponseCode.OK,
                purchases = listOf(pending(TOKEN_ONE)),
            ),
        )
        val pendingResult = assertIs<VitrinaKitAdapterPurchaseResult.Pending>(pending.await())
        assertFalse(pendingResult.resumeData.value.contains(TOKEN_ONE))
        assertEquals(ATTEMPT_REFERENCE, pendingResult.resumeData.value)
    }

    @Test
    fun itemAlreadyOwnedRecoversQueriedProofInsteadOfFailingLaunch() = runTest {
        lateinit var gateway: FakeBillingGateway
        gateway = FakeBillingGateway(
            products = listOf(baseProduct()),
            launchCode = BillingResponseCode.ITEM_ALREADY_OWNED,
            afterLaunch = {
                gateway.purchases = listOf(purchasedPurchase(TOKEN_ONE))
            },
        )

        val recovered = assertIs<VitrinaKitAdapterPurchaseResult.ProofReady>(
            adapter(gateway).present(instruction()),
        )

        assertEquals(TOKEN_ONE, proofValue(recovered))
        assertEquals(1, gateway.launches.size)
    }

    @Test
    fun callbackCancellationAndDisconnectMapExactly() = runTest {
        val cancelledGateway = FakeBillingGateway(products = listOf(baseProduct()))
        val cancelledPurchase = async { adapter(cancelledGateway).present(instruction()) }
        runCurrent()
        cancelledGateway.emit(
            BillingPurchaseUpdate(BillingResponseCode.USER_CANCELED, emptyList()),
        )
        assertIs<VitrinaKitAdapterPurchaseResult.Cancelled>(cancelledPurchase.await())

        val disconnectedGateway = FakeBillingGateway(products = listOf(baseProduct()))
        val disconnectedPurchase = async { adapter(disconnectedGateway).present(instruction()) }
        runCurrent()
        disconnectedGateway.emit(
            BillingPurchaseUpdate(BillingResponseCode.SERVICE_DISCONNECTED, emptyList()),
        )
        val failure = assertIs<VitrinaKitAdapterPurchaseResult.Failure>(disconnectedPurchase.await())
        assertTrue(failure.error.retryable)
        assertEquals("GPB--1", failure.error.supportReference)
    }

    @Test
    fun okCallbackWithoutMatchingPurchaseFailsInsteadOfSuspending() = runTest {
        val gateway = FakeBillingGateway(products = listOf(baseProduct()))
        val purchase = async { adapter(gateway).present(instruction()) }
        runCurrent()

        gateway.emit(BillingPurchaseUpdate(BillingResponseCode.OK, emptyList()))

        advanceTimeBy(49L)
        assertFalse(purchase.isCompleted)
        advanceTimeBy(1L)
        runCurrent()
        val result = withTimeout(100L) { purchase.await() }
        assertTrue(assertIs<VitrinaKitAdapterPurchaseResult.Failure>(result).error.retryable)
    }

    @Test
    fun normalUiWaitDoesNotTimeoutWithoutAnEmptyOkCallback() = runTest {
        val gateway = FakeBillingGateway(products = listOf(baseProduct()))
        val purchase = async { adapter(gateway).present(instruction()) }
        runCurrent()

        advanceTimeBy(51L)
        runCurrent()

        assertFalse(purchase.isCompleted)
        purchase.cancelAndJoin()
    }

    @Test
    fun lateNonmatchingOkCallbackCannotCompleteNewWaiter() = runTest {
        val gateway = FakeBillingGateway(products = listOf(baseProduct()))
        val adapter = adapter(gateway)
        val cancelled = async { adapter.present(instruction()) }
        runCurrent()
        cancelled.cancelAndJoin()

        val next = async { adapter.present(instruction()) }
        runCurrent()
        gateway.emit(
            BillingPurchaseUpdate(
                responseCode = BillingResponseCode.OK,
                purchases = listOf(purchasedPurchase("late-token", "different.product")),
            ),
        )
        runCurrent()
        assertFalse(next.isCompleted)

        gateway.emit(purchased(TOKEN_ONE))
        assertEquals(
            TOKEN_ONE,
            proofValue(assertIs<VitrinaKitAdapterPurchaseResult.ProofReady>(next.await())),
        )
    }

    @Test
    fun duplicateAndLateCallbacksCannotCompleteAnotherPurchase() = runTest {
        val gateway = FakeBillingGateway(products = listOf(baseProduct()))
        val adapter = adapter(gateway)
        val cancelled = async { adapter.present(instruction()) }
        runCurrent()
        cancelled.cancelAndJoin()
        gateway.emit(purchased("late-token"))

        val next = async { adapter.present(instruction()) }
        runCurrent()
        gateway.emit(purchased(TOKEN_ONE))
        gateway.emit(purchased(TOKEN_ONE))
        val result = assertIs<VitrinaKitAdapterPurchaseResult.ProofReady>(next.await())

        assertEquals(TOKEN_ONE, proofValue(result))
        assertFalse(result.toString().contains(TOKEN_ONE))
        assertEquals(2, gateway.launches.size)
    }

    @Test
    fun foregroundQueryResolvesActiveWaiterAndCallbackDuplicateProducesOneProof() = runTest {
        val gateway = FakeBillingGateway(products = listOf(baseProduct()))
        val adapter = adapter(gateway)
        val purchase = async { adapter.present(instruction()) }
        runCurrent()
        gateway.purchases = listOf(purchasedPurchase(TOKEN_ONE))

        assertEquals(null, adapter.recover(instruction = instruction(), resumeData = null))
        gateway.emit(purchased(TOKEN_ONE))
        val result = assertIs<VitrinaKitAdapterPurchaseResult.ProofReady>(purchase.await())

        assertEquals(TOKEN_ONE, proofValue(result))
        adapter.onProofAccepted(result.proof)
        assertTrue(adapter.queryRestorablePurchases().isEmpty())
    }

    @Test
    fun callbackCompletedActiveWaiterStillOwnsForegroundQueryProof() = runTest {
        val gateway = FakeBillingGateway(products = listOf(baseProduct()))
        val adapter = adapter(gateway)
        val purchase = async { adapter.present(instruction()) }
        runCurrent()
        gateway.purchases = listOf(purchasedPurchase(TOKEN_ONE))
        gateway.emit(purchased(TOKEN_ONE))

        assertTrue(hasActiveWaiter(adapter))
        assertEquals(null, adapter.recover(instruction = instruction(), resumeData = null))
        val result = assertIs<VitrinaKitAdapterPurchaseResult.ProofReady>(purchase.await())

        assertEquals(TOKEN_ONE, proofValue(result))
        assertFalse(hasActiveWaiter(adapter))
    }

    @Test
    fun foregroundQueryKeepsPresentationOwnershipWhileProviderQueryIsSuspended() = runTest {
        val queryStarted = CompletableDeferred<Unit>()
        val releaseQuery = CompletableDeferred<Unit>()
        val gateway = FakeBillingGateway(
            products = listOf(baseProduct()),
            beforePurchaseQuery = { queryCount ->
                if (queryCount == 2) {
                    queryStarted.complete(Unit)
                    releaseQuery.await()
                }
            },
        )
        val adapter = adapter(gateway)
        val purchase = async { adapter.present(instruction()) }
        runCurrent()
        gateway.purchases = listOf(purchasedPurchase(TOKEN_ONE))
        val foreground = async { adapter.recover(instruction = instruction(), resumeData = null) }
        queryStarted.await()

        gateway.emit(purchased(TOKEN_ONE))
        val result = assertIs<VitrinaKitAdapterPurchaseResult.ProofReady>(purchase.await())
        assertFalse(hasActiveWaiter(adapter))
        releaseQuery.complete(Unit)

        assertEquals(null, foreground.await())
        assertEquals(TOKEN_ONE, proofValue(result))
    }

    @Test
    fun foregroundQueryOwnsProofWhenClaimedPresentationIsCancelled() = runTest {
        val queryStarted = CompletableDeferred<Unit>()
        val releaseQuery = CompletableDeferred<Unit>()
        val gateway = FakeBillingGateway(
            products = listOf(baseProduct()),
            beforePurchaseQuery = { queryCount ->
                if (queryCount == 2) {
                    queryStarted.complete(Unit)
                    releaseQuery.await()
                }
            },
        )
        val adapter = adapter(gateway)
        val purchase = async { adapter.present(instruction()) }
        runCurrent()
        gateway.purchases = listOf(purchasedPurchase(TOKEN_ONE))
        val foreground = async { adapter.recover(instruction = instruction(), resumeData = null) }
        queryStarted.await()

        purchase.cancelAndJoin()
        assertFalse(hasActiveWaiter(adapter))
        releaseQuery.complete(Unit)

        val recovered = assertIs<VitrinaKitAdapterPurchaseResult.ProofReady>(foreground.await())
        assertEquals(TOKEN_ONE, proofValue(recovered))
    }

    @Test
    fun foregroundQueryOwnsProofWhenPresentationCompletedWithProviderError() = runTest {
        val queryStarted = CompletableDeferred<Unit>()
        val releaseQuery = CompletableDeferred<Unit>()
        val gateway = FakeBillingGateway(
            products = listOf(baseProduct()),
            beforePurchaseQuery = { queryCount ->
                if (queryCount == 2) {
                    queryStarted.complete(Unit)
                    releaseQuery.await()
                }
            },
        )
        val adapter = adapter(gateway)
        val purchase = async { adapter.present(instruction()) }
        runCurrent()
        gateway.purchases = listOf(purchasedPurchase(TOKEN_ONE))
        val foreground = async { adapter.recover(instruction = instruction(), resumeData = null) }
        queryStarted.await()

        gateway.emit(
            BillingPurchaseUpdate(
                responseCode = BillingResponseCode.SERVICE_DISCONNECTED,
                purchases = listOf(purchasedPurchase(TOKEN_ONE)),
            ),
        )
        assertIs<VitrinaKitAdapterPurchaseResult.Failure>(purchase.await())
        releaseQuery.complete(Unit)

        val recovered = assertIs<VitrinaKitAdapterPurchaseResult.ProofReady>(foreground.await())
        assertEquals(TOKEN_ONE, proofValue(recovered))
    }

    @Test
    fun purchasedQueryIsNotOwnedByUnspecifiedCallbackForSameToken() = runTest {
        val queryStarted = CompletableDeferred<Unit>()
        val releaseQuery = CompletableDeferred<Unit>()
        val gateway = FakeBillingGateway(
            products = listOf(baseProduct()),
            beforePurchaseQuery = { queryCount ->
                if (queryCount == 2) {
                    queryStarted.complete(Unit)
                    releaseQuery.await()
                }
            },
        )
        val adapter = adapter(gateway)
        val purchase = async { adapter.present(instruction()) }
        runCurrent()
        gateway.purchases = listOf(purchasedPurchase(TOKEN_ONE))
        val foreground = async { adapter.recover(instruction = instruction(), resumeData = null) }
        queryStarted.await()

        gateway.emit(
            BillingPurchaseUpdate(
                responseCode = BillingResponseCode.OK,
                purchases = listOf(unspecifiedPurchase(TOKEN_ONE)),
            ),
        )
        assertIs<VitrinaKitAdapterPurchaseResult.Failure>(purchase.await())
        releaseQuery.complete(Unit)

        val recovered = assertIs<VitrinaKitAdapterPurchaseResult.ProofReady>(foreground.await())
        assertEquals(TOKEN_ONE, proofValue(recovered))
    }

    @Test
    fun purchasedQueryIsNotOwnedByPendingCallbackForSameToken() = runTest {
        val queryStarted = CompletableDeferred<Unit>()
        val releaseQuery = CompletableDeferred<Unit>()
        val gateway = FakeBillingGateway(
            products = listOf(baseProduct()),
            beforePurchaseQuery = { queryCount ->
                if (queryCount == 2) {
                    queryStarted.complete(Unit)
                    releaseQuery.await()
                }
            },
        )
        val adapter = adapter(gateway)
        val purchase = async { adapter.present(instruction()) }
        runCurrent()
        gateway.purchases = listOf(purchasedPurchase(TOKEN_ONE))
        val foreground = async { adapter.recover(instruction = instruction(), resumeData = null) }
        queryStarted.await()

        gateway.emit(
            BillingPurchaseUpdate(
                responseCode = BillingResponseCode.OK,
                purchases = listOf(pendingPurchase(TOKEN_ONE)),
            ),
        )
        assertIs<VitrinaKitAdapterPurchaseResult.Pending>(purchase.await())
        releaseQuery.complete(Unit)

        val recovered = assertIs<VitrinaKitAdapterPurchaseResult.ProofReady>(foreground.await())
        assertEquals(TOKEN_ONE, proofValue(recovered))
    }

    @Test
    fun foregroundRecoveryForOlderAttemptDoesNotCompleteNewerWaiter() = runTest {
        val gateway = FakeBillingGateway(products = listOf(baseProduct()))
        val adapter = adapter(gateway)
        val newer = async {
            adapter.present(instruction(attemptReference = "newer-attempt"))
        }
        runCurrent()
        gateway.purchases = listOf(purchasedPurchase(TOKEN_ONE))

        val recovered = assertIs<VitrinaKitAdapterPurchaseResult.ProofReady>(
            adapter.recover(instruction = instruction(), resumeData = null),
        )
        assertFalse(newer.isCompleted)
        gateway.emit(purchased(TOKEN_TWO))

        assertEquals(TOKEN_ONE, proofValue(recovered))
        assertEquals(
            TOKEN_TWO,
            proofValue(assertIs<VitrinaKitAdapterPurchaseResult.ProofReady>(newer.await())),
        )
    }

    @Test
    fun foregroundRecoveryReturnsAttemptBoundProofWithoutRawPurchaseCache() = runTest {
        val gateway = FakeBillingGateway(products = listOf(baseProduct()))
        gateway.purchases = listOf(purchasedPurchase(TOKEN_ONE))
        val adapter = adapter(gateway)

        val recovered = assertIs<VitrinaKitAdapterPurchaseResult.ProofReady>(
            adapter.recover(instruction = instruction(), resumeData = null),
        )
        adapter.onProofAccepted(recovered.proof)

        assertEquals(TOKEN_ONE, proofValue(recovered))
        assertTrue(adapter.queryRestorablePurchases().isEmpty())
    }

    @Test
    fun foregroundRecoveryRetriesFailedQueryAndThrottlesOnlyTheSamePendingAttempt() = runTest {
        var nowMillis = 1_000L
        val gateway = FakeBillingGateway(
            products = listOf(baseProduct()),
            purchaseQueryCodes = ArrayDeque(
                listOf(
                    BillingResponseCode.ERROR,
                    BillingResponseCode.OK,
                    BillingResponseCode.OK,
                ),
            ),
        )
        gateway.purchases = listOf(pendingPurchase(TOKEN_ONE))
        val adapter = GooglePlayPurchaseAdapter(
            packageName = PACKAGE_NAME,
            activityHandleProvider = { BillingActivityHandle(ActivityMarker) },
            gatewayFactory = { gateway },
            foregroundQueryIntervalMillis = 5_000L,
            clockMillis = { nowMillis },
            launchDispatcher = Dispatchers.Unconfined,
        )

        assertIs<VitrinaKitAdapterPurchaseResult.Failure>(
            adapter.recover(instruction = instruction(), resumeData = null),
        )
        assertIs<VitrinaKitAdapterPurchaseResult.Pending>(
            adapter.recover(instruction = instruction(), resumeData = null),
        )
        assertEquals(null, adapter.recover(instruction = instruction(), resumeData = null))
        assertEquals(2, gateway.purchaseQueryCount)

        assertIs<VitrinaKitAdapterPurchaseResult.Pending>(
            adapter.recover(
                instruction = instruction(attemptReference = "new-pending-attempt"),
                resumeData = null,
            ),
        )
        assertEquals(3, gateway.purchaseQueryCount)

        nowMillis += 5_000L
        assertIs<VitrinaKitAdapterPurchaseResult.Pending>(
            adapter.recover(instruction = instruction(), resumeData = null),
        )
        assertEquals(4, gateway.purchaseQueryCount)
    }

    @Test
    fun providerTokenCanRetryUntilServerAcceptanceThenIsSuppressed() = runTest {
        val gateway = FakeBillingGateway(products = listOf(baseProduct()))
        gateway.purchases = listOf(purchasedPurchase(TOKEN_ONE))
        val adapter = adapter(gateway)

        val first = adapter.queryRestorablePurchases().single()
        val retry = adapter.queryRestorablePurchases().single()
        adapter.onProofAccepted(first.proof)
        val afterAcceptance = adapter.queryRestorablePurchases()

        assertEquals(TOKEN_ONE, proofValue(first))
        assertEquals(TOKEN_ONE, proofValue(retry))
        assertTrue(afterAcceptance.isEmpty())
    }

    @Test
    fun acceptanceSuppressesForegroundRecoveryWithoutCachingRawPurchase() = runTest {
        val gateway = FakeBillingGateway(products = listOf(baseProduct()))
        val adapter = adapter(gateway)
        val purchase = async { adapter.present(instruction()) }
        runCurrent()
        gateway.emit(purchased(TOKEN_ONE))
        val proof = assertIs<VitrinaKitAdapterPurchaseResult.ProofReady>(purchase.await()).proof

        gateway.purchases = listOf(purchasedPurchase(TOKEN_ONE))
        assertIs<VitrinaKitAdapterPurchaseResult.ProofReady>(
            adapter.recover(instruction = instruction(), resumeData = null),
        )
        adapter.onProofAccepted(proof)

        assertTrue(adapter.queryRestorablePurchases().isEmpty())
    }

    @Test
    fun presentRecoversExistingPurchaseBeforeLaunchingNewUi() = runTest {
        val gateway = FakeBillingGateway(products = listOf(baseProduct()))
        gateway.purchases = listOf(purchasedPurchase(TOKEN_ONE))
        val adapter = adapter(gateway)

        val result = assertIs<VitrinaKitAdapterPurchaseResult.ProofReady>(
            adapter.present(instruction()),
        )

        assertEquals(TOKEN_ONE, proofValue(result))
        assertTrue(gateway.productQueries.isEmpty())
        assertTrue(gateway.launches.isEmpty())
    }

    @Test
    fun restoreReturnsEveryPurchaseWithItsOwnProviderProductId() = runTest {
        val gateway = FakeBillingGateway(products = listOf(baseProduct()))
        gateway.purchases = listOf(
            purchasedPurchase(TOKEN_ONE, PRODUCT_ID),
            purchasedPurchase(TOKEN_TWO, "unmapped.product"),
        )
        val adapter = adapter(gateway)

        val restored = adapter.queryRestorablePurchases()

        assertEquals(2, restored.size)
        val byToken = restored.associateBy { purchase -> proofValue(purchase) }
        assertEquals(PRODUCT_ID, byToken.getValue(TOKEN_ONE).providerProductId)
        assertEquals("unmapped.product", byToken.getValue(TOKEN_TWO).providerProductId)
    }

    @Test
    fun restoreOmitsProviderProductIdWhenPlayReportsMoreThanOne() = runTest {
        val gateway = FakeBillingGateway(products = listOf(baseProduct()))
        gateway.purchases = listOf(
            BillingPurchase(
                productIds = listOf(PRODUCT_ID, "bundled.product"),
                purchaseToken = TOKEN_ONE,
                state = BillingPurchaseState.PURCHASED,
            ),
        )
        val adapter = adapter(gateway)

        val restored = adapter.queryRestorablePurchases()

        assertEquals(1, restored.size)
        assertEquals(null, restored.single().providerProductId)
        assertEquals(TOKEN_ONE, proofValue(restored.single()))
    }

    @Test
    fun resumeQueriesPlayWithoutRelaunchAndNeverStoresTokenInResumeData() = runTest {
        val gateway = FakeBillingGateway(products = listOf(baseProduct()))
        val adapter = adapter(gateway)
        gateway.purchases = listOf(pendingPurchase(TOKEN_ONE))

        val pending = assertIs<VitrinaKitAdapterPurchaseResult.Pending>(
            adapter.resume(instruction(), VitrinaKitPurchaseResumeData(ATTEMPT_REFERENCE)),
        )
        assertEquals(ATTEMPT_REFERENCE, pending.resumeData.value)
        assertFalse(pending.resumeData.value.contains(TOKEN_ONE))
        assertTrue(gateway.launches.isEmpty())

        gateway.purchases = listOf(purchasedPurchase(TOKEN_ONE))
        val proof = assertIs<VitrinaKitAdapterPurchaseResult.ProofReady>(
            adapter.resume(instruction(), pending.resumeData),
        )
        assertEquals(TOKEN_ONE, proofValue(proof))
        assertTrue(gateway.launches.isEmpty())
    }

    @Test
    fun connectionUsesBoundedBackoffAndCloseDisconnects() = runTest {
        val gateway = FakeBillingGateway(
            products = listOf(baseProduct()),
            connectCodes = ArrayDeque(
                listOf(
                    BillingResponseCode.SERVICE_DISCONNECTED,
                    BillingResponseCode.SERVICE_UNAVAILABLE,
                    BillingResponseCode.OK,
                ),
            ),
        )
        val delays = mutableListOf<Long>()
        val connection = BillingClientConnection(
            gateway = gateway,
            retryDelaysMillis = listOf(100L, 200L),
            delayOperation = { value -> delays += value },
        )

        assertEquals(BillingResponseCode.OK, connection.connect())
        assertEquals(listOf(100L, 200L), delays)
        assertEquals(3, gateway.connectCount)

        connection.close()
        assertEquals(1, gateway.closeCount)
    }

    @Test
    fun disconnectedQueryReconnectsAndRetriesOnce() = runTest {
        val gateway = FakeBillingGateway(
            products = listOf(baseProduct()),
            purchaseQueryCodes = ArrayDeque(
                listOf(BillingResponseCode.SERVICE_DISCONNECTED, BillingResponseCode.OK),
            ),
        )
        gateway.purchases = listOf(purchasedPurchase(TOKEN_ONE))
        val connection = BillingClientConnection(gateway = gateway)

        val result = connection.queryPurchases()

        assertEquals(BillingResponseCode.OK, result.responseCode)
        assertEquals(1, result.values.size)
        assertEquals(2, gateway.purchaseQueryCount)
        assertEquals(2, gateway.connectCount)
    }

    @Test
    fun adapterLazilyCreatesFreshBillingClientAfterClose() = runTest {
        val firstGateway = FakeBillingGateway(products = listOf(baseProduct()))
        val secondGateway = FakeBillingGateway(products = listOf(baseProduct()))
        val gateways = ArrayDeque(listOf(firstGateway, secondGateway))
        val adapter = GooglePlayPurchaseAdapter(
            packageName = PACKAGE_NAME,
            activityHandleProvider = { BillingActivityHandle(ActivityMarker) },
            gatewayFactory = { gateways.removeFirst() },
            launchDispatcher = Dispatchers.Unconfined,
        )

        adapter.close()
        val purchase = async { adapter.present(instruction()) }
        runCurrent()
        secondGateway.emit(purchased(TOKEN_ONE))

        assertIs<VitrinaKitAdapterPurchaseResult.ProofReady>(purchase.await())
        assertEquals(1, firstGateway.closeCount)
        assertEquals(1, secondGateway.launches.size)
    }

    @Test
    fun cancelledConnectPropagatesCancellation() = runTest {
        val gateway = FakeBillingGateway(
            products = listOf(baseProduct()),
            connectCodes = ArrayDeque(listOf(BillingResponseCode.SERVICE_DISCONNECTED)),
        )
        val connection = BillingClientConnection(
            gateway = gateway,
            retryDelaysMillis = listOf(100L, 200L),
        )

        val connecting = async { connection.connect() }
        runCurrent()
        connecting.cancelAndJoin()
        advanceUntilIdle()

        assertTrue(connecting.isCancelled)
        assertEquals(1, gateway.connectCount)
    }

    private fun adapter(gateway: FakeBillingGateway): GooglePlayPurchaseAdapter =
        GooglePlayPurchaseAdapter(
            packageName = PACKAGE_NAME,
            activityHandleProvider = { BillingActivityHandle(ActivityMarker) },
            gatewayFactory = { gateway },
            emptyCallbackTimeoutMillis = 50L,
            launchDispatcher = Dispatchers.Unconfined,
        )

    private fun instruction(
        productId: String = PRODUCT_ID,
        packageName: String = PACKAGE_NAME,
        attemptReference: String = ATTEMPT_REFERENCE,
    ): VitrinaKitPurchaseInstruction = VitrinaKitPurchaseInstruction(
        attemptReference = attemptReference,
        productId = productId,
        priceId = BASE_PLAN_ID,
        packageName = packageName,
        accountBinding = ACCOUNT_BINDING,
        expiresAt = "2026-08-06T12:00:00Z",
    )

    private fun baseProduct(): BillingProduct = BillingProduct(
        productId = PRODUCT_ID,
        offers = listOf(BillingOffer(BASE_PLAN_ID, null, "base-plan-token")),
    )

    private fun purchased(token: String): BillingPurchaseUpdate = BillingPurchaseUpdate(
        responseCode = BillingResponseCode.OK,
        purchases = listOf(purchasedPurchase(token)),
    )

    private fun purchasedPurchase(
        token: String,
        productId: String = PRODUCT_ID,
    ): BillingPurchase = BillingPurchase(
        productIds = listOf(productId),
        purchaseToken = token,
        state = BillingPurchaseState.PURCHASED,
    )

    private fun pendingPurchase(token: String): BillingPurchase = BillingPurchase(
        productIds = listOf(PRODUCT_ID),
        purchaseToken = token,
        state = BillingPurchaseState.PENDING,
    )

    private fun unspecifiedPurchase(token: String): BillingPurchase = BillingPurchase(
        productIds = listOf(PRODUCT_ID),
        purchaseToken = token,
        state = BillingPurchaseState.UNSPECIFIED,
    )

    private fun pending(token: String): BillingPurchase = pendingPurchase(token)

    private fun proofValue(result: VitrinaKitAdapterPurchaseResult.ProofReady): String =
        proofValue(result.proof)

    private fun proofValue(purchase: ru.vitrina.sdk.purchase.VitrinaKitRestorablePurchase): String =
        proofValue(purchase.proof)

    private fun proofValue(proof: ru.vitrina.sdk.purchase.VitrinaKitProviderProof): String {
        val field = proof.javaClass.getDeclaredField("value")
        field.isAccessible = true
        return field.get(proof) as String
    }

    private fun hasActiveWaiter(adapter: GooglePlayPurchaseAdapter): Boolean {
        val lockField = adapter.javaClass.getDeclaredField("recoveryStateLock")
        lockField.isAccessible = true
        val lock = lockField.get(adapter) ?: error("Recovery state lock is missing.")
        val waiterField = adapter.javaClass.getDeclaredField("activeWaiter")
        waiterField.isAccessible = true
        return synchronized(lock) { waiterField.get(adapter) != null }
    }

    private companion object {
        const val PACKAGE_NAME = "ru.example.application"
        const val PRODUCT_ID = "premium.subscription"
        const val BASE_PLAN_ID = "monthly"
        const val ACCOUNT_BINDING = "opaque-account-binding"
        const val ATTEMPT_REFERENCE = "attempt-reference"
        const val TOKEN_ONE = "purchase-token-one"
        const val TOKEN_TWO = "purchase-token-two"
    }
}

private val ActivityMarker = Any()

private class HoldingDispatcher : kotlinx.coroutines.CoroutineDispatcher() {
    private val tasks = ConcurrentLinkedQueue<Runnable>()
    private val dispatches = Channel<Unit>(capacity = Channel.UNLIMITED)

    override fun dispatch(context: CoroutineContext, block: Runnable) {
        tasks += block
        dispatches.trySend(Unit)
    }

    suspend fun awaitDispatch() {
        dispatches.receive()
    }

    fun runAll() {
        while (true) {
            val task = tasks.poll() ?: return
            task.run()
        }
    }
}

private class FakeBillingGateway(
    var products: List<BillingProduct>,
    private val launchCode: BillingResponseCode = BillingResponseCode.OK,
    private val connectCodes: ArrayDeque<BillingResponseCode> = ArrayDeque(listOf(BillingResponseCode.OK)),
    private val purchaseQueryCodes: ArrayDeque<BillingResponseCode> =
        ArrayDeque(listOf(BillingResponseCode.OK)),
    private val afterLaunch: () -> Unit = {},
    private val beforePurchaseQuery: suspend (Int) -> Unit = {},
    private val productQueryCodes: ArrayDeque<BillingResponseCode> = ArrayDeque(listOf(BillingResponseCode.OK)),
) : GooglePlayBillingGateway {
    var config: suspend () -> VitrinaKitPurchaseCapability? = { throw AssertionError("Unexpected config query") }
    var beforeProductQuery: suspend () -> Unit = {}
    var purchases: List<BillingPurchase> = emptyList()
    val productQueries = mutableListOf<String>()
    val launches = mutableListOf<BillingFlowRequest>()
    var connectCount = 0
    var purchaseQueryCount = 0
    var closeCount = 0
    val launchThreads = Channel<String>(capacity = Channel.UNLIMITED)
    private var listener: ((BillingPurchaseUpdate) -> Unit)? = null
    private val cachedProducts = mutableMapOf<String, BillingProduct>()

    override fun setPurchaseUpdateListener(listener: ((BillingPurchaseUpdate) -> Unit)?) {
        this.listener = listener
    }

    override suspend fun connect(): BillingResponseCode {
        connectCount += 1
        return if (connectCodes.size > 1) connectCodes.removeFirst() else connectCodes.first()
    }

    override suspend fun queryBillingCapability(): VitrinaKitPurchaseCapability? = config()

    override suspend fun queryProductDetails(productId: String): BillingQueryResult<BillingProduct> {
        productQueries += productId
        beforeProductQuery()
        val response = if (productQueryCodes.size > 1) productQueryCodes.removeFirst() else productQueryCodes.first()
        if (response == BillingResponseCode.OK) products.forEach { cachedProducts[it.productId] = it }
        return BillingQueryResult(response, products)
    }

    override suspend fun queryPurchases(): BillingQueryResult<BillingPurchase> {
        purchaseQueryCount += 1
        beforePurchaseQuery(purchaseQueryCount)
        val response = if (purchaseQueryCodes.size > 1) {
            purchaseQueryCodes.removeFirst()
        } else {
            purchaseQueryCodes.first()
        }
        return BillingQueryResult(response, purchases)
    }

    override fun launch(activity: BillingActivityHandle, request: BillingFlowRequest): BillingResponseCode {
        assertEquals(ActivityMarker, activity.value)
        val details = cachedProducts[request.productId]
        if (details?.offers?.none { it.offerToken == request.offerToken } != false) {
            return BillingResponseCode.ITEM_UNAVAILABLE
        }
        launchThreads.trySend(Thread.currentThread().name)
        launches += request
        afterLaunch()
        return launchCode
    }

    override fun close() {
        closeCount += 1
    }

    fun emit(update: BillingPurchaseUpdate) {
        listener?.invoke(update)
    }
}
