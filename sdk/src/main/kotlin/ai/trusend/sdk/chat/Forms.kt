package ai.trusend.sdk.chat

import ai.trusend.sdk.L10n
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** What the visitor has filled in and what became of it. Outlives the row: the feed scrolls, the screen rotates. */
internal class FormState {
    val values = mutableStateMapOf<String, String>()

    /** String keys by field name. */
    val errors = mutableStateMapOf<String, String>()

    /** String key of an error of the whole form; on a product tile, the text itself. */
    var note by mutableStateOf<String?>(null)
    var isBusy by mutableStateOf(false)
    var isDone by mutableStateOf(false)

    /** The server does not take an answer any more. */
    var isBlocked by mutableStateOf(false)

    /** Grows when new errors appear: the first field with one gets the focus. */
    var refusals by mutableIntStateOf(0)
        private set

    fun value(name: String): String = values[name]?.trim().orEmpty()

    fun set(name: String, value: String) {
        values[name] = value.take(MAX_VALUE)
        errors -= name
    }

    fun refuse(problems: Map<String, String>) {
        errors.clear()
        errors.putAll(problems)
        if (problems.isNotEmpty()) refusals += 1
    }

    /** `false`: nothing to send yet, the reasons are next to the fields. */
    fun check(fields: List<Field>): Boolean {
        val problems = FormRules.problems(fields, values)
        refuse(problems)
        return problems.isEmpty()
    }

    fun start() {
        errors.clear()
        note = null
        isBusy = true
    }

    private companion object {
        const val MAX_VALUE = 4_000
    }
}

internal class Forms {
    private val states = mutableStateMapOf<String, FormState>()

    /** For drawing: does not create anything. */
    fun peek(key: String): FormState? = states[key]

    operator fun get(key: String): FormState = states.getOrPut(key, ::FormState)

    fun remove(key: String) {
        states -= key
    }

    fun clear() = states.clear()
}

/** The question before the conversation. Not mandatory: the cross closes it, and the composer works all the while. */
@Composable
internal fun PrechatCard(session: ChatSession) {
    val l10n = LocalLook.current.l10n
    FormCard(Icons.Form, l10n.text("prechat.title"), onClose = { session.dismiss(ChatRow.Prechat) }) {
        QuestionForm(session.config.preChatFields.map { withHint(it, l10n) }, session.forms["prechat"], Submit(l10n.text("prechat.submit"), session.actions::submitPrechat))
    }
}

/** The form of a trigger: the organization's fields, sent as one visitor message. */
@Composable
internal fun CollectCard(session: ChatSession) {
    val l10n = LocalLook.current.l10n
    FormCard(Icons.Form, l10n.text("proactive.collectInvitation"), onClose = { session.dismiss(ChatRow.Collect) }) {
        QuestionForm(session.opener?.fields.orEmpty().map { withHint(it, l10n) }, session.forms["collect"], Submit(l10n.text("offline.submit"), session.actions::submitCollect))
    }
}

@Composable
private fun QuestionForm(fields: List<Field>, form: FormState, submit: Submit) {
    Fields(fields, form, isPill = true, submit = submit)
    form.note?.let { ErrorLine(LocalLook.current.l10n.text(it)) }
}

private fun withHint(field: Field, l10n: L10n): Field = when (field.type) {
    "EMAIL" -> field.copy(placeholder = l10n.text("prechat.placeholder.email"))
    "PHONE" -> field.copy(placeholder = l10n.text("prechat.placeholder.phone"))
    else -> field
}

/** A copy of a finished conversation by email. */
@Composable
internal fun TranscriptCard(session: ChatSession, host: ChatHost) {
    val look = LocalLook.current
    val l10n = look.l10n
    val transcript = session.actions.transcript
    val form = session.forms["transcript"]
    val email = transcript.email ?: form.value("email")
    val title = when (transcript.status) {
        "AWAITING_VERIFICATION" -> l10n.text("transcript.confirm", email)
        "PENDING", "SENDING" -> l10n.text("transcript.sending")
        "SENT" -> l10n.text("transcript.sent", email)
        "TOO_LARGE" -> l10n.text("transcript.tooLarge")
        "FAILED", "RECONCILIATION_REQUIRED" -> l10n.text("transcript.failed")
        else -> l10n.text("transcript.offer")
    }
    val request = session.actions::requestTranscript
    FormCard(Icons.Mail, title, isDone = transcript.status == "SENT", onClose = { session.dismiss(ChatRow.Transcript) }) {
        when (transcript.status) {
            "PENDING", "SENDING", "SENT", "TOO_LARGE" -> Unit
            "AWAITING_VERIFICATION" -> TextButton(l10n.text("transcript.newLink"), kind = ButtonKind.OUTLINE, busy = form.isBusy, capsule = true, onTap = request)
            "FAILED", "RECONCILIATION_REQUIRED" -> TextButton(l10n.text("transcript.retry"), kind = ButtonKind.OUTLINE, busy = form.isBusy, capsule = true, onTap = request)
            else -> if (transcript.email != null) {
                TextButton(l10n.text("transcript.send"), busy = form.isBusy, capsule = true, onTap = request)
            } else {
                Fields(listOf(withHint(ChatActions.EMAIL.copy(label = l10n.text("offline.emailLabel")), l10n)), form, isPill = true, submit = Submit(l10n.text("transcript.send"), request))
                Label(l10n.text("transcript.purpose"), size = 12.sp, color = look.palette.mutedInk)
                session.config.consentBanner?.let { banner -> LinkText(l10n.text("consent.privacyPolicy"), color = look.palette.mutedInk) { host.open(banner.policy) } }
            }
        }
        form.note?.let { ErrorLine(l10n.text(it)) }
    }
}

private val faces = listOf("😡" to "terrible", "🙁" to "bad", "😐" to "okay", "🙂" to "good", "😍" to "amazing")

@Composable
internal fun RatingCard(request: RatingRequest, session: ChatSession) {
    val look = LocalLook.current
    val l10n = look.l10n
    val form = session.forms["rating:${request.discussionId}"]
    val given = request.rating ?: form.values["rating"]?.toIntOrNull()?.takeIf { !form.isBusy }
    when {
        given == null && (request.isExpired || form.note == "csat.expired") -> FormCard(null, l10n.text("csat.expired")) { }
        given != null && (given > 3 || form.isDone) -> FormCard(null, "${faces[given.coerceIn(1, 5) - 1].first}  ${l10n.text("csat.thankYou")}", isDone = true) { }
        // A low rating: one question, what went wrong.
        given != null -> FormCard(null, l10n.text("csat.thankYou")) {
            QuestionForm(
                listOf(Field("comment", l10n.text("discussion.rating.subtitle"), "TEXTAREA", required = false)), form,
                Submit(l10n.text(if (form.isBusy) "csat.submitting" else "csat.submit")) { session.actions.commentRating(request.discussionId) },
            )
        }
        else -> FormCard(null, l10n.text("discussion.rating.title"), align = TextAlign.Center) {
            Label(l10n.text("discussion.rating.subtitle"), Modifier.fillMaxWidth(), size = 12.sp, color = look.palette.mutedInk, align = TextAlign.Center)
            Row(Modifier.fillMaxWidth()) {
                faces.forEachIndexed { index, (face, key) ->
                    val name = l10n.text("csat.rating.$key")
                    Box(
                        Modifier.weight(1f).heightIn(min = 44.dp).tap(enabled = !form.isBusy) { session.actions.rate(request.discussionId, index + 1) }.semantics { contentDescription = name },
                        Alignment.Center,
                    ) { Label(face, Modifier.clearAndSetSemantics { }, 24.sp) }
                }
            }
            form.note?.let { ErrorLine(l10n.text(it)) }
        }
    }
}

/**
 * The question about storage above the composer. Both buttons are equal: the choice is not nudged. The chat works without
 * an answer too.
 */
@Composable
internal fun ConsentRow(session: ChatSession, host: ChatHost) {
    val banner = session.config.consentBanner ?: return
    val look = LocalLook.current
    val (l10n, palette) = look.l10n to look.palette
    Column(Modifier.fillMaxWidth()) {
        Spacer(Modifier.fillMaxWidth().height(1.dp).background(palette.border))
        if (session.view.consent == false && !session.asksConsentAgain) {
            Row(Modifier.padding(horizontal = 16.dp, vertical = 4.dp), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
                Label(l10n.text("sdk.consent.declined"), Modifier.weight(1f), 12.sp, palette.mutedInk)
                LinkText(l10n.text("consent.change"), color = palette.mutedInk) { session.asksConsentAgain = true }
            }
        } else Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp)) {
            // A long text does not push the feed off the screen.
            Label(banner.text ?: l10n.text("consent.text"), Modifier.weight(1f, fill = false).heightIn(max = 160.dp).verticalScroll(rememberScrollState()))
            Row(Modifier.padding(top = 6.dp), Arrangement.spacedBy(8.dp)) {
                TextButton(l10n.text("consent.accept"), Modifier.weight(1f), ButtonKind.TONAL) { session.decideConsent(true) }
                TextButton(l10n.text("consent.decline"), Modifier.weight(1f), ButtonKind.TONAL) { session.decideConsent(false) }
            }
            LinkText(l10n.text("consent.privacyPolicy"), color = palette.mutedInk) { host.open(banner.policy) }
        }
    }
}

/** A copy of the conversation by email: the answer of `sdk.discussion.transcript.*`. */
internal data class Transcript(
    /** `AWAITING_VERIFICATION`, `PENDING`, `SENDING`, `SENT`, `FAILED`, `TOO_LARGE`, `RECONCILIATION_REQUIRED`, `CANCELLED`. */
    val status: String? = null,
    val email: String? = null,
) {
    /** On its way: the state will change without the visitor. */
    val isQueued: Boolean get() = status == "PENDING" || status == "SENDING"
}
