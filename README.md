# TruSend Android SDK

Customer support chat for Android apps: the TruSend AI agent and your team in one conversation. The
interface is native, not a web view.

- Android 7.0 (API 24) or later
- Your app compiles against Android 15 (API 35) or later and is built with Kotlin 2.1 or later
- Dependencies: AndroidX with Jetpack Compose, kotlinx.coroutines and OkHttp. No Firebase: for push
  notifications the SDK takes the token from your app
- 30 interface languages
- The only permission in the manifest is `INTERNET`: photos are taken by the system camera app and picked
  in the system picker

## Installation

The package is not on Maven Central yet. Until it is, build a release from its source, with JDK 17 and the
Android SDK:

```bash
git clone --depth 1 --branch 0.1.3 https://github.com/TruSend/trusend-android
cd trusend-android
./gradlew :sdk:publishToMavenLocal
```

Then in your app:

```kotlin
// settings.gradle.kts
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        mavenLocal { content { includeGroup("ai.trusend") } }
    }
}

// build.gradle.kts of the app module
dependencies {
    implementation("ai.trusend:sdk:0.1.3")
}
```

The rules for R8 are inside the package.

## Before you start

1. Take your **App ID** from the TruSend Portal: **Settings → Messenger Nerv → Install**.
2. Allow your app: on the same page choose **Mobile app** and add the application ID, which the Portal calls the
   package name, for example `com.acme.shop`, under **Mobile apps**.

**A build with another application ID is another app.** With `applicationIdSuffix = ".debug"` it is
`com.acme.shop.debug`, and the server refuses it until you add it the same way or allow it under **Apps where the
chat was refused**, where it appears after the first attempt. Product flavors with their own application ID work the
same way.

**The mobile SDK is part of the paid plans.** On an organization without one the chat does not open, and the
log says `the server refused this client (PLAN)`.

## Quick start

```kotlin
class App : Application() {
    override fun onCreate() {
        super.onCreate()
        // For a new visitor makes no network requests until the chat is opened.
        TruSend.configure(this, appId = "your-app-id")
    }
}

// From a button in your app.
TruSend.present(activity)
```

Call `configure` in `Application.onCreate`, not in an activity. When Android stops your app in the
background with the chat open, it later restores the chat screen on its own, before any of your
screens. If the SDK is not configured by then, the chat screen closes.

Calls are made from the main thread. A call from another thread is passed to the main one.

If your app has the `ACCESS_NETWORK_STATE` permission, the chat reconnects as soon as the network
appears. Without it the SDK retries on a timer. The SDK does not add this permission itself.

## What opens

`TruSend.present` opens the home screen: the greeting, Help Center search, the latest conversations and
conversation starters. The chat, the list of all conversations and the articles open on top of it, and Back
returns to the previous screen. A visitor who closed it in a conversation less than 30 minutes ago returns to
the chat; after a restart of the app, only with storage consent.

The TruSend Portal decides whether the Help Center and the search are shown. Articles are read over HTTPS
and open even while the chat has no connection. An article written in HTML is shown without scripts, and
its links go to `TruSend.onOpenUrl` like any other.

## The chat inside your screen

`TruSend.present` opens the chat on top of your app. To put it in a tab or under your own title, show
the fragment:

```kotlin
supportFragmentManager.beginTransaction().replace(R.id.support, TruSendChatFragment()).commit()
```

Set `android:windowSoftInputMode="adjustResize"` on the activity that holds it, otherwise the keyboard
covers the message field. The embedded chat has no close button: your navigation is in charge. The home
screen and Help Center open from its menu on top of your app.

Use a container of your layout, as above, not `android.R.id.content`: there a quick Back during a
transition can leave any Compose screen frozen.

## Look and language

Colors, the light or dark theme, the greeting and the working hours come from the TruSend Portal and
change without a release of your app. The language follows the Portal too. To choose either in the app, pass it to
`configure`:

```kotlin
TruSend.configure(this, appId = "your-app-id", TruSendOptions(locale = "de", theme = TruSendTheme.DARK))
```

## Attachments

Visitors send photos, videos and documents up to 50 MB. Location and other metadata are removed from
photos, and coordinates from videos. If your app declares the `CAMERA` permission itself, the chat asks
for it before opening the camera: Android does not let such an app use the camera otherwise.

Files are shared with the camera and viewers through a provider of its own,
`<application id>.trusend.files`. It does not conflict with a `FileProvider` in your app.

## Signed-in users

Without `identify` the visitor is anonymous. When a user signs in to your app, pass a function that
returns a token issued by **your backend**. The SDK calls it again before the token expires, on a
background thread.

```kotlin
TruSend.identify { yourBackend.fetchSupportToken() }

// When the user signs out:
TruSend.logout()
```

The token is the same JWT your backend issues for the TruSend web widget: HS256, signed with your
organization secret, with the claims `app_id`, `sub` (your user ID), `exp` (at most 24 hours ahead)
and `iat` (not older than an hour). Never sign tokens in the app: the secret must stay on your server.

With storage consent given, a conversation started anonymously is attached to the user at the first
`identify`.

When one person signs out and another signs in, call `logout()` before the second `identify`: without
it the SDK treats both as the same person changing accounts.

## Storage consent

```kotlin
TruSend.setConsent(true)
```

Without consent the visitor ID is not written to the device, and the visitor starts from scratch after
every app relaunch. With consent the SDK keeps it, encrypted with a key from the Android Keystore, in a
folder that Android does not include in backups. The decision itself is kept in the same way. An app restored on another
device starts as a new install. Tokens are never written to the device.

If consent is enabled for your organization in the TruSend Portal, the decision is also recorded in its consent
log, so `setConsent` may use the network before the chat is opened.

## Proactive messages

Triggers you set up in the TruSend Portal work in the app too, with storage consent only: without it the
SDK does not even ask for them. The SDK draws nothing over your app, so a trigger is chosen when the
visitor opens the chat, one per opening: a message in an empty conversation or a contact form.

| In the Portal | In an app |
| ------------- | --------- |
| First visit, returning visit | the first launch of the app and the next ones; a start in the background does not count |
| Time on site | how long the app has been on screen since its launch |
| Business hours | whether your team is available |
| Conditions | device type, operating system (`Android`), device language and region, number of visits, whether the visitor has written before or is signed in, day of the week |

A trigger of another type, with another condition or another action, such as a banner, never fires in an app.
With `LogLevel.DEBUG` the log lists the ones that were skipped and why.

## Cart

Product cards in the chat show an "Add to cart" button when you provide a handler:

```kotlin
TruSend.onAddToCart = { item ->
    if (cart.add(item.variantId, item.quantity)) AddToCartResult.Added
    else AddToCartResult.Failed("Only two left")   // without a text the SDK shows a general one
}
```

The handler is a `suspend` function called on the main thread, and it runs to the end even if the chat is
closed meanwhile. An exception counts as a refusal. Without a handler, and for a product that is sold out,
the button is "Open" and leads to the product page.

The item comes from a card in the conversation. Look the variant up in your own catalog and take the price
from there, as you would for any request from outside the app.

If your app uses a Shopify cart of the store connected to your organization, pass its identifier after every
change of the cart, so that answers reflect what is really in it:

```kotlin
TruSend.setShopifyCart(cart.id)   // null when there is no cart
```

The identifier is a secret: the SDK keeps it in memory only. `logout()` does not clear it, since the cart
belongs to your app: pass `null` if it was the user's.

## Unread counter

```kotlin
lifecycleScope.launch {
    TruSend.unreadCount.collect { supportButton.badge = it }
}
```

The counter is updated while the chat is open, from the notifications you pass to `handlePush`, and when your
app starts or returns to the screen. In the last case the SDK opens a short connection, at most once in
5 minutes between returns and only for a visitor who already had a conversation on this device. If it fails,
the counter stays as it was.

## Push notifications

Your app receives messages from Firebase Cloud Messaging and passes two things to the SDK: the token and the
data. The SDK shows the notification, and a tap opens the conversation with the first screen of your app under
it.

```kotlin
class MessagingService : FirebaseMessagingService() {
    override fun onNewToken(token: String) {
        TruSend.setPushToken(token)
    }

    override fun onMessageReceived(message: RemoteMessage) {
        if (TruSend.isTruSendPush(message.data)) TruSend.handlePush(this, message.data)
        // else: a notification of your own
    }
}
```

```kotlin
// In Application.onCreate, after configure: a token issued before you added the SDK is not announced again.
FirebaseMessaging.getInstance().token.addOnSuccessListener { TruSend.setPushToken(it) }
```

What you need:

- **Firebase in your app** and the service above in its manifest, with the `com.google.firebase.MESSAGING_EVENT`
  filter. An app has one such service. If yours already has it, add the two calls there; if another SDK brings
  its own, extend that class or follow its instructions for forwarding messages.
- **A service account of the same Firebase project**: in the Firebase console, **Project settings → Service
  accounts → Generate new private key**. Upload the `.json` file in the TruSend Portal: **Settings → Messenger
  Nerv → Install → Mobile app**, then **Set up push** next to your app. A build with an `applicationIdSuffix` is
  another app there too. **Send test push** checks the key.
- **Permission.** From Android 13 a notification needs `POST_NOTIFICATIONS`. Declare it and ask for it when it
  makes sense in your app: the SDK does neither. Without it nothing is shown, and the counter is still updated.

Things to know:

- **Token.** Pass it at every start: an unchanged token makes no request. `setPushToken(null)` means the device
  gets no notifications any more.
- **Call `handlePush` right from `onMessageReceived`**, without moving it to another thread or a coroutine: the
  notification is shown by the time the call returns, and after that Android may stop the app.
- **Look.** The title is the name of the agent and your organization. The small icon is a speech bubble; pass your
  own white shape on a transparent background with `TruSendOptions(notificationIcon = R.drawable.ic_notification)`.
  A new reply replaces the previous notification of the same conversation. Notifications have a channel of their
  own, named "Support Chat" in the language of the SDK, which the person can turn off without touching yours.
- **While the chat is on screen** no notification is shown: the reply is in the conversation.
- **Text and language.** By default a notification does not carry the reply, only a short line such as "You have a
  new message": showing the reply is a setting in the TruSend Portal. The line is in the language from
  `TruSendOptions.locale` or, without it, the language of the device, when it is English, German, Spanish, French
  or Russian; otherwise in your organization's fallback language or in English.
- **Sign-out.** `logout()` removes the notifications of the person who left and stops new ones. Without a network
  that happens as soon as the app gets one, and until then notifications are not shown: they may belong to the
  previous person.
- **Other TruSend notifications.** A test notification opens only the app. A notification of a type this SDK
  version does not know is still recognised by `isTruSendPush`, and the SDK does nothing with it.

Each time the SDK connects, it registers the app installation under a random identifier, also when your app does
not use push notifications: a token you pass later then works without waiting for the chat. The identifier, the
token and the IDs of the latest notifications are kept encrypted on the device whatever the storage consent:
without the identifier the SDK could not stop the notifications. A new identifier is made for every visitor and
after a reinstall, so it does not connect the person who signed out with the next one.

## Links, screens, log

```kotlin
// Return true if your app opened the link; otherwise the SDK opens the browser.
TruSend.onOpenUrl = { uri -> router.open(uri) }

// The agent sees the screen next to the message. Starters limited to certain pages are matched by this name.
TruSend.setScreen("Checkout")

TruSend.logLevel = LogLevel.DEBUG
TruSend.onLog = { entry -> Log.d("TruSend", entry.message) }
```

The log never contains tokens, message text, email addresses, cart or installation identifiers.

## Data the SDK handles

The support conversation, an anonymous visitor ID or your user ID, the screen name from `setScreen`, the OS version,
app version and device model sent along with a message, and a random installation ID, sent with the package name, app
version and language each time the SDK connects. If you call `setPushToken`, the Firebase token goes with it. The SDK
also sends what the visitor enters in forms (email, phone and other fields your organization asks for), Help Center
searches and questions to the AI, article views and ratings, and events of the proactive messages shown.

Everything the SDK keeps on the device is encrypted with a key from the Android Keystore, stays out of backups and is
kept per App ID. Only with storage consent it keeps the anonymous visitor ID, the choice of the message sound and of
translation, the record of proactive messages shown, the fact that the visitor had a conversation, when it was last
open, and which AI answers were rated. The consent decision itself is always kept. For what push notifications keep,
see [Push notifications](#push-notifications).

Photos are sent without their metadata (location, camera, date), and videos without coordinates. Other files are sent
as they are.

When something fails inside the SDK or its server answers with an error, the SDK sends TruSend a short report: what
failed (an internal name, an HTTP status or an error code), the SDK version, the OS version, the device model, your App
ID and whether the app is a debug build. It names no visitor and no installation, carries nothing the visitor wrote, and
neither the IP address nor a location is stored with it. A lost connection is not reported, crashes are not caught, and
your app's own crash reporting is not touched. If consent is enabled for your organization, reports wait for the
visitor's answer; after a refusal, by the visitor or by `setConsent(false)`, none are sent. The reports are kept by
Sentry in the EU, one of the [subprocessors](https://trusend.ai/subprocessors) of TruSend. To turn them off, switch off
**Send widget error reports** in the TruSend Portal: it covers the web widget and the apps.

Images, files and Help Center articles are loaded without a disk cache. A file the visitor opened or picked to send
stays in the cache folder of your app until the visitor changes, the next `configure`, or the system cleans it. An
article may embed pictures from other sites, and those sites then see the request.

## React Native and Flutter

There are no ready-made packages for them yet. A small bridge is enough, and its files are in the repository:

- [React Native](docs/react-native.md)
- [Flutter](docs/flutter.md)

## Google Play data safety

What to declare under **Data safety** in Play Console and what to mention in your privacy policy:
[docs/data-safety.md](docs/data-safety.md).

## Example app

```bash
./gradlew :example:installDebug -Ptrusend.appId=<your app id>
```

Allow the app `ai.trusend.example` first, see [Before you start](#before-you-start). The example has no Firebase, so
it receives no notifications; the number on its button is `TruSend.unreadCount`.

## Versions

The package follows semantic versioning; until 1.0 a minor version may change the API. An update reaches your
users only when you ship a new version of your app, so [CHANGELOG.md](CHANGELOG.md) marks the fixes worth
taking soon. Fixes come out in the newest version only.

## Help

Questions and problems: open an issue here or write to [support@trusend.ai](mailto:support@trusend.ai).
Do not put App IDs, tokens or conversations of your customers into an issue. For a vulnerability see
[SECURITY.md](SECURITY.md).

## License

MIT, see [LICENSE](LICENSE).
