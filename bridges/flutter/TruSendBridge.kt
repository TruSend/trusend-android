// Put this file next to your MainActivity.kt and change the package to yours.
package com.yourapp

import ai.trusend.sdk.AddToCartResult
import ai.trusend.sdk.TruSend
import ai.trusend.sdk.TruSendOptions
import ai.trusend.sdk.TruSendTheme
import android.app.Activity
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Flutter bridge to the TruSend SDK. `trusend.dart` is the Dart side, the same file as on iOS: the names of the methods
 * must match it. Create it in `configureFlutterEngine` of your activity.
 */
class TruSendBridge<A>(private val activity: A, messenger: BinaryMessenger) where A : Activity, A : LifecycleOwner {
    private val channel = MethodChannel(messenger, "trusend")
    private var unread: Job? = null

    init {
        channel.setMethodCallHandler { call, result ->
            when (call.method) {
                "configure" -> configure(call)
                "identify" -> TruSend.identify { ask("token") as? String }
                "logout" -> TruSend.logout()
                "present" -> TruSend.present(activity)
                "setScreen" -> TruSend.setScreen(call.argument("name"))
                "setConsent" -> TruSend.setConsent(call.argument<Boolean>("granted") == true)
                "setShopifyCart" -> TruSend.setShopifyCart(call.argument("cartId"))
                "unreadCount" -> return@setMethodCallHandler result.success(TruSend.unreadCount.value)
                "setHandlers" -> setHandlers(cart = call.argument<Boolean>("cart") == true, links = call.argument<Boolean>("links") == true)
                else -> return@setMethodCallHandler result.notImplemented()
            }
            result.success(null)
        }
    }

    private fun configure(call: MethodCall) {
        val theme = when (call.argument<String>("theme")) {
            "light" -> TruSendTheme.LIGHT
            "dark" -> TruSendTheme.DARK
            else -> TruSendTheme.SYSTEM
        }
        TruSend.configure(activity, call.argument<String>("appId").orEmpty(), TruSendOptions(locale = call.argument("locale"), theme = theme))
        unread?.cancel()
        unread = activity.lifecycleScope.launch { TruSend.unreadCount.collect { channel.invokeMethod("unread", it) } }
    }

    /**
     * The "Add to cart" button is shown only with a cart handler, and links open in the browser without a link handler.
     */
    private fun setHandlers(cart: Boolean, links: Boolean) {
        TruSend.onAddToCart = if (!cart) null else { item ->
            val added = ask(
                "addToCart",
                mapOf(
                    "productRef" to item.productRef, "variantId" to item.variantId, "title" to item.title,
                    "url" to item.url?.toString(), "quantity" to item.quantity,
                ),
            )
            if (added == true) AddToCartResult.Added else AddToCartResult.Failed()
        }
        TruSend.onOpenUrl = if (!links) null else { url -> ask("openURL", url.toString()) == true }
    }

    /**
     * Asks Dart and waits for its answer. An error, no handler on the Dart side, or silence for 30 seconds is no answer.
     * The SDK asks for a token on a background thread, and a channel works on the main one.
     */
    private suspend fun ask(method: String, arguments: Any? = null): Any? = withContext(Dispatchers.Main) {
        val answer = CompletableDeferred<Any?>()
        channel.invokeMethod(method, arguments, object : MethodChannel.Result {
            override fun success(result: Any?) {
                answer.complete(result)
            }

            override fun error(errorCode: String, errorMessage: String?, errorDetails: Any?) {
                answer.complete(null)
            }

            override fun notImplemented() {
                answer.complete(null)
            }
        })
        withTimeoutOrNull(30_000) { answer.await() }
    }
}
