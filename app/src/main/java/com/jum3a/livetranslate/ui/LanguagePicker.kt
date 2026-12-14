package com.jum3a.livetranslate.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.jum3a.livetranslate.Graph
import com.jum3a.livetranslate.R
import com.jum3a.livetranslate.settings.Languages

/**
 * Searchable list of languages in a bottom sheet. [extra] are choices that aren't a language
 * (code, label), e.g. "Auto-detect" or "None". Returns the chosen code.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LanguageSheet(
    title: String,
    selected: String,
    extra: List<Pair<String, String>>,
    onPick: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var query by remember { mutableStateOf("") }
    val q = query.trim()
    val langs = Languages.all.filter {
        q.isEmpty() || it.name.contains(q, true) || it.native.contains(q, true) || it.code.equals(q, true)
    }
    val colors = MaterialTheme.colorScheme
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheet,
        containerColor = SheetColor,
        contentColor = MaterialTheme.colorScheme.onSurface,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
    ) {
        Text(
            title,
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.padding(start = 24.dp, end = 24.dp, bottom = 14.dp),
        )
        TextField(
            value = query,
            onValueChange = { query = it },
            placeholder = { Text("Search") },
            leadingIcon = { Icon(painterResource(R.drawable.ic_search), contentDescription = null) },
            singleLine = true,
            shape = RoundedCornerShape(28.dp),
            colors = TextFieldDefaults.colors(
                focusedContainerColor = colors.surfaceContainerHigh,
                unfocusedContainerColor = colors.surfaceContainerHigh,
                focusedIndicatorColor = Color.Transparent,
                unfocusedIndicatorColor = Color.Transparent,
            ),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
        )
        LazyColumn(
            contentPadding = PaddingValues(top = 8.dp, bottom = 32.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            if (q.isEmpty()) {
                items(extra, key = { "x" + it.first }) { (code, label) ->
                    PickRow(label, null, code == selected) { onPick(code) }
                }
            }
            items(langs, key = { it.code }) { l ->
                PickRow(l.name, l.native.takeIf { it != l.name }, l.code == selected) { onPick(l.code) }
            }
        }
    }
}

@Composable
private fun PickRow(name: String, native: String?, selected: Boolean, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 24.dp, vertical = 15.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            name,
            style = MaterialTheme.typography.bodyLarge,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            color = colors.onSurface,
            modifier = Modifier.weight(1f),
        )
        native?.let {
            Text(it, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
        }
        Box(Modifier.width(36.dp), contentAlignment = Alignment.CenterEnd) {
            if (selected) Icon(painterResource(R.drawable.ic_check), contentDescription = "Selected", tint = Gold, modifier = Modifier.size(20.dp))
        }
    }
}

/** From ⇄ To: the two main choices of a translator, in one pill. */
@Composable
fun LanguageSelector(enabled: Boolean, modifier: Modifier = Modifier) {
    val store = Graph.settings
    val s by store.state.collectAsStateWithLifecycle()
    var picking by remember { mutableStateOf<String?>(null) }
    val phone = remember { Languages.phone() }
    val colors = MaterialTheme.colorScheme

    val toLabel = buildString {
        append(if (s.to == Languages.AUTO) phone.name else s.toLanguage.name)
        Languages.find(s.to2)?.let { append(" + ").append(it.name) }
    }
    Row(
        modifier
            .fillMaxWidth()
            .height(56.dp)
            .clip(RoundedCornerShape(28.dp))
            .background(colors.surfaceContainerHigh),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        LangSlot(s.fromLanguage?.name ?: "Auto-detect", enabled, Modifier.weight(1f)) { picking = "from" }
        IconButton(
            enabled = enabled && s.fromLanguage != null,
            onClick = {
                store.update {
                    val newFrom = it.toLanguage.code
                    val newTo = it.fromLanguage?.code ?: it.to
                    it.copy(from = newFrom, to = newTo, to2 = it.to2.takeIf { c -> c != newTo }.orEmpty())
                }
            },
        ) {
            Icon(painterResource(R.drawable.ic_swap), contentDescription = "Swap", tint = colors.onSurfaceVariant)
        }
        LangSlot(toLabel, enabled, Modifier.weight(1f)) { picking = "to" }
    }

    when (picking) {
        "from" -> LanguageSheet(
            "Translate from",
            s.from,
            listOf(Languages.AUTO to "Auto-detect"),
            onPick = { c -> store.update { it.copy(from = c) }; picking = null },
            onDismiss = { picking = null },
        )
        "to" -> LanguageSheet(
            "Translate to",
            s.to,
            listOf(Languages.AUTO to "Phone language (${phone.name})"),
            onPick = { c -> store.update { it.copy(to = c, to2 = it.to2.takeIf { x -> x != c }.orEmpty()) }; picking = null },
            onDismiss = { picking = null },
        )
    }
}

@Composable
private fun LangSlot(label: String, enabled: Boolean, modifier: Modifier, onClick: () -> Unit) {
    Box(
        modifier
            .fillMaxHeight()
            .clip(RoundedCornerShape(28.dp))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 14.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
            modifier = Modifier.alpha(if (enabled) 1f else 0.5f),
        )
    }
}
