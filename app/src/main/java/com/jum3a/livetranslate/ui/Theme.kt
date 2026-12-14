package com.jum3a.livetranslate.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

// The logo's gold on a plain, neutral dark background.
val Gold = Color(0xFFD5AC37)
val GoldLight = Color(0xFFEACB72)
/** "Live" colour: speech being heard right now, and things that work. */
val Live = Color(0xFFF2D27C)
val Ivory = Color(0xFFF1EBDC)

// Always dark: easy on the eyes (and on others nearby) in a lecture hall or a quiet room.
private val Scheme = darkColorScheme(
    primary = Gold,
    onPrimary = Color(0xFF2B2003),
    primaryContainer = Color(0xFF3A2F12),
    onPrimaryContainer = Color(0xFFF3E3B5),
    secondary = Color(0xFFC9B98F),
    onSecondary = Color(0xFF362B0F),
    secondaryContainer = Color(0xFF2B2618),
    onSecondaryContainer = Color(0xFFEBDFC1),
    tertiary = Color(0xFFF0B45E),
    onTertiary = Color(0xFF452B00),
    background = Color(0xFF0B0B0B),
    onBackground = Ivory,
    surface = Color(0xFF0B0B0B),
    onSurface = Ivory,
    surfaceVariant = Color(0xFF232323),
    onSurfaceVariant = Color(0xFFB3AEA4),
    surfaceContainerLowest = Color(0xFF060606),
    surfaceContainerLow = Color(0xFF121212),
    surfaceContainer = Color(0xFF171717),
    surfaceContainerHigh = Color(0xFF1E1E1E),
    surfaceContainerHighest = Color(0xFF262626),
    outline = Color(0xFF77736A),
    outlineVariant = Color(0xFF2C2A26),
    error = Color(0xFFFFB4AB),
    onError = Color(0xFF690005),
    errorContainer = Color(0xFF8C1D18),
    onErrorContainer = Color(0xFFFFDAD6),
)

/** Classical serif for headings; the default sans-serif stays for the translation text itself. */
private val Serif = FontFamily.Serif
private val Type = Typography().let { t ->
    t.copy(
        headlineSmall = t.headlineSmall.copy(fontFamily = Serif, fontWeight = FontWeight.SemiBold),
        titleLarge = t.titleLarge.copy(fontFamily = Serif, fontWeight = FontWeight.SemiBold),
        titleMedium = t.titleMedium.copy(fontFamily = Serif, fontWeight = FontWeight.SemiBold, letterSpacing = 0.3.sp),
    )
}

@Composable
fun AloTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = Scheme, typography = Type, content = content)
}

/** Section heading: serif gold title and a fading gold rule. */
@Composable
fun SectionHeading(title: String, modifier: Modifier = Modifier) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(title, style = MaterialTheme.typography.titleMedium, color = Gold)
        Box(
            Modifier
                .weight(1f)
                .height(1.dp)
                .drawBehind {
                    drawLine(
                        brush = androidx.compose.ui.graphics.Brush.horizontalGradient(
                            listOf(Gold.copy(alpha = 0.45f), Color.Transparent),
                        ),
                        start = Offset(0f, size.height / 2),
                        end = Offset(size.width, size.height / 2),
                        strokeWidth = size.height,
                    )
                },
        )
    }
}

/** Gold title text style for the app name. */
val AppTitleStyle: TextStyle
    @Composable get() = MaterialTheme.typography.titleLarge.copy(color = Ivory)
