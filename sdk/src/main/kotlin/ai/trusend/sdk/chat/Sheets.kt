package ai.trusend.sdk.chat

import ai.trusend.sdk.api.ApiException
import ai.trusend.sdk.home.Article
import android.annotation.SuppressLint
import android.graphics.Color.TRANSPARENT
import android.view.View
import android.view.ViewGroup
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import java.io.ByteArrayInputStream
import java.io.File

/** What lies over the chat. Closed by the system back, a tap past it or its cross; scrolling never closes it. */
internal sealed interface Sheet {
    /** The whole text of a message, to select a part of it. */
    class Text(val text: String) : Sheet

    /** A knowledge base article cited by an AI answer. */
    class Source(val slug: String, val title: String) : Sheet

    class Photos(val files: List<File>, val start: Int) : Sheet
}

@Composable
internal fun SheetView(session: ChatSession, host: ChatHost) {
    val sheet = session.sheet ?: return
    val close = { session.sheet = null }
    if (sheet is Sheet.Photos) return PhotoViewer(sheet, host, close)
    val look = LocalLook.current
    var title by remember(sheet) { mutableStateOf((sheet as? Sheet.Source)?.title.orEmpty()) }
    Dialog(close, DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        val bars = WindowInsets.systemBars.union(WindowInsets.displayCutout)
        Box(Modifier.fillMaxSize().pointerInput(sheet) { detectTapGestures { close() } }.windowInsetsPadding(bars.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)).padding(top = 24.dp), Alignment.BottomCenter) {
            Column(
                Modifier.widthIn(max = 640.dp).fillMaxWidth().background(look.palette.card, RoundedCornerShape(topStart = Radius.bubble, topEnd = Radius.bubble))
                    .pointerInput(sheet) { detectTapGestures { } }.windowInsetsPadding(bars.only(WindowInsetsSides.Bottom)),
            ) {
                Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Label(title, Modifier.weight(1f).semantics { heading() }, size = 16.sp, weight = FontWeight.Medium, lines = 2)
                    IconButton(Icons.Close, look.l10n.text("common.close"), onTap = close)
                }
                when (sheet) {
                    is Sheet.Text -> SelectionContainer(Modifier.verticalScroll(rememberScrollState()).padding(start = 16.dp, end = 16.dp, bottom = 24.dp)) { RichText(sheet.text, look.palette.ink, host) }
                    is Sheet.Source -> ArticleView(session, sheet, host) { title = it }
                    is Sheet.Photos -> Unit
                }
            }
        }
    }
}

@Composable
private fun ArticleView(session: ChatSession, sheet: Sheet.Source, host: ChatHost, onTitle: (String) -> Unit) {
    val look = LocalLook.current
    var attempt by remember { mutableIntStateOf(0) }
    var failed by remember { mutableStateOf(false) }
    val article by produceState<Article?>(null, sheet, attempt) {
        failed = false
        try {
            value = session.core.article(sheet.slug).also { onTitle(it.title) }
        } catch (_: ApiException) {
            failed = true
        }
    }
    val found = article
    Box(Modifier.fillMaxWidth().heightIn(min = 240.dp), Alignment.Center) {
        when {
            found != null && found.format == "HTML" -> HtmlArticle(found.content, host, Modifier.fillMaxSize(), margin = "4px 16px 24px")
            found != null -> SelectionContainer(Modifier.verticalScroll(rememberScrollState()).padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 24.dp)) {
                RichText(if (found.format == "SLATE_JSON") Slate.plainText(found.content) else found.content, look.palette.ink, host)
            }
            failed -> Notice(null, look.l10n.text("helpCenter.articleError"), button = look.l10n.text("helpCenter.retry")) { attempt += 1 }
            else -> Spinner(24.dp, look.palette.mutedInk, Modifier.semantics { announces(look.l10n.text("helpCenter.loading")) })
        }
    }
}

/**
 * The page loads nothing but the article itself: neither a link nor a redirect in the markup leads to a foreign page.
 *
 * ponytail: a link to a section of the same article does nothing. Without scripts the place of a section is unknown.
 */
internal class ArticleClient(private val open: (url: String) -> Unit, private val onGone: () -> Unit) : WebViewClient() {
    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
        if (request.isForMainFrame) open(request.url.toString())
        return true
    }

    /** A form sent with POST does not get to the method above. "No content" leaves the page as it is. The text of the article itself is a request too, without the network. */
    override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
        if (request.isForMainFrame && request.url.scheme.orEmpty().startsWith("http")) WebResourceResponse("text/plain", "utf-8", 204, "No Content", emptyMap(), ByteArrayInputStream(ByteArray(0))) else null

    /** The page's process ended: too heavy, or the system wanted its memory. Unanswered, this ends the app as well. */
    override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail?): Boolean {
        onGone()
        return true
    }
}

/**
 * `<meta http-equiv="refresh">` would follow its link by itself. A link opened by a screen reader comes without a gesture,
 * so the two cannot be told apart later.
 */
internal fun withoutMeta(html: String): String = html.replace(metaTag, "<x-meta")

private val metaTag = Regex("<meta", RegexOption.IGNORE_CASE)

/** An article written in HTML: no scripts, no storage, no files, and links open outside. As tall as [modifier] lets it. */
@SuppressLint("SetJavaScriptEnabled")
@Composable
internal fun HtmlArticle(content: String, host: ScreenHost, modifier: Modifier, margin: String) {
    val (l10n, palette) = LocalLook.current.run { l10n to palette }
    var isGone by remember(content) { mutableStateOf(false) }
    if (isGone) return Notice(null, l10n.text("helpCenter.articleError"), Modifier.fillMaxWidth(), button = l10n.text("helpCenter.retry")) { isGone = false }
    fun css(color: Color) = "#%06X".format(color.toArgb() and 0xFFFFFF)
    AndroidView(
        modifier = modifier,
        factory = { context ->
            val page = try {
                WebView(context)
            } catch (_: RuntimeException) {
                null // turned off, or being updated right now
            }
            page?.apply {
                layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                setBackgroundColor(TRANSPARENT)
                settings.apply {
                    javaScriptEnabled = false
                    domStorageEnabled = false
                    allowFileAccess = false
                    allowContentAccess = false
                    cacheMode = WebSettings.LOAD_NO_CACHE
                    textZoom = (resources.configuration.fontScale * 100).toInt()
                }
                webViewClient = ArticleClient(host::open) { isGone = true }
                // The article looks like the text of the chat: its colors, and pictures no wider than the sheet.
                // The first line is for frames: their pages load past the methods of the client.
                val style = """
                    <meta http-equiv="Content-Security-Policy" content="default-src 'none'; img-src http: https: data:; media-src http: https: data:; font-src http: https: data:; style-src 'unsafe-inline' http: https:; form-action 'none'">
                    <meta name="viewport" content="width=device-width, initial-scale=1">
                    <style>body{font:16px sans-serif;line-height:1.5;margin:$margin;overflow-wrap:break-word;color:${css(palette.ink)}}
                    img,video{max-width:100%;height:auto}iframe{display:none}a{color:inherit}pre{white-space:pre-wrap}</style>
                """.trimIndent()
                loadDataWithBaseURL(null, style + withoutMeta(content), "text/html", "utf-8", null)
            } ?: View(context).also { isGone = true }
        },
        onRelease = { (it as? WebView)?.destroy() },
    )
}

/** Photos of a message: paging, zoom with two fingers or a double tap, sharing. */
@Composable
private fun PhotoViewer(sheet: Sheet.Photos, host: ChatHost, close: () -> Unit) {
    val l10n = LocalLook.current.l10n
    Dialog(close, DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        val pager = rememberPagerState(sheet.start) { sheet.files.size }
        Box(Modifier.fillMaxSize().background(Color.Black)) {
            HorizontalPager(pager, Modifier.fillMaxSize()) { page -> Photo(sheet.files[page], if (sheet.files.size > 1) l10n.text("album.tile.open", "${page + 1}", "${sheet.files.size}") else l10n.text("media.open")) }
            Row(Modifier.fillMaxWidth().background(Color.Black.copy(alpha = 0.4f)).windowInsetsPadding(WindowInsets.systemBars), Arrangement.SpaceBetween, Alignment.CenterVertically) {
                IconButton(Icons.Close, l10n.text("common.close"), color = Color.White, onTap = close)
                if (sheet.files.size > 1) Label("${pager.currentPage + 1} / ${sheet.files.size}", color = Color.White)
                IconButton(Icons.Share, l10n.text("media.download"), color = Color.White) { host.share(sheet.files[pager.currentPage]) }
            }
        }
    }
}

@Composable
private fun Photo(file: File, label: String) {
    val l10n = LocalLook.current.l10n
    var hasFailed by remember(file) { mutableStateOf(false) }
    val image by produceState(Images.cached("file:$file")?.asImageBitmap(), file) {
        value = Images.load("file:$file")?.asImageBitmap()
        hasFailed = value == null
    }
    var zoom by remember(file) { mutableFloatStateOf(1f) }
    var shift by remember(file) { mutableStateOf(Offset.Zero) }
    fun move(to: Float, by: Offset, around: Offset, width: Int, height: Int) {
        val next = to.coerceIn(1f, 5f)
        val center = Offset(width / 2f, height / 2f)
        // The point under the fingers stays under them, and the picture does not leave the screen.
        val moved = (shift - (around - center)) * (next / zoom) + (around - center) + by
        val (x, y) = width * (next - 1) / 2 to height * (next - 1) / 2
        zoom = next
        shift = Offset(moved.x.coerceIn(-x, x), moved.y.coerceIn(-y, y))
    }
    Box(
        Modifier.fillMaxSize().pointerInput(file) {
            detectTapGestures(onDoubleTap = { move(if (zoom > 1f) 1f else 2.5f, Offset.Zero, it, size.width, size.height) })
        }.pointerInput(file) {
            awaitEachGesture {
                awaitFirstDown(requireUnconsumed = false)
                do {
                    val event = awaitPointerEvent()
                    // One finger on a picture that is not zoomed turns the page.
                    if (event.changes.size > 1 || zoom > 1f) {
                        move(zoom * event.calculateZoom(), event.calculatePan(), event.calculateCentroid(useCurrent = false).takeIf { it != Offset.Unspecified } ?: Offset(size.width / 2f, size.height / 2f), size.width, size.height)
                        event.changes.forEach { if (it.positionChanged()) it.consume() }
                    }
                } while (event.changes.any { it.pressed })
            }
        },
        Alignment.Center,
    ) {
        image?.let {
            Image(it, label, Modifier.fillMaxSize().graphicsLayer { scaleX = zoom; scaleY = zoom; translationX = shift.x; translationY = shift.y }, contentScale = ContentScale.Fit)
        } ?: if (hasFailed) Label(l10n.text("media.loadFailed"), Modifier.padding(24.dp).semantics { announces(l10n.text("media.loadFailed")) }, color = Color.White, align = TextAlign.Center) else Spinner(24.dp, Color.White)
    }
}
