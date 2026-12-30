# React Native

There is no ready-made React Native package yet. The chat is a native screen, so a small native module is
enough: it calls the SDK and passes a few events to JavaScript. The files are in
[bridges/react-native](../bridges/react-native):

| File               | Where it goes                                            |
| ------------------ | -------------------------------------------------------- |
| `TruSendModule.kt` | next to `MainApplication.kt`, with your package name in it |
| `trusend.ts`       | your JavaScript sources                                  |

This page covers Android. On iOS the same `trusend.ts` talks to a Swift module: its files and setup are in the
[iOS repository](https://github.com/TruSend/trusend-ios/blob/main/Docs/react-native.md).

## Setup

1. Add the SDK to `android/app/build.gradle` as in [Installation](../README.md#installation).
2. In `android/build.gradle` set `minSdkVersion` to 24 or later, `compileSdkVersion` to 35 or later and
   `kotlinVersion` to 2.1 or later. React Native 0.80 and later already do.
3. Copy `TruSendModule.kt` and change its first line to your package.
4. Add the package in `MainApplication.kt`:

   ```kotlin
   PackageList(this).packages.apply {
       add(TruSendPackage())
   }
   ```
5. Copy `trusend.ts` into your JavaScript sources.
6. Do the steps from [Before you start](../README.md#before-you-start): the App ID and the app's host in
   **Allowed Domains**.

**Expo.** The SDK is native code, so Expo Go cannot run it. Use a development build (`npx expo prebuild`, then
`npx expo run:android`) and do the steps above in the generated `android` project. `prebuild --clean` recreates
that folder, so keep the files outside it and add them again, or wrap the steps in a config plugin.

**New Architecture.** The module uses the classic native module API, which the New Architecture runs through its
interop layer.

## Use

```ts
import { TruSend } from './trusend';

// Once at app start.
TruSend.configure('your-app-id');

// From a button.
<Button title="Contact support" onPress={() => TruSend.present()} />
```

Signed-in users, see [Signed-in users](../README.md#signed-in-users) for what the token is:

```ts
TruSend.identify(async () => {
  const response = await fetch('https://api.example.com/support-token', { headers: authHeaders() });
  return response.ok ? (await response.json()).token : null;
});

// When the user signs out:
TruSend.logout();
```

Unread counter:

```ts
useEffect(() => {
  TruSend.unreadCount().then(setUnread);
  const subscription = TruSend.onUnreadCountChange(setUnread);
  return () => subscription.remove();
}, []);
```

Cart and links. Both handlers answer through a promise; the chat waits for the answer for up to 30 seconds, then
treats it as "no":

```ts
// The item comes from a card in the conversation: look the variant up in your own catalog.
TruSend.setOnAddToCart(async (item) => cart.add(item.variantId, item.quantity));

// The address comes from a message, not from your app: route only what you recognize.
TruSend.setOnOpenURL(async (url) => {
  if (!url.startsWith('https://shop.example.com/')) return false; // the SDK opens the browser
  navigation.navigate(routeFor(url));
  return true;
});
```

On Android the chat is a screen above yours: a route opened by the link handler is seen when the visitor leaves
the chat.

The rest maps one to one: `setScreen`, `setConsent`, `setShopifyCart`.

## Push notifications

Push stays in native code, as in [Push notifications](../README.md#push-notifications): your
`FirebaseMessagingService` passes the token and the data to the SDK. A notification may start the app without
JavaScript, so configure the SDK in `MainApplication.onCreate` as well, with the same App ID:

```kotlin
TruSend.configure(this, "your-app-id")
```

The call from JavaScript then changes nothing: pass the language and the theme here, in `TruSendOptions`. This
call also lets Android restore the chat after it stopped your app in the background; without it the chat
closes and your app is shown.

An app has one `FirebaseMessagingService`. If `@react-native-firebase/messaging`, `expo-notifications` or another
library brings its own, extend that class, pass the TruSend messages to the SDK and everything else to `super`,
and declare your class in the manifest instead of theirs.

## What is not bridged

`TruSendChatFragment` (the chat inside your own screen) needs a native view component and is not part of this
example. The log (`TruSend.logLevel`, `TruSend.onLog`) and the notification icon are set in native code.
