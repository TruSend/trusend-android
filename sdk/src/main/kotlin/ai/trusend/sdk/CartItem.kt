package ai.trusend.sdk

import android.net.Uri
import androidx.core.net.toUri

/**
 * A product from a card in the chat that the visitor adds to the cart.
 *
 * @property variantId The product variant. Today it is a Shopify GID, but the SDK passes it through as is: do not check
 *   its format.
 */
public class CartItem internal constructor(
    public val productRef: String,
    public val variantId: String,
    public val title: String,
    private val page: String?,
    public val quantity: Int,
) {
    /** The product page. */
    public val url: Uri? get() = page?.toUri()
}

/** What came of adding a product to your app's cart. */
public sealed interface AddToCartResult {
    public data object Added : AddToCartResult

    /**
     * The product was not added.
     *
     * @property message Shown under the product. Without it the SDK shows a general text in the language of the chat.
     */
    public class Failed(public val message: String? = null) : AddToCartResult
}
