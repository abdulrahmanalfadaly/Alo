package com.jum3a.livetranslate.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings as AndroidSettings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeTopAppBar
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.jum3a.livetranslate.BuildConfig
import com.jum3a.livetranslate.Graph
import com.jum3a.livetranslate.R
import com.jum3a.livetranslate.audio.AudioCapture
import com.jum3a.livetranslate.audio.MicTest
import com.jum3a.livetranslate.settings.AppSettings
import com.jum3a.livetranslate.diag.Reports
import com.jum3a.livetranslate.settings.ClaudeModel
import com.jum3a.livetranslate.usage.GroqLimit
import com.jum3a.livetranslate.usage.UsageMeter
import com.jum3a.livetranslate.usage.UsageTotals
import com.jum3a.livetranslate.settings.Defaults
import com.jum3a.livetranslate.settings.Languages
import com.jum3a.livetranslate.settings.MicSource
import com.jum3a.livetranslate.settings.Pace
import com.jum3a.livetranslate.settings.SettingsStore
import com.jum3a.livetranslate.settings.TalkType
import com.jum3a.livetranslate.update.UpdateState
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

private sealed interface MicTestUi {
    data object Idle : MicTestUi
    data class Running(val index: Int, val total: Int, val source: MicSource) : MicTestUi
    data class Done(val results: List<MicTest.Result>, val best: MicSource?) : MicTestUi
}

private val MicSource.chip: String get() = if (this == MicSource.AUTO) "Auto" else short.removeSuffix(" mic")

/** The pages of Settings: the first page lists them, each opens on its own. */
private enum class Page(val title: String, val icon: Int) {
    TRANSLATION("Translation", R.drawable.ic_translate),
    MODES("Conversation and meetings", R.drawable.ic_people),
    MICROPHONE("Microphone", R.drawable.ic_mic),
    DISPLAY("Display", R.drawable.ic_text),
    SERVICES("Services and usage", R.drawable.ic_key),
    UPDATES("Updates and reports", R.drawable.ic_update),
    ADVANCED("Advanced", R.drawable.ic_tune),
}

/** On a page with one group, the page's title already says what the group is. */
private val LocalGroupTitles = compositionLocalOf { true }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(onBack: () -> Unit) {
    val store = Graph.settings
    val s by store.state.collectAsStateWithLifecycle()
    val engineState by Graph.engine.state.collectAsStateWithLifecycle()
    var page by rememberSaveable { mutableStateOf<Page?>(null) }
    BackHandler(enabled = page != null) { page = null }

    AnimatedContent(
        targetState = page,
        transitionSpec = {
            val forward = targetState != null
            (slideInHorizontally(tween(260)) { w -> if (forward) w / 4 else -w / 4 } + fadeIn(tween(220))) togetherWith
                (slideOutHorizontally(tween(220)) { w -> if (forward) -w / 4 else w / 4 } + fadeOut(tween(160)))
        },
        label = "settingsPage",
    ) { current ->
        SettingsPage(
            title = current?.title ?: "Settings",
            onBack = { if (current != null) page = null else onBack() },
        ) {
            when (current) {
                null -> {
                    Hub(s, onOpen = { page = it })
                    Footer()
                }
                Page.TRANSLATION -> Single { TranslationGroup(s, store) }
                Page.MODES -> {
                    ConversationGroup(s, store)
                    MeetingGroup(s, store)
                }
                Page.MICROPHONE -> Single { MicrophoneGroup(s, store, engineState.running) }
                Page.DISPLAY -> Single { DisplayGroup(s, store) }
                Page.SERVICES -> {
                    ServicesGroup(s, store)
                    UsageGroup()
                }
                Page.UPDATES -> {
                    UpdatesGroup(s, store)
                    ReportsGroup(s, store)
                }
                Page.ADVANCED -> Single { AdvancedGroup(s, store) }
            }
        }
    }
}

@Composable
private fun Single(content: @Composable () -> Unit) = CompositionLocalProvider(LocalGroupTitles provides false, content = content)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SettingsPage(title: String, onBack: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    val bar = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    Box(Modifier.fillMaxSize().appBackground()) {
        Scaffold(
            containerColor = Color.Transparent,
            contentColor = MaterialTheme.colorScheme.onBackground,
            modifier = Modifier.nestedScroll(bar.nestedScrollConnection),
            topBar = {
                LargeTopAppBar(
                    title = { Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    navigationIcon = {
                        IconButton(onClick = onBack) { Icon(painterResource(R.drawable.ic_back), contentDescription = "Back") }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = Color.Transparent,
                        scrolledContainerColor = MaterialTheme.colorScheme.surfaceContainer,
                    ),
                    scrollBehavior = bar,
                )
            },
        ) { padding ->
            Column(
                Modifier
                    .padding(padding)
                    .fillMaxSize()
                    .imePadding()
                    .verticalScroll(rememberScrollState())
                    .navigationBarsPadding()
                    .padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(28.dp),
                content = content,
            )
        }
    }
}

/** The first page: a short list of pages, each with what is set there now. */
@Composable
private fun Hub(s: AppSettings, onOpen: (Page) -> Unit) {
    val update by Graph.updates.state.collectAsStateWithLifecycle()
    if (s.apiKey.isBlank()) {
        Surface(
            shape = RoundedCornerShape(24.dp),
            color = Gold.copy(alpha = 0.14f),
            border = BorderStroke(1.dp, Gold.copy(alpha = 0.4f)),
            modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(24.dp)).clickable { onOpen(Page.SERVICES) },
        ) {
            Column(Modifier.padding(20.dp)) {
                Text("Add a Groq key to start", style = MaterialTheme.typography.titleMedium, color = GoldBright)
                Spacer(Modifier.height(4.dp))
                Text(
                    "It's free and takes a minute. Claude and Soniox keys make it better and faster.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
    fun summary(p: Page): String = when (p) {
        Page.TRANSLATION -> listOfNotNull(s.pace.title, s.talkType.title, Languages.find(s.to2)?.let { "also ${it.name}" }).joinToString(" · ")
        Page.MODES -> "Voice ${if (s.speakAloud) "on" else "off"} · meetings ${if (s.meetingReadAloud || s.meetingSpeakMine) "with sound" else "silent"}"
        Page.MICROPHONE -> if (s.micSource == MicSource.AUTO) "Automatic" + (s.testedSource?.let { " · tested ${it.chip}" } ?: "") else s.micSource.short
        Page.DISPLAY -> "Text ${(s.fontScale * 100).roundToInt()}%" + if (s.showMalay) " · original shown" else ""
        Page.SERVICES -> if (s.apiKey.isBlank()) {
            "No Groq key yet"
        } else {
            listOfNotNull("Groq", "Claude".takeIf { s.claudeKey.isNotBlank() }, "Soniox".takeIf { s.sonioxKey.isNotBlank() }).joinToString(" · ")
        }
        Page.UPDATES -> when (val u = update) {
            is UpdateState.Available -> "${u.release.version} available"
            is UpdateState.Ready -> "${u.release.version} ready to install"
            else -> "Version ${BuildConfig.VERSION_NAME}"
        }
        Page.ADVANCED -> "Sensitivity, models, reset"
    }
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        listOf(
            listOf(Page.TRANSLATION, Page.MODES, Page.MICROPHONE, Page.DISPLAY),
            listOf(Page.SERVICES, Page.UPDATES, Page.ADVANCED),
        ).forEach { pages ->
            Surface(
                shape = RoundedCornerShape(24.dp),
                color = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.92f),
                contentColor = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column {
                    pages.forEachIndexed { i, p ->
                        if (i > 0) HorizontalDivider(Modifier.padding(start = 72.dp), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                        PageRow(p, summary(p), attention = p == Page.UPDATES && (update is UpdateState.Available || update is UpdateState.Ready)) { onOpen(p) }
                    }
                }
            }
        }
    }
}

@Composable
private fun PageRow(p: Page, summary: String, attention: Boolean, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).heightIn(min = 72.dp).padding(start = 16.dp, end = 14.dp, top = 10.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.size(40.dp).clip(CircleShape).background(if (attention) Gold.copy(alpha = 0.25f) else colors.surfaceContainerHighest),
            contentAlignment = Alignment.Center,
        ) {
            Icon(painterResource(p.icon), contentDescription = null, tint = if (attention) GoldBright else colors.onSurfaceVariant, modifier = Modifier.size(22.dp))
        }
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            Text(p.title, style = MaterialTheme.typography.bodyLarge)
            Text(
                summary,
                style = MaterialTheme.typography.bodySmall,
                color = if (attention) GoldBright else colors.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Icon(
            painterResource(R.drawable.ic_chevron_right),
            contentDescription = null,
            tint = colors.onSurfaceVariant.copy(alpha = 0.6f),
            modifier = Modifier.padding(start = 4.dp).size(20.dp),
        )
    }
}

// ---------------------------------------------------------------------------- groups

@Composable
private fun TranslationGroup(s: AppSettings, store: SettingsStore) {
    var pickSecond by remember { mutableStateOf(false) }
    Group("Translation") {
        ControlRow("Speed") {
            Segmented(Pace.entries.map { it to it.title }, s.pace) { v -> store.update { it.copy(pace = v) } }
        }
        RowDivider()
        ControlRow("Listening to") {
            Segmented(TalkType.entries.map { it to it.title }, s.talkType) { t -> store.update { it.copy(talkType = t) } }
        }
        RowDivider()
        NavRow("Second language", Languages.find(s.to2)?.name ?: "None") { pickSecond = true }
        RowDivider()
        Box(Modifier.padding(horizontal = 16.dp, vertical = 14.dp)) {
            TextField(
                value = s.notes,
                onValueChange = { v -> store.update { it.copy(notes = v.take(300)) } },
                placeholder = { Text("Names and terms") },
                shape = RoundedCornerShape(16.dp),
                colors = softFieldColors(),
                maxLines = 3,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
    if (pickSecond) {
        LanguageSheet(
            "Second language",
            s.to2.ifBlank { "none" },
            listOf("none" to "None"),
            onPick = { c ->
                store.update { it.copy(to2 = if (c == "none" || c == it.toLanguage.code) "" else c) }
                pickSecond = false
            },
            onDismiss = { pickSecond = false },
        )
    }
}

@Composable
private fun ServicesGroup(s: AppSettings, store: SettingsStore) {
    var editing by remember { mutableStateOf<String?>(null) }
    var pickModel by remember { mutableStateOf(false) }
    Group("Services") {
        NavRow("Groq", keyLabel(s.apiKey)) { editing = "groq" }
        RowDivider()
        NavRow("Claude", keyLabel(s.claudeKey)) { editing = "claude" }
        if (s.claudeKey.isNotBlank()) {
            RowDivider()
            NavRow(
                "Claude model",
                if (s.claudeModel == ClaudeModel.AUTO) "Auto · ${s.claudeModel.resolve(s.pace).title}" else s.claudeModel.title,
            ) { pickModel = true }
        }
        RowDivider()
        NavRow("Soniox", keyLabel(s.sonioxKey)) { editing = "soniox" }
        if (s.sonioxKey.isNotBlank()) {
            RowDivider()
            // Soniox hears the words while they are said; Whisper takes over if it can't be reached.
            SwitchRow("Live listening", s.liveListening) { on -> store.update { it.copy(liveListening = on) } }
        }
    }
    when (editing) {
        "groq" -> KeyDialog(
            title = "Groq key",
            value = s.apiKey,
            hint = "gsk_…",
            getUrl = "https://console.groq.com/keys",
            onChange = { v -> store.update { it.copy(apiKey = v) } },
            test = {
                val cur = store.value
                val available = Graph.groq.listModels(cur.apiKey).toSet()
                val speechMissing = Defaults.ASR_MODELS.filter { it !in available }
                val missing = cur.modelList().filter { it !in available }
                when {
                    speechMissing.size == Defaults.ASR_MODELS.size -> false to "No speech recognition on this key"
                    missing.isEmpty() && speechMissing.isEmpty() -> true to "Works"
                    else -> true to "Works · skipping ${(speechMissing + missing).joinToString { it.substringAfter('/') }}"
                }
            },
            onDismiss = { editing = null },
        )
        "claude" -> KeyDialog(
            title = "Claude key",
            value = s.claudeKey,
            hint = "sk-ant-…",
            getUrl = "https://console.anthropic.com/settings/keys",
            onChange = { v -> store.update { it.copy(claudeKey = v) } },
            test = {
                Graph.claude.checkKey(store.value.claudeKey)
                true to "Works"
            },
            onDismiss = { editing = null },
        )
        "soniox" -> KeyDialog(
            title = "Soniox key",
            value = s.sonioxKey,
            hint = "Soniox API key",
            getUrl = "https://console.soniox.com",
            onChange = { v -> store.update { it.copy(sonioxKey = v, liveListening = v.isNotBlank() && (it.liveListening || it.sonioxKey.isBlank())) } },
            test = {
                Graph.soniox.checkKey(store.value.sonioxKey)
                true to "Works"
            },
            onDismiss = { editing = null },
        )
    }
    if (pickModel) {
        ChoiceDialog("Claude model", ClaudeModel.entries.map { it to it.title }, s.claudeModel, onPick = { m ->
            store.update { it.copy(claudeModel = m) }
            pickModel = false
        }, onDismiss = { pickModel = false })
    }
}

private fun keyLabel(key: String) = if (key.isBlank()) "Not set" else "••••" + key.takeLast(4)

@Composable
private fun MicrophoneGroup(s: AppSettings, store: SettingsStore, running: Boolean) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var test by remember { mutableStateOf<MicTestUi>(MicTestUi.Idle) }
    var picking by remember { mutableStateOf<String?>(null) }

    var devices by remember { mutableStateOf(AudioCapture.inputDevices(context)) }
    DisposableEffect(Unit) {
        val stop = AudioCapture.watchDevices(context) { devices = AudioCapture.inputDevices(context) }
        onDispose { stop() }
    }
    val rawSupported = remember { AudioCapture.unprocessedSupported(context) }

    fun runTest() {
        scope.launch {
            val cur = store.value
            val results = MicTest.run(context, cur.inputDeviceId, cur.phoneProcessing) { i, total, src ->
                test = MicTestUi.Running(i, total, src)
            }
            val best = MicTest.best(results)
            if (best != null) store.update { it.copy(testedSource = best.source, micSource = MicSource.AUTO) }
            test = MicTestUi.Done(results, best?.source)
        }
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) runTest()
    }

    val deviceOptions = listOf(0 to "Auto") + devices
    val selectedDevice = s.inputDeviceId.takeIf { id -> devices.any { it.first == id } } ?: 0
    val modes = MicSource.entries.filter { it != MicSource.CALL && (it != MicSource.UNPROCESSED || rawSupported) }

    Group("Microphone") {
        val t = test
        Row(
            Modifier.fillMaxWidth().heightIn(min = 64.dp).padding(start = 20.dp, end = 12.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text("Best microphone", style = MaterialTheme.typography.bodyLarge)
                val status = when {
                    t is MicTestUi.Running -> "Testing ${t.source.chip} · ${t.index + 1}/${t.total}"
                    t is MicTestUi.Done && t.best == null -> "No clear speech"
                    s.testedSource != null -> s.testedSource.chip
                    else -> null
                }
                status?.let {
                    Text(
                        it,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (t is MicTestUi.Done && t.best == null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (t is MicTestUi.Running) {
                CircularProgressIndicator(
                    progress = { (t.index + 0.5f) / t.total },
                    color = Gold,
                    trackColor = MaterialTheme.colorScheme.surfaceVariant,
                    strokeWidth = 3.dp,
                    modifier = Modifier.padding(end = 8.dp).size(28.dp),
                )
            } else {
                if (s.testedSource != null) {
                    TextButton(onClick = { store.update { it.copy(testedSource = null) }; test = MicTestUi.Idle }) {
                        Text("Reset", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                FilledTonalButton(
                    enabled = !running,
                    onClick = {
                        val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                            PackageManager.PERMISSION_GRANTED
                        if (granted) runTest() else permission.launch(Manifest.permission.RECORD_AUDIO)
                    },
                ) { Text("Test") }
            }
        }
        if (t is MicTestUi.Done && t.results.isNotEmpty()) MicTestBars(t)
        RowDivider()
        NavRow("Input", deviceOptions.firstOrNull { it.first == selectedDevice }?.second ?: "Auto") { picking = "input" }
        RowDivider()
        NavRow("Mode", s.micSource.chip) { picking = "mode" }
    }
    when (picking) {
        "input" -> ChoiceDialog("Input", deviceOptions, selectedDevice, onPick = { id ->
            store.update { it.copy(inputDeviceId = id) }
            picking = null
        }, onDismiss = { picking = null })
        "mode" -> ChoiceDialog("Mode", modes.map { it to it.chip }, s.micSource, onPick = { m ->
            store.update { it.copy(micSource = m) }
            picking = null
        }, onDismiss = { picking = null })
    }
}

@Composable
private fun MicTestBars(t: MicTestUi.Done) {
    val colors = MaterialTheme.colorScheme
    Column(
        Modifier.padding(start = 20.dp, end = 20.dp, bottom = 14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        t.results.forEach { r ->
            val best = r.source == t.best
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    r.source.chip,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (best) colors.onSurface else colors.onSurfaceVariant,
                    fontWeight = if (best) FontWeight.SemiBold else FontWeight.Normal,
                    modifier = Modifier.width(76.dp),
                )
                LinearProgressIndicator(
                    progress = { if (r.works) (r.clarityDb / 35f).coerceIn(0.02f, 1f) else 0f },
                    color = if (best) Gold else colors.outline,
                    trackColor = colors.surfaceVariant,
                    drawStopIndicator = {},
                    modifier = Modifier.weight(1f).height(6.dp).clip(CircleShape),
                )
                Text(
                    when {
                        !r.works -> "—"
                        r.clipped -> "${r.clarityDb.roundToInt()} dB ⚠"
                        else -> "${r.clarityDb.roundToInt()} dB"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                    textAlign = TextAlign.End,
                    modifier = Modifier.width(56.dp),
                )
            }
        }
    }
}

@SuppressLint("BatteryLife") // Sideloaded app: asking to run unrestricted is the only way some phones keep it alive.
@Composable
private fun DisplayGroup(s: AppSettings, store: SettingsStore) {
    val context = LocalContext.current
    val pm = remember { context.getSystemService(PowerManager::class.java) }
    var unrestricted by remember { mutableStateOf(pm.isIgnoringBatteryOptimizations(context.packageName)) }
    LifecycleResumeEffect(Unit) {
        unrestricted = pm.isIgnoringBatteryOptimizations(context.packageName)
        onPauseOrDispose { }
    }

    Group("Display") {
        ControlRow("Text size") {
            Text(
                "Nice to meet you. Shall we begin?",
                fontSize = (20 * s.fontScale).sp,
                lineHeight = (30 * s.fontScale).sp,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Spacer(Modifier.height(4.dp))
            Slider(
                value = s.fontScale.coerceIn(0.8f, 1.8f),
                onValueChange = { v -> store.update { it.copy(fontScale = v) } },
                valueRange = 0.8f..1.8f,
            )
        }
        RowDivider()
        SwitchRow("Show original", s.showMalay) { v -> store.update { it.copy(showMalay = v) } }
        RowDivider()
        SwitchRow("Timing", s.showTiming) { v -> store.update { it.copy(showTiming = v) } }
        RowDivider()
        SwitchRow("Keep screen on", s.keepScreenOn) { v -> store.update { it.copy(keepScreenOn = v) } }
        if (!unrestricted) {
            RowDivider()
            ActionRow("Run with screen off", "Allow") {
                val pkg = Uri.parse("package:${context.packageName}")
                try {
                    context.startActivity(Intent(AndroidSettings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, pkg))
                } catch (_: ActivityNotFoundException) {
                    runCatching { context.startActivity(Intent(AndroidSettings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
                }
            }
        }
    }
}

@Composable
private fun UsageGroup() {
    val usage = Graph.usage
    val version by usage.version.collectAsStateWithLifecycle()
    val session by usage.session.collectAsStateWithLifecycle()
    val limits by usage.groqLimits.collectAsStateWithLifecycle()
    val periods = remember(version) { listOf("Today" to usage.today(), "This month" to usage.month(), "All time" to usage.allTime()) }
    var open by remember { mutableStateOf<String?>(null) }
    val uriHandler = LocalUriHandler.current
    val rows = listOf("This session" to session) + periods
    Group("Usage on this phone") {
        rows.forEachIndexed { i, (label, t) ->
            if (i > 0) RowDivider()
            NavRow(label, if (t.isEmpty) "None" else "${UsageMeter.money(t.cost)} · ${UsageMeter.minutes(t.audioMs)}") { open = label }
        }
        RowDivider()
        ActionRow("Claude balance", "Open") { runCatching { uriHandler.openUri(UsageMeter.BILLING_URL) } }
        Text(
            "An estimate from what Claude reports for each request, counted on this phone since Version 3.3 " +
                "(18 Dec). It leaves out Claude use before that, on other phones, and in other apps with the same key. " +
                "Your real balance and spending are on the Claude Console.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 20.dp, end = 20.dp, bottom = 14.dp),
        )
    }
    rows.firstOrNull { it.first == open }?.let { (label, t) -> UsageDialog(label, t, limits) { open = null } }
}

@Composable
private fun UsageDialog(title: String, totals: UsageTotals, limits: Map<String, GroqLimit>, onDismiss: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = SheetColor,
        title = { Text(title) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (totals.isEmpty) Text("None", color = colors.onSurfaceVariant)
                if (totals.cutOff > 0) {
                    Text(
                        "${totals.cutOff} Claude requests were cut off (too slow or the connection dropped). " +
                            "Claude may still charge for them, so the real cost can be a little higher.",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                    )
                }
                totals.models.entries.sortedByDescending { it.value.cost + it.value.audioMs / 1e9 }.forEach { (model, u) ->
                    Column {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(UsageMeter.shortModel(model), style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                            Text(UsageMeter.money(u.cost), style = MaterialTheme.typography.titleSmall, color = if (u.cost > 0) Gold else colors.onSurfaceVariant)
                        }
                        Text(
                            buildList {
                                add("${u.calls} calls")
                                if (u.cutOff > 0) add("${u.cutOff} cut off")
                                if (u.audioMs > 0) add(UsageMeter.minutes(u.audioMs))
                                if (u.input + u.cacheRead + u.cacheWrite > 0) add("in ${UsageMeter.tokens(u.input + u.cacheRead + u.cacheWrite)}")
                                if (u.cacheRead > 0) add("${u.cacheRead * 100 / (u.input + u.cacheRead + u.cacheWrite)}% cached")
                                if (u.output > 0) add("out ${UsageMeter.tokens(u.output)}")
                            }.joinToString(" · "),
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurfaceVariant,
                        )
                    }
                }
                if (limits.isNotEmpty()) {
                    HorizontalDivider(color = colors.outlineVariant.copy(alpha = 0.4f))
                    Text("Groq limits left", style = MaterialTheme.typography.titleSmall)
                    limits.entries.sortedBy { it.key }.forEach { (model, l) ->
                        Text(
                            "${UsageMeter.shortModel(model)} · " + listOfNotNull(
                                l.requestsLeft?.let { "$it/${l.requestsLimit ?: "?"} today" },
                                l.tokensLeft?.let { "${UsageMeter.tokens(it)}/${l.tokensLimit?.let(UsageMeter::tokens) ?: "?"} a minute" },
                            ).joinToString(" · "),
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurfaceVariant,
                        )
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } },
    )
}

@Composable
private fun ReportsGroup(s: AppSettings, store: SettingsStore) {
    val context = LocalContext.current
    val reports = Graph.reports
    val status by reports.status.collectAsStateWithLifecycle()
    var editing by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf(false) }
    var deleted by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    Group("Reports") {
        NavRow("GitHub", keyLabel(s.githubToken)) { editing = true }
        if (s.githubToken.isNotBlank()) {
            RowDivider()
            SwitchRow("Send automatically", s.autoSendReports) { v -> store.update { it.copy(autoSendReports = v) } }
        }
        RowDivider()
        ActionRow(
            "Send report",
            when (status) {
                is Reports.Status.Sending -> "Sending"
                is Reports.Status.Failed -> "Retry"
                else -> "Send"
            },
        ) {
            val file = reports.save("report", Graph.engine.report(), send = s.githubToken.isNotBlank())
            if (s.githubToken.isBlank()) runCatching { context.startActivity(reports.shareIntent(file)) }
        }
        (status as? Reports.Status.Failed)?.let {
            Text(
                it.message,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(start = 18.dp, end = 18.dp, bottom = 12.dp),
            )
        }
        RowDivider()
        ActionRow("Delete all reports", if (deleting) "Deleting" else "Delete") {
            if (!deleting) confirmDelete = true
        }
        deleted?.let {
            Text(
                it,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 18.dp, end = 18.dp, bottom = 12.dp),
            )
        }
    }
    if (confirmDelete) {
        val online = s.githubToken.isNotBlank()
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            containerColor = SheetColor,
            title = { Text("Delete all reports?") },
            text = {
                Text(
                    if (online) {
                        "This deletes the reports and the event log on this phone, and the uploaded reports in " +
                            "${reports.repo} (diagnostics/reports). It can't be undone. GitHub still keeps old " +
                            "copies in the repository's history."
                    } else {
                        "This deletes the reports and the event log on this phone. It can't be undone. " +
                            "Reports already on GitHub stay there until you add a token and delete again."
                    },
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmDelete = false
                    deleting = true
                    deleted = null
                    scope.launch {
                        deleted = runCatching { reports.deleteAll() }.getOrElse { it.message ?: "Delete failed" }
                        deleting = false
                    }
                }) { Text("Delete", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Cancel") } },
        )
    }
    if (editing) {
        KeyDialog(
            title = "GitHub token",
            value = s.githubToken,
            hint = "github_pat_…",
            getUrl = Reports.tokenUrl(reports.repo),
            onChange = { v -> store.update { it.copy(githubToken = v) } },
            test = { reports.test(store.value.githubToken) },
            onDismiss = {
                editing = false
                if (store.value.githubToken.isNotBlank() && store.value.autoSendReports) reports.sendPending()
            },
        )
    }
}

@Composable
private fun UpdatesGroup(s: AppSettings, store: SettingsStore) {
    val context = LocalContext.current
    val update by Graph.updates.state.collectAsStateWithLifecycle()
    Group("Updates") {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 64.dp).padding(start = 20.dp, end = 12.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text("Version ${BuildConfig.VERSION_NAME}", style = MaterialTheme.typography.bodyLarge)
                val label = when (val u = update) {
                    is UpdateState.Checking -> "Checking…"
                    is UpdateState.UpToDate -> "Up to date"
                    is UpdateState.Available -> "${u.release.version} available"
                    is UpdateState.Downloading -> "Downloading ${(u.progress * 100).roundToInt()}%"
                    is UpdateState.Ready -> "${u.release.version} ready"
                    is UpdateState.Failed -> u.message
                    UpdateState.Idle -> null
                }
                label?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2)
                }
            }
            // One button that does the next step: check → update (download) → install.
            when (val u = update) {
                is UpdateState.Available -> FilledTonalButton(onClick = { Graph.updates.download(u.release) }) { Text("Update") }
                is UpdateState.Ready -> FilledTonalButton(onClick = { Graph.updates.install(context) }) { Text("Install") }
                is UpdateState.Downloading, is UpdateState.Checking -> CircularProgressIndicator(
                    strokeWidth = 3.dp,
                    color = Gold,
                    modifier = Modifier.padding(end = 8.dp).size(24.dp),
                )
                else -> TextButton(onClick = { Graph.updates.check(userInitiated = true) }) { Text("Check") }
            }
        }
        RowDivider()
        SwitchRow("Check automatically", s.autoUpdateCheck) { v -> store.update { it.copy(autoUpdateCheck = v) } }
    }
}

@Composable
private fun AdvancedGroup(s: AppSettings, store: SettingsStore) {
    var confirmReset by remember { mutableStateOf(false) }

    Group("Advanced") {
        Column {
            Column {
                SwitchRow("Auto sensitivity", s.autoSensitivity) { v -> store.update { it.copy(autoSensitivity = v) } }
                if (!s.autoSensitivity) {
                    Row(Modifier.padding(start = 20.dp, end = 20.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Slider(
                            value = s.sensitivity,
                            onValueChange = { v -> store.update { it.copy(sensitivity = v) } },
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            "${(s.sensitivity * 100).roundToInt()}%",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.End,
                            modifier = Modifier.width(52.dp),
                        )
                    }
                }
                RowDivider()
                SwitchRow("Phone voice processing", s.phoneProcessing) { v -> store.update { it.copy(phoneProcessing = v) } }
                RowDivider()
                ControlRow("Translation models") {
                    TextField(
                        value = s.translationModels,
                        onValueChange = { v -> store.update { it.copy(translationModels = v) } },
                        shape = RoundedCornerShape(16.dp),
                        colors = softFieldColors(),
                        minLines = 2,
                        textStyle = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    TextButton(
                        onClick = { store.update { it.copy(translationModels = Defaults.TRANSLATION_MODELS) } },
                        modifier = Modifier.align(Alignment.End),
                    ) { Text("Default models") }
                }
                RowDivider()
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clickable { confirmReset = true }
                        .heightIn(min = 60.dp)
                        .padding(horizontal = 20.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("Reset all settings", style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.error)
                }
            }
        }
    }
    if (confirmReset) {
        AlertDialog(
            onDismissRequest = { confirmReset = false },
            containerColor = SheetColor,
            title = { Text("Reset all settings?") },
            confirmButton = { TextButton(onClick = { store.reset(); confirmReset = false }) { Text("Reset") } },
            dismissButton = { TextButton(onClick = { confirmReset = false }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun Footer() {
    Column(
        Modifier.fillMaxWidth().padding(top = 4.dp, bottom = 36.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Image(
            painterResource(R.drawable.ic_logo),
            contentDescription = null,
            modifier = Modifier.height(36.dp).alpha(0.8f),
        )
        Spacer(Modifier.height(10.dp))
        Text(
            "Alo ${BuildConfig.VERSION_NAME}",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
        )
    }
}

// ---------------------------------------------------------------------------- dialogs

@Composable
private fun KeyDialog(
    title: String,
    value: String,
    hint: String,
    getUrl: String,
    onChange: (String) -> Unit,
    test: suspend () -> Pair<Boolean, String>,
    onDismiss: () -> Unit,
) {
    val uriHandler = LocalUriHandler.current
    val scope = rememberCoroutineScope()
    var show by remember { mutableStateOf(false) }
    var testing by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<Pair<Boolean, String>?>(null) }
    val colors = MaterialTheme.colorScheme

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = SheetColor,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                OutlinedTextField(
                    value = value,
                    onValueChange = { onChange(it.trim()); result = null },
                    placeholder = { Text(hint) },
                    singleLine = true,
                    shape = RoundedCornerShape(14.dp),
                    visualTransformation = if (show) VisualTransformation.None else PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                    trailingIcon = {
                        TextButton(onClick = { show = !show }) { Text(if (show) "Hide" else "Show", color = colors.onSurfaceVariant) }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    when {
                        testing -> {
                            CircularProgressIndicator(strokeWidth = 2.dp, color = Gold, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(10.dp))
                            Text("Testing", style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                        }
                        result != null -> {
                            val (ok, msg) = result!!
                            Icon(
                                painterResource(if (ok) R.drawable.ic_check else R.drawable.ic_close),
                                contentDescription = null,
                                tint = if (ok) Gold else colors.error,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                msg,
                                style = MaterialTheme.typography.bodyMedium,
                                color = if (ok) colors.onSurface else colors.error,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                        }
                        else -> TextButton(onClick = { uriHandler.openUri(getUrl) }) { Text("Get a key") }
                    }
                    if (result == null && !testing) Spacer(Modifier.weight(1f))
                    if (!testing) {
                        FilledTonalButton(
                            enabled = value.isNotBlank(),
                            onClick = {
                                testing = true
                                result = null
                                scope.launch {
                                    result = try {
                                        test()
                                    } catch (e: Exception) {
                                        false to (e.message ?: "Test failed")
                                    }
                                    testing = false
                                }
                            },
                        ) { Text("Test") }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Done") } },
    )
}

@Composable
private fun <T> ChoiceDialog(
    title: String,
    options: List<Pair<T, String>>,
    selected: T,
    onPick: (T) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = SheetColor,
        title = { Text(title) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                options.forEach { (value, label) ->
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .selectable(selected = value == selected, role = Role.RadioButton) { onPick(value) }
                            .padding(vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = value == selected, onClick = null)
                        Spacer(Modifier.width(14.dp))
                        Text(label, style = MaterialTheme.typography.bodyLarge)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } },
    )
}

@Composable
private fun ConversationGroup(s: AppSettings, store: SettingsStore) {
    Group("Conversation") {
        SwitchRow("Speak translations aloud", s.speakAloud) { v -> store.update { it.copy(speakAloud = v) } }
        RowDivider()
        SwitchRow("Pause when someone talks", s.autoCutIn) { v -> store.update { it.copy(autoCutIn = v) } }
        RowDivider()
        ActionRow(
            if (!s.echoChecked) "Echo check: at the first conversation" else if (s.echoCancels) "Echo check: the mic stays on" else "Echo check: the mic pauses",
            "Run again",
        ) { store.update { it.copy(echoChecked = false, echoCancels = false) } }
    }
}

@Composable
private fun MeetingGroup(s: AppSettings, store: SettingsStore) {
    Group("Meeting") {
        SwitchRow("Read translations to me", s.meetingReadAloud) { v -> store.update { it.copy(meetingReadAloud = v) } }
        RowDivider()
        SwitchRow("Say my words to the room", s.meetingSpeakMine) { v -> store.update { it.copy(meetingSpeakMine = v) } }
        Text(
            "Both off: meetings are silent, on screen only. The glossary is on the Meeting screen.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 20.dp, end = 20.dp, bottom = 14.dp),
        )
    }
}

// ---------------------------------------------------------------------------- building blocks

@Composable
private fun Group(title: String, content: @Composable ColumnScope.() -> Unit) {
    Column {
        if (LocalGroupTitles.current) SectionLabel(title, Modifier.padding(start = 20.dp, bottom = 10.dp))
        Surface(
            shape = RoundedCornerShape(24.dp),
            color = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.92f),
            contentColor = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.fillMaxWidth(),
        ) { Column(content = content) }
    }
}

@Composable
private fun RowDivider() {
    HorizontalDivider(Modifier.padding(start = 20.dp), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f))
}

@Composable
private fun NavRow(title: String, value: String?, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .heightIn(min = 60.dp)
            .padding(start = 20.dp, end = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(title, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
        value?.let {
            Text(
                it,
                style = MaterialTheme.typography.bodyMedium,
                color = colors.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(start = 12.dp).widthIn(max = 180.dp),
            )
        }
        Icon(
            painterResource(R.drawable.ic_chevron_right),
            contentDescription = null,
            tint = colors.onSurfaceVariant.copy(alpha = 0.6f),
            modifier = Modifier.padding(start = 4.dp).size(20.dp),
        )
    }
}

@Composable
private fun SwitchRow(title: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .toggleable(value = checked, onValueChange = onChange, role = Role.Switch)
            .heightIn(min = 60.dp)
            .padding(horizontal = 20.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(title, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = null)
    }
}

@Composable
private fun ActionRow(title: String, action: String, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 60.dp).padding(start = 20.dp, end = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(title, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
        FilledTonalButton(onClick = onClick) { Text(action) }
    }
}

@Composable
private fun ControlRow(title: String, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 16.dp, bottom = 16.dp)) {
        Text(title, style = MaterialTheme.typography.bodyLarge)
        Spacer(Modifier.height(12.dp))
        content()
    }
}

@Composable
private fun <T> Segmented(options: List<Pair<T, String>>, selected: T, onSelect: (T) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val line = colors.outline.copy(alpha = 0.45f)
    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
        options.forEachIndexed { i, (value, label) ->
            SegmentedButton(
                selected = value == selected,
                onClick = { onSelect(value) },
                shape = SegmentedButtonDefaults.itemShape(i, options.size),
                colors = SegmentedButtonDefaults.colors(
                    activeContainerColor = colors.surfaceBright,
                    activeContentColor = colors.onSurface,
                    activeBorderColor = line,
                    inactiveContainerColor = Color.Transparent,
                    inactiveContentColor = colors.onSurfaceVariant,
                    inactiveBorderColor = line,
                ),
                icon = {},
            ) { Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis) }
        }
    }
}

@Composable
private fun softFieldColors() = TextFieldDefaults.colors(
    focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
    unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
    focusedIndicatorColor = Color.Transparent,
    unfocusedIndicatorColor = Color.Transparent,
)
