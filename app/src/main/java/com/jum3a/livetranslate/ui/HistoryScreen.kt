package com.jum3a.livetranslate.ui

import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.jum3a.livetranslate.Graph
import com.jum3a.livetranslate.R
import com.jum3a.livetranslate.session.SIDE_MINE
import com.jum3a.livetranslate.session.SessionInfo
import com.jum3a.livetranslate.session.SessionRecord
import com.jum3a.livetranslate.session.TranscriptStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Earlier talks: a list, and each one to read again, share or delete. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HistoryScreen(onBack: () -> Unit) {
    val store = Graph.transcripts
    val context = LocalContext.current
    var sessions by remember { mutableStateOf<List<SessionInfo>?>(null) }
    var reload by remember { mutableIntStateOf(0) }
    var open by remember { mutableStateOf<SessionInfo?>(null) }
    var confirmDelete by remember { mutableStateOf(false) }

    LaunchedEffect(reload) { sessions = withContext(Dispatchers.IO) { runCatching { store.list() }.getOrDefault(emptyList()) } }
    BackHandler(enabled = open != null) { open = null }

    val bar = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    val current = open
    Box(Modifier.fillMaxSize().appBackground()) {
        Scaffold(
            containerColor = Color.Transparent,
            contentColor = MaterialTheme.colorScheme.onBackground,
            modifier = Modifier.nestedScroll(bar.nestedScrollConnection),
            topBar = {
                LargeTopAppBar(
                    title = { Text(current?.let { title(it.started) } ?: "History", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    navigationIcon = {
                        IconButton(onClick = { if (open != null) open = null else onBack() }) {
                            Icon(painterResource(R.drawable.ic_back), contentDescription = "Back")
                        }
                    },
                    actions = {
                        if (current != null) {
                            IconButton(onClick = {
                                val text = shareable(store, current)
                                val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
                                runCatching { context.startActivity(Intent.createChooser(send, "Share transcript")) }
                            }) { Icon(painterResource(R.drawable.ic_share), contentDescription = "Share") }
                            IconButton(onClick = { confirmDelete = true }) {
                                Icon(painterResource(R.drawable.ic_delete), contentDescription = "Delete")
                            }
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = Color.Transparent,
                        scrolledContainerColor = MaterialTheme.colorScheme.surfaceContainer,
                    ),
                    scrollBehavior = bar,
                )
            },
        ) { padding ->
            if (current == null) {
                SessionList(sessions, PaddingValues(top = padding.calculateTopPadding())) { open = it }
            } else {
                SessionView(store, current, PaddingValues(top = padding.calculateTopPadding()))
            }
        }
    }

    if (confirmDelete && current != null) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            containerColor = SheetColor,
            title = { Text("Delete this transcript?") },
            confirmButton = {
                TextButton(onClick = {
                    store.delete(current.file)
                    confirmDelete = false
                    open = null
                    reload++
                }) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun SessionList(all: List<SessionInfo>?, padding: PaddingValues, onOpen: (SessionInfo) -> Unit) {
    val colors = MaterialTheme.colorScheme
    var query by rememberSaveable { mutableStateOf("") }
    val q = query.trim().lowercase()
    val sessions = if (q.isEmpty()) all else all?.filter { q in it.searchable || q in it.preview.lowercase() }
    if (all != null && all.isEmpty()) {
        Box(Modifier.fillMaxSize().padding(padding), contentAlignment = androidx.compose.ui.Alignment.Center) {
            Text("No transcripts yet", color = colors.onSurfaceVariant)
        }
        return
    }
    LazyColumn(
        Modifier.fillMaxSize().navigationBarsPadding(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = padding.calculateTopPadding() + 4.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item(key = "search") {
            TextField(
                value = query,
                onValueChange = { query = it.take(80) },
                placeholder = { Text("Search meetings, talks and conversations") },
                leadingIcon = { Icon(painterResource(R.drawable.ic_search), contentDescription = null) },
                trailingIcon = {
                    if (query.isNotEmpty()) IconButton(onClick = { query = "" }) { Icon(painterResource(R.drawable.ic_close), contentDescription = "Clear search") }
                },
                singleLine = true,
                shape = CircleShape,
                colors = TextFieldDefaults.colors(
                    focusedContainerColor = colors.surfaceContainerHigh,
                    unfocusedContainerColor = colors.surfaceContainerHigh,
                    focusedIndicatorColor = Color.Transparent,
                    unfocusedIndicatorColor = Color.Transparent,
                ),
                modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp),
            )
        }
        if (q.isNotEmpty() && sessions.isNullOrEmpty()) {
            item(key = "none") {
                Text("Nothing found for \"${query.trim()}\"", color = colors.onSurfaceVariant, modifier = Modifier.padding(start = 8.dp, top = 12.dp))
            }
        }
        items(sessions.orEmpty(), key = { it.file.path }) { info ->
            Surface(
                shape = RoundedCornerShape(22.dp),
                color = colors.surfaceContainer.copy(alpha = 0.92f),
                contentColor = colors.onSurface,
                modifier = Modifier.fillMaxWidth().clickable { onOpen(info) },
            ) {
                Column(Modifier.padding(horizontal = 20.dp, vertical = 14.dp)) {
                    Row {
                        Text(title(info.started), style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                        Text(
                            "${info.lines} ${if (info.lines == 1) "line" else "lines"}",
                            style = MaterialTheme.typography.labelMedium,
                            color = colors.onSurfaceVariant,
                        )
                    }
                    if (info.preview.isNotBlank()) {
                        Spacer(Modifier.height(4.dp))
                        Text(
                            info.preview,
                            style = MaterialTheme.typography.bodyMedium,
                            color = colors.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SessionView(store: TranscriptStore, info: SessionInfo, padding: PaddingValues) {
    val colors = MaterialTheme.colorScheme
    val settings = Graph.settings.value
    var record by remember(info) { mutableStateOf<SessionRecord?>(null) }
    var legacy by remember(info) { mutableStateOf<String?>(null) }
    LaunchedEffect(info) {
        withContext(Dispatchers.IO) {
            if (info.file.name.endsWith(".json")) record = store.load(info.file)
            else legacy = runCatching { info.file.readText() }.getOrDefault("")
        }
    }
    val time = remember { SimpleDateFormat("HH:mm", Locale.getDefault()) }
    LazyColumn(
        Modifier.fillMaxSize().navigationBarsPadding(),
        contentPadding = PaddingValues(start = 22.dp, end = 22.dp, top = padding.calculateTopPadding() + 4.dp, bottom = 32.dp),
        verticalArrangement = Arrangement.spacedBy(22.dp),
    ) {
        legacy?.let { text ->
            item { Text(text, style = MaterialTheme.typography.bodyLarge) }
        }
        record?.takeIf { it.conversation }?.let { r ->
            r.summary?.let { summary ->
                item {
                    Surface(shape = RoundedCornerShape(20.dp), color = colors.surfaceContainerHigh, modifier = Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(16.dp)) {
                            Text("Summary", style = MaterialTheme.typography.labelMedium, color = Gold)
                            Spacer(Modifier.height(6.dp))
                            Text(summary, style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
            }
            items(r.entries.filter { it.hasTranslation || it.source != null }, key = { it.id }) { e ->
                Column {
                    val who = if (e.speaker == SIDE_MINE) r.mine else r.theirs
                    Text(
                        listOfNotNull(time.format(Date(e.time)), who).joinToString("  ·  "),
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.onSurfaceVariant.copy(alpha = 0.65f),
                    )
                    Spacer(Modifier.height(4.dp))
                    e.source?.let { Text(it, fontSize = (15 * settings.fontScale).sp, color = colors.onSurfaceVariant) }
                    e.text?.let { Text(it, fontSize = (19 * settings.fontScale).sp, lineHeight = (28 * settings.fontScale).sp) }
                    e.note?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant) }
                }
            }
        }
        record?.takeIf { it.meeting }?.let { r ->
            r.summary?.let { notes ->
                item {
                    Surface(shape = RoundedCornerShape(20.dp), color = colors.surfaceContainerHigh, modifier = Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(16.dp)) {
                            Text("Meeting notes", style = MaterialTheme.typography.labelMedium, color = Gold)
                            Spacer(Modifier.height(6.dp))
                            Text(notesText(notes), style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
            }
            items(r.entries.filter { it.hasTranslation || it.source != null }, key = { it.id }) { e ->
                Column {
                    Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                        if (e.bookmark) Text("★  ", style = MaterialTheme.typography.labelMedium, color = Gold)
                        Text(r.speakerName(e.voiceTag), style = MaterialTheme.typography.labelMedium, color = speakerColor(e.voiceTag))
                        Text(
                            listOfNotNull(e.lang, time.format(Date(e.time))).joinToString("  ·  ", prefix = "  ·  "),
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.onSurfaceVariant.copy(alpha = 0.65f),
                        )
                    }
                    Spacer(Modifier.height(4.dp))
                    e.text?.let { Text(it, fontSize = (19 * settings.fontScale).sp, lineHeight = (28 * settings.fontScale).sp) }
                    e.text2?.let { Text("→ $it", fontSize = (15 * settings.fontScale).sp, color = Gold.copy(alpha = 0.9f)) }
                    e.source?.takeIf { it != e.text }?.let { Text(it, fontSize = (14 * settings.fontScale).sp, color = colors.onSurfaceVariant) }
                }
            }
        }
        record?.takeIf { !it.conversation && !it.meeting }?.let { r ->
            items(r.entries.filter { it.hasTranslation || it.source != null }, key = { it.id }) { e ->
                Column {
                    Text(
                        listOfNotNull(time.format(Date(e.time)), e.lang).joinToString("  ·  "),
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.onSurfaceVariant.copy(alpha = 0.65f),
                    )
                    if (settings.showTiming) {
                        timingLabel(e)?.let {
                            Text(it, style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant.copy(alpha = 0.5f))
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                    e.text?.let { Text(it, fontSize = (19 * settings.fontScale).sp, lineHeight = (28 * settings.fontScale).sp) }
                    e.text2?.let {
                        Spacer(Modifier.height(6.dp))
                        Text(it, fontSize = (19 * settings.fontScale).sp, lineHeight = (28 * settings.fontScale).sp)
                    }
                    if (settings.showMalay && e.source != null) {
                        Spacer(Modifier.height(6.dp))
                        Text(
                            e.source,
                            fontSize = (14 * settings.fontScale).sp,
                            lineHeight = (21 * settings.fontScale).sp,
                            color = colors.onSurfaceVariant.copy(alpha = 0.85f),
                        )
                    }
                }
            }
        }
    }
}

private fun shareable(store: TranscriptStore, info: SessionInfo): String =
    if (info.file.name.endsWith(".json")) {
        store.load(info.file)?.let { TranscriptStore.text(it) }.orEmpty()
    } else {
        runCatching { info.file.readText() }.getOrDefault("")
    }

private fun title(at: Long): String = SimpleDateFormat("EEE d MMM · HH:mm", Locale.getDefault()).format(Date(at))
