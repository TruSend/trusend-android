# Flutter

There is no ready-made Flutter plugin yet. The chat is a native screen, so a method channel is enough: Dart calls
the SDK through it, and the SDK asks Dart for a token, a cart result or a link decision the same way. The files are
in [bridges/flutter](../bridges/flutter):

| File               | Where it goes                                           |
| ------------------ | ------------------------------------------------------- |
| `TruSendBridge.kt` | next to `MainActivity.kt`, with your package name in it |
| `trusend.dart`     | `lib/`                                                  |

This page covers Android. On iOS the same `trusend.dart` talks to a Swift class: its file and setup are in the
[iOS repository](https://github.com/TruSend/trusend-ios/blob/main/Docs/flutter.md).

## Setup

1. Add the SDK to `android/app/build.gradle.kts` as in [Installation](../README.md#installation). The
   repositories of a Flutter project are listed in `android/build.gradle.kts`, under `allprojects`.
2. In `android/app/build.gradle.kts` set `minSdk` to 24 or later and `compileSdk` to 35 or later; in
   `android/settings.gradle.kts` set the version of the `org.jetbrains.kotlin.android` plugin to 2.1 or later.
3. Copy `TruSendBridge.kt`, change its first line to your package and create the bridge in `MainActivity.kt`:

   ```kotlin
   class MainActivity : FlutterActivity() {
       override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
           super.configureFlutterEngine(flutterEngine)
           TruSendBridge(this, flutterEngine.dartExecutor.binaryMessenger)
       }
   }
   ```
4. Copy `trusend.dart` into `lib/`.
5. Do the steps from [Before you start](../README.md#before-you-start): the App ID and the app's host in
   **Allowed Domains**.

## Use

```dart
import 'trusend.dart';

// Once at app start, after WidgetsFlutterBinding.ensureInitialized().
await TruSend.configure('your-app-id');

// From a button.
ElevatedButton(onPressed: TruSend.present, child: const Text('Contact support'));
```

Signed-in users, see [Signed-in users](../README.md#signed-in-users) for what the token is:

```dart
await TruSend.identify(() async {
  final response = await http.get(Uri.parse('https://api.example.com/support-token'), headers: authHeaders());
  return response.statusCode == 200 ? jsonDecode(response.body)['token'] as String : null;
});

// When the user signs out:
await TruSend.logout();
```

Unread counter:

```dart
TruSend.onUnreadCountChange = (count) => setState(() => unread = count);
final current = await TruSend.unreadCount();
```

Cart and links. The chat waits for the answer for up to 30 seconds, then treats it as "no":

```dart
// The item comes from a card in the conversation: look the variant up in your own catalog.
await TruSend.setOnAddToCart((item) => cart.add(item['variantId'] as String, item['quantity'] as int));

// The address comes from a message, not from your app: route only what you recognize.
await TruSend.setOnOpenURL((url) async {
  if (url.host != 'shop.example.com') return false; // the SDK opens the browser
  router.go(url.path);
  return true;
});
```

On Android the chat is a screen above yours: a route opened by the link handler is seen when the visitor leaves
the chat.

The rest maps one to one: `setScreen`, `setConsent`, `setShopifyCart`.

## Push notifications

Push stays in native code, as in [Push notifications](../README.md#push-notifications): your
`FirebaseMessagingService` passes the token and the data to the SDK. A notification may start the app without
Dart, so configure the SDK in `Application.onCreate` as well, with the same App ID:

```kotlin
class App : Application() { // android:name=".App" in the manifest
    override fun onCreate() {
        super.onCreate()
        TruSend.configure(this, "your-app-id")
    }
}
```

The call from Dart then changes nothing: pass the language and the theme here, in `TruSendOptions`. This call also
lets Android restore the chat after it stopped your app in the background; without it the chat closes and your
app is shown.

An app has one service with the `com.google.firebase.MESSAGING_EVENT` filter. If `firebase_messaging` or another
plugin is installed, extend its service, pass the TruSend messages to the SDK and everything else to `super`, and
declare your class in the manifest instead of theirs.

## What is not bridged

`TruSendChatFragment` (the chat inside your own screen) needs a platform view and is not part of this example. The
log (`TruSend.logLevel`, `TruSend.onLog`) and the notification icon are set in native code.
