// Put this file next to your MainApplication.kt and change the package to yours.
package com.yourapp

import ai.trusend.sdk.AddToCartResult
import ai.trusend.sdk.TruSend
import ai.trusend.sdk.TruSendOptions
import ai.trusend.sdk.TruSendTheme
import com.facebook.react.ReactPackage
import com.facebook.react.bridge.Arguments
import com.facebook.react.bridge.NativeModule
import com.facebook.react.bridge.Promise
import com.facebook.react.bridge.ReactApplicationContext
import com.facebook.react.bridge.ReactContextBaseJavaModule
import com.facebook.react.bridge.ReactMethod
import com.facebook.react.bridge.ReadableMap
import com.facebook.react.modules.core.DeviceEventManagerModule
import com.facebook.react.uimanager.ViewManager
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * React Native bridge to the TruSend SDK. `trusend.ts` is the JavaScript side, the same file as on iOS: the names of the
 * methods and events must match it.
 */
class TruSendModule(private val context: ReactApplicationContext) : ReactContextBaseJavaModule(context) {
    private val scope = MainScope()
    private var unread: Job? = null

    /** Questions JavaScript has not answered yet: a token, a cart result, a link. */
    private val waiting = ConcurrentHashMap<String, CompletableDeferred<String?>>()

    override fun getName(): String = "TruSendModule"

    @ReactMethod
    fun configure(appId: String, options: ReadableMap) {
        val theme = when (options.getString("theme")) {
            "light" -> TruSendTheme.LIGHT
            "dark" -> TruSendTheme.DARK
            else -> TruSendTheme.SYSTEM
        }
        TruSend.configure(context, appId, TruSendOptions(locale = options.getString("locale"), theme = theme))
        scope.launch {
            unread?.cancel()
            unread = launch { TruSend.unreadCount.collect { emit("TruSendUnread", it) } }
        }
    }

    @ReactMethod
    fun identify() = TruSend.identify { ask("TruSendToken") }

    @ReactMethod
    fun logout() = TruSend.logout()

    @ReactMethod
    fun present() {
        context.currentActivity?.let(TruSend::present)
    }

    @ReactMethod
    fun setScreen(name: String?) = TruSend.setScreen(name)

    @ReactMethod
    fun setConsent(granted: Boolean) = TruSend.setConsent(granted)

    @ReactMethod
    fun setShopifyCart(cartId: String?) = TruSend.setShopifyCart(cartId)

    @ReactMethod
    fun unreadCount(promise: Promise) = promise.resolve(TruSend.unreadCount.value)

    /**
     * Which handlers JavaScript has. The "Add to cart" button is shown only with a cart handler, and links open in the
     * browser without a link handler.
     */
    @ReactMethod
    fun setHandlers(cart: Boolean, links: Boolean) {
        TruSend.onAddToCart = if (!cart) null else { item ->
            val answer = ask(
                "TruSendAddToCart",
                mapOf(
                    "productRef" to item.productRef, "variantId" to item.variantId, "title" to item.title,
                    "url" to item.url?.toString().orEmpty(), "quantity" to item.quantity.toString(),
                ),
            )
            if (answer == "added") AddToCartResult.Added else AddToCartResult.Failed()
        }
        TruSend.onOpenUrl = if (!links) null else { url -> ask("TruSendOpenURL", mapOf("url" to url.toString())) == "opened" }
    }

    /** The answer of JavaScript to a question sent as an event. */
    @ReactMethod
    fun answer(question: String, value: String?) {
        waiting.remove(question)?.complete(value)
    }

    // NativeEventEmitter in JavaScript asks for these two; there is nothing to do in them.
    @ReactMethod
    fun addListener(eventName: String) = Unit

    @ReactMethod
    fun removeListeners(count: Double) = Unit

    /** JavaScript is reloaded or gone: nobody is left to answer. */
    override fun invalidate() {
        scope.cancel()
        TruSend.onAddToCart = null
        TruSend.onOpenUrl = null
        waiting.values.forEach { it.complete(null) }
        super.invalidate()
    }

    private suspend fun ask(event: String, body: Map<String, String> = emptyMap()): String? {
        val question = UUID.randomUUID().toString()
        val answer = CompletableDeferred<String?>()
        waiting[question] = answer
        return try {
            val map = Arguments.createMap()
            (body + ("id" to question)).forEach { (key, value) -> map.putString(key, value) }
            // JavaScript that never answers must not keep the chat waiting.
            if (emit(event, map)) withTimeoutOrNull(30_000) { answer.await() } else null
        } finally {
            waiting.remove(question)
        }
    }

    private fun emit(event: String, body: Any): Boolean {
        if (!context.hasActiveReactInstance()) return false
        context.getJSModule(DeviceEventManagerModule.RCTDeviceEventEmitter::class.java).emit(event, body)
        return true
    }
}

/** Add it to the packages in MainApplication.kt. */
class TruSendPackage : ReactPackage {
    override fun createNativeModules(reactContext: ReactApplicationContext): List<NativeModule> = listOf(TruSendModule(reactContext))

    override fun createViewManagers(reactContext: ReactApplicationContext): List<ViewManager<*, *>> = emptyList()
}
