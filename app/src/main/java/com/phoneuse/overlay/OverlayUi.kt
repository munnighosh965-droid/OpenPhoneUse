package com.phoneuse.overlay

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.phoneuse.i18n.tr
import com.phoneuse.ui.chat.CardHeader
import com.phoneuse.ui.chat.ConfirmDetails
import com.phoneuse.ui.chat.OptionButtons
import com.phoneuse.ui.chat.confirmCopy
import com.phoneuse.ui.chat.look
import com.phoneuse.ui.theme.ButtonKind
import com.phoneuse.ui.theme.ButtonPair
import com.phoneuse.ui.theme.IconBtn
import com.phoneuse.ui.theme.PlexSans
import com.phoneuse.ui.theme.PuButton
import com.phoneuse.ui.theme.PuIcons
import com.phoneuse.ui.theme.SendCircle
import com.phoneuse.ui.theme.pu
import kotlinx.coroutines.delay

/**
 * While the agent works, shows only a compact [StopPill] so the underlying screen stays unobstructed and
 * interactive. Confirmation, question, and hand-off cards appear only when user input or approval is needed.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DockContent(
    state: AgentUiState,
    draft: TextFieldValue,
    onDraftChange: (TextFieldValue) -> Unit,
    focusClears: Int,
    onStop: () -> Unit,
    onSubmit: (DockCard?) -> Boolean,
    onCardResult: (id: Long, result: String) -> Unit,
    onInputFocus: (Boolean) -> Unit,
    onVoice: () -> Unit = {},
    onMoveHandoff: () -> Unit = {},
    handoffSize: IntSize? = null,
    atTop: Boolean = false,
    onMovePanel: () -> Unit = {},
) {
    val card = state.card
    if (card is DockCard.HandOff) {
        HandoffBar(
            card = card,
            availableSize = handoffSize,
            onMove = onMoveHandoff,
            onDone = { onCardResult(card.id, OverlayUserGate.HAND_OFF_DONE) },
            onStop = onStop,
        )
        return
    }

    val focusManager = LocalFocusManager.current
    LaunchedEffect(focusClears) {
        if (focusClears > 0) focusManager.clearFocus()
    }
    LaunchedEffect(card == null) {
        if (card == null) focusManager.clearFocus()
    }

    if (dockShowsStopPillOnly(card)) {
        StopPill(onStop)
        return
    }

    var wantKeyboard by remember { mutableStateOf(false) }
    var sendRefused by remember(draft.text) { mutableStateOf(false) }
    val keyboard = LocalSoftwareKeyboardController.current

    LaunchedEffect(wantKeyboard) {
        if (wantKeyboard) {
            delay(120) // the window must become focusable before the IME can attach
            keyboard?.show()
            wantKeyboard = false
        }
    }

    // Back or IME dismissal leaves the text field focused; drop focus so the dock gives the window focus back.
    val imeVisible = WindowInsets.isImeVisible
    var imeWasVisible by remember { mutableStateOf(false) }
    LaunchedEffect(imeVisible) {
        if (imeWasVisible && !imeVisible) focusManager.clearFocus()
        imeWasVisible = imeVisible
    }

    // Text typed while a question card is open answers that card (with its id); otherwise it steers.
    fun send() {
        if (draft.text.isBlank()) return
        if (!onSubmit(state.card)) {
            sendRefused = true
            return
        }
        sendRefused = false
        focusManager.clearFocus()
    }

    val c = pu
    val border = when (card) {
        is DockCard.Confirm -> card.category.look(c).border
        else -> c.line
    }
    val shape = RoundedCornerShape(26.dp)

    Box(
        Modifier
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom))
            .padding(start = 10.dp, end = 10.dp, bottom = 14.dp),
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .shadow(16.dp, shape, ambientColor = Color(0x2E14161A), spotColor = Color(0x2E14161A))
                .clip(shape)
                .background(c.surface)
                .border(1.dp, border, shape)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                if (atTop) tr("↓ Move panel down", "↓ 패널 아래로") else tr("↑ Move panel up", "↑ 패널 위로"),
                Modifier.align(Alignment.End).clickable(role = Role.Button, onClick = onMovePanel)
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                fontSize = 13.sp, color = c.textSub,
            )
            CardBody(card!!) { result -> onCardResult(card.id, result) }
            InputPill(
                draft = draft,
                onText = onDraftChange,
                placeholder = if (card is DockCard.Ask) tr("You can type another answer", "다른 답을 써도 돼요")
                else tr("Tell me if you want it different", "다르게 하려면 말해 주세요"),
                stopInPill = true,
                onSend = { send() },
                onStop = onStop,
                onVoice = onVoice,
                onFocus = { focused ->
                    onInputFocus(focused)
                    if (focused) wantKeyboard = true
                },
            )
            if (sendRefused) {
                Text(
                    tr("Still here. Send again when the task finishes", "입력창에 남아 있어요. 작업이 끝나면 다시 보내 주세요"),
                    Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    fontSize = 13.sp, color = c.textSub,
                )
            }
        }
    }
}

@Composable
private fun StopPill(onStop: () -> Unit) {
    val c = pu
    val shape = RoundedCornerShape(22.dp)
    Box(
        Modifier
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom))
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        Row(
            Modifier
                .heightIn(min = 40.dp)
                .shadow(10.dp, shape, ambientColor = Color(0x2E14161A), spotColor = Color(0x2E14161A))
                .clip(shape)
                .background(c.surface.copy(alpha = 0.96f))
                .border(1.dp, c.line, shape)
                .clickable(role = Role.Button, onClick = onStop)
                .semantics { contentDescription = tr("Stop", "중단") }
                .padding(start = 14.dp, end = 16.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.size(10.dp).clip(RoundedCornerShape(2.dp)).background(c.danger))
            Spacer(Modifier.width(8.dp))
            Text(tr("Stop", "중단"), fontSize = 13.5.sp, fontWeight = FontWeight.Bold, color = c.danger, maxLines = 1)
        }
    }
}

@Composable
private fun InputPill(
    draft: TextFieldValue,
    onText: (TextFieldValue) -> Unit,
    placeholder: String,
    stopInPill: Boolean,
    onSend: () -> Unit,
    onStop: () -> Unit,
    onFocus: (Boolean) -> Unit,
    onVoice: () -> Unit,
) {
    val c = pu
    val text = draft.text
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(22.dp))
            .background(c.sunken)
            .padding(3.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(Modifier.weight(1f).padding(start = 14.dp, end = 8.dp, top = 9.dp, bottom = 9.dp)) {
            if (text.isEmpty()) Text(placeholder, fontSize = 15.sp, color = c.textSub, maxLines = 1)
            BasicTextField(
                value = draft,
                onValueChange = onText,
                modifier = Modifier
                    .fillMaxWidth()
                    .onFocusChanged { onFocus(it.isFocused) }
                    .semantics { contentDescription = placeholder },
                singleLine = true,
                textStyle = TextStyle(fontFamily = PlexSans, fontSize = 15.sp, color = c.text),
                cursorBrush = SolidColor(c.accent),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(onSend = { onSend() }),
            )
        }
        IconBtn(PuIcons.Mic, tr("Voice input", "음성 입력"), onClick = onVoice, tint = c.textSub, modifier = Modifier.size(48.dp))
        if (stopInPill && text.isBlank()) {
            Box(
                Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .background(c.dangerSoft)
                    .clickable(role = Role.Button, onClick = onStop)
                    .semantics { contentDescription = tr("Stop", "중단") },
                contentAlignment = Alignment.Center,
            ) {
                Box(Modifier.size(11.dp).clip(RoundedCornerShape(2.dp)).background(c.danger))
            }
        } else {
            SendCircle(onSend, enabled = text.isNotBlank(), size = 40.dp)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ColumnScope.CardBody(card: DockCard, onResult: (String) -> Unit) {
    val c = pu
    when (card) {
        is DockCard.Confirm -> {
            val look = card.category.look(c)
            val copy = confirmCopy(card.category, card.summary)
            card.alarm?.let { ticket ->
                com.phoneuse.voice.AlarmVoiceEffect(ticket, copy, overlay = true) { yes ->
                    onResult(if (yes) OverlayUserGate.CONFIRM_YES else OverlayUserGate.CONFIRM_NO)
                }
            }
            CardHeader(look.icon, look.fg, look.soft, copy.kicker, copy.question)
            ConfirmDetails(copy)
            copy.note?.let { Text(it, fontSize = 12.5.sp, lineHeight = 18.sp, color = c.textSub) }
            ButtonPair {
                PuButton(tr("Deny", "거부"), { onResult(OverlayUserGate.CONFIRM_NO) }, Modifier.weight(1f), ButtonKind.OUTLINE)
                PuButton(
                    copy.allowLabel,
                    { onResult(OverlayUserGate.CONFIRM_YES) },
                    Modifier.weight(1f),
                    if (look.danger) ButtonKind.DANGER else ButtonKind.PRIMARY,
                )
            }
        }
        is DockCard.Ask -> {
            CardHeader(PuIcons.Question, c.accentText, c.accentSoft, null, card.question)
            OptionButtons(card.options, onResult)
        }
        is DockCard.HandOff -> Unit // Uses the compact handoff bar in place of the dock.
    }
}
