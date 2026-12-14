package com.jum3a.livetranslate.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.jum3a.livetranslate.R

// Quiet, near-monochrome interface on deep slate; gold belongs to the brand (logo, main button, live ring).
val Gold = Color(0xFFD5AC37)
val GoldBright = Color(0xFFE9C65C)
val GoldDeep = Color(0xFFB08A22)
val Ink = Color(0xFF10141B)
private val InkTop = Color(0xFF1A202A)
private val InkBottom = Color(0xFF0B0E13)
private val Paper = Color(0xFFEDEAE3)

private val Scheme = darkColorScheme(
    primary = Paper,
    onPrimary = Color(0xFF14171D),
    primaryContainer = Color(0xFF2A303A),
    onPrimaryContainer = Paper,
    secondary = Color(0xFFC3C8D1),
    onSecondary = Color(0xFF1A1E25),
    secondaryContainer = Color(0xFF2B313B),
    onSecondaryContainer = Paper,
    tertiary = Color(0xFFE8B566),
    onTertiary = Color(0xFF3D2800),
    background = Ink,
    onBackground = Paper,
    surface = Ink,
    onSurface = Paper,
    surfaceVariant = Color(0xFF252B34),
    onSurfaceVariant = Color(0xFF9AA1AC),
    surfaceContainerLowest = Color(0xFF0B0E13),
    surfaceContainerLow = Color(0xFF151A22),
    surfaceContainer = Color(0xFF1A2029),
    surfaceContainerHigh = Color(0xFF212832),
    surfaceContainerHighest = Color(0xFF29303B),
    surfaceBright = Color(0xFF2F3742),
    outline = Color(0xFF5D6570),
    outlineVariant = Color(0xFF2A313B),
    error = Color(0xFFF2B8B5),
    onError = Color(0xFF601410),
    errorContainer = Color(0xFF4A1F1E),
    onErrorContainer = Color(0xFFF9DEDC),
)

private val Type = Typography().let { t ->
    t.copy(
        titleLarge = t.titleLarge.copy(fontWeight = FontWeight.Medium),
        titleMedium = t.titleMedium.copy(fontWeight = FontWeight.Medium),
        labelSmall = t.labelSmall.copy(letterSpacing = 0.4.sp),
    )
}

@Composable
fun AloTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = Scheme, typography = Type) {
        // Light text by default, also on the app's own (non-scheme) backgrounds.
        CompositionLocalProvider(LocalContentColor provides Scheme.onBackground, content = content)
    }
}

/** Deep slate that lightens towards the top, with a faint warm glow: depth without decoration. */
fun Modifier.appBackground(): Modifier = drawBehind {
    drawRect(Brush.verticalGradient(listOf(InkTop, Ink, InkBottom)))
    drawRect(
        Brush.radialGradient(
            listOf(Gold.copy(alpha = 0.07f), Color.Transparent),
            center = Offset(size.width * 0.5f, 0f),
            radius = size.width * 0.9f,
        ),
    )
}

/** The brand: the mark and the name. */
@Composable
fun Wordmark(modifier: Modifier = Modifier) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        Image(painterResource(R.drawable.ic_logo), contentDescription = null, modifier = Modifier.height(15.dp))
        Spacer(Modifier.width(10.dp))
        Text(
            "Alo",
            fontFamily = FontFamily.Serif,
            fontSize = 23.sp,
            fontWeight = FontWeight.Medium,
            letterSpacing = 0.5.sp,
            color = MaterialTheme.colorScheme.onBackground,
        )
    }
}

/** Small upper-case label above a group of settings. */
@Composable
fun SectionLabel(text: String, modifier: Modifier = Modifier) {
    Text(
        text.uppercase(),
        style = MaterialTheme.typography.labelMedium,
        letterSpacing = 1.2.sp,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier,
    )
}

/** A filled gold disc: only the main button uses it. */
val GoldDisc: Brush get() = Brush.linearGradient(listOf(GoldBright, Gold, GoldDeep))

/** Used where a plain background colour is needed for the same look (dialogs, sheets). */
val SheetColor = Color(0xFF181D25)
