package app.ghostly.ui.components

import androidx.compose.ui.graphics.Color

internal enum class PlateDepth { CARD, STRONG, INSET, SHEET }

/** Static optical stops, not a sampled backdrop. No renderer-specific blur, extra frame clock or layer. */
internal class SmokedPlate(
    val top: Color, val body: Color, val foot: Color,
    val rimTop: Color, val rimSide: Color, val rimFoot: Color,
)

private fun material(lit: Boolean, depth: PlateDepth): SmokedPlate {
    val inset = depth == PlateDepth.INSET
    val top = when {
        inset -> if (lit) Color(0xFF211F2A) else Color(0xFF202127)
        lit -> Color(0xFF22232B)
        else -> Color(0xFF20232A)
    }
    val body = if (lit) Color(0xFF0F0D18) else Color(0xFF0B0E17)
    val foot = if (lit) Color(0xFF110F1A) else Color(0xFF101218)
    val a = when (depth) {
        PlateDepth.CARD -> Triple(.86f, .755f, .81f)
        PlateDepth.STRONG -> Triple(.87f, .755f, .83f)
        PlateDepth.INSET -> Triple(.90f, .81f, .88f)
        PlateDepth.SHEET -> Triple(.96f, .91f, .96f)
    }
    val ice = if (lit) Color(0xFFE0DEED) else Color(0xFFDCE3EB)
    return SmokedPlate(top.copy(alpha = a.first), body.copy(alpha = a.second), foot.copy(alpha = a.third),
        ice.copy(alpha = if (inset) .13f else .31f), ice.copy(alpha = .065f), ice.copy(alpha = .105f))
}

private val greyGlass = PlateDepth.entries.map { material(false, it) }
private val violetGlass = PlateDepth.entries.map { material(true, it) }
internal fun smokedPlate(lit: Boolean, depth: PlateDepth): SmokedPlate =
    (if (lit) violetGlass else greyGlass)[depth.ordinal]
