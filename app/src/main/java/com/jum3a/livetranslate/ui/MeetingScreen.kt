package com.jum3a.livetranslate.ui

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.jum3a.livetranslate.R
import com.jum3a.livetranslate.session.EngineState
import com.jum3a.livetranslate.session.Entry
import com.jum3a.livetranslate.session.EntryStatus
import com.jum3a.livetranslate.settings.AppSettings
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Colours that tell the speakers apart at a glance. */
private val SpeakerColors = listOf(
    Color(0xFFE9C65C), Color(0xFF7FB8E8), Color(0xFF8FD19E), Color(0xFFE39A8F),
    Color(0xFFC3A3E6), Color(0xFF7FD6D0), Color(0xFFE6B87F), Color(0xFFB8C27A),
)

internal fun speakerColor(tag: String?): Color =
    tag?.let { SpeakerColors[(it.toIntOrNull() ?: it.hashCode()).mod(SpeakerColors.size)] } ?: Color(0xFF9AA3AF)

internal fun speakerName(tag: String?, names: Map<String, String>): String =
    tag?.let { names[it] ?: "Speaker $it" } ?: "Someone"

/**
 * Meeting: the phone in the middle of the table. A live transcript of everyone, each line with its
 * speaker (tap the name to rename), translated into the user's language; a star bookmarks a key
 * moment. Above it: "What did I miss", the glossary and the sound options. After it: the notes.
 */
@Composable
internal fun MeetingContent(state: EngineState, settings: AppSettings, actions: HomeActions, modifier: Modifier = Modifier) {
    var renaming by remember { mutableStateOf<String?>(null) }
    var glossary by remember { mutableStateOf(false) }
    val entries = state.entries
    val listState = rememberLazyListState()
    val atBottom by remember {
        derivedStateOf {
            val info = listState.layoutInfo
            val last = info.visibleItemsInfo.lastOrNull()?.index ?: 0
            last >= info.totalItemsCount - 2
        }
    }
    val lastText = entries.lastOrNull()?.let { "${it.text}${it.text2}${it.source}" }
    val hasNotes = state.summary != null || state.summarizing
    LaunchedEffect(entries.size, lastText) {
        val last = entries.size - 1 + if (hasNotes) 1 else 0
        if (entries.isNotEmpty() && atBottom && state.running) listState.animateScrollToItem(last, Int.MAX_VALUE / 2)
    }
    // When the notes arrive after Stop, they are shown at the top.
    LaunchedEffect(state.summary != null) { if (state.summary != null && !state.running) listState.animateScrollToItem(0) }

    Column(modifier.fillMaxWidth()) {
        MeetingTools(state, settings, actions, onGlossary = { glossary = true })
        Box(Modifier.weight(1f).fillMaxWidth()) {
            if (entries.isEmpty() && !hasNotes) {
                Text(
                    if (state.running) "Listening to the room…" else "Put the phone in the middle of the table and tap the mic.\nEveryone's words appear here in ${settings.toLanguage.name}.",
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.align(Alignment.Center).padding(32.dp),
                )
            }
            LazyColumn(
                state = listState,
                contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 8.dp, bottom = 28.dp),
                verticalArrangement = Arrangement.spacedBy(20.dp),
                modifier = Modifier.fillMaxSize(),
            ) {
                if (hasNotes) item(key = "notes") { NotesCard(state.summary, state.summarizing, actions.onShare) }
                items(entries, key = { it.id }) { e ->
                    MeetingLine(
                        e, settings, state.speakerNames,
                        onRename = { e.voiceTag?.let { renaming = it } },
                        onStar = { actions.onBookmark(e.id) },
                        onRetry = { actions.onRetry(e.id) },
                    )
                }
            }
        }
    }

    renaming?.let { tag ->
        var name by remember(tag) { mutableStateOf(state.speakerNames[tag].orEmpty()) }
        AlertDialog(
            onDismissRequest = { renaming = null },
            containerColor = SheetColor,
            title = { Text("Name Speaker $tag") },
            text = {
                TextField(
                    value = name,
                    onValueChange = { name = it.take(40) },
                    placeholder = { Text("Speaker $tag") },
                    singleLine = true,
                    shape = RoundedCornerShape(16.dp),
                    colors = fieldColors(),
                )
            },
            confirmButton = {
                TextButton(onClick = { actions.onRenameSpeaker(tag, name); renaming = null }) { Text("Save", fontWeight = FontWeight.SemiBold) }
            },
            dismissButton = { TextButton(onClick = { renaming = null }) { Text("Cancel") } },
        )
    }

    if (glossary) {
        var text by remember { mutableStateOf(settings.glossary) }
        AlertDialog(
            onDismissRequest = { glossary = false },
            containerColor = SheetColor,
            title = { Text("Glossary") },
            text = {
                Column {
                    Text(
                        "Names and jargon from this meeting, one per line. Add how to say it if you like: \"KPI = key results\".",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(12.dp))
                    TextField(
                        value = text,
                        onValueChange = { text = it.take(1000) },
                        placeholder = { Text("Aisyah\nProject Kenanga\nPO = purchase order") },
                        minLines = 4,
                        maxLines = 8,
                        shape = RoundedCornerShape(16.dp),
                        colors = fieldColors(),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { actions.onGlossary(text); glossary = false }) { Text("Save", fontWeight = FontWeight.SemiBold) }
            },
            dismissButton = { TextButton(onClick = { glossary = false }) { Text("Cancel") } },
        )
    }

    if (state.catchUp != null || state.catchingUp) {
        AlertDialog(
            onDismissRequest = actions.onDismissCatchUp,
            containerColor = SheetColor,
            title = { Text("What you missed") },
            text = {
                if (state.catchingUp) {
                    Pulsing("Catching up on the last few minutes…")
                } else {
                    Text(state.catchUp.orEmpty(), style = MaterialTheme.typography.bodyLarge, lineHeight = 26.sp)
                }
            },
            confirmButton = { TextButton(onClick = actions.onDismissCatchUp) { Text("Got it", fontWeight = FontWeight.SemiBold) } },
        )
    }
}

/** "What did I miss", the glossary and the sound, as a row of chips. */
@Composable
private fun MeetingTools(state: EngineState, settings: AppSettings, actions: HomeActions, onGlossary: () -> Unit) {
    var sound by remember { mutableStateOf(false) }
    val hasLines = state.entries.any { it.status == EntryStatus.DONE }
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Chip("What did I miss?", R.drawable.ic_history, enabled = hasLines && !state.catchingUp, onClick = actions.onCatchUp)
        val terms = settings.glossary.lines().count { it.isNotBlank() }
        Chip(if (terms > 0) "Glossary · $terms" else "Glossary", null, onClick = onGlossary)
        Box {
            val silent = !settings.meetingReadAloud && !settings.meetingSpeakMine
            Chip(
                if (silent) "Silent" else "Sound on",
                if (silent) R.drawable.ic_volume_off else R.drawable.ic_volume,
                onClick = { sound = true },
            )
            DropdownMenu(expanded = sound, onDismissRequest = { sound = false }, shape = RoundedCornerShape(16.dp), containerColor = SheetColor) {
                SoundItem("Read translations to me", "Best with earphones", settings.meetingReadAloud) { actions.onMeetingSound(it, null) }
                SoundItem("Say my words to the room", "In the room's language", settings.meetingSpeakMine) { actions.onMeetingSound(null, it) }
            }
        }
        if (!state.running && hasLines && state.summary == null && !state.summarizing) {
            Chip("Write notes", null, onClick = actions.onSummarize)
        }
    }
}

@Composable
private fun SoundItem(title: String, detail: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    DropdownMenuItem(
        text = {
            Column {
                Text(title)
                Text(detail, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        },
        trailingIcon = { Switch(checked = checked, onCheckedChange = null, modifier = Modifier.padding(start = 12.dp)) },
        onClick = { onChange(!checked) },
    )
}

@Composable
private fun Chip(label: String, icon: Int?, enabled: Boolean = true, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(
        shape = CircleShape,
        color = colors.surfaceContainerHigh,
        contentColor = colors.onSurface,
        border = BorderStroke(1.dp, colors.outlineVariant.copy(alpha = 0.6f)),
        modifier = Modifier.alpha(if (enabled) 1f else 0.45f).clip(CircleShape).clickable(enabled = enabled, onClick = onClick),
    ) {
        Row(Modifier.heightIn(min = 36.dp).padding(horizontal = 14.dp), verticalAlignment = Alignment.CenterVertically) {
            icon?.let {
                Icon(painterResource(it), contentDescription = null, modifier = Modifier.size(16.dp), tint = colors.onSurfaceVariant)
                Spacer(Modifier.width(6.dp))
            }
            Text(label, style = MaterialTheme.typography.labelLarge, maxLines = 1)
        }
    }
}

/** The notes at the end: summary, decisions and action items, to read or share. */
@Composable
private fun NotesCard(summary: String?, writing: Boolean, onShare: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        border = BorderStroke(1.dp, Gold.copy(alpha = 0.35f)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(start = 20.dp, end = 8.dp, top = 8.dp, bottom = 18.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Meeting notes", style = MaterialTheme.typography.titleSmall, color = Gold, modifier = Modifier.weight(1f))
                if (summary != null) {
                    IconButton(onClick = onShare) { Icon(painterResource(R.drawable.ic_share), contentDescription = "Share the meeting") }
                } else {
                    Spacer(Modifier.height(48.dp))
                }
            }
            Box(Modifier.padding(end = 12.dp)) {
                if (summary == null) {
                    Pulsing("Writing the summary, decisions and action items…")
                } else {
                    Text(notesText(summary), style = MaterialTheme.typography.bodyMedium, lineHeight = 22.sp)
                }
            }
        }
    }
}

/** The meeting notes with their headings (Summary, Decisions, Action items) in bold. */
internal fun notesText(notes: String) = buildAnnotatedString {
    notes.lines().forEachIndexed { i, line ->
        if (i > 0) append('\n')
        val heading = line.isNotBlank() && !line.trimStart().startsWith("•") && !line.trimStart().startsWith("-") && line.length <= 40 && !line.trimEnd().endsWith(".")
        if (heading) withStyle(SpanStyle(fontWeight = FontWeight.SemiBold, color = GoldBright)) { append(line) } else append(line)
    }
}

@Composable
private fun MeetingLine(
    e: Entry,
    settings: AppSettings,
    names: Map<String, String>,
    onRename: () -> Unit,
    onStar: () -> Unit,
    onRetry: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val scale = settings.fontScale
    val time = remember(e.time) { SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(e.time)) }
    val color = speakerColor(e.voiceTag)
    val hearing = e.status == EntryStatus.TRANSCRIBING
    Column(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Row(
                Modifier.clip(CircleShape).clickable(enabled = e.voiceTag != null, onClick = onRename).padding(vertical = 4.dp, horizontal = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.size(10.dp).clip(CircleShape).background(color))
                Spacer(Modifier.width(8.dp))
                Text(speakerName(e.voiceTag, names), style = MaterialTheme.typography.labelLarge, color = color, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Text(
                listOfNotNull(e.lang, time).joinToString("  ·  ", prefix = "  ·  "),
                style = MaterialTheme.typography.labelSmall,
                color = colors.onSurfaceVariant.copy(alpha = 0.65f),
                modifier = Modifier.weight(1f),
                maxLines = 1,
            )
            if (!hearing) {
                IconButton(onClick = onStar, modifier = Modifier.size(36.dp)) {
                    Icon(
                        painterResource(if (e.bookmark) R.drawable.ic_star else R.drawable.ic_star_outline),
                        contentDescription = if (e.bookmark) "Remove bookmark" else "Bookmark",
                        tint = if (e.bookmark) Gold else colors.onSurfaceVariant.copy(alpha = 0.5f),
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
        }
        Spacer(Modifier.height(4.dp))
        val translated = e.text?.takeIf { it != e.source }
        when {
            hearing -> Text(e.source.orEmpty(), fontSize = (17 * scale).sp, lineHeight = (25 * scale).sp, color = colors.onSurfaceVariant)
            e.text != null -> Text(e.text, fontSize = (20 * scale).sp, lineHeight = (30 * scale).sp, color = colors.onBackground)
            e.status != EntryStatus.FAILED -> Pulsing("Translating…")
        }
        // The user's own words, as said to the room.
        e.text2?.let {
            Spacer(Modifier.height(4.dp))
            Text("→ $it", fontSize = (16 * scale).sp, lineHeight = (24 * scale).sp, color = Gold.copy(alpha = 0.9f))
        }
        if (!hearing && settings.showMalay && translated != null && e.source != null) {
            Spacer(Modifier.height(6.dp))
            Text(e.source, fontSize = (14 * scale).sp, lineHeight = (21 * scale).sp, color = colors.onSurfaceVariant.copy(alpha = 0.85f))
        }
        if (e.status == EntryStatus.FAILED) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(e.error ?: "Failed", style = MaterialTheme.typography.bodySmall, color = colors.error, modifier = Modifier.weight(1f))
                TextButton(onClick = onRetry) { Text("Retry") }
            }
        }
    }
}

@Composable
private fun Pulsing(text: String) {
    val pulse by rememberInfiniteTransition(label = "wait").animateFloat(
        initialValue = 0.35f,
        targetValue = 0.85f,
        animationSpec = infiniteRepeatable(tween(900), RepeatMode.Reverse),
        label = "waitAlpha",
    )
    Text(text, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.alpha(pulse))
}

@Composable
private fun fieldColors() = TextFieldDefaults.colors(
    focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
    unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
    focusedIndicatorColor = Color.Transparent,
    unfocusedIndicatorColor = Color.Transparent,
)
