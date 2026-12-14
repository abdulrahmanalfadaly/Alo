package com.jum3a.livetranslate.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.jum3a.livetranslate.Graph
import com.jum3a.livetranslate.settings.Languages

/**
 * Searchable list of languages. [extra] is an optional first choice that isn't a language
 * (code, label), e.g. "Detect language" or "None". Returns the chosen code.
 */
@Composable
fun LanguagePickerDialog(
    title: String,
    selected: String,
    extra: List<Pair<String, String>>,
    onPick: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var query by remember { mutableStateOf("") }
    val q = query.trim()
    val langs = Languages.all.filter {
        q.isEmpty() || it.name.contains(q, true) || it.native.contains(q, true) || it.code.equals(q, true)
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    placeholder = { Text("Search") },
                    singleLine = true,
                    shape = RoundedCornerShape(14.dp),
                    colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = Gold, cursorColor = Gold),
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.padding(4.dp))
                LazyColumn(Modifier.heightIn(max = 420.dp)) {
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
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } },
    )
}

@Composable
private fun PickRow(name: String, native: String?, selected: Boolean, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            name,
            style = MaterialTheme.typography.bodyLarge,
            color = if (selected) GoldLight else MaterialTheme.colorScheme.onSurface,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            modifier = Modifier.weight(1f),
        )
        native?.let {
            Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** From ⇄ To bar: the two main choices of a translator, one tap away. */
@Composable
fun LanguageBar(enabled: Boolean, modifier: Modifier = Modifier) {
    val store = Graph.settings
    val s by store.state.collectAsStateWithLifecycle()
    var picking by remember { mutableStateOf<String?>(null) }
    val phone = remember { Languages.phone() }

    Row(
        modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        LangButton(
            s.fromLanguage?.name ?: "Detect language",
            enabled,
            Modifier.weight(1f),
        ) { picking = "from" }
        TextButton(
            enabled = enabled && s.fromLanguage != null,
            onClick = {
                store.update {
                    val newFrom = it.toLanguage.code
                    val newTo = it.fromLanguage?.code ?: it.to
                    it.copy(from = newFrom, to = newTo, to2 = it.to2.takeIf { c -> c != newTo }.orEmpty())
                }
            },
        ) { Text("⇄", style = MaterialTheme.typography.titleLarge) }
        LangButton(
            if (s.to == Languages.AUTO) "${phone.name} (phone)" else s.toLanguage.name,
            enabled,
            Modifier.weight(1f),
        ) { picking = "to" }
    }

    when (picking) {
        "from" -> LanguagePickerDialog(
            "Translate from",
            s.from,
            listOf(Languages.AUTO to "Detect language"),
            onPick = { c -> store.update { it.copy(from = c) }; picking = null },
            onDismiss = { picking = null },
        )
        "to" -> LanguagePickerDialog(
            "Translate to",
            s.to,
            listOf(Languages.AUTO to "Phone language (${phone.name})"),
            onPick = { c -> store.update { it.copy(to = c, to2 = it.to2.takeIf { x -> x != c }.orEmpty()) }; picking = null },
            onDismiss = { picking = null },
        )
    }
}

@Composable
private fun LangButton(label: String, enabled: Boolean, modifier: Modifier, onClick: () -> Unit) {
    OutlinedButton(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier,
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, Gold.copy(alpha = if (enabled) 0.6f else 0.25f)),
    ) {
        Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis, color = GoldLight)
    }
}
