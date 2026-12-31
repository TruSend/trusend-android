# Google Play data safety answers

When you add the SDK, your app sends support conversations and a few identifiers to TruSend. This page lists what to
declare in **Play Console → App content → Data safety** and what to mention in your own privacy policy. It describes
what the SDK does; the answers for your app are yours to give and depend on which features you use.

## The same for every type

- **Collected:** Yes. The data leaves the device.
- **Shared:** No. Google does not count a transfer to a service provider that processes the data on your behalf, and
  that is what TruSend is under the [Data Processing Agreement](https://trusend.ai/dpa).
- **Processed ephemerally:** No. Conversations are kept so that you and the visitor can come back to them.
- **Purpose:** App functionality; for Diagnostics also Analytics, which is where Google puts finding and fixing errors.

## Data types

| Category                 | Data type                    | What the SDK sends                                                                                 | When it applies                                        |
| ------------------------ | ---------------------------- | -------------------------------------------------------------------------------------------------- | ------------------------------------------------------ |
| Messages                 | Other in-app messages        | The messages of the conversation                                                                   | Always                                                 |
| Photos and videos        | Photos, Videos               | Photos and videos the visitor attaches                                                             | Whenever a visitor attaches one                        |
| Files and docs           | Files and docs               | Other files the visitor attaches                                                                   | Whenever a visitor attaches one                        |
| Audio files              | Other audio files            | Audio files the visitor attaches; the SDK records no sound                                         | Whenever a visitor attaches one                        |
| Device or other IDs      | Device or other IDs          | A random visitor ID and a random installation ID; with `setPushToken`, the Firebase token as well  | Always; the token only if you call `setPushToken`      |
| Personal info            | User IDs                     | The user ID from the token your backend issues                                                     | If you call `identify`                                 |
| Personal info            | Name, Email address, Phone number | What the visitor enters in a chat form; the email address a copy of the conversation is sent to | If your organization asks for them or sends copies     |
| App activity             | App interactions             | The screen name you pass to `setScreen`, article views, proactive messages shown                   | If you call `setScreen`, use the Help Center or triggers |
| App activity             | In-app search history        | Help Center searches and questions to the AI                                                       | If the Help Center is enabled                          |
| App activity             | Other user-generated content | Ratings of answers and articles, answers in other form fields                                      | Whenever a visitor gives one                           |
| App info and performance | Diagnostics                  | OS version, app version and device model with a message; app version on connection; reports of SDK errors | Always                                          |

If you call `setShopifyCart`, TruSend reads the cart to answer questions about it: decide whether your use belongs to
**Financial info → Purchase history**.

Not collected by the SDK: location (photos are sent without their metadata, videos without coordinates), contacts,
health, payment information, browsing history, installed apps, the advertising ID, crash and performance data.

A report of an SDK error says what failed, in which SDK and OS version and on which device model, and names no visitor.
See [Data the SDK handles](../README.md#data-the-sdk-handles) for when reports are sent and how to turn them off.

**Required or optional.** Google lets you choose "optional" only if every user can use the app without giving the
data. A visitor who never opens the chat sends no messages, so for most apps the chat is optional; if your app
cannot be used without it, choose "required".

## Security

- **Encrypted in transit:** Yes, over HTTPS and secure WebSocket.
- **Users can request that their data is deleted:** this is a question about your app and your account deletion. For
  such a request, erase the support data of the person with **Erase data (GDPR)** on their page in the TruSend Portal.

## Permissions

The SDK adds only `INTERNET` to your manifest. Photos are taken by the system camera app and picked in the system
picker. `POST_NOTIFICATIONS` is declared and asked for by your app, and only if you use push notifications.

## Your privacy policy

Your policy should tell users that support conversations in the app are handled by TruSend on your behalf. A
paragraph you can adapt:

> Customer support in this app is provided with TruSend (trusend.ai), which processes your messages and attachments
> on our behalf, together with your visitor or account identifier, a random identifier of the app installation, the
> version of the app and of the operating system, your device model and the screen you wrote from. Replies may be
> written by an AI agent. If you allow notifications, a reply is announced by a push notification delivered by
> Google; it shows the text of the reply only if we have enabled that.

Check the wording against your own policy before publishing. TruSend acts as your processor: the terms are in the Data
Processing Agreement at [trusend.ai/dpa](https://trusend.ai/dpa), the providers it uses are listed at
[trusend.ai/subprocessors](https://trusend.ai/subprocessors), and the company behind it is named at
[trusend.ai/legal](https://trusend.ai/legal).

## Consent to storage

Until the visitor consents, the SDK keeps the anonymous visitor only in memory. If consent is enabled for your
organization, the chat asks for it; if your app has its own consent screen, pass the decision with
`TruSend.setConsent`. See [Data the SDK handles](../README.md#data-the-sdk-handles) for what is stored and where.
