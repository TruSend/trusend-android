package ai.trusend.sdk.chat

import ai.trusend.sdk.TruSend
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale

/** An AI action card: fields, buttons, a carousel, products, an order and the state the server gives it. */
@Composable
internal fun CardView(card: ActionCard, message: ChatMessage, session: ChatSession, host: ChatHost) {
    // Products are tiles of their own under the answer, without a common frame.
    if (card.products.isNotEmpty()) return Tiles(144) { for (product in card.products) ProductTile(product, message, session, host) }
    val look = LocalLook.current
    val (l10n, palette) = look.l10n to look.palette
    Column(Modifier.widthIn(max = 384.dp).fillMaxWidth().surface(RoundedCornerShape(Radius.card), palette.card).padding(12.dp), Arrangement.spacedBy(12.dp)) {
        if (card.kind == "ORDER" && card.order != null) return@Column OrderView(card.order, host)
        val key = session.actions.cardKey(message, card)
        val form = session.forms[key]
        val isSubmitted = session.view.feed.messages.any { it.submittedCardId == card.cardId }
        // A card with a state is closed only by the server: until the new state it stays, dimmed, and its height does not
        // jump. A card without one is closed by the answer itself.
        val isTracked = card.state != null
        val isSettled = if (isTracked) card.state != "WAITING_CUSTOMER" else isSubmitted || form.isDone
        val isLocked = isSubmitted || form.isBusy || form.isDone || form.isBlocked

        val badge: (@Composable () -> Unit)? = when {
            // An unfamiliar state gets no label.
            !card.isUnderstood -> null
            isTracked -> ({ StateBadge(card.state.orEmpty()) })
            isSettled -> ({ Pill(l10n.text("chat.card.submitted"), palette.online) })
            else -> null
        }
        if (card.title != null || badge != null || card.body != null) Column(Modifier.semantics(mergeDescendants = true) { }, verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (card.title != null || badge != null) TitleLine(card.title, badge)
            if (card.body != null) Label(card.body, color = palette.mutedInk)
        }
        if (isSettled) {
            // What the person answered, instead of fields and buttons.
            val answers = card.fields.mapNotNull { field ->
                val raw = form.value(field.name)
                val shown = if (field.type == "CHECKBOX") "✓".takeIf { raw == "true" } else field.options.firstOrNull { it.value == raw }?.label ?: raw.ifEmpty { null }
                shown?.let { field.label to it }
            }
            for ((label, value) in answers) Label(buildAnnotatedString {
                withStyle(SpanStyle(palette.mutedInk)) { append("$label: ") }
                append(value)
            })
        } else {
            if (card.isUnderstood && card.fields.isNotEmpty()) Fields(card.fields, form, isPill = false, isLocked = isLocked)
            if (card.carousel.isNotEmpty()) Tiles(160) { for (slide in card.carousel) SlideTile(slide, isLocked, host) { session.actions.submitCard(message, card, it) } }
            if (card.isUnderstood && card.buttons.isNotEmpty()) {
                val isChoice = card.fields.isEmpty()
                val buttons = @Composable { modifier: Modifier ->
                    card.buttons.forEachIndexed { index, button ->
                        val kind = when {
                            isTracked -> if (index == 0) ButtonKind.PRIMARY else ButtonKind.TONAL
                            button.url != null -> ButtonKind.TONAL
                            isChoice -> ButtonKind.OUTLINE
                            else -> ButtonKind.PRIMARY
                        }
                        // A link sends nothing, so it stays open when the card is closed.
                        TextButton(button.label.text, modifier, kind, enabled = button.url != null || !isLocked, capsule = isChoice && !isTracked, isLink = button.url != null, address = button.label.address) {
                            if (button.url != null) host.open(button.url) else session.actions.submitCard(message, card, button.actionId)
                        }
                    }
                }
                // Answers wrap across lines; form buttons are as wide as the card, for the thumb.
                if (isChoice || card.buttons.size == 2 && card.buttons.sumOf { it.label.toString().length } < 24) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) { buttons(Modifier) }
                else Column { buttons(Modifier.fillMaxWidth()) }
            }
            if (card.isUnderstood && card.expiresAt != null) Label(l10n.text("chat.card.validUntil", LocalFormats.current.until(card.expiresAt)), size = 12.sp, color = palette.mutedInk)
        }
        form.note?.let { ErrorLine(l10n.text(it)) }
    }
}

/** The title and the badge at the edges of one line; a long title sends the badge below. */
@Composable
private fun TitleLine(title: String?, badge: (@Composable () -> Unit)?) {
    FlowRow(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Arrangement.spacedBy(4.dp), itemVerticalAlignment = Alignment.CenterVertically) {
        if (title != null) Label(title, Modifier.padding(end = 8.dp), weight = FontWeight.Medium)
        badge?.invoke()
    }
}

/** The state is named in words: the color of the dot is only a hint. */
@Composable
private fun StateBadge(state: String) {
    val look = LocalLook.current
    val palette = look.palette
    val (key, color) = when (state) {
        "WAITING_CUSTOMER" -> "waitingCustomer" to palette.warning
        "WAITING_TEAMMATE" -> "waitingTeammate" to palette.warning
        "IN_PROGRESS" -> "inProgress" to look.accent
        "COMPLETED" -> "completed" to palette.online
        "DECLINED" -> "declined" to palette.mutedInk
        "EXPIRED" -> "expired" to palette.mutedInk
        else -> "failed" to palette.destructive
    }
    Pill(look.l10n.text("chat.card.state.$key"), color, pulses = state == "IN_PROGRESS")
}

/** A strip of tiles of one height: their buttons stand on one line. TalkBack reads a tile to its end before the next one. */
@Composable
private fun Tiles(width: Int, content: @Composable TileScope.() -> Unit) {
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).height(IntrinsicSize.Max).padding(vertical = 1.dp), Arrangement.spacedBy(8.dp)) {
        TileScope(Modifier.width(width.dp).fillMaxHeight().semantics { isTraversalGroup = true }).content()
    }
}

private class TileScope(val tile: Modifier)

@Composable
private fun TileScope.SlideTile(slide: ActionCard.Slide, isLocked: Boolean, host: ChatHost, submit: (String) -> Unit) {
    val palette = LocalLook.current.palette
    val shape = RoundedCornerShape(Radius.control)
    Column(tile.border(1.dp, palette.border, shape).padding(8.dp), Arrangement.spacedBy(2.dp)) {
        if (slide.imageUrl != null) Picture(slide.imageUrl, null, Modifier.padding(bottom = 4.dp).fillMaxWidth().aspectRatio(16f / 9).clip(shape).background(palette.muted))
        if (slide.title != null) Label(slide.title, weight = FontWeight.Medium, lines = 3)
        if (slide.body != null) Label(slide.body, size = 12.sp, color = palette.mutedInk, lines = 3)
        Spacer(Modifier.weight(1f))
        for (button in slide.buttons) {
            TextButton(button.label.text, Modifier.fillMaxWidth(), if (button.url == null) ButtonKind.PRIMARY else ButtonKind.TONAL, enabled = button.url != null || !isLocked, isLink = button.url != null, address = button.label.address) {
                if (button.url != null) host.open(button.url) else submit(button.actionId)
            }
        }
    }
}

@Composable
private fun TileScope.ProductTile(product: ActionCard.Product, message: ChatMessage, session: ChatSession, host: ChatHost) {
    val look = LocalLook.current
    val (l10n, palette) = look.l10n to look.palette
    val isSoldOut = product.available == false
    val open = product.url?.let { url -> { host.open(url) } }
    Column(tile.surface(RoundedCornerShape(Radius.card), palette.card)) {
        // The picture and the name lead to the product page, as in any store.
        Column(if (open == null) Modifier else Modifier.tap(onTap = open)) {
            // The whole product on white in both themes: that is how products are shot, and a crop would cut the product.
            Box(Modifier.clip(RoundedCornerShape(topStart = Radius.card, topEnd = Radius.card)).fillMaxWidth().aspectRatio(4f / 3).background(Color.White)) {
                Picture(product.imageUrl, null, Modifier.matchParentSize().alpha(if (isSoldOut) 0.5f else 1f), ContentScale.Fit)
                if (isSoldOut) Pill(l10n.text("chat.products.soldOut"), palette.mutedInk, modifier = Modifier.padding(6.dp))
            }
            LinkName(product.name, Modifier.padding(start = 8.dp, end = 8.dp, top = 8.dp), lines = 3)
        }
        Column(Modifier.weight(1f).padding(start = 8.dp, end = 8.dp, top = 2.dp, bottom = 4.dp), Arrangement.spacedBy(2.dp)) {
            if (product.variantTitle != null) Label(product.variantTitle, size = 12.sp, color = palette.mutedInk, lines = 1)
            if (product.price != null) Label(LocalFormats.current.money(product.price, product.currency), weight = FontWeight.Medium, lines = 1)
            Spacer(Modifier.weight(1f))
            val state = session.forms.peek(session.actions.tileKey(message, product))
            val button = ProductButton.of(product, TruSend.onAddToCart != null, state?.isBusy == true, state?.isDone == true)
            val label = l10n.text(when (button) {
                ProductButton.ADD, ProductButton.BUSY -> "chat.products.addToCart"
                ProductButton.IN_CART -> "chat.products.inCart"
                ProductButton.OPEN, ProductButton.NONE -> "chat.products.open"
            })
            // Of several products TalkBack has to say which one.
            val spoken = "$label: ${product.name}"
            when (button) {
                ProductButton.ADD, ProductButton.BUSY ->
                    TextButton(label, Modifier.fillMaxWidth(), busy = button == ProductButton.BUSY, icon = Icons.Cart, inset = 8.dp, spoken = spoken) { session.actions.addToCart(message, product) }
                // As high as the button it takes the place of.
                ProductButton.IN_CART -> Row(
                    Modifier.fillMaxWidth().heightIn(min = 44.dp).clearAndSetSemantics { contentDescription = spoken },
                    Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally), Alignment.CenterVertically,
                ) {
                    Icon(Icons.Check, 14.dp, palette.online)
                    Label(label, size = 12.sp, color = palette.mutedInk, weight = FontWeight.Medium)
                }
                ProductButton.OPEN -> TextButton(label, Modifier.fillMaxWidth(), ButtonKind.TONAL, isLink = true, spoken = spoken, onTap = open ?: {})
                ProductButton.NONE -> Unit
            }
            state?.note?.let { Label(it, Modifier.padding(bottom = 4.dp), size = 12.sp, color = palette.destructive) }
        }
    }
}

// region Order

private val payments = mapOf(
    "PAID" to "chat.order.payment.paid", "PENDING" to "chat.order.payment.pending", "REFUNDED" to "chat.order.payment.refunded",
    "PARTIALLY_REFUNDED" to "chat.order.payment.partiallyRefunded",
)
private val deliveries = mapOf(
    "DELIVERED" to "chat.order.delivery.delivered", "FULFILLED" to "chat.order.delivery.fulfilled", "IN_TRANSIT" to "chat.order.delivery.inTransit",
    "OUT_FOR_DELIVERY" to "chat.order.delivery.outForDelivery", "PARTIALLY_FULFILLED" to "chat.order.delivery.partiallyFulfilled",
    "PARTIAL" to "chat.order.delivery.partiallyFulfilled", "UNFULFILLED" to "chat.order.delivery.unfulfilled",
)

private fun normal(status: String?): String = status.orEmpty().uppercase(Locale.ROOT).replace('-', '_')

/**
 * One state for the whole order. The order's own says how much has shipped; once everything has, the parcels know more
 * ("on the way", "delivered"), if all of them say the same.
 */
internal fun deliveryOf(order: ActionCard.Order): String? {
    val whole = normal(order.fulfillmentStatus).takeIf(deliveries::containsKey)
    val parcels = order.shipments.map { normal(it.status) }.filter(deliveries::containsKey).toSet()
    return if ((whole == null || whole == "FULFILLED") && parcels.size == 1) parcels.first() else whole
}

@Composable
private fun OrderView(order: ActionCard.Order, host: ChatHost) {
    val look = LocalLook.current
    val (l10n, palette) = look.l10n to look.palette
    val formats = LocalFormats.current
    Column(Modifier.semantics(mergeDescendants = true) { }, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        val status = deliveryOf(order)
        TitleLine(l10n.text("chat.order.title", order.number), when {
            order.cancelled -> ({ Pill(l10n.text("chat.order.cancelled"), palette.mutedInk) })
            status != null -> ({
                Pill(l10n.text(deliveries.getValue(status)), when (status) {
                    "DELIVERED" -> palette.online
                    "UNFULFILLED" -> palette.warning
                    else -> look.accent
                })
            })
            else -> null
        })
        val facts = listOfNotNull(payments[normal(order.financialStatus)]?.let { l10n.text(it) }, order.totalPrice?.let { formats.money(it, order.currency) })
        if (facts.isNotEmpty()) Label(facts.joinToString(" · "), color = palette.mutedInk)
    }
    if (order.items.isNotEmpty()) Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        for (item in order.items.take(3)) Row(Modifier.semantics(mergeDescendants = true) { }, horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Picture(item.imageUrl, null, Modifier.size(40.dp).clip(RoundedCornerShape(Radius.mark)).background(if (item.imageUrl == null) palette.muted else Color.White), ContentScale.Fit)
            Column(Modifier.weight(1f)) {
                Label(item.title, lines = 1)
                if (item.variantTitle != null) Label(item.variantTitle, size = 12.sp, color = palette.mutedInk, lines = 1)
            }
            if (item.quantity != null) Label("× ${item.quantity}", size = 12.sp, color = palette.mutedInk, lines = 1)
        }
        if (order.items.size > 3) Label(l10n.count("chat.order.moreItems", order.items.size - 3), size = 12.sp, color = palette.mutedInk)
    }
    val tracked = order.shipments.filter { it.trackingUrl != null }
    val arrival = if (order.cancelled) null else order.shipments.firstOrNull { it.estimatedDeliveryAt != null && normal(it.status) != "DELIVERED" }?.estimatedDeliveryAt
    if (tracked.isNotEmpty() || arrival != null) FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp), itemVerticalAlignment = Alignment.CenterVertically) {
        for (parcel in tracked) {
            // With several parcels the button is named after the carrier.
            val name = if (tracked.size > 1) (parcel.carrier ?: parcel.trackingNumber)?.let { LinkLabel.honest(it, parcel.trackingUrl) } else null
            TextButton(listOfNotNull(l10n.text("chat.order.track"), name?.text).joinToString(" · "), kind = ButtonKind.TONAL, capsule = true, isLink = true, address = name?.address) { host.open(parcel.trackingUrl.orEmpty()) }
        }
        if (arrival != null) Label(l10n.text("chat.order.eta", formats.arrival(arrival)), size = 12.sp, color = palette.mutedInk)
    }
}

// endregion
// region Fields

/** @param run what the arrow in the only field or the button under several does. */
internal class Submit(val label: String, val run: () -> Unit)

/**
 * The fields of a form. In a question card a field is a capsule like the composer, and a single question is sent by an
 * arrow inside it. In an AI card it is a rectangle with a label above, sent by the buttons of the card.
 */
@Composable
internal fun Fields(fields: List<Field>, form: FormState, isPill: Boolean, isLocked: Boolean = false, submit: Submit? = null) {
    val look = LocalLook.current
    val palette = look.palette
    val focus = LocalFocusManager.current
    val requesters = remember(fields.size) { List(fields.size) { FocusRequester() } }
    val isOff = isLocked || form.isBusy
    // New refusals: the person gets to the first field with one. A rotated screen does not repeat it.
    var handled by rememberSaveable { mutableIntStateOf(form.refusals) }
    LaunchedEffect(form.refusals) {
        if (form.refusals == handled) return@LaunchedEffect
        handled = form.refusals
        fields.indexOfFirst { it.name in form.errors }.takeIf { it >= 0 }?.let { requesters[it].requestFocus() }
    }
    val hasArrow = fields.size == 1 && submit != null
    val lastTyped = fields.indexOfLast { it.type != "SELECT" && it.type != "CHECKBOX" }
    Column(Modifier.fillMaxWidth().alpha(if (isOff && !isPill) 0.5f else 1f), Arrangement.spacedBy(if (isPill) 8.dp else 12.dp)) {
        fields.forEachIndexed { index, field ->
            val inset = Modifier.padding(horizontal = if (isPill) 14.dp else 0.dp)
            val error = form.errors[field.name]?.let { look.l10n.text(it) }
            Column(verticalArrangement = Arrangement.spacedBy(if (isPill) 4.dp else 6.dp)) {
                if (field.type != "CHECKBOX" && !(isPill && fields.size == 1 && field.placeholder != null)) {
                    // The field itself is named by it.
                    Label(starred(field), inset.clearAndSetSemantics { }, if (isPill) 12.sp else 14.sp, if (isPill) palette.mutedInk else palette.ink, if (isPill) FontWeight.Normal else FontWeight.Medium)
                }
                val name = starred(field).text
                val access = Modifier.focusRequester(requesters[index]).semantics {
                    contentDescription = name
                    if (error != null) error(error)
                }
                when (field.type) {
                    "SELECT" -> SelectField(field, form, isPill, error != null, isOff, access)
                    "CHECKBOX" -> CheckField(field, form, isOff, access)
                    else -> TypedField(field, form, isPill, error != null, isOff, access, if (index < lastTyped) ImeAction.Next else if (submit != null) ImeAction.Send else ImeAction.Done, {
                        if (index < lastTyped) focus.moveFocus(FocusDirection.Next) else {
                            focus.clearFocus()
                            submit?.run?.invoke()
                        }
                    }) { if (hasArrow) SendButton(submit.label, isReady = true, Modifier.padding(4.dp), 36.dp, form.isBusy, submit.run) }
                }
                if (error != null) ErrorLine(error, inset)
            }
        }
        if (!hasArrow && submit != null) TextButton(submit.label, Modifier.fillMaxWidth(), busy = form.isBusy, capsule = true, onTap = submit.run)
    }
}

@Composable
private fun starred(field: Field): AnnotatedString {
    val red = LocalLook.current.palette.destructive
    return buildAnnotatedString {
        append(field.label)
        if (field.required) withStyle(SpanStyle(red)) { append("\u2009*") }
    }
}

@Composable
private fun Modifier.fieldBox(isPill: Boolean, isTall: Boolean, hasError: Boolean, isFocused: Boolean): Modifier {
    val palette = LocalLook.current.palette
    val shape = RoundedCornerShape(if (!isPill) Radius.control else if (isTall) Radius.card else 22.dp)
    return fillMaxWidth().heightIn(min = 44.dp).surface(shape, palette.card, if (hasError) palette.destructive else if (isFocused) palette.ink else palette.input)
}

@Composable
private fun TypedField(
    field: Field, form: FormState, isPill: Boolean, hasError: Boolean, isOff: Boolean, modifier: Modifier, action: ImeAction, onAction: () -> Unit, trailing: @Composable () -> Unit,
) {
    val palette = LocalLook.current.palette
    val touches = remember { MutableInteractionSource() }
    val isFocused by touches.collectIsFocusedAsState()
    val isTall = field.type == "TEXTAREA"
    val value = form.values[field.name].orEmpty()
    val keyboard = when (field.type) {
        "EMAIL" -> KeyboardType.Email
        "PHONE" -> KeyboardType.Phone
        "NUMBER" -> KeyboardType.Decimal
        else -> KeyboardType.Text
    }
    Row(Modifier.fieldBox(isPill, isTall, hasError, isFocused), verticalAlignment = if (isTall) Alignment.Bottom else Alignment.CenterVertically) {
        BasicTextField(
            value, { form.set(field.name, it) }, modifier.weight(1f).padding(start = if (isPill) 14.dp else 12.dp, end = 8.dp, top = 8.dp, bottom = 8.dp).heightIn(min = if (isTall) 44.dp else 0.dp),
            enabled = !isOff, textStyle = style(16.sp, palette.ink), singleLine = !isTall, maxLines = if (isTall) 5 else 1, interactionSource = touches,
            cursorBrush = SolidColor(palette.ink), keyboardActions = KeyboardActions { onAction() },
            keyboardOptions = KeyboardOptions(
                if (keyboard == KeyboardType.Text) KeyboardCapitalization.Sentences else KeyboardCapitalization.None, autoCorrectEnabled = keyboard == KeyboardType.Text,
                keyboardType = keyboard, imeAction = if (isTall) ImeAction.Default else action,
            ),
            decorationBox = { inner ->
                Box {
                    if (value.isEmpty() && field.placeholder != null) Label(field.placeholder, size = 16.sp, color = palette.mutedInk, lines = 1)
                    inner()
                }
            },
        )
        trailing()
    }
}

@Composable
private fun SelectField(field: Field, form: FormState, isPill: Boolean, hasError: Boolean, isOff: Boolean, modifier: Modifier) {
    val palette = LocalLook.current.palette
    var isOpen by remember { mutableStateOf(false) }
    val value = form.values[field.name].orEmpty()
    // The label is shown, the value is sent. The first choice is empty, as in the widget.
    val options = listOf(Field.Option("", "—")) + field.options
    val chosen = options.firstOrNull { it.value == value } ?: options.first()
    MenuAnchor(isOpen, options.map { MenuItem(it.label, isOn = it.value == value) { form.set(field.name, it.value) } }, atEnd = false, onClose = { isOpen = false }) {
        Row(
            modifier.semantics { if (chosen.value.isNotEmpty()) stateDescription = chosen.label }.fieldBox(isPill, isTall = false, hasError, isOpen).tap(enabled = !isOff, role = Role.DropdownList) { isOpen = true }
                .padding(start = if (isPill) 14.dp else 12.dp, end = 12.dp, top = 8.dp, bottom = 8.dp),
            Arrangement.spacedBy(8.dp), Alignment.CenterVertically,
        ) {
            Label(chosen.label, Modifier.weight(1f).clearAndSetSemantics { }, 16.sp, if (chosen.value.isEmpty()) palette.mutedInk else palette.ink, lines = 1)
            Icon(Icons.Chevron, 16.dp, palette.mutedInk)
        }
    }
}

/** The whole row is one button: a finger hits the label, not the box. */
@Composable
private fun CheckField(field: Field, form: FormState, isOff: Boolean, modifier: Modifier) {
    val look = LocalLook.current
    val isOn = form.values[field.name] == "true"
    val shape = RoundedCornerShape(5.dp)
    Row(
        modifier.semantics { selected = isOn }.fillMaxWidth().tap(enabled = !isOff, role = Role.Checkbox) { form.set(field.name, if (isOn) "false" else "true") }.heightIn(min = 44.dp),
        Arrangement.spacedBy(8.dp), Alignment.CenterVertically,
    ) {
        Box(Modifier.size(20.dp).background(if (isOn) look.accent else Color.Transparent, shape).border(1.5.dp, if (isOn) look.accent else look.palette.input, shape), Alignment.Center) {
            if (isOn) Icon(Icons.Check, 14.dp, look.onAccent)
        }
        Label(starred(field), Modifier.weight(1f).clearAndSetSemantics { })
    }
}

// endregion
