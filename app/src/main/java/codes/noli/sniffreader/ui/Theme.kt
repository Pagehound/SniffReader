package codes.noli.sniffreader.ui

import androidx.compose.foundation.Indication
import androidx.compose.foundation.IndicationNodeFactory
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.foundation.text.selection.TextSelectionColors
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.node.DelegatableNode
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import codes.noli.sniffreader.R

/** Three inks, and a middle gray for the part of a waveform that's still to come. Light grays disappear on e-ink, so there are none. */
object Ink {
    val Black = Color(0xFF000000)
    val Gray = Color(0xFF4A4A4A)
    /** Halfway on a panel with 16 grays. Bars as thin as these look black in [Gray]. Never for words. */
    val Muted = Color(0xFF777777)
    val White = Color(0xFFFFFFFF)
}

object Dim {
    val stroke = 2.dp
    val touch = 56.dp
    val margin = 24.dp
}

@OptIn(ExperimentalTextApi::class)
private fun variable(res: Int, weight: Int) =
    Font(res, FontWeight(weight), variationSettings = FontVariation.Settings(FontVariation.weight(weight)))

private val Atkinson = FontFamily(variable(R.font.atkinson, 450), variable(R.font.atkinson, 700))
private val Literata = FontFamily(variable(R.font.literata, 600), variable(R.font.literata, 700))

/**
 * Atkinson for anything she operates, Literata for anything that names a book.
 * At a font scale of 0.85, 19 sp comes out at about 16 dp.
 */
object Type {
    val body = TextStyle(fontFamily = Atkinson, fontWeight = FontWeight(450), fontSize = 19.sp, lineHeight = 25.sp, color = Ink.Black)
    val strong = body.copy(fontWeight = FontWeight.Bold)
    val quiet = body.copy(color = Ink.Gray)
    val screen = TextStyle(fontFamily = Literata, fontWeight = FontWeight.Bold, fontSize = 38.sp, lineHeight = 44.sp, color = Ink.Black)
    val section = strong.copy(fontSize = 22.sp, lineHeight = 28.sp)
    val book = TextStyle(fontFamily = Literata, fontWeight = FontWeight(600), fontSize = 27.sp, lineHeight = 33.sp, color = Ink.Black)
    val tile = book.copy(fontSize = 19.sp, lineHeight = 24.sp)
    val numeral = TextStyle(fontFamily = Literata, fontWeight = FontWeight.Bold, fontSize = 92.sp, lineHeight = 84.sp, color = Ink.Black,
        lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.Both))
}

/** No ripple, no pressed state: each would be an extra e-ink refresh. */
private object NoIndication : IndicationNodeFactory {
    override fun create(interactionSource: InteractionSource): DelegatableNode = object : Modifier.Node() {}
    override fun equals(other: Any?) = other === this
    override fun hashCode() = 0
}

/** Keep the physical dp grid intact, even when the screen only fits two book covers. */
@Suppress("UNUSED_PARAMETER")
internal fun fit(density: Density, widthDp: Int): Density {
    val text = density.fontScale
    return Density(density.density, if (text >= 1) text * .85f else minOf(text, .85f))
}

/** [paper]: a white background. The reader leaves it out, because the page is below. */
@Composable
fun SrTheme(paper: Boolean = true, content: @Composable () -> Unit) {
    CompositionLocalProvider(
        LocalDensity provides fit(LocalDensity.current, LocalConfiguration.current.screenWidthDp),
        LocalIndication provides (NoIndication as Indication),
        LocalTextSelectionColors provides TextSelectionColors(Ink.Black, Color(0xFFBDBDBD)),
    ) {
        Box(if (paper) Modifier.fillMaxSize().background(Ink.White) else Modifier.fillMaxSize()) { content() }
    }
}
