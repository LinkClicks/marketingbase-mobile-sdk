# MarketingBase for iOS

Swift, no dependencies, iOS 14+. Ships its privacy manifest (`PrivacyInfo.xcprivacy`).

## Install

Xcode → File → Add Package Dependencies → `https://github.com/LinkClicks/marketingbase-mobile-sdk`
(Up to Next Major from 0.2.0), product **MarketingBase**.

## Use

```swift
import MarketingBase

// In the App init (SwiftUI) or application(_:didFinishLaunchingWithOptions:):
MarketingBase.start(pixelKey: "<your pixel key>")

// Screens. SwiftUI, on each screen's root view:
ProductView().marketingBaseScreen("Product", path: "/products/[id]")
// UIKit, in viewDidAppear:
MarketingBase.screen("Product", path: "/products/[id]")

// Conversions, with the website's event names:
MarketingBase.track("purchase", value: 19.99, currency: "USD", params: ["order_id": "A-1001"])

// Deep links, so ad clicks and UTMs are credited:
.onOpenURL { MarketingBase.handleDeepLink($0) }

// Signed in or not: true at sign-in, false at sign-out (remembered across launches).
MarketingBase.setSignedIn(true)

// Consent:
MarketingBase.setEnabled(false)
```

Use the route pattern as the path (`/products/[id]`), never ids or personal data.

**App Store privacy label:** "Product Interaction" and, if you track purchases, "Purchase
History": used for analytics, not linked to the user, not used for tracking.
