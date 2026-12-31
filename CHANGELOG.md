# Changelog

## 0.1.3

- Errors of the SDK and of its server are reported to TruSend: what failed, the SDK and OS version and the device
  model, with nothing about the visitor. The reports follow storage consent and are turned off in the TruSend Portal
- **Google Play:** in the data safety form add the purpose **Analytics** to **Diagnostics**, see
  [the answers](docs/data-safety.md)
- The R8 rules of the SDK keep the names of its classes, about 16 KB in a minified app

## 0.1.2

- `TruSendOptions(theme = …)` shows the chat light or dark whatever the TruSend Portal and the device say
- Files and instructions for React Native and Flutter apps
- Answers for the data safety form of Google Play, and what the SDK sends and keeps
- The package has its documentation and everything else Maven Central asks for

## 0.1.1

- The real address of a link whose name points to another site stands on a line of its own under the
  name and is never cut: a long name, or one with empty lines, could push it off a product, a button
  or a source
- A link to a file, such as `https://acme.com/price.pdf`, no longer gets its own address after it

## 0.1.0

The first version, for Android 7.0 and later.

- Home screen, conversations, Help Center and the chat, on top of your app or as a fragment inside your screen
- Attachments, product cards, contact and pre-chat forms, message translation, 30 interface languages
- Signed-in users by a token of your backend; storage only with consent
- Proactive messages from the triggers of the TruSend Portal
- "Add to cart" handed to your app, and the Shopify cart of the visitor
- Push notifications through the Firebase of your app, and the unread counter
