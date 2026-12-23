package com.jum3a.livetranslate.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.jum3a.livetranslate.Graph
import com.jum3a.livetranslate.R
import com.jum3a.livetranslate.session.EngineState
import com.jum3a.livetranslate.session.Entry
import com.jum3a.livetranslate.session.EntryStatus
import com.jum3a.livetranslate.session.Meter
import com.jum3a.livetranslate.session.TranslateService
import com.jum3a.livetranslate.usage.UsageMeter
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.jum3a.livetranslate.settings.AppMode
import com.jum3a.livetranslate.settings.AppSettings
import com.jum3a.livetranslate.session.SIDE_MINE
import com.jum3a.livetranslate.update.Release
import com.jum3a.livetranslate.update.UpdateState
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Everything the home screen can ask the app to do. */
class HomeActions(
    val onStartStop: () -> Unit = {},
    val onOpenSettings: () -> Unit = {},
    val onShare: () -> Unit = {},
    val onClear: () -> Unit = {},
    val onRetry: (Long) -> Unit = {},
    val onDismissError: () -> Unit = {},
    val onUpdate: (Release) -> Unit = {},
    val onInstall: () -> Unit = {},
    val onDismissUpdate: () -> Unit = {},
    val onOpenHistory: () -> Unit = {},
    val onAllowMic: () -> Unit = {},
    val onSendReport: () -> Unit = {},
    val onShareCrash: () -> Unit = {},
    val onDismissCrash: () -> Unit = {},
    /** Listen or Conversation. */
    val onMode: (AppMode) -> Unit = {},
    // Conversation
    val onMyTurn: (Int) -> Unit = {},
    val onInterrupt: () -> Unit = {},
    val onReplay: (Long) -> Unit = {},
    val onSaveConversation: () -> Unit = {},
    val onDiscardConversation: () -> Unit = {},
    val onKeepConversation: () -> Unit = {},
    val onSwapHalves: () -> Unit = {},
    val onToggleVoice: () -> Unit = {},
    val onConversationLanguage: (Int, String) -> Unit = { _, _ -> },
    // Meeting
    val onBookmark: (Long) -> Unit = {},
    val onRenameSpeaker: (String, String) -> Unit = { _, _ -> },
    val onCatchUp: () -> Unit = {},
    val onDismissCatchUp: () -> Unit = {},
    val onSummarize: () -> Unit = {},
    val onGlossary: (String) -> Unit = {},
    /** Read translations to me, say my words to the room: null leaves one as it is. */
    val onMeetingSound: (Boolean?, Boolean?) -> Unit = { _, _ -> },
)

@Composable
fun MainScreen(onOpenSettings: () -> Unit, onOpenHistory: () -> Unit = {}) {
    val context = LocalContext.current
    val activity = context as? android.app.Activity
    val engine = Graph.engine
    val state by engine.state.collectAsStateWithLifecycle()
    val meter by engine.meter.collectAsStateWithLifecycle()
    val settings by Graph.settings.state.collectAsStateWithLifecycle()
    val update by Graph.updates.state.collectAsStateWithLifecycle()
    val session by Graph.usage.session.collectAsStateWithLifecycle()
    val missingVoice by engine.missingVoice.collectAsStateWithLifecycle()

    // The microphone was refused: a banner offers to ask again (or open the app's settings),
    // and it goes away by itself once the permission is given.
    var micDenied by rememberSaveable { mutableStateOf(false) }
    // A crash report from last time that can't be uploaded (no GitHub token): offer to share it.
    var crash by remember { mutableStateOf<java.io.File?>(null) }
    LifecycleResumeEffect(Unit) {
        if (hasPermission(context, Manifest.permission.RECORD_AUDIO)) micDenied = false
        val s = Graph.settings.value
        crash = if (s.githubToken.isBlank() || !s.autoSendReports) Graph.reports.pendingCrashes().lastOrNull() else null
        onPauseOrDispose { }
    }

    val view = LocalView.current
    DisposableEffect(state.running, settings.keepScreenOn) {
        view.keepScreenOn = state.running && settings.keepScreenOn
        onDispose { view.keepScreenOn = false }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        if (hasPermission(context, Manifest.permission.RECORD_AUDIO)) {
            micDenied = false
            TranslateService.start(context)
        } else {
            micDenied = true
        }
    }

    val onAllowMic: () -> Unit = {
        val canAsk = activity?.shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO) == true
        if (canAsk) {
            permissionLauncher.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
        } else {
            // Android won't ask again: the switch is in the app's settings page.
            runCatching {
                context.startActivity(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null)),
                )
            }
        }
    }

    val onStartStop: () -> Unit = {
        when {
            state.running -> TranslateService.stop(context)
            settings.apiKey.isBlank() -> onOpenSettings()
            else -> {
                val needed = buildList {
                    add(Manifest.permission.RECORD_AUDIO)
                    if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
                }.filterNot { hasPermission(context, it) }
                if (needed.isEmpty()) TranslateService.start(context) else permissionLauncher.launch(needed.toTypedArray())
            }
        }
    }

    HomeContent(
        state = state,
        meter = meter,
        settings = settings,
        update = update,
        actions = HomeActions(
            onStartStop = onStartStop,
            onOpenSettings = onOpenSettings,
            onShare = { shareText(context, engine.exportText()) },
            onClear = engine::clear,
            onRetry = engine::retry,
            onDismissError = engine::dismissError,
            onUpdate = { Graph.updates.download(it) },
            onInstall = { Graph.updates.install(context) },
            onDismissUpdate = Graph.updates::dismiss,
            onOpenHistory = onOpenHistory,
            onAllowMic = onAllowMic,
            onSendReport = {
                val token = Graph.settings.value.githubToken
                val file = Graph.reports.save("report", engine.report(), send = token.isNotBlank())
                if (token.isBlank()) {
                    runCatching { context.startActivity(Graph.reports.shareIntent(file)) }
                } else {
                    Toast.makeText(context, "Sending report", Toast.LENGTH_SHORT).show()
                }
            },
            onShareCrash = {
                crash?.let { f -> runCatching { context.startActivity(Graph.reports.shareIntent(Graph.reports.archive(f))) } }
                crash = null
            },
            onDismissCrash = {
                crash?.let { Graph.reports.archive(it) }
                crash = null
            },
            onMode = engine::setMode,
            onMyTurn = engine::myTurn,
            onInterrupt = engine::interrupt,
            onReplay = engine::replay,
            onSaveConversation = engine::saveConversation,
            onDiscardConversation = engine::discardConversation,
            onKeepConversation = engine::keepConversationOpen,
            onSwapHalves = { Graph.settings.update { it.copy(swapHalves = !it.swapHalves) } },
            onToggleVoice = {
                Graph.settings.update { it.copy(speakAloud = !it.speakAloud) }
                if (!Graph.settings.value.speakAloud) engine.interrupt()
            },
            onConversationLanguage = { side, code ->
                Graph.settings.update { if (side == SIDE_MINE) it.copy(convMine = code) else it.copy(convTheirs = code) }
            },
            onBookmark = engine::bookmark,
            onRenameSpeaker = engine::renameSpeaker,
            onCatchUp = engine::catchUp,
            onDismissCatchUp = engine::dismissCatchUp,
            onSummarize = engine::summarizeMeeting,
            onGlossary = { g -> Graph.settings.update { it.copy(glossary = g.trim()) } },
            onMeetingSound = { readAloud, speakMine ->
                Graph.settings.update { it.copy(meetingReadAloud = readAloud ?: it.meetingReadAloud, meetingSpeakMine = speakMine ?: it.meetingSpeakMine) }
                if (readAloud == false || speakMine == false) engine.interrupt()
            },
        ),
        micDenied = micDenied,
        crashReport = crash != null,
        sessionCost = session.cost,
        missingVoice = missingVoice,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeContent(
    state: EngineState,
    meter: Meter,
    settings: AppSettings,
    update: UpdateState,
    actions: HomeActions,
    micDenied: Boolean = false,
    crashReport: Boolean = false,
    sessionCost: Double = 0.0,
    missingVoice: String? = null,
) {
    var confirmClear by remember { mutableStateOf(false) }
    var menu by remember { mutableStateOf(false) }
    val conversation = settings.conversation
    // While two people talk, the whole screen is theirs: no app bar, no tabs.
    val fullScreen = conversation && state.running

    Box(Modifier.fillMaxSize().appBackground()) {
        Scaffold(
            containerColor = Color.Transparent,
            contentColor = MaterialTheme.colorScheme.onBackground,
            topBar = {
                if (!fullScreen) TopAppBar(
                    title = { Wordmark() },
                    actions = {
                        IconButton(onClick = actions.onOpenSettings) {
                            Icon(painterResource(R.drawable.ic_settings), contentDescription = "Settings")
                        }
                        Box {
                            IconButton(onClick = { menu = true }) {
                                Icon(painterResource(R.drawable.ic_more), contentDescription = "More")
                            }
                            DropdownMenu(
                                expanded = menu,
                                onDismissRequest = { menu = false },
                                shape = RoundedCornerShape(16.dp),
                                containerColor = SheetColor,
                            ) {
                                DropdownMenuItem(
                                    text = { Text("History") },
                                    leadingIcon = { Icon(painterResource(R.drawable.ic_history), contentDescription = null) },
                                    onClick = { menu = false; actions.onOpenHistory() },
                                )
                                if (conversation && !state.running && state.entries.any { it.asr != null }) {
                                    DropdownMenuItem(
                                        text = { Text("Save conversation") },
                                        leadingIcon = { Icon(painterResource(R.drawable.ic_history), contentDescription = null) },
                                        onClick = { menu = false; actions.onSaveConversation() },
                                    )
                                }
                                if (settings.meeting && !state.running && state.entries.any { it.status == EntryStatus.DONE } && !state.summarizing) {
                                    DropdownMenuItem(
                                        text = { Text(if (state.summary == null) "Write meeting notes" else "Write the notes again") },
                                        leadingIcon = { Icon(painterResource(R.drawable.ic_history), contentDescription = null) },
                                        onClick = { menu = false; actions.onSummarize() },
                                    )
                                }
                                if (state.entries.isNotEmpty()) {
                                    DropdownMenuItem(
                                        text = { Text("Share") },
                                        leadingIcon = { Icon(painterResource(R.drawable.ic_share), contentDescription = null) },
                                        onClick = { menu = false; actions.onShare() },
                                    )
                                    DropdownMenuItem(
                                        text = { Text("Clear") },
                                        leadingIcon = { Icon(painterResource(R.drawable.ic_delete), contentDescription = null) },
                                        onClick = { menu = false; confirmClear = true },
                                    )
                                }
                                DropdownMenuItem(
                                    text = { Text("Send report") },
                                    leadingIcon = { Icon(painterResource(R.drawable.ic_report), contentDescription = null) },
                                    onClick = { menu = false; actions.onSendReport() },
                                )
                            }
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = Color.Transparent,
                        scrolledContainerColor = Color.Transparent,
                    ),
                )
            },
            bottomBar = { if (!conversation) Dock(state, meter, actions, sessionCost.takeIf { settings.showTiming && it > 0 }) },
        ) { padding ->
            Column(Modifier.padding(padding).fillMaxSize()) {
                if (!fullScreen) ModeTabs(settings.mode, enabled = !state.running, onPick = actions.onMode)
                if (!fullScreen) Banners(state, settings, update, actions, micDenied, crashReport)
                if (conversation) {
                    val notice = listOfNotNull(
                        missingVoice?.let { "No $it voice on this phone · add one in Android's text-to-speech settings" },
                        state.error.takeIf { fullScreen },
                        state.micHint, state.aiNotice, state.notice,
                        "Saving with a summary…".takeIf { state.saving },
                    ).firstOrNull()
                    ConversationContent(state, meter, settings, actions, notice, Modifier.weight(1f))
                } else if (settings.meeting) {
                    MeetingContent(state, settings, actions, Modifier.weight(1f))
                } else {
                    Transcript(state, settings, actions.onRetry, Modifier.weight(1f))
                }
            }
        }
    }

    if (state.askSave && !state.running) {
        AlertDialog(
            onDismissRequest = actions.onKeepConversation,
            containerColor = SheetColor,
            title = { Text("Save this conversation?") },
            text = { Text("It goes to History with a short summary in both languages.") },
            confirmButton = { TextButton(onClick = actions.onSaveConversation) { Text("Save", fontWeight = FontWeight.SemiBold) } },
            dismissButton = {
                Row {
                    TextButton(onClick = actions.onKeepConversation) { Text("Not now", color = MaterialTheme.colorScheme.onSurfaceVariant) }
                    TextButton(onClick = actions.onDiscardConversation) { Text("Discard") }
                }
            },
        )
    }

    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            containerColor = SheetColor,
            title = { Text("Clear transcript?") },
            confirmButton = {
                TextButton(onClick = { actions.onClear(); confirmClear = false }) { Text("Clear") }
            },
            dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("Cancel") } },
        )
    }
}

// ---------------------------------------------------------------------------- transcript

@Composable
private fun Transcript(state: EngineState, settings: AppSettings, onRetry: (Long) -> Unit, modifier: Modifier) {
    val entries = state.entries
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val atBottom by remember {
        derivedStateOf {
            val info = listState.layoutInfo
            val last = info.visibleItemsInfo.lastOrNull()?.index ?: 0
            last >= info.totalItemsCount - 2
        }
    }
    // Follow the newest line, unless the user has scrolled up to re-read something.
    val lastText = entries.lastOrNull()?.let { "${it.text}${it.text2}${it.source}" }
    LaunchedEffect(entries.size, lastText) {
        if (entries.isNotEmpty() && atBottom) listState.animateScrollToItem(entries.size - 1, Int.MAX_VALUE / 2)
    }

    Box(modifier.fillMaxWidth()) {
        if (entries.isEmpty()) EmptyState(state.running, Modifier.align(Alignment.Center))
        LazyColumn(
            state = listState,
            contentPadding = PaddingValues(start = 24.dp, end = 24.dp, top = 8.dp, bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(26.dp),
            modifier = Modifier.fillMaxSize(),
        ) {
            items(entries, key = { it.id }) { EntryItem(it, settings, onRetry) }
        }
        AnimatedVisibility(
            visible = !atBottom && entries.isNotEmpty(),
            enter = fadeIn() + scaleIn(),
            exit = fadeOut() + scaleOut(),
            modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 14.dp),
        ) {
            SmallFloatingActionButton(
                onClick = { scope.launch { listState.animateScrollToItem(entries.size - 1, Int.MAX_VALUE / 2) } },
                shape = CircleShape,
                containerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                contentColor = MaterialTheme.colorScheme.onSurface,
            ) { Icon(painterResource(R.drawable.ic_arrow_down), contentDescription = "Latest") }
        }
    }
}

@Composable
private fun EmptyState(running: Boolean, modifier: Modifier) {
    // Just the mark; it breathes gently while the app is listening.
    val breathe by rememberInfiniteTransition(label = "breathe").animateFloat(
        initialValue = 0.45f,
        targetValue = 0.95f,
        animationSpec = infiniteRepeatable(tween(1400), RepeatMode.Reverse),
        label = "breatheAlpha",
    )
    Image(
        painterResource(R.drawable.ic_logo),
        contentDescription = null,
        modifier = modifier
            .padding(bottom = 24.dp)
            .width(170.dp)
            .alpha(if (running) breathe else 0.9f),
    )
}

@Composable
private fun EntryItem(e: Entry, settings: AppSettings, onRetry: (Long) -> Unit) {
    val scale = settings.fontScale
    val colors = MaterialTheme.colorScheme
    val time = remember(e.time) { SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(e.time)) }
    val targets = settings.targets

    // A correction makes the "edited" mark glow for a moment (the changed sentence itself is
    // highlighted and retyped by TranslationText).
    val glow = remember { Animatable(0f) }
    var shownEdits by remember { mutableStateOf(e.edits) }
    LaunchedEffect(e.edits) {
        if (e.edits > shownEdits) {
            shownEdits = e.edits
            glow.snapTo(1f)
            glow.animateTo(0f, tween(1800))
        }
    }

    // A lone "you" or "thank you" over little real speech may have been made up by Whisper: faded.
    Column(Modifier.fillMaxWidth().alpha(if (e.doubtful) DOUBTFUL_ALPHA else 1f)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                listOfNotNull(time, e.lang).joinToString("  ·  "),
                style = MaterialTheme.typography.labelSmall,
                color = colors.onSurfaceVariant.copy(alpha = 0.65f),
            )
            if (e.edits > 0) {
                Text(
                    "  ·  edited",
                    style = MaterialTheme.typography.labelSmall,
                    color = lerpColor(colors.onSurfaceVariant.copy(alpha = 0.65f), Gold, glow.value),
                )
            }
        }
        if (settings.showTiming && e.status == EntryStatus.DONE) {
            timingLabel(e)?.let {
                Text(it, style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant.copy(alpha = 0.5f))
            }
        }
        Spacer(Modifier.height(6.dp))
        e.text?.let { TranslationText(it, targets.first().rtl, scale) }
        e.text2?.let {
            if (e.text != null) Spacer(Modifier.height(8.dp))
            TranslationText(it, targets.getOrNull(1)?.rtl ?: false, scale)
        }
        if (!e.hasTranslation && e.status != EntryStatus.FAILED) {
            val pulse by rememberInfiniteTransition(label = "wait").animateFloat(
                initialValue = 0.35f,
                targetValue = 0.8f,
                animationSpec = infiniteRepeatable(tween(900), RepeatMode.Reverse),
                label = "waitAlpha",
            )
            Text(
                when {
                    e.source == null -> "Recognising…"
                    e.status == EntryStatus.TRANSCRIBING -> "Listening…"
                    e.status == EntryStatus.WAITING -> "Listening for the rest…"
                    else -> "Translating…"
                },
                fontSize = (17 * scale).sp,
                color = colors.onSurfaceVariant,
                modifier = Modifier.alpha(pulse),
            )
        }
        if (settings.showMalay && e.source != null) {
            Spacer(Modifier.height(8.dp))
            Text(
                e.source,
                fontSize = (14 * scale).sp,
                lineHeight = (21 * scale).sp,
                color = colors.onSurfaceVariant.copy(alpha = 0.85f),
            )
        }
        if (e.status == EntryStatus.FAILED) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    e.error ?: "Failed",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.error,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = { onRetry(e.id) }) { Text("Retry") }
            }
        }
    }
}

private const val DOUBTFUL_ALPHA = 0.4f

/**
 * "1.9–3.8s · ASR 1.2s · Sonnet 2.4s · $0.0021": from the end of the speech to the first translated
 * words and to the finished translation, then each step.
 */
internal fun timingLabel(e: Entry): String? {
    val t = e.timing ?: return null
    fun num(ms: Long) = String.format(Locale.US, "%.1f", ms / 1000.0)
    fun sec(ms: Long) = num(ms) + "s"
    return buildList {
        t.totalMs?.let { total ->
            val first = t.firstMs?.takeIf { it < total - 100 }
            add(if (first != null) "${num(first)}–${sec(total)}" else sec(total))
        }
        t.asrMs?.let { add("ASR ${sec(it)}") }
        t.mtMs?.let { add("${UsageMeter.shortModel(t.mtModel).ifBlank { "AI" }} ${sec(it)}") }
        if (t.costUsd > 0) add(UsageMeter.money(t.costUsd))
    }.takeIf { it.isNotEmpty() }?.joinToString("  ·  ")
}

private fun lerpColor(a: Color, b: Color, t: Float) = androidx.compose.ui.graphics.lerp(a, b, t.coerceIn(0f, 1f))

@Composable
private fun TranslationText(text: String, rtl: Boolean, scale: Float) {
    // Only the part that changed moves: new words are typed out, a corrected sentence is highlighted
    // and retyped, and a line that changed almost entirely fades in again.
    val last = remember { object { var text = text } }
    val change = remember(text) { TextChange.of(last.text, text).also { last.text = text } }
    val typed = remember(text) { Animatable(0f) }
    val glow = remember(text) { Animatable(if (change?.correction == true) 1f else 0f) }
    val fade = remember(text) { Animatable(if (change?.whole == true) 0f else 1f) }
    LaunchedEffect(text) {
        val c = change ?: return@LaunchedEffect
        if (c.whole) {
            launch { fade.animateTo(1f, tween(500)) }
        } else {
            val chars = c.typeEnd - c.typeStart
            typed.animateTo(chars.toFloat(), tween((chars * 28).coerceAtMost(1600), easing = LinearEasing))
        }
        if (c.correction) glow.animateTo(0f, tween(1500))
    }
    val dim = MaterialTheme.colorScheme.onSurfaceVariant
    val styled = buildAnnotatedString {
        append(text)
        // Anything Claude says that isn't a translation is in [brackets]: shown quieter.
        for (m in NOTE.findAll(text)) addStyle(SpanStyle(color = dim, fontStyle = FontStyle.Italic), m.range.first, m.range.last + 1)
        val c = change ?: return@buildAnnotatedString
        if (c.whole) {
            addStyle(SpanStyle(background = Gold.copy(alpha = 0.22f * glow.value)), 0, text.length)
            return@buildAnnotatedString
        }
        val shownUntil = (c.typeStart + typed.value.toInt()).coerceAtMost(c.typeEnd)
        if (c.correction && shownUntil > c.highlightStart) {
            addStyle(SpanStyle(background = Gold.copy(alpha = 0.22f * glow.value)), c.highlightStart, shownUntil)
        }
        if (shownUntil < c.typeEnd) addStyle(SpanStyle(color = Color.Transparent), shownUntil, c.typeEnd)
    }
    Text(
        styled,
        fontSize = ((if (rtl) 22 else 20) * scale).sp,
        lineHeight = ((if (rtl) 35 else 30) * scale).sp,
        fontWeight = FontWeight.Normal,
        color = MaterialTheme.colorScheme.onBackground,
        style = LocalTextStyle.current.copy(textDirection = if (rtl) TextDirection.Rtl else TextDirection.Content),
        modifier = Modifier.fillMaxWidth().alpha(fade.value),
    )
}

private val NOTE = Regex("\\[[^\\]\n]*]")

// ---------------------------------------------------------------------------- dock

@Composable
private fun Dock(state: EngineState, meter: Meter, actions: HomeActions, cost: Double?) {
    val colors = MaterialTheme.colorScheme
    Surface(
        color = SheetColor,
        contentColor = colors.onSurface,
        shape = RoundedCornerShape(topStart = 32.dp, topEnd = 32.dp),
        border = BorderStroke(1.dp, colors.outlineVariant.copy(alpha = 0.7f)),
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(start = 20.dp, end = 20.dp, top = 18.dp, bottom = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            listOfNotNull(state.micHint, state.aiNotice, state.notice).distinct().forEach {
                Text(
                    it,
                    style = MaterialTheme.typography.labelMedium,
                    color = colors.tertiary,
                    textAlign = TextAlign.Center,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(bottom = 10.dp),
                )
            }
            AnimatedContent(
                targetState = state.running,
                transitionSpec = { fadeIn(tween(220)) togetherWith fadeOut(tween(160)) },
                label = "dockTop",
            ) { running ->
                if (running) LiveStatus(state, meter, cost) else LanguageSelector(enabled = true)
            }
            Spacer(Modifier.height(16.dp))
            MicButton(state.running, meter, actions.onStartStop)
        }
    }
}

@Composable
private fun LiveStatus(state: EngineState, meter: Meter, cost: Double?) {
    val colors = MaterialTheme.colorScheme
    val hearing = meter.capturingMs > 0
    val pending = state.entries.count {
        it.status == EntryStatus.QUEUED || it.status == EntryStatus.TRANSCRIBING ||
            it.status == EntryStatus.TRANSLATING || it.status == EntryStatus.WAITING
    }
    Column(
        Modifier.fillMaxWidth().height(56.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            LiveDot(hearing)
            Spacer(Modifier.width(10.dp))
            Text(
                if (hearing) "Hearing speech · ${meter.capturingMs / 1000}s" else "Listening",
                style = MaterialTheme.typography.titleSmall,
                color = colors.onSurface,
            )
            if (pending > 0) {
                Text("  ·  $pending in progress", style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            }
            cost?.let {
                Text("  ·  ${UsageMeter.money(it)}", style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            }
        }
        Spacer(Modifier.height(4.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            // How far the speaker's voice stands out from the room, once the app has learned it.
            meter.voiceDb?.let { voice ->
                val snr = voice - meter.noiseDb
                val (label, color) = when {
                    snr >= 18f -> "Clear sound" to colors.onSurfaceVariant
                    snr >= 10f -> "Fair sound" to colors.onSurfaceVariant
                    else -> "Weak sound" to colors.tertiary
                }
                Text(label, style = MaterialTheme.typography.labelSmall, color = color)
                if (state.micInfo.isNotBlank()) Text("  ·  ", style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
            }
            val info = buildList {
                if (state.micInfo.isNotBlank()) add(state.micInfo)
                state.lastBoostDb?.let { add(String.format(Locale.US, "%+.0f dB", it)) }
            }.joinToString("  ·  ")
            Text(
                info,
                style = MaterialTheme.typography.labelSmall,
                color = colors.onSurfaceVariant.copy(alpha = 0.75f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun LiveDot(active: Boolean) {
    val pulse by rememberInfiniteTransition(label = "dot").animateFloat(
        initialValue = 0.4f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(700), RepeatMode.Reverse),
        label = "dotAlpha",
    )
    Box(
        Modifier
            .size(8.dp)
            .clip(CircleShape)
            .alpha(if (active) pulse else 1f)
            .background(if (active) GoldBright else MaterialTheme.colorScheme.outline),
    )
}

/** Listen (one speaker, you follow along) or Conversation (two people, the phone between them). */
@Composable
private fun ModeTabs(mode: AppMode, enabled: Boolean, onPick: (AppMode) -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier
            .padding(horizontal = 16.dp, vertical = 4.dp)
            .fillMaxWidth()
            .height(44.dp)
            .clip(CircleShape)
            .background(colors.surfaceContainerHigh)
            .padding(4.dp),
    ) {
        AppMode.entries.forEach { m ->
            val selected = m == mode
            Box(
                Modifier
                    .weight(1f)
                    .fillMaxSize()
                    .clip(CircleShape)
                    .background(if (selected) colors.surfaceContainerHighest else Color.Transparent)
                    .clickable(enabled = enabled && !selected) { onPick(m) }
                    .semantics { role = Role.Tab },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    m.title,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                    color = if (selected) Gold else colors.onSurfaceVariant.copy(alpha = if (enabled) 1f else 0.5f),
                )
            }
        }
    }
}

/** The one big control: gold to start; while live, a dark disc with a gold halo that follows the voice. */
@Composable
internal fun MicButton(running: Boolean, meter: Meter, onClick: () -> Unit) {
    val haptics = LocalHapticFeedback.current
    val level = if (running) ((meter.db + 62f) / 50f).coerceIn(0f, 1f) else 0f
    val halo by animateFloatAsState(level, animationSpec = tween(90), label = "halo")
    val ripple by rememberInfiniteTransition(label = "ripple").animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(1800, easing = LinearEasing)),
        label = "rippleProgress",
    )
    val colors = MaterialTheme.colorScheme
    Box(Modifier.size(84.dp), contentAlignment = Alignment.Center) {
        if (running) {
            Canvas(Modifier.size(84.dp)) {
                val base = 36.dp.toPx()
                val glow = base + 4.dp.toPx() + halo * 8.dp.toPx()
                drawCircle(
                    Brush.radialGradient(
                        0.75f to Gold.copy(alpha = 0.10f + 0.22f * halo),
                        1f to Color.Transparent,
                        center = center,
                        radius = glow,
                    ),
                    radius = glow,
                )
                drawCircle(
                    Gold.copy(alpha = 0.45f * (1f - ripple)),
                    radius = base + ripple * 22.dp.toPx(),
                    style = Stroke(1.5.dp.toPx()),
                )
            }
        }
        Box(
            Modifier
                .size(72.dp)
                .clip(CircleShape)
                .background(if (running) SolidColor(colors.surfaceContainerHighest) else GoldDisc)
                .clickable {
                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                    onClick()
                }
                .semantics {
                    role = Role.Button
                    contentDescription = if (running) "Stop" else "Start"
                },
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                painterResource(if (running) R.drawable.ic_stop else R.drawable.ic_mic),
                contentDescription = null,
                tint = if (running) colors.onSurface else Color(0xFF241A02),
                modifier = Modifier.size(30.dp),
            )
        }
    }
}

// ---------------------------------------------------------------------------- banners

@Composable
private fun Banners(
    state: EngineState,
    settings: AppSettings,
    update: UpdateState,
    actions: HomeActions,
    micDenied: Boolean,
    crashReport: Boolean,
) {
    Column(Modifier.padding(horizontal = 16.dp)) {
        if (micDenied) {
            Banner("Microphone off", error = true) {
                TextButton(onClick = actions.onAllowMic) { Text("Allow", fontWeight = FontWeight.SemiBold) }
            }
        }
        if (crashReport) {
            Banner("Alo closed unexpectedly") {
                TextButton(onClick = actions.onDismissCrash) { Text("Dismiss", color = MaterialTheme.colorScheme.onSurfaceVariant) }
                TextButton(onClick = actions.onShareCrash) { Text("Send", fontWeight = FontWeight.SemiBold) }
            }
        }
        when (update) {
            is UpdateState.Available -> Banner("Version ${update.release.version} available") {
                TextButton(onClick = actions.onDismissUpdate) { Text("Later", color = MaterialTheme.colorScheme.onSurfaceVariant) }
                TextButton(onClick = { actions.onUpdate(update.release) }) { Text("Update", fontWeight = FontWeight.SemiBold) }
            }
            is UpdateState.Downloading -> Banner(
                "Downloading ${update.release.version}  ·  ${(update.progress * 100).toInt()}%",
                progress = update.progress,
            )
            is UpdateState.Ready -> Banner("Version ${update.release.version} ready") {
                TextButton(onClick = actions.onDismissUpdate) { Text("Later", color = MaterialTheme.colorScheme.onSurfaceVariant) }
                TextButton(onClick = actions.onInstall) { Text("Install", fontWeight = FontWeight.SemiBold) }
            }
            is UpdateState.Failed -> Banner(update.message, error = true) { CloseButton(actions.onDismissUpdate) }
            else -> Unit
        }
        state.error?.let { Banner(it, error = true) { CloseButton(actions.onDismissError) } }
        if (settings.apiKey.isBlank()) {
            Banner("Add a Groq key") {
                TextButton(onClick = actions.onOpenSettings) { Text("Add", fontWeight = FontWeight.SemiBold) }
            }
        }
    }
}

@Composable
private fun Banner(
    text: String,
    error: Boolean = false,
    progress: Float? = null,
    actions: @Composable RowScope.() -> Unit = {},
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = if (error) colors.errorContainer else colors.surfaceContainerHigh,
        contentColor = if (error) colors.onErrorContainer else colors.onSurface,
        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
    ) {
        Column {
            Row(
                Modifier.heightIn(min = 52.dp).padding(start = 18.dp, end = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text,
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f).padding(vertical = 10.dp),
                )
                actions()
            }
            progress?.let {
                LinearProgressIndicator(
                    progress = { it },
                    color = Gold,
                    trackColor = colors.surfaceVariant,
                    drawStopIndicator = {},
                    modifier = Modifier.fillMaxWidth().padding(start = 18.dp, end = 18.dp, bottom = 14.dp).clip(CircleShape),
                )
            }
        }
    }
}

@Composable
private fun CloseButton(onClick: () -> Unit) {
    IconButton(onClick = onClick) {
        Icon(painterResource(R.drawable.ic_close), contentDescription = "Dismiss", modifier = Modifier.size(20.dp))
    }
}

private fun hasPermission(context: Context, permission: String) =
    ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

private fun shareText(context: Context, text: String) {
    val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
    context.startActivity(Intent.createChooser(send, "Share transcript"))
}
