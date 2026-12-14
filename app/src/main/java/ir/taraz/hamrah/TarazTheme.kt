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
    primary = Color(0xFF25466D), onPrimary = Color.White,
    primaryContainer = Color(0xFFDCE8F7), onPrimaryContainer = Color(0xFF173253),
    secondary = Color(0xFF166356), onSecondary = Color.White,
    secondaryContainer = Color(0xFFD9EFE8), onSecondaryContainer = Color(0xFF164C41),
    tertiary = Color(0xFF77551D), onTertiary = Color.White,
    tertiaryContainer = Color(0xFFF9EBD0), onTertiaryContainer = Color(0xFF593C0C),
    error = Color(0xFF9C3540), onError = Color.White,
    errorContainer = Color(0xFFFFE4E5), onErrorContainer = Color(0xFF822936),
    background = Color(0xFFF4F6FA), onBackground = Color(0xFF192639),
    surface = Color(0xFFFFFFFF), onSurface = Color(0xFF192639),
    surfaceVariant = Color(0xFFE8EDF4), onSurfaceVariant = Color(0xFF4D5C71),
    surfaceContainer = Color(0xFFEFF3F8), surfaceContainerHigh = Color(0xFFE6ECF5),
    outline = Color(0xFF65758B), outlineVariant = Color(0xFFCDD7E4)
)

private val dark = darkColorScheme(
    primary = Color(0xFFB2CFF4), onPrimary = Color(0xFF18304F),
    primaryContainer = Color(0xFF294766), onPrimaryContainer = Color(0xFFDCE9FC),
    secondary = Color(0xFF9EDBCB), onSecondary = Color(0xFF153C32),
    secondaryContainer = Color(0xFF204A40), onSecondaryContainer = Color(0xFFC1EBDF),
    tertiary = Color(0xFFE9CB8B), onTertiary = Color(0xFF453107),
    tertiaryContainer = Color(0xFF4F3E1B), onTertiaryContainer = Color(0xFFF9E0A9),
    error = Color(0xFFFFB3BA), onError = Color(0xFF561722),
    errorContainer = Color(0xFF632D36), onErrorContainer = Color(0xFFFFD8DB),
    background = Color(0xFF111926), onBackground = Color(0xFFE4ECF8),
    surface = Color(0xFF192435), onSurface = Color(0xFFE4ECF8),
    surfaceVariant = Color(0xFF28374C), onSurfaceVariant = Color(0xFFBECADD),
    surfaceContainer = Color(0xFF202C3E), surfaceContainerHigh = Color(0xFF28374C),
    outline = Color(0xFF93A3BA), outlineVariant = Color(0xFF41516B)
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
            small = RoundedCornerShape(8.dp), medium = RoundedCornerShape(12.dp),
            large = RoundedCornerShape(16.dp), extraLarge = RoundedCornerShape(22.dp)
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

