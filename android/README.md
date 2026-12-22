# MarketingBase for Android

Kotlin, no dependencies beyond the Kotlin standard library, minSdk 21. Needs only `INTERNET`.

## Install

```kotlin
// app/build.gradle.kts, with mavenCentral() in the repositories
implementation("app.marketingbase:sdk:0.2.0")
```

## Use

```kotlin
import app.marketingbase.sdk.MarketingBase

// In Application.onCreate(). trackActivities reports each Activity as a screen.
MarketingBase.start(this, "<your pixel key>", trackActivities = true)

// Compose or fragments:
MarketingBase.screen("Product", "/products/[id]")

// Conversions, with the website's event names:
MarketingBase.track("purchase", value = 19.99, currency = "USD", params = mapOf("order_id" to "A-1001"))

// Deep links, in onCreate and onNewIntent, so ad clicks and UTMs are credited:
MarketingBase.handleDeepLink(intent?.data)

// Signed in or not: true at sign-in, false at sign-out (remembered across launches).
MarketingBase.setSignedIn(true)

// Consent:
MarketingBase.setEnabled(false)
```

Use the route pattern as the path (`/products/[id]`), never ids or personal data.

**Google Play Data safety:** "App interactions" and, if you track purchases, "Purchase
history": collected, not shared, for analytics.
