package com.jum3a.livetranslate.ui

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.jum3a.livetranslate.R
import com.jum3a.livetranslate.session.EngineState
import com.jum3a.livetranslate.session.Entry
import com.jum3a.livetranslate.session.EntryStatus
import com.jum3a.livetranslate.session.Meter
import com.jum3a.livetranslate.session.SIDE_MINE
import com.jum3a.livetranslate.session.SIDE_THEIRS
import com.jum3a.livetranslate.settings.AppSettings
import com.jum3a.livetranslate.settings.Language
import com.jum3a.livetranslate.settings.Languages

/**
 * Conversation: the phone lies flat between two people. The screen is split; the far half is upside
 * down so it faces the other person. Each half is the conversation in that person's language: their
 * own words as they said them, and the other person's words interpreted for them.
 */
@Composable
fun ConversationContent(
    state: EngineState,
    meter: Meter,
    settings: AppSettings,
    actions: HomeActions,
    notice: String?,
    modifier: Modifier = Modifier,
) {
    val far = if (settings.swapHalves) SIDE_MINE else SIDE_THEIRS
    val near = 1 - far
    var picking by remember { mutableStateOf<Int?>(null) }
    Column(modifier.fillMaxSize().padding(horizontal = 12.dp)) {
        Half(far, state, settings, actions, onPick = { picking = far }, Modifier.weight(1f).graphicsLayer { rotationZ = 180f })
        CenterBar(state, meter, settings, actions, notice)
        Half(near, state, settings, actions, onPick = { picking = near }, Modifier.weight(1f))
    }
    when (picking) {
        SIDE_MINE -> LanguageSheet(
            "Your language",
            settings.convMine,
            listOf(Languages.AUTO to "Phone language (${Languages.phone().name})"),
            onPick = { c -> actions.onConversationLanguage(SIDE_MINE, c); picking = null },
            onDismiss = { picking = null },
        )
        SIDE_THEIRS -> LanguageSheet(
            "Their language",
            settings.convTheirs,
            emptyList(),
            onPick = { c -> actions.onConversationLanguage(SIDE_THEIRS, c); picking = null },
            onDismiss = { picking = null },
        )
    }
}

@Composable
private fun Half(
    side: Int,
    state: EngineState,
    settings: AppSettings,
    actions: HomeActions,
    onPick: () -> Unit,
    modifier: Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val language: Language? = if (side == SIDE_MINE) settings.mine else settings.theirs
    val lit = state.running && state.liveSide == side
    val glow by animateFloatAsState(if (lit) 1f else 0f, tween(250), label = "glow")
    val lines = state.entries.filter { e ->
        val s = e.speaker ?: return@filter false
        when {
            e.status == EntryStatus.TRANSCRIBING -> s == side // live words: only on the speaker's half
            e.status == EntryStatus.FAILED -> s == side
            else -> true
        }
    }
    val listState = rememberLazyListState()
    val last = lines.lastOrNull()?.let { "${it.id}${it.text}${it.source}" }
    LaunchedEffect(lines.size, last) { if (lines.isNotEmpty()) listState.animateScrollToItem(lines.size - 1, Int.MAX_VALUE / 2) }

    Surface(
        shape = RoundedCornerShape(28.dp),
        color = SheetColor.copy(alpha = 0.92f),
        contentColor = colors.onSurface,
        border = BorderStroke(if (lit) 2.dp else 1.dp, lerp(colors.outlineVariant.copy(alpha = 0.6f), GoldBright, glow)),
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp)
            // A tap on your half while the phone speaks stops it.
            .clickable(
                enabled = state.speakingTo != null,
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = actions.onInterrupt,
            ),
    ) {
        Column(Modifier.fillMaxSize()) {
            Header(side, language, state, settings, actions, onPick)
            Box(Modifier.weight(1f).fillMaxWidth()) {
                if (lines.isEmpty()) {
                    Column(Modifier.align(Alignment.Center).padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(
                            language?.native ?: "Choose their language",
                            style = MaterialTheme.typography.headlineSmall,
                            color = colors.onSurfaceVariant.copy(alpha = if (language == null) 0.9f else 0.45f),
                            textAlign = TextAlign.Center,
                            modifier = if (language == null) Modifier.clickable(onClick = onPick) else Modifier,
                        )
                    }
                }
                LazyColumn(
                    state = listState,
                    contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    modifier = Modifier.fillMaxSize(),
                ) {
                    items(lines, key = { it.id }) { e -> Line(e, side, language, settings, actions) }
                }
            }
        }
    }
}

@Composable
private fun Header(side: Int, language: Language?, state: EngineState, settings: AppSettings, actions: HomeActions, onPick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val thinking = state.entries.any { it.status == EntryStatus.TRANSLATING && it.speaker == 1 - side }
    val status = when {
        !state.running -> null
        state.speakingTo == side -> "Speaking"
        thinking -> "Thinking"
        state.liveSide == side -> "Listening to you"
        else -> "Listening"
    }
    Row(Modifier.fillMaxWidth().padding(start = 8.dp, end = 8.dp, top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        TextButton(onClick = onPick, enabled = !state.running) {
            Text(
                language?.name ?: "Their language",
                style = MaterialTheme.typography.titleSmall,
                color = if (language == null) Gold else colors.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        status?.let { StatusSignal(it, active = it != "Listening") }
        Spacer(Modifier.weight(1f))
        if (state.running) {
            val forced = state.forcedSide == side
            Surface(
                shape = CircleShape,
                color = if (forced) Gold else colors.surfaceContainerHighest,
                contentColor = if (forced) Color(0xFF241A02) else colors.onSurface,
                modifier = Modifier.clip(CircleShape).clickable { actions.onMyTurn(side) },
            ) {
                Row(Modifier.padding(horizontal = 14.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(painterResource(R.drawable.ic_person), contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("My turn", style = MaterialTheme.typography.labelLarge)
                }
            }
        }
    }
}

/** Listening, thinking or speaking: a dot that pulses while something is happening. */
@Composable
private fun StatusSignal(label: String, active: Boolean) {
    val colors = MaterialTheme.colorScheme
    val pulse by rememberInfiniteTransition(label = "signal").animateFloat(
        initialValue = 0.35f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(650), RepeatMode.Reverse),
        label = "signalAlpha",
    )
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(
            Modifier
                .size(8.dp)
                .clip(CircleShape)
                .alpha(if (active) pulse else 1f)
                .background(if (active) GoldBright else colors.outline),
        )
        Spacer(Modifier.width(6.dp))
        Text(label, style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
    }
}

@Composable
private fun Line(e: Entry, side: Int, language: Language?, settings: AppSettings, actions: HomeActions) {
    val colors = MaterialTheme.colorScheme
    val scale = settings.fontScale
    val rtl = language?.rtl == true
    val direction = LocalTextStyle.current.copy(textDirection = if (rtl) TextDirection.Rtl else TextDirection.Content)
    val own = e.speaker == side
    when {
        // The interpreter asks this person to say it again, in their language.
        own && e.ask -> Text(
            e.text.orEmpty(),
            fontSize = (18 * scale).sp,
            fontStyle = FontStyle.Italic,
            color = Gold,
            style = direction,
            modifier = Modifier.fillMaxWidth().clickable { actions.onReplay(e.id) },
        )
        !own && e.ask -> Text("…", fontSize = (18 * scale).sp, color = colors.onSurfaceVariant)
        // What this person said, as they said it: small, on the right, like a sent message.
        own -> Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
            Column(horizontalAlignment = Alignment.End) {
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = colors.surfaceContainerHigh,
                    modifier = Modifier.widthIn(max = 300.dp),
                ) {
                    Text(
                        e.source ?: "…",
                        fontSize = (15 * scale).sp,
                        lineHeight = (21 * scale).sp,
                        color = colors.onSurfaceVariant,
                        style = direction,
                        modifier = Modifier
                            .padding(horizontal = 14.dp, vertical = 9.dp)
                            .alpha(if (e.status == EntryStatus.TRANSCRIBING) 0.7f else 1f),
                    )
                }
                if (e.status == EntryStatus.FAILED) {
                    TextButton(onClick = { actions.onRetry(e.id) }) {
                        Text(e.error ?: "Failed · retry", style = MaterialTheme.typography.labelMedium, color = colors.error)
                    }
                }
            }
        }
        // The other person's words, interpreted for this person: big, so it reads at arm's length.
        else -> Column(Modifier.fillMaxWidth().clickable(enabled = e.text != null) { actions.onReplay(e.id) }) {
            val text = e.text
            if (text == null) {
                Thinking(scale)
            } else {
                Text(
                    text,
                    fontSize = ((if (rtl) 24 else 22) * scale).sp,
                    lineHeight = ((if (rtl) 36 else 31) * scale).sp,
                    color = colors.onBackground,
                    style = direction,
                )
            }
            e.keys?.let { keys ->
                Spacer(Modifier.height(8.dp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    keys.split(Regex("[,;·\\n]+")).map { it.trim() }.filter { it.isNotEmpty() }.forEach { k ->
                        Surface(shape = RoundedCornerShape(12.dp), color = Gold.copy(alpha = 0.16f), contentColor = GoldBright) {
                            Text(
                                k,
                                fontSize = (20 * scale).sp,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                            )
                        }
                    }
                }
            }
            e.note?.let {
                Spacer(Modifier.height(6.dp))
                Text(it, fontSize = (14 * scale).sp, fontStyle = FontStyle.Italic, color = colors.onSurfaceVariant, style = direction)
            }
        }
    }
}

@Composable
private fun Thinking(scale: Float) {
    val pulse by rememberInfiniteTransition(label = "thinking").animateFloat(
        initialValue = 0.3f,
        targetValue = 0.9f,
        animationSpec = infiniteRepeatable(tween(700), RepeatMode.Reverse),
        label = "thinkingAlpha",
    )
    Text("• • •", fontSize = (22 * scale).sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.alpha(pulse))
}

/** Between the halves: flip the halves, the big start/stop button, and the voice on or off. */
@Composable
private fun CenterBar(state: EngineState, meter: Meter, settings: AppSettings, actions: HomeActions, notice: String?) {
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth().padding(vertical = 2.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        notice?.let {
            Text(
                it,
                style = MaterialTheme.typography.labelMedium,
                color = colors.tertiary,
                textAlign = TextAlign.Center,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 2.dp),
            )
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center, modifier = Modifier.fillMaxWidth()) {
            IconButton(onClick = actions.onSwapHalves) {
                Icon(painterResource(R.drawable.ic_flip), contentDescription = "Flip the halves", tint = colors.onSurfaceVariant)
            }
            Spacer(Modifier.width(28.dp))
            MicButton(state.running, meter, actions.onStartStop)
            Spacer(Modifier.width(28.dp))
            IconButton(onClick = actions.onToggleVoice) {
                Icon(
                    painterResource(if (settings.speakAloud) R.drawable.ic_volume else R.drawable.ic_volume_off),
                    contentDescription = if (settings.speakAloud) "Voice on" else "Voice off",
                    tint = if (settings.speakAloud) Gold else colors.onSurfaceVariant,
                )
            }
        }
    }
}

private fun lerp(a: Color, b: Color, t: Float) = androidx.compose.ui.graphics.lerp(a, b, t.coerceIn(0f, 1f))
