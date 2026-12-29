package codes.noli.sniffreader.reader

import codes.noli.sniffreader.data.Amount
import codes.noli.sniffreader.data.ReadingFont
import codes.noli.sniffreader.data.TextSettings
import org.readium.r2.navigator.epub.EpubNavigatorFragment
import org.readium.r2.navigator.epub.EpubPreferences
import org.readium.r2.navigator.epub.css.FontStyle
import org.readium.r2.navigator.preferences.Color
import org.readium.r2.navigator.preferences.FontFamily
import org.readium.r2.navigator.preferences.TextAlign
import org.readium.r2.shared.ExperimentalReadiumApi

private val Literata = FontFamily("Literata")
private val Atkinson = FontFamily("Atkinson Hyperlegible Next")

/** Her text settings in Readium's terms. Line height and alignment only work with publisherStyles off. */
@OptIn(ExperimentalReadiumApi::class)
fun TextSettings.preferences() = EpubPreferences(
    fontFamily = when (font) { ReadingFont.LITERATA -> Literata; ReadingFont.ATKINSON -> Atkinson; ReadingFont.BOOK -> null },
    fontSize = scale,
    fontWeight = if (bold) 1.5 else null,
    lineHeight = when (spacing) { Amount.SMALL -> 1.2; Amount.MEDIUM -> 1.4; Amount.LARGE -> 1.7 },
    pageMargins = when (margins) { Amount.SMALL -> 0.6; Amount.MEDIUM -> 1.0; Amount.LARGE -> 1.6 },
    textAlign = if (justified) TextAlign.JUSTIFY else TextAlign.LEFT,
    publisherStyles = false,
    scroll = false,
    textColor = Color(0xFF000000.toInt()),
    backgroundColor = Color(0xFFFFFFFF.toInt()),
)

/** The fonts the page can use, from our own assets. */
@OptIn(ExperimentalReadiumApi::class)
fun pageFonts() = EpubNavigatorFragment.Configuration {
    servedAssets = listOf("fonts/.*")
    for ((family, file, weights) in listOf(Triple(Literata, "Literata%s_opsz_wght", 200..900), Triple(Atkinson, "AtkinsonHyperlegibleNext%s_wght", 200..800))) {
        addFontFamilyDeclaration(family) {
            addFontFace { addSource("fonts/${file.format("")}.ttf"); setFontStyle(FontStyle.NORMAL); setFontWeight(weights) }
            addFontFace { addSource("fonts/${file.format("-Italic")}.ttf"); setFontStyle(FontStyle.ITALIC); setFontWeight(weights) }
        }
    }
}
