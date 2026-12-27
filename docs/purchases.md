# Provider-neutral purchases

Application feature code uses one API regardless of the packaged provider:

```kotlin
val paywall = when (val result = VitrinaKit.getPaywall("main")) {
    is VitrinaKitResult.Success -> result.value
    is VitrinaKitResult.Failure -> return showPaywallFailure(result.error)
}
val purchase = VitrinaKit.purchase(paywall.products.first())
val restore = VitrinaKit.restorePurchases()
```

Register exactly one provider adapter per SDK configuration. Provider selection
belongs to the application composition root. Never infer eligibility from locale,
SIM, IP address or device language.

## Store prices before purchase

`VitrinaKit.purchaseCapability()` reports the configured native capability, or
`YOOKASSA_HOSTED` for a hosted checkout adapter. It returns `null` before activation.
This describes the packaged provider, not the source of an existing subscription.

Paywall products returned by `GET /api/v1/paywall/{key}` and
`GET /api/v1/published-offers/{key}` can include `store_products`:

```json
{
  "store_products": [
    { "capability": "google_play", "product_id": "premium_monthly", "price_id": "monthly" }
  ]
}
```

The SDK decodes these as `PaywallProduct.storeProducts`. Missing fields default to
an empty list; unknown capabilities decode as `UNKNOWN`. `price_id` is optional
in the wire contract, but Google Play requires an exact base-plan identifier to
resolve a price.

```kotlin
when (val result = VitrinaKit.getStorePrices(paywall)) {
    is VitrinaKitResult.Success -> {
        val price = result.value[selectedProduct.productKey]
        if (price == null) showStorePriceUnavailable()
        else showPrice(price.formattedPrice)
    }
    is VitrinaKitResult.Failure -> showPriceQueryFailure(result.error)
}
```

For store-priced checkout, an absent price means unavailable, never free. Disable
purchase for that option; do not substitute its catalog price. A partial response
can still contain prices for other options. Hosted checkout, unsupported adapters
and products without matching store references return a successful empty map; use
catalog pricing for hosted checkout.

`VitrinaKitStorePrice` carries the store-formatted string, `amountMicros` (millionths
of a currency unit) and `currencyCode`. Display the formatted string verbatim.
Compare numeric prices only within the same currency. Display prices do not grant
access or guarantee purchase eligibility; the store and server remain authoritative.

Google Play resolves only the recurring phase of the exact base plan with no
promotional offer (`offerId == null`). It queries each distinct store product once
per call, reconnects using the existing billing connection policy, and returns a
provider failure if the query cannot complete. Repeated calls and purchase
presentation query fresh product details. No receipt or purchase UI is opened by
the price query, and Play Billing types remain private to `vitrinakit-googleplay`.
Display queries serialize with purchase presentation so they cannot replace
native product details selected for an in-flight checkout.

Custom adapters may implement the opt-in `queryStorePrices` boundary; the default
returns `VitrinaKitStorePriceQuery.Unsupported`. Existing adapters do not need to
implement store pricing.

## Result handling

Handle every purchase outcome:

```kotlin
when (val result = VitrinaKit.purchase(selectedProduct)) {
    is VitrinaKitPurchaseResult.Success -> renderAccess(result.profile)
    is VitrinaKitPurchaseResult.Pending -> showPending(result.attemptReference)
    VitrinaKitPurchaseResult.Cancelled -> keepCurrentScreen()
    is VitrinaKitPurchaseResult.Failure -> {
        if (result.error.retryable) showRetry() else showFailure()
        reportSafeSupportReference(result.error.supportReference)
    }
}
```

`purchaseReference`, `attemptReference`, and `supportReference` are opaque
VitrinaKit references. They are not provider evidence. `Pending` never grants
access. `Cancelled` sends no fabricated failure. `Success` is returned only
after server confirmation supplies an authoritative profile.

Restore returns `Success`, `NoPurchases`, or `Failure`. It never transfers a
purchase between identified application accounts. After returning to the
foreground, call `VitrinaKit.onForeground()` so a native adapter can reconcile a
missed callback without reopening provider UI.

## Google Play Billing

Use `vitrinakit-googleplay`. It integrates Google Play Billing Library 9.1.0 and
requires Android API 23 or newer.

Construct the adapter in the Android composition root. Supply a resumed
`Activity` only at launch time:

```kotlin
val adapter = GooglePlayPurchaseAdapter(
    context = applicationContext,
    activityProvider = GooglePlayActivityProvider { resumedActivityOrNull() },
)

val config = VitrinaKitConfig.Builder("PUBLIC_API_KEY")
    .withPurchaseAdapter(adapter)
    .build()
```

Restore composition is server-side: the adapter reports every purchase visible
to the current Play account, and the server resolves the placement and catalog
product from the purchase it already knows or from the store's own product ID.
The application does not declare a restore catalog mapping.

Configure subscriptions, base plans, offers, package name, and account policy in
Google Play Console and VitrinaKit before sandbox testing. The adapter resolves
fresh product details immediately before presentation. It does not validate,
acknowledge, consume, or grant access on device. See the official
[Google Play Billing integration guide](https://developer.android.com/google/play/billing/integrate).

### Guarded Google Play launches

The two-argument constructor keeps the existing single-provider behavior.
To recheck eligibility at launch, supply a live, non-blocking policy check:

```kotlin
val adapter = GooglePlayPurchaseAdapter(
    context = applicationContext,
    activityProvider = GooglePlayActivityProvider { resumedActivityOrNull() },
    isSaleAllowed = { salePolicy.isCurrentAndEnabled() },
)

val capability = adapter.resolveBillingCapability()
```

Each call reads `BillingConfig` on the same connection used for prices and
purchases. The SDK maps the result immediately, without storing, logging or
sending the billing country. The result is a routing hint, not authorization:

- `YOOKASSA_HOSTED` for Russia. Do not launch Google Play. Use a separately
  permitted hosted checkout only if the application supports it.
- `GOOGLE_PLAY` for another valid ISO 3166-1 alpha-2 market. Offer only
  products with a current Google Play price.
- `null` for missing, invalid, superseded or failed reads, including the
  five-second timeout. Disable new sales. Caller cancellation propagates.

Resolve before showing offers and again before starting a purchase. If the
decision changes, discard the selection and displayed prices. Never fall back
to another provider. This method does not switch the registered adapter or
change `VitrinaKit.purchaseCapability()`.

For Google Play, use `VitrinaKit.getStorePrices(paywall)` with this same adapter.
The guarded constructor requires the exact product and base plan in the latest
successful query. A new query replaces the previous prices. A failed query,
a non-Play decision, a disconnect or `close()` invalidates them. At presentation
the adapter checks fresh product details against the quoted price, reads
`BillingConfig` again and calls `isSaleAllowed` on the main thread immediately
before launch. Compare the original account, foreground session and policy
revision with their live values; deny expired or revoked sales. If a check fails,
refresh offers before retrying. Do not reuse the previous decision.

Already visible purchases, pending results, restore, resume and foreground
recovery do not require a new-sale decision.

## Hosted checkout

Use `vitrinakit-hosted`. Supply a browser launcher, receipt-address callback,
allowlisted return scheme, and secure resume-state store in the composition
root:

```kotlin
val adapter = HostedCheckoutAdapter(
    HostedCheckoutConfiguration(
        launcher = hostedLauncher,
        receiptEmail = { currentAccountReceiptEmail() },
        returnUrl = "myapp://subscription/return",
        allowedReturnSchemes = setOf("myapp"),
        resumeStateStore = encryptedResumeStateStore,
    ),
)

val config = VitrinaKitConfig.Builder("PUBLIC_API_KEY")
    .withHostedCheckoutAdapter(adapter)
    .build()
```

Open only the `HostedCheckoutLaunchRequest.confirmationUrl` supplied to the
launcher. A return/deep link is only a signal to refresh authoritative state;
navigation never proves payment. Persist only `HostedCheckoutResumeState` using
platform-protected storage. Do not persist checkout URLs or receipt addresses.

### Email verification required

Hosted checkout refuses a subscriber without a verified email with
`VitrinaKitPurchaseErrorCode.EMAIL_VERIFICATION_REQUIRED`. Resolve it inline
before retrying the purchase:

```kotlin
when (val result = VitrinaKit.purchase(selectedProduct)) {
    is VitrinaKitPurchaseResult.Failure -> when (result.error.code) {
        VitrinaKitPurchaseErrorCode.EMAIL_VERIFICATION_REQUIRED -> {
            VitrinaKit.requestEmailVerification(email)
            val code = collectCodeFromUser()
            when (VitrinaKit.confirmEmailVerification(email, code)) {
                is VitrinaKitResult.Success -> VitrinaKit.purchase(selectedProduct)
                is VitrinaKitResult.Failure -> showVerificationFailure()
            }
        }
        else -> showFailure()
    }
    else -> Unit
}
```

`RECEIPT_EMAIL_REQUIRED`, `INVALID_RECEIPT_EMAIL`, and
`ACTIVE_ENTITLEMENT_EXISTS` reach `purchase()` the same way, each as its own
code with the server's explanatory message attached.

`PURCHASE_IN_PROGRESS` also reaches `purchase()` as its own code. It means
another purchase for the subscriber is still running, possibly one started in
another channel: show it as a conflict rather than a failure to open the
payment page, and refresh the profile. Branch on the code, not on the message
text. A refusal code this SDK version does not recognize arrives as `UNKNOWN`
instead of an adapter failure.

On iOS, build the hosted binary with:

```bash
./gradlew assembleVitrinaKitXCFramework
```

Link `vitrinakit-hosted/build/XCFrameworks/release/VitrinaKitHosted.xcframework`
and `import VitrinaKitHosted`. It exports both `HostedCheckoutAdapter` and the
core VitrinaKit API, so do not also link `VitrinaKit.xcframework` into that app
target. The standalone core framework remains available at
`vitrinakit-core/build/XCFrameworks/release/VitrinaKit.xcframework` for custom
adapter integrations.

## RuStore Pay

Use `vitrinakit-rustore`. RC 0.1.0-rc.7 integrates RuStore Pay 11.0.0 through
the official BOM 2026.07.01 and requires Android API 23 or newer.

```kotlin
val adapter = RuStorePurchaseAdapter(
    context = applicationContext,
    activityProvider = RuStoreActivityProvider { resumedActivityOrNull() },
)

val config = VitrinaKitConfig.Builder("PUBLIC_API_KEY")
    .withPurchaseAdapter(adapter)
    .build()
```

Restore composition is server-side: the adapter reports every purchase visible
to the current RuStore session together with its subscription ID, which RuStore
requires to resolve the purchase. The server resolves the placement and catalog
product from it; the application does not declare a restore catalog mapping.

Configure the official Pay SDK manifest metadata resources
`console_app_id_value` and `sdk_pay_scheme_value`, a matching deep-link intent
filter, and `singleTop` on the receiving activity. Forward both the initial and
every new payment-return intent immediately:

```kotlin
override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    ruStoreAdapter.handlePaymentIntent(intent)
}

override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    setIntent(intent)
    ruStoreAdapter.handlePaymentIntent(intent)
}
```

The adapter uses one-step purchase only. Confirmation, cancellation, refund,
revocation, validation, and entitlement decisions remain server/operator
responsibilities. Follow the official
[RuStore Pay Kotlin/Java setup guide](https://www.rustore.ru/help/en/sdk/pay/kotlin-java)
for current console and manifest steps.

## Subscription management

The subscriber profile carries the renewal state of the subscription it belongs
to. `subscription` is `null` for a subscriber who has never bought anything, and
`paymentMethod` is `null` when nothing is stored to charge.

```kotlin
val profile = when (val result = VitrinaKit.getProfile(forceRefresh = true)) {
    is VitrinaKitResult.Success -> result.value
    is VitrinaKitResult.Failure -> return showProfileError(result.error)
}

profile.subscription?.let { subscription ->
    renderPeriodEnd(subscription.currentPeriodEnd)
    renderNextCharge(subscription.nextChargeAt)
    renderRenewal(subscription.autoRenewEnabled)
    subscription.paymentMethod?.let { method -> renderCard(method.brand, method.last4) }
}
```

Auto-renewal is on for every subscription VitrinaKit creates. Nothing in the SDK
opts a subscriber into renewal, and nothing turns it off except the subscriber's
own deliberate action:

```kotlin
// Stops future charges. Access continues until the paid period ends.
when (val result = VitrinaKit.cancelAutoRenew()) {
    is VitrinaKitResult.Success -> showAccessUntil(result.value.currentPeriodEnd)
    is VitrinaKitResult.Failure -> showRenewalError(result.error)
}

// Removes the stored card, so nothing can be charged again. Paid access is kept.
when (val result = VitrinaKit.detachPaymentMethod()) {
    is VitrinaKitResult.Success -> showNoStoredCard()
    is VitrinaKitResult.Failure -> showRenewalError(result.error)
}
```

Both calls are idempotent. Calling them again after the state is already reached
succeeds and reports the same state, so a retry after a lost response is safe and
a screen does not have to remember whether it asked already.

A rejection arrives as a typed error, not as a transport failure:
`VitrinaKitError.Subscription` when the server refused the change (no renewing
subscription, nothing stored to detach), `VitrinaKitError.Auth` when the caller
may not act for this subscriber, and `VitrinaKitError.Network` only when the
request did not produce a server answer.

Store-managed subscriptions are out of scope for these two calls: Google Play and
RuStore own renewal for what they sold, and a subscriber cancels those in the
store's own subscription settings.

## Build variants

The executable [Android flavor sample](../samples/android-flavors) demonstrates:

- `global`: core plus Google Play;
- `ru`: core plus hosted checkout;
- shared feature code importing core packages only.

RuStore is intentionally documented as a separate distribution composition and
is absent from both sample flavors. The root `verifyAndroidFlavorSample` task
compiles both variants, resolves their runtime graphs, rejects forbidden
provider modules, and enforces exactly one adapter registration per factory.

## Sandbox acceptance checklist

- The artifact contains core plus one adapter and activation succeeds once.
- Identity is fetched from the application backend and replaced on account
  switch.
- Published product, placement, package, base plan/offer, and return settings
  match the selected distribution artifact.
- Success is visible only after the refreshed profile grants the selected
  entitlement.
- Pending, cancellation, offline retry, foreground recovery, and restore have
  been exercised.
- Restore ownership errors reveal no other account details.
- Logs and crash reports contain no identity values, provider evidence,
  checkout URLs, receipt addresses, or complete request payloads.
