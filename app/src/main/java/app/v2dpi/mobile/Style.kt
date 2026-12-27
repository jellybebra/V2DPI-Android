package app.v2dpi.mobile

import android.app.Activity
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.font.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.core.view.WindowCompat

@OptIn(ExperimentalTextApi::class)
val inter = FontFamily(listOf(400, 500, 600, 700, 800).map {
    Font(R.font.inter, FontWeight(it), variationSettings = FontVariation.Settings(FontVariation.weight(it)))
})

// V2DPI desktop/src/style.css, Neutral. The page and connection panes use
// 35% and 20% muted tints over the base background respectively.
@Immutable
class Palette(val night: Boolean) {
    val ink = if (night) Color(0xFFFAFAFA) else Color(0xFF0A0A0A)
    val faint = if (night) Color(0xFFA3A3A3) else Color(0xFF737373)
    val dim = faint
    val primary = if (night) Color(0xFFFAFAFA) else Color(0xFF171717)
    val contrast = if (night) Color(0xFF171717) else Color(0xFFFAFAFA)
    val good = ink
    val warning = if (night) Color(0xFFFF8B8B) else Color(0xFFBC2929)
    val bg = if (night) Color(0xFF141414) else Color(0xFFFCFCFC)
    val panel = if (night) Color(0xFF101010) else Color(0xFFFDFDFD)
    val card = if (night) Color(0xFF0A0A0A) else Color.White
    val well = if (night) Color(0xFF262626) else Color(0xFFF5F5F5)
    val line = if (night) Color(0xFF262626) else Color(0xFFE5E5E5)
    val wash = well
}

val LocalPalette = staticCompositionLocalOf { Palette(false) }
val paint: Palette @Composable get() = LocalPalette.current

@Composable
fun MobileTheme(theme: Appearance, body: @Composable () -> Unit) {
    val night = when (theme) {
        Appearance.SYSTEM -> isSystemInDarkTheme()
        Appearance.LIGHT -> false
        Appearance.DARK -> true
    }
    val p = remember(night) { Palette(night) }
    val view = LocalView.current
    SideEffect {
        val window = (view.context as Activity).window
        WindowCompat.getInsetsController(window, view).apply {
            isAppearanceLightStatusBars = !night
            isAppearanceLightNavigationBars = !night
        }
        window.isNavigationBarContrastEnforced = false
    }
    val scheme = (if (night) darkColorScheme() else lightColorScheme()).copy(
        primary = p.primary, onPrimary = p.contrast,
        secondary = p.primary, onSecondary = p.contrast, surface = p.card, onSurface = p.ink,
        surfaceContainer = p.well, surfaceContainerHigh = p.card, surfaceContainerHighest = p.well,
        surfaceContainerLow = p.panel, surfaceContainerLowest = p.card,
        onSurfaceVariant = p.faint, surfaceVariant = p.well, surfaceTint = Color.Transparent,
        secondaryContainer = p.well, onSecondaryContainer = p.ink, onPrimaryContainer = p.ink,
        inverseSurface = p.ink, inverseOnSurface = p.card, inversePrimary = p.contrast,
        background = p.bg, onBackground = p.ink, error = p.warning,
        outline = p.dim, outlineVariant = p.line, primaryContainer = p.wash,
    )
    CompositionLocalProvider(LocalPalette provides p) {
        MaterialTheme(colorScheme = scheme) {
            ProvideTextStyle(LocalTextStyle.current.copy(fontFamily = inter)) { body() }
        }
    }
}

enum class Glyph(val data: String) {
    Cloud("M6 19 H18 Q22 19 22 14.8 Q22 10 17.7 10 Q16.2 4.5 11 4.5 Q4.8 4.5 4.5 11 Q1.6 11.6 1.8 15 Q2.1 19 6 19 Z"),
    Shield("M12 2.5 L20 5.6 V12 Q20 17.5 12 21.5 Q4 17.5 4 12 V5.6 Z M8.7 11.9 L11.2 14.4 L15.8 9.5"),
    Home("M3 10 L10.5 3.8 Q12 2.5 13.5 3.8 L21 10 V19 Q21 21 19 21 H15 V14 H9 V21 H5 Q3 21 3 19 Z"),
    Route("M5.5 11 V8 M5.5 14 V16 Q5.5 19 8.5 19 H15 M9 5 H15.5 Q18.5 5 18.5 8 V11 M15.5 14 L18.5 17 L21.5 14 M8 5 A2.5 2.5 0 1 1 3 5 A2.5 2.5 0 1 1 8 5 M15 19 A2.5 2.5 0 1 1 20 19 A2.5 2.5 0 1 1 15 19"),
    Pulse("M2 12 H6 L9.5 3.5 L14 20.5 L17.5 12 H22"),
    Check("M4.5 12.5 L9.5 17.5 L20 6.5"),
    Close("M6 6 L18 18 M6 18 L18 6"),
    Arrow("M9 5.5 L15.5 12 L9 18.5"),
    Back("M20 12 H4 M11 5 L4 12 L11 19"),
    Settings("M9.6 3.4 Q9.8 2 11 2 H13 Q14.2 2 14.4 3.4 L14.7 4.7 L17 6 L18.2 5.6 Q19.4 5 20.1 6.1 L21.3 8.3 Q21.9 9.5 20.9 10.2 L20 11 V13 L20.9 13.8 Q21.9 14.5 21.3 15.7 L20.1 17.9 Q19.4 19 18.2 18.4 L17 18 L14.7 19.3 L14.4 20.6 Q14.2 22 13 22 H11 Q9.8 22 9.6 20.6 L9.3 19.3 L7 18 L5.8 18.4 Q4.6 19 3.9 17.9 L2.7 15.7 Q2.1 14.5 3.1 13.8 L4 13 V11 L3.1 10.2 Q2.1 9.5 2.7 8.3 L3.9 6.1 Q4.6 5 5.8 5.6 L7 6 L9.3 4.7 Z M15.5 12 A3.5 3.5 0 1 1 8.5 12 A3.5 3.5 0 1 1 15.5 12"),
    Server("M5 3 H19 Q21 3 21 5 V8 Q21 10 19 10 H5 Q3 10 3 8 V5 Q3 3 5 3 Z M5 14 H19 Q21 14 21 16 V19 Q21 21 19 21 H5 Q3 21 3 19 V16 Q3 14 5 14 Z M7 6.5 H7.3 M7 17.5 H7.3"),
    Layers("M2 7 L12 2 L22 7 L12 12 Z M2 12 L12 17 L22 12 M2 17 L12 22 L22 17"),
    Plus("M12 5 V19 M5 12 H19"),
    Search("M17.5 10.5 A7 7 0 1 1 3.5 10.5 A7 7 0 1 1 17.5 10.5 M16 16 L21 21"),
    Globe("M21.5 12 A9.5 9.5 0 1 1 2.5 12 A9.5 9.5 0 1 1 21.5 12 M2.5 12 H21.5 M12 2.5 C6 8 6 16 12 21.5 C18 16 18 8 12 2.5"),
    Moon("M20.5 14.5 A9 9 0 0 1 9.5 3.5 A9 9 0 1 0 20.5 14.5 Z"),
    Apps("M4 4 H10 V10 H4 Z M14 4 H20 V10 H14 Z M4 14 H10 V20 H4 Z M14 14 H20 V20 H14 Z"),
    Refresh("M20 5 V10 H15 M4 19 V14 H9 M20 10 A8.2 8.2 0 0 0 5 7.5 M4 14 A8.2 8.2 0 0 0 19 16.5"),
    Clipboard("M9 5 H6 Q4 5 4 7 V19 Q4 21 6 21 H18 Q20 21 20 19 V7 Q20 5 18 5 H15 M9 3 H15 V7 H9 Z M8 12 H16 M8 16 H13"),
    Bolt("M13.5 2 L3.5 14 H11 L10.5 22 L20.5 10 H13 Z"),
    Trash("M3 6 H21 M9 6 V3 H15 V6 M6 6 L7 21 H17 L18 6 M10 10 V17 M14 10 V17"),
    Bell("M4 17 Q6 14 6 9 A6 6 0 1 1 18 9 Q18 14 20 17 Z M10 20 Q12 22 14 20"),
    Info("M21.5 12 A9.5 9.5 0 1 1 2.5 12 A9.5 9.5 0 1 1 21.5 12 M12 16 V11 M12 7.5 V7.7"),
    Wifi("M2 8 Q12 0 22 8 M5.5 12 Q12 6.5 18.5 12 M9 16 Q12 13.5 15 16 M12 19.5 H12.1"),
    More("M5 12 H5.1 M12 12 H12.1 M19 12 H19.1"),
    Up("M5 14 L12 7 L19 14"),
    Down("M5 10 L12 17 L19 10"),
    Download("M12 3 V15 M7 10 L12 15 L17 10 M4 15 V19 Q4 21 6 21 H18 Q20 21 20 19 V15"),
    Clock("M21 12 A9 9 0 1 1 3 12 A9 9 0 1 1 21 12 M12 7 V12 L16 14"),
    Power("M12 2.5 V11.5 M6.2 5.3 A9 9 0 1 0 17.8 5.3")
}

@Composable
fun Mark(glyph: Glyph, color: Color = paint.ink, size: Dp = 22.dp, weight: Float = 1.8f) {
    val path = remember(glyph) { PathParser().parsePathString(glyph.data).toPath() }
    Canvas(Modifier.size(size)) {
        scale(this.size.width / 24f, pivot = Offset.Zero) {
            drawPath(path, color, style = Stroke(weight, cap = StrokeCap.Round, join = StrokeJoin.Round))
        }
    }
}

@Composable
fun TapIcon(icon: Glyph, label: String, onTap: () -> Unit, solid: Boolean = false) {
    val p = paint
    Box(Modifier.size(46.dp).clip(CircleShape)
        .background(if (solid) p.primary else p.card)
        .border(1.dp, if (solid) p.primary else p.line, CircleShape)
        .clickable(role = Role.Button, onClick = onTap)
        .semantics { contentDescription = label }, contentAlignment = Alignment.Center) {
        Mark(icon, if (solid) p.contrast else p.ink, if (solid) 25.dp else 22.dp)
    }
}

@Composable
fun Line(text: String, size: Int = 15, weight: FontWeight = FontWeight.SemiBold,
         color: Color = paint.ink, modifier: Modifier = Modifier, lines: Int = 1) {
    Text(text, modifier, color, fontSize = size.sp, fontWeight = weight, fontFamily = inter,
        letterSpacing = if (size >= 24) (-.75).sp else 0.sp,
        maxLines = lines, overflow = TextOverflow.Ellipsis, lineHeight = (size * 1.36).sp)
}

@Composable
fun Block(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    val shape = RoundedCornerShape(20.dp)
    Column(modifier.fillMaxWidth().clip(shape).background(paint.card).border(1.dp, paint.line, shape), content = content)
}

@Composable
fun DividerLine(start: Int = 20) {
    HorizontalDivider(Modifier.padding(start = start.dp), .8.dp, paint.line)
}

@Composable
fun TintIcon(glyph: Glyph, color: Color = paint.primary) {
    Box(Modifier.size(42.dp).clip(RoundedCornerShape(14.dp)).background(if (color == paint.warning) color.copy(alpha = .10f) else paint.well), contentAlignment = Alignment.Center) {
        Mark(glyph, color)
    }
}

@Composable
fun MainButton(label: String, enabled: Boolean = true, glyph: Glyph? = null, onTap: () -> Unit) {
    Button(onClick = onTap, enabled = enabled, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
        shape = RoundedCornerShape(18.dp), colors = ButtonDefaults.buttonColors(
            containerColor = paint.primary, contentColor = paint.contrast)) {
        if (glyph != null) {
            Mark(glyph, LocalContentColor.current, 21.dp)
            Spacer(Modifier.width(10.dp))
        }
        ProvideTextStyle(LocalTextStyle.current.copy(textAlign = androidx.compose.ui.text.style.TextAlign.Center)) {
            Line(label, 16, FontWeight.Bold, LocalContentColor.current, lines = 2)
        }
    }
}

@Composable
fun Brand(key: String, compact: Boolean = false) {
    val p = paint
    val icon = when (key) {
        "youtube" -> R.drawable.brand_youtube
        "discord" -> R.drawable.brand_discord
        "twitter" -> R.drawable.brand_x
        "instagram" -> R.drawable.brand_instagram
        "facebook" -> R.drawable.brand_facebook
        "telegram" -> R.drawable.brand_telegram
        "github" -> R.drawable.brand_github
        "linkedin" -> 0
        "rutracker" -> 0
        "soundcloud" -> R.drawable.brand_soundcloud
        "notion" -> R.drawable.brand_notion
        "medium" -> R.drawable.brand_medium
        "patreon" -> R.drawable.brand_patreon
        "claude" -> R.drawable.brand_claude
        "twitch" -> R.drawable.brand_twitch
        "steam" -> R.drawable.brand_steam
        "pinterest" -> R.drawable.brand_pinterest
        "vercel" -> R.drawable.brand_vercel
        "openai" -> 0
        else -> 0
    }
    val ink = p.ink
    val back = p.well
    Box(Modifier.size(if (compact) 30.dp else 40.dp).clip(RoundedCornerShape(if (compact) 10.dp else 13.dp)).background(back), contentAlignment = Alignment.Center) {
        if (icon != 0) Icon(painterResource(icon), null, Modifier.size(if (compact) 17.dp else if (key == "twitter") 18.dp else 22.dp), tint = ink)
        else when (key) {
            "linkedin" -> Line("in", 22, FontWeight.Bold, ink)
            "openai" -> Line("AI", 17, FontWeight.Bold, ink)
            "grok" -> Line("xAI", 15, FontWeight.Bold, ink)
            "gemini" -> Canvas(Modifier.size(22.dp)) {
                val m = size.width / 2
                val w = size.width
                val b = m * .43f
                drawPath(Path().apply {
                    moveTo(m, 0f)
                    cubicTo(m, m - b, m + b, m, w, m)
                    cubicTo(m + b, m, m, m + b, m, w)
                    cubicTo(m, m + b, m - b, m, 0f, m)
                    cubicTo(m - b, m, m, m - b, m, 0f)
                    close()
                }, ink)
            }
            "rutracker" -> Line("Ru", 16, FontWeight.Bold, ink)
            else -> Mark(Glyph.Globe, ink)
        }
    }
}
