package ir.taraz.hamrah

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private val light = lightColorScheme(
    primary = Color(0xFF13594D), onPrimary = Color.White,
    primaryContainer = Color(0xFFDCEEE6), onPrimaryContainer = Color(0xFF154C41),
    secondary = Color(0xFF515E79), onSecondary = Color.White,
    secondaryContainer = Color(0xFFE7EBF7), onSecondaryContainer = Color(0xFF354360),
    tertiary = Color(0xFF73571A), onTertiary = Color.White,
    tertiaryContainer = Color(0xFFFFEBC3), onTertiaryContainer = Color(0xFF60480D),
    error = Color(0xFF9C3540), onError = Color.White,
    errorContainer = Color(0xFFFFE4E5), onErrorContainer = Color(0xFF822936),
    background = Color(0xFFF4F6F2), onBackground = Color(0xFF172D27),
    surface = Color(0xFFFFFFFF), onSurface = Color(0xFF172D27),
    surfaceVariant = Color(0xFFE8EDE7), onSurfaceVariant = Color(0xFF4F6058),
    surfaceContainer = Color(0xFFEFF3ED), surfaceContainerHigh = Color(0xFFE8EDE7),
    outline = Color(0xFF73867B), outlineVariant = Color(0xFFCFDAD2)
)

private val dark = darkColorScheme(
    primary = Color(0xFF9CDBCB), onPrimary = Color(0xFF103A31),
    primaryContainer = Color(0xFF1E493E), onPrimaryContainer = Color(0xFFBDEBDD),
    secondary = Color(0xFFBBC8E8), onSecondary = Color(0xFF242E47),
    secondaryContainer = Color(0xFF343E55), onSecondaryContainer = Color(0xFFDCE5FE),
    tertiary = Color(0xFFE9CB8B), onTertiary = Color(0xFF453107),
    tertiaryContainer = Color(0xFF4F3E1B), onTertiaryContainer = Color(0xFFF9E0A9),
    error = Color(0xFFFFB3BA), onError = Color(0xFF561722),
    errorContainer = Color(0xFF632D36), onErrorContainer = Color(0xFFFFD8DB),
    background = Color(0xFF101A17), onBackground = Color(0xFFE3EBE6),
    surface = Color(0xFF192521), onSurface = Color(0xFFE3EBE6),
    surfaceVariant = Color(0xFF2E3D36), onSurfaceVariant = Color(0xFFB8C8BF),
    surfaceContainer = Color(0xFF202D27), surfaceContainerHigh = Color(0xFF2B3832),
    outline = Color(0xFF8A9B92), outlineVariant = Color(0xFF3D5046)
)

private val vazirmatn = FontFamily(
    Font(R.font.vazirmatn_regular, FontWeight.Normal),
    Font(R.font.vazirmatn_medium, FontWeight.Medium),
    Font(R.font.vazirmatn_semibold, FontWeight.SemiBold),
    Font(R.font.vazirmatn_bold, FontWeight.Bold)
)

private fun type(size: Int, line: Int, weight: FontWeight = FontWeight.Normal) = TextStyle(
    fontFamily = vazirmatn, fontSize = size.sp, lineHeight = line.sp, fontWeight = weight
)

private val typography = Typography(
    displayLarge = type(48, 64, FontWeight.Bold),
    displayMedium = type(40, 54, FontWeight.Bold),
    displaySmall = type(34, 46, FontWeight.Bold),
    headlineLarge = type(30, 43, FontWeight.Bold),
    headlineMedium = type(26, 38, FontWeight.Bold),
    headlineSmall = type(22, 33, FontWeight.Bold),
    titleLarge = type(20, 30, FontWeight.Bold),
    titleMedium = type(16, 25, FontWeight.SemiBold),
    titleSmall = type(14, 22, FontWeight.SemiBold),
    bodyLarge = type(16, 26),
    bodyMedium = type(14, 23),
    bodySmall = type(12, 20),
    labelLarge = type(14, 23, FontWeight.SemiBold),
    labelMedium = type(12, 20, FontWeight.Medium),
    labelSmall = type(11, 18, FontWeight.Medium)
)

@Composable
internal fun TarazTheme(darkMode: Boolean = isSystemInDarkTheme(), content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = if (darkMode) dark else light,
        typography = typography,
        shapes = Shapes(
            small = RoundedCornerShape(10.dp), medium = RoundedCornerShape(14.dp),
            large = RoundedCornerShape(20.dp), extraLarge = RoundedCornerShape(26.dp)
        ),
        content = content
    )
}

@Composable
internal fun Panel(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large, color = colors.surface,
        border = BorderStroke(1.dp, colors.outlineVariant)
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp), content = content)
    }
}

@Composable
internal fun SectionTitle(title: String) {
    Text(title, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
}

@Composable
internal fun StatusPill(label: String, container: Color, foreground: Color) {
    Surface(shape = CircleShape, color = container, contentColor = foreground) {
        Row(
            Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically
        ) {
            Box(Modifier.size(6.dp).clip(CircleShape).background(foreground))
            Text(label, style = MaterialTheme.typography.labelMedium)
        }
    }
}

