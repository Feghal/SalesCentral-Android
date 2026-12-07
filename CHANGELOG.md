# Changelog

All notable changes to the SalesCentral Android SDK are tracked here. Format
follows [Keep a Changelog](https://keepachangelog.com/en/1.1.0/); versions
follow [semver](https://semver.org).

## [1.9.1] - 2026-12-07

Phones without Google Play get through on servers that admit phones Play Integrity cannot vouch for. Source- and
behaviour-compatible with 1.9.0 on every phone with the Play Store and Play services.

### Fixed
- **A phone without the Play Store or Google Play services now says so.** Play Integrity answers such a phone (a Huawei
  without Google services, a China-market phone) with `INTERNAL_ERROR` (-100) or not at all (0), Google's "try
  again" codes, so the server asked it to retry forever and it never got an account, even with
  `integrityUnverifiedAdmission` on. Before every token request the SDK now checks that `com.android.vending` and
  `com.google.android.gms` are installed and enabled. If one is not, the call fails at once with `-2`
  PLAY_STORE_NOT_FOUND or `-6` PLAY_SERVICES_NOT_FOUND, without asking Play (no 1 s + 3 s retries, no 25 s timeout).
  The code reaches the server in the usual `unavailable:<code>` claim, which lets the phone in as an unverified user.
  A lookup that cannot answer counts as present.

### Added
- **`<queries>` for `com.android.vending` and `com.google.android.gms`** in the SDK's manifest, merged into the app's.
  Android 11+ hides other apps from a package lookup that the manifest does not name. Do not strip it with
  `tools:node="remove"`, or every phone will look like it has no Play Store.

## [1.9.0] - 2026-12-07

Web checkout (FreeKassa) for phones Google Play cannot bill, plus linking the phone to an account. Additive and
source-compatible with 1.8.1; needs a server with the FreeKassa routes for the new calls.

### Added
- **Billing countries in the user context** (`UserContext.billing`, the last parameter). The Play account's country
  (`playCountry`) and the SIM's (`simCountry`) are sent to the server, which decides who is offered web payment. The
  last country Play gave this device is remembered: with one remembered, the bootstrap goes at once; on a first
  launch `start()` waits up to 3 s for Play. When Play answers later with a different country, the user context is
  sent again (after the bootstrap, if that is still in flight).
- **`webCheckout` as `WebCheckout` / `WebProduct` / `WebPrice`**, and **`SalesCentral.loadWebProducts()`**: the web
  products this user is offered (empty when none), prices as exact `BigDecimal` with an ISO currency.
- **`linkAccount(firebaseIdToken)`** on `SalesClient` and `SalesStore` -> `LinkAccountResult(switched, user)`: ties
  the phone to the account holder. When the server answers `switched`, the SDK adopts the holder's session (user,
  products, retention, subscription are refreshed). A session epoch keeps a request that was in flight before the
  switch — or before a restore or `clearUser()` — from writing the new session: not its token, user, credits,
  retention, premium or subscription.
- **`SalesCentral.sessionReplaced: SharedFlow<Unit>`**: emits when the holder's session the phone adopted from
  `linkAccount` is replaced by this install's own (a `403 token_key_mismatch` re-mint, or a 401 that wiped it) — the
  phone then sees its original user until it links again, so link again on it (`ensureUser()` first after a 401). The
  mark that a session came from a switch is stored next to the token (`TokenStore.readLinkedSession` /
  `writeLinkedSession`, defaults keep custom stores compiling); a session the install minted itself never emits.
- **FreeKassa rows in `currentSubscription`**: `SubscriptionDetail.platform`, `isWeb`, `displayName`, `status`,
  `isAutoRenewing`, `nextChargeAt`, `price` (`WebPrice`) and `failedAttempts` for a `freekassa` row.
- **`cancelWebSubscription()` / `resumeWebSubscription()`** -> `WebSubscription`, on `SalesClient` and `SalesStore`
  (the store re-reads the subscription afterwards).
- **Three optional config tokens**: `linkAccount`, `webSubscriptionCancel`, `webSubscriptionResume` in
  `SalesCentral.json`'s `tokens`. Without one, its call fails; nothing else is affected. Regenerate the config from the admin.

### Changed
- **`401 invalid_firebase_token` from `linkAccount` keeps the session.** Before, every non-attest `401` wiped the
  token, and the tokenless re-mint resolved the install to the phone's original user, silently dropping a holder the
  phone had switched to. The call fails and the caller can retry with a fresh token.

### Unchanged
- Every Google Play path: products, purchases, restore, acknowledgement, retries, Play Integrity.
- Apps that never call the new methods behave as on 1.8.1, except that every app now sends `billing` in the user
  context, and on a first launch (no country remembered) `start()` waits up to 3 s for Play's country before the
  bootstrap.

## [1.8.1] - 2026-12-03

The server now hears why a phone cannot attest. Source-compatible with 1.8.0; nothing changes for the app.

### Changed
- **Every Play Integrity error code now reaches the server.** When Play cannot issue a token, the call still goes out
  as an `unavailable:<code>` claim, as 1.6.0 does for Google's retryable codes, and now also for the others: no Play
  Store (`-2`), Play services missing or outdated (`-6`, `-15`), an outdated Play Store (`-14`), the API not
  available (`-1`)… The server refuses those (`401 attestation_required`) and logs the code, so phones that fail
  before ever reaching it (Huawei and other phones without Google Play, emulators) can be counted and told apart.
  Before, they failed on the phone and the server saw only the challenge request.

### Unchanged
- What the app sees: the call still fails with the device's own `SalesError.Network`, `integrityErrorCode` set,
  and the error is still logged once per code. The session and the stored key are kept.
- To a server that does not advertise the Play Integrity protocol, nothing is sent, as before.

## [1.8.0] - 2026-11-27

Additive: Play Billing's own code on its failures. Same wire protocol; source-compatible with 1.7.0.

### Added
- **`SalesError.Network.billingResponseCode`** — Google Play Billing's `BillingResponseCode` when it refused a call:
  the connection, a product query (`loadProducts()`), or the purchase query of an already-owned purchase;
  `SERVICE_TIMEOUT` (`-3`) for a connection or call Play never answered. `FEATURE_NOT_SUPPORTED` (`-2`) is the
  device's Play Store — an app can now offer its update without parsing the message; `BILLING_UNAVAILABLE` (`3`) is
  an out-of-date Play Store or a country / account Play cannot bill, so not by itself a reason to ask for an update.
  Null for every other `Network` error.

### Unchanged
- The messages (they still end with `(<code>)`) and which failures are retried.

## [1.7.0] - 2026-10-12

Additive: promo codes. Same wire protocol for every existing call; `redeemPromoCode` needs a server with the promo-codes endpoint and the `redeemPromoCode` token in SalesCentral.json (regenerate it from the admin's SDK config card).

### Added
- **`redeemPromoCode(code)`** on `SalesClient` and `SalesStore` — redeems a promo code; every business outcome is a `PromoRedemptionResult.Rejected` with a `PromoRejectReason` (the raw reason kept for codes this SDK does not know), transport failures throw `SalesError`; on success the cached user is replaced with the server's.
- **`isPromoCodeRedemptionAvailable`** — show a "Redeem code" entry only when true.
- **`PromoRedemption`, `PromoPremiumGrant`, `PromoPremiumSkip`**; the optional `redeemPromoCode` config token.

## [1.6.3] - 2026-10-08

Grace, account hold and pause made explicit, and the server's word on what is worth re-uploading. Same wire
protocol as 1.6.2; source-compatible with it (every addition is a defaulted constructor parameter or a new
property). Against a server from before 2026-10-08 it behaves like 1.6.2, except that the grace / hold flags
read the fields such servers already sent.

### Added
- **`SubscriptionDetail` says what state a subscription is in.** `isInGracePeriod` (the renewal failed, access
  continues until `gracePeriodExpiresAt`), `isOnHold` (Google Play's account hold: no access, Google still
  retrying the charge — fixing the payment method restores it, so never sell a second subscription over it;
  on Apple data, billing retry after grace) and `isPaused`, read against the clock like `PremiumState.isPaid`,
  plus the fields behind them the server has always sent and 1.6.2 dropped: `billingIssueDetectedAt`,
  `gracePeriodExpiresAt`, `isInBillingRetry` — and `autoResumeAt`. Both grace and hold read `status ==
  "billing_retry"`; apps no longer need to infer a hold from `premium` (audit B, M4).
- **`CurrentSubscriptionResponse.pausedSubscription`**: a Google Play subscription the user paused — not the
  current `subscription` (still null then, as before) — with its `autoResumeAt`. Servers from 2026-10-08.
- **`AppliedReceipt.retryable`**: the server's additive per-receipt flag (servers from 2026-10-08).

### Changed
- **A receipt the server calls final is not retried.** When the server says `retryable: false` the purchase is
  rejected for good — `PurchaseResult.NotEntitled(code)`, left unacknowledged so Google refunds it, never
  uploaded again — whatever the code: `verification_failed` for a purchase token Google does not know (404 on
  both purchase endpoints, or a subscription expired more than 60 days ago) used to be retried for Play's whole
  3-day window, a Play Integrity token each time. `retryable: true` is retried whatever the code. Without the
  flag (an older server) the code decides, as before (`expired_transaction`, `revoked_transaction`,
  `invalid_transaction`, `invalid_receipt` final; the rest retried). The purchase ledger remembers such a
  rejection (`terminal` in its record), so a later sweep or re-buy answers it without an upload; records from
  1.6.2 read as before.

## [1.6.2] - 2026-10-07

Play Integrity at scale, final review follow-ups. Same wire protocol and server as 1.6.1 (pairs with
SalesCentral `cbaff07` or later); source-compatible with 1.6.1.

### Fixed
- **A device key the Keystore never reads or uses again is replaced.** Some OS updates leave a key whose alias is
  still there and whose key blob is not usable ("invalid key blob"). 1.6.1 rightly kept a key the Keystore could
  not serve right now, but it kept that one forever too, failing every attested call (no spends, rewards or
  purchase uploads) until the app's data was cleared. Now a device key that fails to read or sign **3 times in a
  row over at least an hour** — counted on the device, across launches — is treated as lost: deleted, and a new
  key registered (one Play Integrity verdict). Any success starts the count again, so a Keystore that is merely
  busy still costs nothing.
- **The Keystore retry date no longer rides backups.** 1.6.1 kept "this device's Keystore cannot make keys, try
  again in a week" in the app's SharedPreferences, which Auto Backup restores onto other phones. It now lives,
  with the failure count above, in a small file in `Context.getNoBackupFilesDir()`
  (`salescentral-device.properties`), which backups never carry; a restored install starts clean. The value
  1.6.1 left in the preferences is removed. (A client built without a Context keeps it in memory.)

### Deprecated
- `TokenStore.readDeviceKeyRetryAt()` / `writeDeviceKeyRetryAt()` (added in 1.6.1): no longer used — the SDK keeps
  device state off backups itself.

## [1.6.1] - 2026-10-07

Play Integrity at scale, second security review. Supersedes 1.6.0, which was never published. Pairs with a
SalesCentral server at or after `cbaff07` (2026-10-07); against a server that does not advertise the protocol
it behaves exactly like 1.4.3. Source-compatible with 1.4.3: the `DeviceAttestService` device-key members
added in 1.6.0 (never published) are now `suspend`, and `deleteDeviceKey` is new — all with defaults; the
`TokenStore` gains a defaulted pair; nothing removed.

### Changed
- **Token calls are signed too.** A key registered with a device key signs every call that carries a Play
  Integrity token, not only the ones riding the trust: `x-attest-assertion: <base64 token>.<base64 signature>`
  over the same clientDataHash. The server checks it before it spends a decode, so a stolen session token plus
  a token minted on another device no longer passes as this phone. A key without a device key (registered by
  SDK 1.5 or older), and any call to a server that does not speak the protocol, carry the token alone, as before.
- **No second, claim call after a 503.** A token the server could not verify (`503 integrity_unavailable`) is
  the answer: the server weighed its outage grace on that signed call itself. (1.6.0 followed it with a signed
  `unavailable:0` claim.)
- **The Keystore off the calling thread.** Creating, reading, signing with and deleting device keys runs on
  `Dispatchers.IO` — they are blocking IPCs (generating a key in the TEE can take hundreds of milliseconds), and
  a credit spend may be called from the main thread.
- **A busy Keystore is not a lost key.** A device key the Keystore cannot read or use right now fails the call
  with `SalesError.Network` (`android_keystore: …`, no `integrityErrorCode`) and is kept; only a key that is not
  there, or that the platform invalidated for good, is replaced. (1.6.0 replaced it on any read failure — a
  registration and an orphaned key each time.)
- **A broken Keystore is retried weekly, not at every launch.** When the Keystore cannot create a device key
  the SDK remembers it in the token store (`device_key_retry_at_ms` in the default store) and carries a token
  on every call for a week before trying again. (1.6.0 forgot at every cold start and re-registered — about
  two tokens and an orphaned server record per launch.)
- **Replaced device keys are deleted**: when a key is replaced (its device key lost, the server no longer
  knowing it, an older SDK's key) and when a registration fails after its device key was made.

### What the server does with it (central_sales_rest cbaff07)
- A token call on a key with a device key needs that key's signature (`401 unknown_attest_key` without it, on
  which every SDK registers a key of its own; `401 invalid_assertion` for a wrong one).
- Outage grace and admission only while the server itself sees Google failing on registered devices' tokens.
- In production, an app without the Play Integrity response-encryption keys refuses Play Integrity (`403
  attest_config_missing`) unless the operator opts in to Google decodes.

### Notes
- The Keystore path itself still runs only on a device: smoke-test a release build (GO AI's T4).

## [1.6.0] - 2026-10-07 (not published — superseded by 1.6.1)

Its token calls were unsigned, and it followed a 503 with a claim call; servers from `cbaff07` refuse an
unsigned token on a key registered with a device key. Kept here for the record.

Play Integrity at scale, security-reviewed: trust bound to a device key. Supersedes 1.5.0, which was never
published. Pairs with a SalesCentral server at or after `6fa85bc` (2026-10-07). Against an older server it
behaves exactly like 1.4.3. Source-compatible with 1.4.3:
- four new `DeviceAttestService` members, all with defaults: `supportsDeviceKey`, `createDeviceKey`,
  `deviceKeyPublic`, `signWithDeviceKey`;
- the `TokenStore` pair from 1.5.0, with defaults;
- nothing removed.

### Changed
- **Trust is bound to a key on the phone.**
  - At registration the SDK creates an Android Keystore EC P-256 device key and binds it into the registration's
    verdict (nonce = SHA256(challenge ‖ SHA256(SPKI))). The key never leaves the device and is not in backups.
  - A call that rides the server's trust goes out as `x-attest-assertion: trust:<signature>`. The signature is
    ECDSA-SHA256 by that key over clientDataHash for a fresh challenge. It costs one extra (cheap) request for the
    challenge, and no Play Integrity token.
  - 1.5.0's unsigned `trust` let anyone holding the session token and key id — a leaked JWT, a copied prefs file —
    ride the trust from anywhere. Servers no longer honour it.
- **Keys from 1.5.0 or older are replaced once** by one with a device key, at the first call that could ride the
  trust. That costs two or three tokens, once.
- **Only Google's retryable integrity errors are claimed as an outage:** `-3`, `-8`, `-12`, `-17`
  (CLIENT_TRANSIENT_ERROR in the classic API), `-100`, and 0 for no answer within 25 s.
  - Every other code (`-1`, `-2`, `-14`, `-15`, `-16`, …) surfaces as `SalesError.Network` with its
    `integrityErrorCode`, and is logged once at error level. A misconfigured app fails loudly instead of quietly
    starting unverified installs.
  - Claims from a device with a device key are signed (`unavailable:<code>:<signature>`); a device with no key yet
    sends `unavailable:<code>`.
- **A token the server could not verify** (`503 integrity_unavailable`: Google down, the server's own limits) is
  followed by one signed claim, which the server's outage grace may admit.
- **The protocol needs `playIntegrity.version` ≥ 2 in the challenge.** A 1.5.0-era advertisement (no version) is
  treated as none. A device key is created only for a server that speaks the protocol; an older server would not
  expect it in the registration nonce.

### What the server does with it (central_sales_rest 8d3034e, 6fa85bc, 9e23e69)
- Trust and outage grace admit only calls signed by the registered device key, for a live, verified user.
- A brand-new install becomes a provisional identity only while the server itself sees Google failing.
- SDK ≤1.4.3 tokens are decoded on every call.
- Trust 0 is a full kill switch.

### Notes
- A device whose Keystore cannot make keys keeps working with a token on every call, without a re-registration
  loop.
- The JVM tests use a software key store in place of the Android Keystore. The Keystore path itself runs only on a
  device: smoke-test a release build (GO AI's T4).

## [1.5.0] - 2026-10-05 (not published — superseded by 1.6.0)

Its trust was a bearer credential (droid T3 security review). Kept here for the record.

Play Integrity at scale. Needs nothing from the app; pairs with a
SalesCentral server from 2026-10 (`central_sales_rest` 4bf5ce3) and behaves
exactly like 1.4.3 against an older one. Source-compatible with 1.4.3: two
`TokenStore` methods with default implementations, nothing removed.

### Changed
- **About one Play Integrity token a day instead of one per attested call.**
  The server now trusts a device for a while after a good verdict (24 h by
  default, per app). An attested call that carries the user's session —
  a bootstrap after the first, a credit spend, a reward claim, a purchase
  upload — goes out with the device key alone (`x-attest-assertion: trust`,
  no challenge, no token); only `401 attestation_required` (trust missing or
  stale) costs one token, and the call is retried once with it. A tokenless
  bootstrap and a restore still carry a token: the server resolves an
  identity on those. With 1.4.3 a GO AI-like app spent ~19 tokens per active
  user per day, so Google's default 10,000 covered ~525 daily users; now it
  covers roughly 10,000, less one per new install and per restore. Faster
  too: a trusted call is one round trip instead of a challenge, a classic
  token ("a few seconds") and the call.
- **A Google outage or an exhausted quota no longer fails attested calls on
  the device.** When Play cannot issue a token (an integrity error code, or
  no answer within 25 s), or the server cannot verify the key registration
  (`503 integrity_unavailable`), the call goes out as
  `x-attest-assertion: unavailable:<code>` and the server's outage policy
  decides: a device verified recently keeps working; a new install starts as
  an unverified identity (no signup credits; purchases apply; spends,
  rewards and restores wait); otherwise 503. A claim the server refuses
  surfaces the device's own `SalesError.Network` (with `integrityErrorCode`),
  as 1.4.3 did. A server that cannot be reached, or a failed verdict, is not
  an outage and is not claimed.
- The protocol is used only once the server advertised it (the attest
  challenge's `playIntegrity.trustSeconds`, kept in the token store —
  `TokenStore.readServerIntegrityTrust` / `writeServerIntegrityTrust`, new,
  with defaults: a custom store just re-learns it after a relaunch).
  `trustSeconds: 0` means a token per call; a challenge without the field
  turns it all off again (e.g. a rolled-back server).

### Notes
- Classic requests, not standard ones, on purpose: Google meters classic
  requests and standard *preparations* against one daily token quota, and
  standard tokens can only be decoded on Google's servers, which a second
  quota meters; with about a token a day per device, classic plus the
  server's local decryption is the cheapest
  (developer.android.com/google/play/integrity/setup).
- New server code: `integrity_unavailable` (HTTP 503) — the server could not
  ask Google about this device right now; retry later.
- The SDK's identity preferences file gains one key,
  `server_integrity_trust_seconds` (server configuration, harmless to back up).

## [1.4.3] - 2026-10-05

Review fixes on top of 1.4.2 (neither was published). Source-compatible
with 1.4.2: `PurchaseResult.Success` gains a defaulted property and
`SalesError.Network.integrityErrorCode` becomes public; no new subtype.

### Fixed
- **Re-buying a purchase the server already applied never re-uploads it.**
  On "already owned" the SDK uploaded the purchase again even when its own
  record showed the server had applied it; a failed re-upload (offline, a
  Play Integrity quota, a 5xx) marked the sale "not applied" and threw
  `ReceiptUpload`, and from then on only a successful upload could finish it
  — a long outage meant Google refunding a sale the server had granted. It
  is now only acknowledged / consumed (no server call), and `purchase()`
  returns `Success`.
- **The retry machinery runs after any successful bootstrap.** Only
  `start()`'s own bootstrap started it: an app that refreshed through
  `store.bootstrap()` after a failed `start()` got no foreground, network or
  timer retries. Now every successful bootstrap starts it, and so does a
  purchase made while a user exists.
- **A hung call can no longer stall the SDK.** A Play Integrity token
  request now gives up after 25 s, and Play's acknowledge, consume and
  purchase / product queries after 20 s. Before, one request Play never
  answered blocked every bootstrap, credit spend, restore and purchase
  upload for the life of the process (asserted calls take turns since
  1.4.2), or every purchase's finish.
- **Finishing goes on while Play still lists a purchase unfinished.** A
  stale "not owned" from Play's cache, or the 3-day mark passing, could
  leave an applied purchase unacknowledged (refunded) or a pack the server
  had acknowledged unconsumed (blocking a re-buy). A purchase the server
  applied is now finished on every sweep until Play stops listing it; a pack
  Play lists as acknowledged — only the server acknowledges one, after
  applying it — is consumed without an upload.
- **Passes bought under SDK ≤ 1.4.1 are left alone.** 1.4.2 uploaded and
  consumed every acknowledged `non_renewing_subscription`: one with no
  record on this server would be granted again, and a consumed pass cannot
  be restored. An acknowledged pass is now consumed only when this SDK
  applied it; an older SDK's pass stays as it was (and, as under 1.4.1,
  cannot be bought again on that account).
- **Fewer Play Integrity tokens on rejections only an operator can fix.**
  `product_not_registered`, `package_name_mismatch`, `ownership_boundary`,
  `production_receipt_on_sandbox_user` and `transaction_owner_mismatch`
  are retried after 10 min, 1 h, 4 h, then every 8 h (about 11 uploads over
  3 days instead of about 40). Every retry wait is spread ±20%, so devices
  that failed together don't retry in the same second.

### Added
- `PurchaseResult.Success.alreadyApplied`: true when Play answered "already
  owned" — nothing was charged — and the purchase had been applied before;
  don't count such a Success as a sale. False for a purchase this call
  charged.
- `SalesError.Network.integrityErrorCode` is public: Google's
  `IntegrityErrorCode` when Play Integrity could not produce a token (e.g.
  `-14` PLAY_STORE_VERSION_OUTDATED), `0` when it failed without one (a
  timeout), null for a transport failure.

### Docs
- README: what `<package>.centralSales.purchases` holds and why apps need
  not exclude it from Auto Backup; `alreadyApplied` in the purchase example;
  the retry schedules; older SDKs' passes.
- `PurchaseResult.NotEntitled` lists `already_owned_purchase_not_found`.
- `purchase()`: an `InvalidState` from Play's listener can, rarely, follow a
  charge Play then completes (the sweep applies it).
- 1.4.2's "every existing call site keeps compiling" was wrong; corrected
  below.

## [1.4.2] - 2026-10-05

Google Play sales made correct. Existing call sites keep compiling, with
one exception: a `when` over `SalesError`'s subtypes with no `else` branch
must now handle the new `SalesError.ReceiptNotApplied`. "Changed" lists what
an app that branches on purchase outcomes should re-read.

### Fixed
- **Subscriptions can be listed and sold.** The server sends a
  subscription's type as `auto_renewable_subscription`, but the SDK only
  recognised `"subscription"`, a value the server never sends. Every
  subscription was asked for as a one-time product, Play returned nothing,
  and `purchase(activity, id)` threw `product_not_found`. Products are now
  queried by the server's real types: `auto_renewable_subscription` as a
  subscription; `consumable`, `non_consumable` and
  `non_renewing_subscription` as one-time products; an unknown type under
  both. `"subscription"` still works.
- **A purchase is acknowledged or consumed only when the server applied
  it.** The server answers HTTP 200 even when it did not apply the receipt
  (`ok: false` per receipt). The SDK used to acknowledge or consume on any
  200: a token pack rejected with `verification_failed` was consumed (paid
  for, never credited, never refundable), and a rejected subscription was
  acknowledged, which cancels Google's 3-day automatic refund. Now only
  `ok: true` finishes a purchase. A rejection that can never apply
  (`expired_transaction`, `revoked_transaction`, `invalid_transaction`,
  `invalid_receipt`) is left unacknowledged, so Google refunds it. Any other
  (`verification_failed`, `product_not_registered`, `pending_transaction`,
  identity and ownership codes, unknown codes) is left unacknowledged and
  retried.
- **Unfinished purchases are retried while the app runs, not only at the
  next launch.** A sweep of Play's purchase list runs on launch, on every
  return to the foreground, as soon as the network returns after a network
  failure, and on a backoff timer (30 s, 2 min, 10 min, 30 min, 1 h, then
  every 2 h). It stops when Play's 3-day acknowledgement window has passed.
  What it knows survives process death: a purchase the server already
  applied is only acknowledged (no second upload), a rejection for good is
  never uploaded again. The server is idempotent on the transaction id, so a
  retry never grants twice. A sweep that cannot reach Play, or cannot list
  its purchases, waits out the same backoff; only a network failure (not a
  Play Integrity quota) is retried as soon as the network returns.
- **Play's answer to acknowledge / consume is checked.** It used to be
  dropped. A transient refusal is retried at once (3 attempts in all), and
  any refusal again by the retry loop; a purchase the server applied still
  reports `Success`.
- **A token pack acknowledged by someone else is still consumed**, so the
  same pack can be bought again. A subscription the server reports it
  acknowledged itself (its new acknowledge backstop, `acknowledged: true` on
  the receipt's result) is not acknowledged a second time.
- **Connecting to Play never hangs.** A disconnect before setup finished, or
  no answer within 15 s, now fails the attempt instead of blocking every
  later product load and purchase. The client also turns on Play's automatic
  service reconnection.
- **An OK from Play with no purchase in it no longer hangs `purchase()`**
  (and every purchase after it).
- **A failed Play query on the "already owned" path is reported as
  `SalesError.Network`**, not as `NotEntitled("already_owned_purchase_not_found")`.
- **A Play Integrity error no longer replaces the device key.** Any failure
  to sign used to discard the key and register a new one (two more integrity
  tokens, a new device record, then a forced session re-mint), whether the
  device was offline, over quota or had an outdated Play Store. The key is
  now kept; only the server saying it does not know the key replaces it.
  Google's transient Play Integrity errors are retried twice on the same
  request. The error message now names the Play Integrity code
  (`play_integrity: TOO_MANY_REQUESTS (-8): …`).
- **Asserted calls take turns.** One attested call at a time, from signing
  until the server answers, and identical `createOrFetchUser` calls (start-up
  bootstrap, refreshes, paywall cache misses) share one request: fewer Play
  Integrity tokens, and no token-mismatch re-mint races.
- **`start()` names why bootstrap failed.** It said "likely offline" for
  every failure; now only a network error says that.
- `SalesCentral.reset()` releases the Play connection; a later
  `configure()` no longer leaves a second purchase listener running.

### Added
- `AppliedReceipt.acknowledged`: true when the server acknowledged the Play
  purchase itself; null when it did not say.
- `SalesError.ReceiptNotApplied(reason)`: the cause of a `ReceiptUpload`
  when the server answered but did not apply the receipt; `code` reads
  through to the server's code.
- `AttestKeyInvalidatedException`: for a custom `DeviceAttestService` whose
  hardware key is gone; the only signing failure that replaces the key.
- `SalesProduct.TYPE_AUTO_RENEWABLE_SUBSCRIPTION`, `TYPE_CONSUMABLE`,
  `TYPE_NON_CONSUMABLE`, `TYPE_NON_RENEWING_SUBSCRIPTION`: the server's
  product types.

### Changed
- **`PurchaseResult.NotEntitled` now means a rejection for good, and the
  purchase is left unacknowledged** (Google refunds it within 3 days). It
  used to be acknowledged first, and also covered `product_not_registered`.
- **A rejection a retry can fix now throws `SalesError.ReceiptUpload`**
  with a `ReceiptNotApplied` cause, instead of returning `NotEntitled`. As
  before, the user is charged and the SDK keeps retrying; Google refunds it
  if it is never applied. So does an answer with no per-receipt result
  (`no_receipt_result`), which used to return `Success`.
- A `non_renewing_subscription` purchase is consumed, not acknowledged, so a
  pass can be bought again.
- The SDK stores unfinished-purchase state in
  `<package>.centralSales.purchases` (app-private, hashed purchase tokens,
  pruned after 4 days).
- Internal: `SalesClient.claimTransaction` / `unclaimTransaction` /
  `uploadObservedTransaction` are gone (purchase processing lives in
  `PlayBillingConnector`).

## [1.4.1] - 2026-09-12

Three fixes from the consuming app's P1 phase review. No signature changes;
every existing call site keeps compiling and behaving, except where noted
as the fix.

### Fixed
- **A pre-bootstrap `loadProducts()` no longer poisons the product cache.**
  `SalesCentral.loadProducts()` used to cache its first fetch for the life
  of the process whatever it produced — and a call made before `start()`
  had absorbed the config bundle (the SKU list still empty; a paywall
  opened during the bootstrap window, or after an offline launch) produced
  an empty list, so every later paywall stayed empty until relaunch even
  after bootstrap succeeded. The cache (`ProductsLoader`, internal) now
  retains a fetch only when it succeeded with at least one product: a
  fetch that failed (Play unreachable) or came back empty evicts itself as
  it finishes, and `loadProducts()` does not start one at all while no SKU
  is known — it answers an empty list without caching it, so the next call
  (or `start()`'s prefetch once bootstrap lands) fetches for real.
  Concurrent callers still share one in-flight job; `reloadProducts()`
  still forces a fresh one. The `loadProducts()` KDoc, which claimed a
  pre-bootstrap call "starts the product load now", now describes this.
  Gate a paywall on bootstrap (`store.user` non-null) if an empty
  pre-bootstrap answer is not acceptable.
- **Observer-path grants reach `SalesStore.user`.** After the Play observer
  uploaded an out-of-band purchase (a pending consumable resolving, the
  launch sweep after a process death, a purchase completing after its
  screen was gone), it called `store.refreshSubscription()`, which copied
  only `premium` onto the store's own stale user — the credits the upload
  had already put on `SalesClient.currentUser` never reached `user.credits`.
  `refreshSubscription()` now rebuilds `user` from the client's snapshot
  (when there is one) and applies the fetched `premium` on top; premium
  still comes from the GET alone, and a failed GET still leaves `user` /
  `subscription` untouched. Subscriptions were unaffected; this is
  consumables only.
- **`SessionTracker.start()` is thread-safe.** Its idempotency guard was an
  unsynchronised null check, so two bootstraps racing each other (the
  SDK's own and an app's defensive one) could register two process
  lifecycle observers and record every session twice. The check-and-set
  is now under a lock; `stop()` uses the same one.

### Added
- `SessionTracker` gained an `internal` constructor taking the lifecycle
  provider, so the JVM tests can count registrations; the public
  `SessionTracker(client)` constructor is unchanged.

## [1.4.0] - 2026-09-12

Restore and post-purchase failures become distinguishable. Every existing
call site keeps compiling; see "Changed" for the one thrown-type change.

### Added
- **`SalesStore.restorePurchasesResult(): RestorePurchasesOutcome`** — the
  call to wire to a "Restore purchases" button. Runs the same sequence as
  `restorePurchases()` (analytics-only guard → `restoreUser` → mirror
  `user` / `products` / `retention` → refresh `subscription`, all before
  returning) but reports THIS call's outcome instead of collapsing it into
  the store-wide `lastError`: `Completed(result, subscription,
  subscriptionRefreshError)` carries the wire `RestoreResult` (whose
  `restored` means "an existing owner of one of the receipts was found and
  the device re-linked to it" — not "a receipt was accepted"; see the
  KDoc) plus whether the follow-up `currentSubscription()` read succeeded,
  so a caller can tell "no subscription" from "couldn't check";
  `Failed(error)` carries the `SalesError` with the store left untouched.
  `lastError` is still written on failure, so existing observers see no
  change. `restored == false` is a success, and the common one — a button
  needs its own "nothing to restore" copy for it, and must never show a
  `Failed` as that.
- **`SalesError.ReceiptUpload(productId, cause)`** — thrown by
  `SalesCentral.purchase()` when Google Play completed the purchase but the
  receipt upload failed. Unlike every other purchase error the user IS
  charged: the purchase is left unacknowledged with its upload claim
  released, and the observer re-uploads it on the next process launch
  (`start()` → `sweepUnacknowledged`, once per process; a foreground return
  does not re-sweep), earlier only if Play redelivers it or the same product
  is bought again. `cause` is the original `Network` / `Http` / `Decoding`;
  `code` / `isClientError` read through to it. Play auto-refunds a purchase
  that stays unacknowledged ≈3 days, so nothing is silently kept.

### Changed
- `SalesStore.restorePurchases()` now delegates to `restorePurchasesResult()`
  and discards the outcome — one code path; its contract (never throws,
  records failures in `lastError`, mirrors state on success) is unchanged.
  The one visible difference: a `CancellationException` from a cancelled
  caller now propagates instead of being recorded as `lastError` (swallowing
  a cancellation was a bug).
- **For integrators:** a `purchase()` that used to throw `SalesError.Network`
  / `SalesError.Http` / `SalesError.Decoding` AFTER Play completed the
  purchase now throws `SalesError.ReceiptUpload` with the original as
  `cause`. A `catch (e: SalesError)` still catches it; a `when` over the
  subtypes that wants the pre-charge meaning of `Network` / `Http` should
  branch on `ReceiptUpload` first. Failures BEFORE Play charged anything
  (connection, product lookup, dialog launch) are thrown exactly as before.
- `SalesError`'s base constructor gained an optional `cause` (default null)
  so `ReceiptUpload` chains its cause into `Throwable.cause`. No existing
  subtype's constructor, message or `code` / `isClientError` changed, but
  every subtype now goes through `Exception(message, cause)`, which
  initialises `Throwable`'s cause slot (to null) where `Exception(message)`
  left it unset — so a caller that used to `initCause(...)` a `SalesError`
  after the fact now gets `IllegalStateException` from `Throwable`. The SDK
  never did that; noted for completeness.

## [1.3.0] - 2026-09-11

### Added
- **Server-driven analytics-only.** Every config bundle (`createOrFetchUser`,
  `restoreUser`) carries the server's per-platform `analyticsOnly`
  (Settings → Android → Analytics-only (Android) in the admin). When it is
  on, `SalesCentral.start()` skips the Play Billing observer, the product
  prefetch and the subscription fetch, `SalesStore.refreshSubscription()`
  is a no-op, and transaction APIs (`loadProducts` / `purchase` /
  `applyReceipts` / `currentSubscription` / `spendCredits` / `claimReward` /
  `restorePurchases`) throw `SalesError.InvalidState("analytics_only")` — no
  `SalesCentral.json` key, no app update. Cached in the `TokenStore`
  (`SharedPreferences` in the default store) so relaunches are correct
  before bootstrap.
- `TokenStore.readServerAnalyticsOnly()` / `writeServerAnalyticsOnly(...)`
  with default implementations, so custom stores keep compiling.

## [1.2.1] - 2026-09-11

Event-tracking parity with the Swift SDK: every `track`-side API it has —
the outbox, enqueue-time `occurredAt`, `flush()`, and now registered event
properties (Swift 1.3.2) — exists here with the same semantics, bar the
deliberate never-send-directly delivery difference documented under 1.2.0.

### Added
- **Registered event ("super") properties** (port of Swift 1.3.2).
  `SalesClient.setEventProperties(mapOf(...))` — and `setEventProperty` /
  `removeEventProperty` / `clearEventProperties`, all forwarded by
  `SalesStore` too — registers properties the SDK merges into every
  subsequent `track` / `trackBatch` event, so a persistent trait segments
  event analytics without being passed at each call site. Per-call
  properties override a registered key; the merge happens at ENQUEUE time,
  so an event queued before the user exists carries the values registered
  when it was tracked, not when it flushes. In-memory (re-register each
  launch) and untouched by `clearUser()`, same as iOS. Values take the same
  shapes as `track`'s `properties` (`Map<String, Any?>`); a null value rides
  as JSON null exactly like a null per-call property. Typical use: an
  analytics-only app that handles subscriptions elsewhere registers
  `"plan" to "premium"|"trial"|"free"` from its subscription callback, then
  segments events by `properties.plan` in the admin.

## [1.2.0] - 2026-09-11

Analytics parity with the Swift SDK's outbox (1.3.1+). Every existing call
site keeps compiling; see "Changed" for the two signature changes.

### Added
- **Analytics outbox** (`Outbox.kt`, port of `Outbox.swift`): `track` /
  `trackBatch` / `recordSession` now queue into an in-memory FIFO (cap 500,
  oldest dropped) and the SDK's own drain coroutine delivers it — after the
  user is established (`ensureUser` / `restorePurchases`), on network
  reconnect (`NetworkMonitor`), and on every enqueue (coalesced into a
  single in-flight pass). Sends are token-checked (no doomed 401
  round-trips), batched at 50 events per request, and a batch is only let
  go once the server acknowledges it: network errors, 5xx and 401 re-queue
  it at the FRONT (order preserved), validation-class 4xx drop it with a
  `SalesLog` warning. Known limitations, same as iOS: memory-only (lost on
  process kill), no idempotency key (a lost 2xx can duplicate a batch on
  retry), and `clearUser()` empties the queue — **an event tracked
  immediately before `clearUser()` or process exit is dropped** before it
  ever reaches the wire; `await flush()` first if you need it delivered
  (e.g. a final `sign_out`-style event). `clearUser()` now logs a
  `SalesLog.warn` naming how many queued items it discarded, so a non-zero
  drop is at least visible in logcat even when that call was skipped.
- `occurredAt` on events: `SalesClient.track(name, properties, occurredAt =
  now)` and `SalesEvent.occurredAt` (defaults to construction time) put the
  ENQUEUE time on the wire, so a late flush no longer skews timelines.
  Previously `track` stamped `Instant.now()` at send time and `trackBatch`
  stamped one `now` for the whole batch.
- `SalesClient.flush(): FlushResult` — awaits one drain pass and reports
  `Delivered(count)` / `Retryable(reason)` / `Permanent(reason)` /
  `NothingToSend`. Production code never needs it (the SDK flushes on its
  own); it exists so a caller or a test can await delivery.
- `SalesClient.pendingAnalyticsCount`, `SalesLog.Category.OUTBOX`.
- `SalesClient` constructor gained `clock: Clock` and `outboxScope:
  CoroutineScope` (both defaulted) for tests.

### Changed
- `SalesClient.track` / `trackBatch` / `recordSession` and
  `SalesStore.track` are **no longer `suspend`** and return immediately —
  an app-side call never blocks on the 15s/30s HTTP timeouts again.
  Source-compatible for the usual call sites (calling a plain function from
  a coroutine is fine; `SessionTracker` and `SalesStore` were updated); a
  caller that passed `::track` as a `suspend` function reference needs a
  lambda. **Binary-incompatible**, though, for anyone consuming a
  precompiled artifact: dropping `suspend` changes the JVM method signature
  (it drops the trailing `Continuation` parameter and the `Any?` return
  used to bridge suspension), so a module built against 1.1.0 and shipped
  as an AAR/JAR — not rebuilt from source against 1.2.0 — can fail to link
  at runtime even though its *source* still compiles unchanged against
  1.2.0. Recompile any such dependent. `recordSession` no longer throws:
  retryable failures queue, permanent ones are logged and dropped.
- `track` used to POST the single-event wire shape (`{name, properties,
  occurredAt}`); everything now goes out as the batch shape
  (`{events: [...]}`), which the events endpoint has always accepted.
- Failed sends are no longer silently swallowed (`catch (_: Exception) {}`
  is gone): they are re-queued or logged, and `flush()` reports them.

## [1.1.0] - 2026-09-11

Toolchain release — **no public API change**. `SalesCentral`, `SalesClient`,
`SalesStore` and `PlayBillingConnector.purchase` / `loadProducts` /
`queryCurrentReceipts` keep their signatures and behaviour.

### Changed
- Build: AGP 9.4.0 with built-in Kotlin (the standalone
  `org.jetbrains.kotlin.android` plugin is no longer applied — AGP 9 rejects
  it), Kotlin 2.4.20, Gradle 9.7.1 wrapper, `compileSdk` 34 → 37 (Android
  17; minSdk stays 26). The removed `kotlinOptions { jvmTarget = "17" }`
  String DSL is now `kotlin { compilerOptions { jvmTarget = JVM_17 } }`.
  Consumers therefore need AGP 9.1+ / compileSdk 37+ (AGP 9 enforces the
  same-or-higher compileSdk rule for library consumers by default).
- Google Play Billing Library `billing-ktx` 6.2.1 → 9.1.0. Google Play has
  required Billing Library 8+ for every new app and update since 2026-08-31
  (extension deadline 2026-11-01); 9.x is supported until 2028-08-31.
  Migrations inside `PlayBillingConnector` (behaviour preserved —
  acknowledge-after-server-accept, unacknowledged-purchase auto-refund,
  single-flight purchase mutex and launch sweep are unchanged):
  - `BillingClient.Builder.enablePendingPurchases()` (removed in 8.0) →
    `enablePendingPurchases(PendingPurchasesParams)` with
    `enableOneTimeProducts()`, Google's documented functional equivalent.
    Prepaid-plan pending transactions are deliberately not opted into.
  - `queryProductDetailsAsync` (8.0) now delivers a `QueryProductDetailsResult`
    (fetched + unfetched products) — the connector reads it directly instead
    of the ktx `queryProductDetails` wrapper, and `loadProducts`' "Google Play
    did not return" warning now names WHY each SKU is missing (invalid id
    format / product not found / no eligible offer).
  - Nothing else in the connector was affected: `launchBillingFlow`,
    `queryPurchasesAsync(QueryPurchasesParams)`, the ktx `acknowledgePurchase`
    / `consumePurchase` wrappers and `Purchase` accessors kept their
    signatures. Suspended subscriptions (8.1) are not included in purchase
    queries unless opted into, so sweeps and restores see the same purchases
    as before.
- `play:integrity` 1.3.0 → 1.6.0 (API unchanged for
  `PlayIntegrityAttestService`), `kotlinx-coroutines-android` 1.7.3 → 1.11.0,
  `lifecycle-process` 2.6.2 → 2.11.0.

## [1.0.0] - 2026-07-09

Initial release — feature parity with the Swift SDK 1.2.0.

### Added
- `SalesCentral` facade: `start(context)`, assets-file configuration
  (`SalesCentral.json`), product loading from admin-registered SKUs,
  end-to-end `purchase(activity, product)` via Google Play Billing
  (acknowledge-after-server-accept), FCM push token registration.
- `SalesClient`: users (idempotent creation via stable clientId), receipts,
  subscriptions, credits + spend receipts with idempotency keys, retention
  rewards, sessions, custom events, user properties, paywalls, remote
  config, experiments.
- `SalesStore`: `StateFlow`-based observable state for Compose.
- Play Integrity device attestation (`"playIntegrity": true` in
  `SalesCentral.json`) — sessions attest like the iOS SDK's App Attest and
  run as production identities; without it, sessions are sandbox
  identities.
- Out-of-band purchase observer (renewals, pending purchases, launch
  sweep of unacknowledged purchases).
