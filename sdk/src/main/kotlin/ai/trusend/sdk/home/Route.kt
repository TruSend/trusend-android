package ai.trusend.sdk.home

import ai.trusend.sdk.parseObject
import ai.trusend.sdk.sync.Destination
import ai.trusend.sdk.text
import ai.trusend.sdk.whole
import org.json.JSONObject

/** A screen of the SDK and what it opens with. Written as text it outlives the process in the saved state of a fragment. */
internal sealed interface Route {
    data object Home : Route
    data object Conversations : Route

    /**
     * @property collection the one that is open from the start.
     * @property isSearch the person came for the search field.
     */
    data class Help(val collection: String? = null, val isSearch: Boolean = false) : Route
    data class Article(val slug: String) : Route

    /**
     * @property destination `null`: the chat chooses the conversation itself.
     * @property prefill a text for the field; it is not sent.
     */
    data class Chat(val destination: Destination? = null, val prefill: String? = null) : Route

    fun write(): String = JSONObject().apply {
        when (val route = this@Route) {
            Home -> Unit
            Conversations -> put("screen", "conversations")
            is Help -> put("screen", "help").put("collection", route.collection).put("search", route.isSearch)
            is Article -> put("screen", "article").put("slug", route.slug)
            is Chat -> {
                put("screen", "chat").put("prefill", route.prefill)
                when (val to = route.destination) {
                    null -> Unit
                    is Destination.Chat -> put("chat", to.id)
                    Destination.First -> put("first", true)
                    is Destination.New -> put("new", to.key)
                }
            }
        }
    }.toString()

    companion object {
        /** Where a fragment and an intent keep it. */
        const val KEY = "route"

        /** Anything unreadable is Home. */
        fun read(text: String?): Route {
            val json = text?.let(::parseObject) ?: return Home
            return when (json.text("screen")) {
                "conversations" -> Conversations
                "help" -> Help(json.text("collection"), json.opt("search") == true)
                "article" -> json.text("slug")?.let(::Article) ?: Home
                "chat" -> Chat(
                    json.whole("chat")?.let(Destination::Chat) ?: json.text("new")?.let(Destination::New) ?: Destination.First.takeIf { json.has("first") },
                    json.text("prefill"),
                )
                else -> Home
            }
        }
    }
}
