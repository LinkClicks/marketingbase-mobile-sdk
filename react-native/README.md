# @marketingbase/react-native

MarketingBase app analytics for React Native and Expo. TypeScript, no native code.

## Install

```bash
npx expo install @marketingbase/react-native @react-native-async-storage/async-storage
# optional, for the app version and device model:
npx expo install expo-application expo-device
```

## Use

```tsx
import MarketingBase from '@marketingbase/react-native';

// Once, as the app starts (the root layout or App.tsx):
MarketingBase.start({ pixelKey: '<your pixel key>' });

// expo-router: in app/_layout.tsx
import { useMarketingBaseScreens } from '@marketingbase/react-native/expo-router';
export default function RootLayout() {
  useMarketingBaseScreens();          // or ({ ignore: ['/'] }) when the index route only redirects
  // ...
}

// React Navigation: on the NavigationContainer
import { trackNavigationState } from '@marketingbase/react-native';
<NavigationContainer onStateChange={trackNavigationState}>

// Conversions, with the website's event names:
MarketingBase.track('purchase', { value: 19.99, currency: 'USD', order_id: 'A-1001' });

// Signed in or not: true at sign-in, false at sign-out (remembered across launches).
// Analytics then splits signed-in people from everyone else, as on the website.
MarketingBase.setSignedIn(true);

// Consent:
MarketingBase.setEnabled(false);
```

Deep links are read on their own (React Native `Linking`), so ad clicks and UTMs are credited.
Screens use the route pattern (`/products/[id]`), never ids.
