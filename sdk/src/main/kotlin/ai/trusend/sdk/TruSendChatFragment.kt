package ai.trusend.sdk

import ai.trusend.sdk.chat.Attachments
import ai.trusend.sdk.chat.ChatHost
import ai.trusend.sdk.chat.ChatScreen
import ai.trusend.sdk.chat.ChatSession
import ai.trusend.sdk.chat.UploadRules
import ai.trusend.sdk.home.Route
import ai.trusend.sdk.sync.Destination
import android.Manifest
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.textclassifier.TextClassificationManager
import android.view.textclassifier.TextLanguage
import android.webkit.MimeTypeMap
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.CallSuper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.fragment.app.Fragment
import java.io.File
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The chat for your own navigation. Without [TruSend.configure] it stays empty.
 *
 * Put it into a container of your layout. In `android.R.id.content` itself a quick Back can leave any Compose screen frozen.
 */
public class TruSendChatFragment : Fragment() {
    private var session by mutableStateOf<ChatSession?>(null)
    private lateinit var attachments: Attachments
    private var isStarted = false
    private var isShown = false

    private val camera = registerForActivityResult(TakePhoto()) { taken ->
        // The visitor left while the camera was open: the photo is theirs, and the place where it was taken is in it.
        if (taken && session?.attach(listOf(Unit)) { attachments.fromCamera() } == false) attachments.cameraFile().delete()
    }
    private val cameraPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) takePhoto() else session?.run { notice = l10n.text("sdk.attach.cameraDenied") }
    }
    private val photos = registerForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(UploadRules.MAX_COUNT), ::picked)
    private val files = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments(), ::picked)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val core = TruSend.core ?: return TruSend.log.error("the chat fragment was shown before TruSend.configure")
        attachments = Attachments(requireContext().applicationContext)
        start(core, Route.read((savedInstanceState ?: arguments)?.getString(Route.KEY)) as? Route.Chat ?: Route.Chat())
    }

    private fun start(core: Core, route: Route.Chat) {
        val context = requireContext().applicationContext
        session = session(core) { ChatSession(core, texts(context), Attachments.folder(context), { languageOf(context, it) }, route.destination, route.prefill) }
    }

    /** The conversation of a notification, unless it is the open one. */
    internal fun open(route: Route.Chat) {
        val open = session?.run { chatId?.let(Destination::Chat) ?: destination }
        if (route.destination != open) replace(route)
    }

    /** Another conversation takes the place of the open one. */
    private fun replace(route: Route.Chat) {
        val core = session?.core ?: return
        session?.stopTyping()
        viewModelStore.clear()
        start(core, route)
        session?.isActive = isResumed && !isHidden
    }

    /** A chat restored by the system returns to its conversation; a prepared text was in the field once. */
    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        val session = session ?: return
        outState.putString(Route.KEY, Route.Chat(session.chatId?.let(Destination::Chat) ?: session.destination).write())
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View? {
        if (session == null) return null
        return screen { session?.let { key(it) { ChatScreen(it, host) { isDark -> (activity as? TruSendActivity)?.applyLook(isDark) } } } }
    }

    override fun onStart() {
        super.onStart()
        isStarted = true
        showing()
    }

    override fun onResume() {
        super.onResume()
        session?.isActive = !isHidden
    }

    override fun onPause() {
        session?.isActive = false
        super.onPause()
    }

    override fun onStop() {
        isStarted = false
        showing()
        super.onStop()
    }

    /** Tabs of an app are often fragments hidden one under another. */
    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        session?.isActive = isResumed && !hidden
        showing()
    }

    private fun showing() {
        val session = session ?: return
        val shown = isStarted && !isHidden
        if (shown == isShown) return
        isShown = shown
        if (shown) {
            session.core.chatDidAppear()
            session.chatId?.let(session.core.hideNotifications)
            session.applyConfig()
            session.actions.returned()
        } else {
            session.stopTyping()
            session.core.chatDidDisappear()
        }
        // Left for another screen of the SDK, the conversation is over; an app that is closed or killed returns to it.
        if (activity is TruSendActivity) session.core.inChat(isOpen = !isRemoving || requireActivity().isFinishing)
    }

    // region What the screen asks of the system

    private val host = object : ChatHost {
        override val back get() = (activity as? TruSendActivity)?.let { { it.back(this@TruSendChatFragment) } }
        override val close get() = (activity as? TruSendActivity)?.takeIf { it.isDeep }?.let { it::finish }
        override val hasCamera get() = requireContext().packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)

        override fun open(url: String) = openLink(url)

        override fun go(route: Route) = if (route is Route.Chat) replace(route) else show(route)

        // The system camera needs no permission of its own. But an app that declares `CAMERA` and does not have it is not
        // allowed to call that camera either.
        override fun camera() {
            val context = requireContext()
            val declared = context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS).requestedPermissions.orEmpty()
            val isDenied = Manifest.permission.CAMERA in declared && context.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED
            if (isDenied) cameraPermission.launch(Manifest.permission.CAMERA) else takePhoto()
        }

        override fun photos() = pick { photos.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo)) }

        override fun files() = pick { files.launch(arrayOf("*/*")) }

        override fun view(file: File) {
            val uri = TruSendFileProvider.uri(requireContext(), file)
            try {
                startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, mimeOf(file)).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
            } catch (_: ActivityNotFoundException) {
                share(file)
            }
        }

        override fun share(file: File) {
            val uri = TruSendFileProvider.uri(requireContext(), file)
            val send = Intent(Intent.ACTION_SEND).setType(mimeOf(file)).putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            send.clipData = ClipData.newRawUri(null, uri)
            pick { startActivity(Intent.createChooser(send, null)) }
        }
    }

    private fun mimeOf(file: File): String = MimeTypeMap.getSingleton().getMimeTypeFromExtension(file.extension.lowercase(Locale.ROOT)) ?: "application/octet-stream"

    /** @param show opens a screen of another app: there may be none. */
    private fun pick(show: () -> Unit) {
        val session = session ?: return
        session.picks()
        try {
            show()
        } catch (_: ActivityNotFoundException) {
            session.notice = session.l10n.text("error.general")
        }
    }

    private fun takePhoto() = pick { camera.launch(TruSendFileProvider.uri(requireContext(), attachments.cameraFile())) }

    private fun picked(uris: List<Uri>) {
        if (uris.isNotEmpty()) session?.attach(uris) { attachments.copy(it) }
    }

    /** The grant to write the photo is given by us, not guessed by the system. */
    private class TakePhoto : ActivityResultContracts.TakePicture() {
        @CallSuper
        override fun createIntent(context: Context, input: Uri): Intent = super.createIntent(context, input).apply {
            clipData = ClipData.newRawUri(null, input)
            addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    // endregion
}

/** `null`: the system has no detector (before Android 10) or is not sure. */
private suspend fun languageOf(context: Context, text: String): String? = withContext(Dispatchers.Default) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return@withContext null
    try {
        val found = context.getSystemService(TextClassificationManager::class.java).textClassifier.detectLanguage(TextLanguage.Request.Builder(text).build())
        if (found.localeHypothesisCount == 0) null else found.getLocale(0).takeIf { found.getConfidenceScore(it) > 0.8f }?.toLanguageTag()
    } catch (_: RuntimeException) {
        null // the classifier is another process, supplied by the phone's maker
    }
}
