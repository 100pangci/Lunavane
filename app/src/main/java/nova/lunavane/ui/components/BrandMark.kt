package nova.lunavane.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

@Composable
internal fun BrandMark(size: Dp = 34.dp) {
    val colors = MaterialTheme.colorScheme
    Canvas(Modifier.size(size)) {
        val d = this.size.minDimension
        drawCircle(Brush.linearGradient(listOf(colors.primary, colors.tertiary)))
        val moon = Path().apply {
            moveTo(d * .53f, d * .19f)
            cubicTo(d * .09f, d * .23f, d * .17f, d * .88f, d * .59f, d * .79f)
            quadraticTo(d * .76f, d * .75f, d * .81f, d * .58f)
            cubicTo(d * .52f, d * .68f, d * .35f, d * .39f, d * .53f, d * .19f)
        }
        drawPath(moon, colors.onPrimary)
        drawCircle(colors.onPrimary, d * .065f, Offset(d * .69f, d * .34f))
    }
}

@Composable
internal fun WelcomeOrbit(compact: Boolean) {
    val colors = MaterialTheme.colorScheme
    val diameter = if (compact) 104.dp else 168.dp
    Box(contentAlignment = Alignment.Center) {
        Canvas(Modifier.size(diameter)) {
            val r = size.minDimension / 2
            drawCircle(Brush.radialGradient(listOf(colors.primary.copy(alpha = .19f), colors.primary.copy(alpha = 0f)), radius = r))
            drawCircle(colors.primary.copy(alpha = .2f), r * .78f, style = Stroke(1.dp.toPx()))
            rotate(-28f) {
                drawOval(colors.primary.copy(alpha = .42f), Offset(0f, .61f * r), Size(2 * r, .78f * r), style = Stroke(1.dp.toPx()))
                drawCircle(colors.primary, r * .045f, Offset(2 * r, r))
                drawCircle(colors.tertiary, r * .065f, Offset(.2f * r, 1.234f * r))
            }
            drawCircle(colors.tertiary, r * .032f, Offset(.45f * r, .45f * r))
        }
        BrandMark(diameter * .45f)
    }
}
