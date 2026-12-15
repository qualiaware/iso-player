package cc.qualia.depthplay

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

val Ink = Color(0xFF0D1014)
val Card = Color(0xFF12161D)
val Line = Color(0xFF262C38)
val Chip = Color(0xFF1D222C)
val Accent = Color(0xFF7BD8F0)
val Dim = Color(0xFF9AA7B4)

enum class SeekLook { PILL, BLOCKS, HATCH, GLOW, ASCII, TICKS }

/** Button roles: how a control is drawn within a look. */
const val NORMAL = 0; const val PLAY = 1; const val GHOST = 2; const val DANGER = 3; const val ON = 4; const val OVERLAY = 5

/** One complete look: colours, but also how surfaces, buttons, the seek bar and the title strip are built. */
data class Skin(
    val name: String, val panel: Color, val border: Color, val radius: Dp, val btn: Color, val btnBorder: Color, val fg: Color,
    val btnRadius: Dp, val accent: Color, val accentFg: Color, val text: Color, val fill: Color,
    val font: FontFamily = FontFamily.Default, val fontScale: Float = 1f,
    val panelBrush: List<Color>? = null, val split: Boolean = false, val btnBrush: List<Color>? = null,
    val bevel: Boolean = false,        // raised and sunk edges, the Windows 9x way
    val hardShadow: Boolean = false,   // 1-bit outlines with a hard drop shadow
    val gloss: Boolean = false,        // glass highlight across the top half
    val scan: Boolean = false,         // CRT scanlines
    val invertOn: Boolean = false,     // selected things flip to inverse video
    val words: Boolean = false,        // buttons are bracketed words, not icons
    val well: Boolean = false,         // the time and seek row sits in a sunken display
    val wellColor: Color = Color(0xFF07090B),
    val topSeek: Boolean = false,      // seek bar runs along the top edge
    val seek: SeekLook = SeekLook.PILL,
    val titleBar: Int = 0,             // 0 none, 1 window caption, 2 striped, 3 tiny with meter, 4 plain text
    val title: Color? = null,
    val orb: Boolean = false,          // play is a glowing round button
    val danger: Color? = null, val dangerFg: Color = Color.White, val onColor: Color? = null,
)

private val VT = FontFamily(Font(R.font.vt323))
private val Silk = FontFamily(Font(R.font.silkscreen))

val Skins = listOf(
    Skin("Console strip", Card, Line, 36.dp, Chip, Color.Transparent, Color(0xFFE9EDF3), 50.dp, Accent, Ink, Color(0xFFC5CCD8), Accent,
        danger = Color(0xFF3A1F24), dangerFg = Color(0xFFFF9AA5), onColor = Color(0xFF2B3A55)),
    Skin("95 Charcoal", Color(0xFF2B2C30), Color(0xFF55575E), 0.dp, Color(0xFF2B2C30), Color.Transparent, Color(0xFFD7D9DE), 0.dp, Color(0xFF2B2C30), Color.White,
        Color(0xFFC9CCD3), Color(0xFF7F8794), bevel = true, well = true, seek = SeekLook.BLOCKS, titleBar = 1, title = Color(0xFF1B2238)),
    Skin("System 7", Color.Black, Color(0xFFD9D9D9), 0.dp, Color.Black, Color(0xFFD9D9D9), Color(0xFFD9D9D9), 8.dp, Color.Black, Color.White,
        Color(0xFFD9D9D9), Color(0xFFD9D9D9), hardShadow = true, invertOn = true, seek = SeekLook.HATCH, titleBar = 2, title = Color.Black),
    Skin("Vista Smoke", Color(0xE61B2329), Color(0x66FFFFFF), 12.dp, Color(0x14FFFFFF), Color(0x33FFFFFF), Color(0xFFDFE7EE), 6.dp, Color(0xFF2F5F76), Color.White,
        Color(0xFFB7C6D1), Color(0xFF8FD0E8), panelBrush = listOf(Color(0xE63A474F), Color(0xE61B2329), Color(0xE60E1317)), btnBrush = listOf(Color(0x30FFFFFF), Color(0x08FFFFFF)),
        gloss = true, orb = true, seek = SeekLook.GLOW),
    // green phosphor, scanlines and the VT323 type, but with icons on square outlined keys instead of bracketed words
    Skin("Terminal", Color.Black, Color(0xFF2F7A45), 0.dp, Color.Black, Color(0xFF2F7A45), Color(0xFF58C777), 2.dp, Color(0xFF58C777), Color.Black,
        Color(0xFF58C777), Color(0xFF58C777), font = VT, fontScale = 1.15f, scan = true, invertOn = true, seek = SeekLook.TICKS),
    Skin("Mini player", Color(0xFF1F2127), Color(0xFF4A4D57), 2.dp, Color(0xFF2F3138), Color.Transparent, Color(0xFFC8CCD6), 2.dp, Color(0xFF3A3D46), Color.White,
        Color(0xFF8FB8A6), Color(0xFF6F9A88), font = Silk, fontScale = 0.8f, panelBrush = listOf(Color(0xFF2A2C33), Color(0xFF191A1F)), bevel = true, well = true,
        wellColor = Color(0xFF0A0F0D), seek = SeekLook.TICKS, titleBar = 3, title = Color(0xFF14161A)),
    Skin("Black glass", Color(0xFF121416), Color(0xFF32373C), 14.dp, Color(0x12FFFFFF), Color(0x24FFFFFF), Color(0xFFD5DDE4), 6.dp, Color(0xFF2B6176), Color.White,
        Color(0xFF9FB0BB), Color(0xFF6FB6CF), panelBrush = listOf(Color(0xFF2A2E32), Color(0xFF121416), Color(0xFF050607), Color(0xFF0E1012)), split = true,
        btnBrush = listOf(Color(0x22FFFFFF), Color(0x05FFFFFF)), topSeek = true, orb = true, seek = SeekLook.GLOW),
    Skin("Glass taskbar", Color(0xD9182A33), Color(0x80BEE1F0), 8.dp, Color(0x22FFFFFF), Color(0x40FFFFFF), Color(0xFFE3EDF2), 4.dp, Color(0x33FFFFFF), Color.White,
        Color(0xFFC4D3DB), Color(0xFF6CBF5E), panelBrush = listOf(Color(0xD92E5060), Color(0xD9122028)), btnBrush = listOf(Color(0x38FFFFFF), Color(0x0AFFFFFF), Color(0x22000000)),
        gloss = true, seek = SeekLook.BLOCKS, wellColor = Color(0x80000000), titleBar = 4),
)
val TimelineSkin = Skin("Timeline", Color(0xFF050607), Color(0xFF2A2E35), 12.dp, Color(0xFF14171B), Color(0xFF2A2E35), Color(0xFFE9EDF3), 6.dp, Color(0xFFE9EDF3), Color.Black,
    Color(0xFFAAB3C0), Color(0xFFE9EDF3), font = FontFamily.Monospace)
fun skinFor(style: Int): Skin = when (style) { 0 -> Skins[0]; 1 -> TimelineSkin; else -> Skins.getOrElse(style - 1) { Skins[0] } }

fun DrawScope.bevel(sunk: Boolean) {
    val light = Color(0x70FFFFFF); val dark = Color(0xC0000000)
    val a = if (sunk) dark else light; val b = if (sunk) light else dark; val w = 2.dp.toPx()
    drawRect(a, Offset.Zero, Size(size.width, w)); drawRect(a, Offset.Zero, Size(w, size.height))
    drawRect(b, Offset(0f, size.height - w), Size(size.width, w)); drawRect(b, Offset(size.width - w, 0f), Size(w, size.height))
}

/** Background of a bar, drawer or page. */
fun Modifier.skinPanel(k: Skin, round: Dp = k.radius): Modifier = drawBehind {
    val cr = CornerRadius(round.toPx())
    val b = k.panelBrush
    val brush = if (b == null) null else if (k.split) Brush.verticalGradient(0f to b[0], 0.49f to b[1], 0.5f to b[2], 1f to b[3]) else Brush.verticalGradient(b)
    if (brush != null) drawRoundRect(brush, cornerRadius = cr) else drawRoundRect(k.panel, cornerRadius = cr)
    if (k.gloss) drawRoundRect(Brush.verticalGradient(listOf(Color(0x30FFFFFF), Color(0x05FFFFFF)), endY = size.height * 0.45f), size = Size(size.width, size.height * 0.45f), cornerRadius = cr)
    if (k.scan) { var y = 0f; while (y < size.height) { drawRect(Color(0x1458C777), Offset(0f, y), Size(size.width, 1.5f)); y += 4f } }
    if (k.bevel) bevel(false) else drawRoundRect(k.border, cornerRadius = cr, style = Stroke(1.dp.toPx()))
}

/** A sunken display, for readouts. */
fun Modifier.skinWell(k: Skin): Modifier = drawBehind { drawRect(k.wellColor); bevel(true) }

/** The face of a button. */
fun Modifier.skinFace(k: Skin, role: Int, circle: Boolean, hot: Boolean = false): Modifier = drawBehind {
    val r = if (circle) size.minDimension / 2f else k.btnRadius.toPx()
    val cr = CornerRadius(r)
    if (role == GHOST) { if (hot) { drawRoundRect(Color(0x22FFFFFF), cornerRadius = cr); drawRoundRect(k.fill, cornerRadius = cr, style = Stroke(1.5.dp.toPx())) }; return@drawBehind }
    // glass looks light up from behind when the pointer is on them
    if (hot && (k.gloss || k.orb) && role != OVERLAY) { val o = 4.dp.toPx(); drawRoundRect(k.fill.copy(alpha = 0.30f), Offset(-o, -o), Size(size.width + 2 * o, size.height + 2 * o), CornerRadius(r + o)) }
    if (k.hardShadow && role != OVERLAY) drawRoundRect(k.btnBorder, Offset(3.dp.toPx(), 3.dp.toPx()), size, cr)
    val solid = when (role) {
        OVERLAY -> Color(0xB0000000)
        ON -> if (k.invertOn) k.fill else k.onColor ?: k.btn
        else -> if (hot && k.hardShadow) k.fill           // 1-bit looks flip to inverse under the pointer, whatever the button
                else when (role) { PLAY -> k.accent; DANGER -> k.danger ?: k.btn; else -> k.btn }
    }
    val br = if (role == NORMAL || (role == ON && !k.invertOn) || (role == DANGER && k.danger == null)) k.btnBrush else null
    if (br != null) drawRoundRect(Brush.verticalGradient(br), cornerRadius = cr) else drawRoundRect(solid, cornerRadius = cr)
    if (role == PLAY && k.orb) {
        drawCircle(k.fill.copy(alpha = 0.22f), radius = size.minDimension * 0.62f)                         // glow
        drawCircle(Brush.radialGradient(listOf(k.fill, k.accent, Color(0xFF05090C)), center = Offset(size.width / 2f, size.height * 0.85f), radius = size.width * 0.8f))
        drawCircle(k.fill, style = Stroke(1.5.dp.toPx()))
    }
    if (k.gloss && role != OVERLAY) drawRoundRect(Color(0x1CFFFFFF), size = Size(size.width, size.height / 2f), cornerRadius = cr)
    if (hot && !k.hardShadow) {
        drawRoundRect(Color(0x1EFFFFFF), cornerRadius = cr)
        if (k.bevel) {   // the dotted focus box of old dialogs
            val i = 5.dp.toPx(); val dash = androidx.compose.ui.graphics.PathEffect.dashPathEffect(floatArrayOf(3f, 3f))
            drawRect(k.fg, Offset(i, i), Size(size.width - 2 * i, size.height - 2 * i), style = Stroke(1.dp.toPx(), pathEffect = dash))
        } else drawRoundRect(k.fill, cornerRadius = cr, style = Stroke(2.dp.toPx()))
    }
    if (k.bevel) bevel(role == ON)
    else {
        val c = if (role == ON && !k.invertOn && k.onColor == null) k.fill else k.btnBorder
        if (c.alpha > 0f) drawRoundRect(c, cornerRadius = cr, style = Stroke((if (role == ON) 2 else 1).dp.toPx()))
    }
    if (k.hardShadow && role == PLAY) {   // the heavy ring of a default button
        val o = 4.dp.toPx()
        drawRoundRect(k.fg, Offset(-o, -o), Size(size.width + 2 * o, size.height + 2 * o), CornerRadius(r + o), style = Stroke(2.5.dp.toPx()))
    }
}

/** How tall the seek track is drawn for a look; PILL and GLOW grow under the pointer. */
fun seekHeight(k: Skin, active: Boolean): Dp = when (k.seek) {
    // every look thickens under the pointer, so it's plain the bar is ready to take a pinch
    SeekLook.PILL -> if (active) 14.dp else 6.dp
    SeekLook.GLOW -> if (active) 11.dp else 5.dp
    SeekLook.BLOCKS -> if (active) 26.dp else 20.dp; SeekLook.HATCH -> if (active) 24.dp else 16.dp; SeekLook.TICKS -> if (active) 22.dp else 14.dp; SeekLook.ASCII -> 24.dp
}

fun DrawScope.drawSeek(k: Skin, shown: Float) {
    val w = size.width; val h = size.height; val x1 = w * shown.coerceIn(0f, 1f)
    when (k.seek) {
        SeekLook.PILL -> {
            val cr = CornerRadius(h / 2f)
            drawRoundRect(Color(0xFF2A303C), cornerRadius = cr); drawRoundRect(k.fill, size = Size(x1, h), cornerRadius = cr)
        }
        SeekLook.BLOCKS -> {
            drawRect(k.wellColor); bevel(true)
            val pad = 4.dp.toPx(); val bw = 11.dp.toPx(); val gap = 3.dp.toPx(); var x = pad
            while (x + bw <= x1) { drawRect(k.fill, Offset(x, pad), Size(bw, h - 2 * pad)); drawRect(Color(0x40FFFFFF), Offset(x, pad), Size(bw, (h - 2 * pad) / 3f)); x += bw + gap }
        }
        SeekLook.HATCH -> {
            clipRect(right = x1) { var x = -h; while (x < w) { drawLine(k.fill, Offset(x, h), Offset(x + h, 0f), 1.5.dp.toPx()); x += 5.dp.toPx() } }
            drawRect(k.fg, style = Stroke(1.5.dp.toPx()))
            drawLine(k.fg, Offset(x1, 0f), Offset(x1, h), 1.5.dp.toPx())
        }
        SeekLook.GLOW -> {
            drawRect(Color(0x99000000)); drawRect(Color(0x24FFFFFF), style = Stroke(1f))
            drawRect(k.fill.copy(alpha = 0.22f), Offset(0f, -h * 0.8f), Size(x1, h * 2.6f))
            drawRect(Brush.horizontalGradient(listOf(k.accent, k.fill), endX = x1.coerceAtLeast(1f)), size = Size(x1, h))
            drawCircle(Color.White, h * 0.9f, Offset(x1, h / 2f))
        }
        SeekLook.TICKS -> {
            val step = 5.dp.toPx(); var x = 0f
            while (x < w) { drawRect(if (x <= x1) k.fill else k.fill.copy(alpha = 0.18f), Offset(x, 0f), Size(step * 0.55f, h)); x += step }
        }
        SeekLook.ASCII -> { }
    }
}

/** The strip across the top of a window, where a look has one. */
/** [status]: the time, battery and when the film ends, small, at the right (blank: none). */
@Composable
private fun StatusText(k: Skin, status: String, color: Color = k.text) {
    if (status.isNotBlank()) Text(status, fontSize = 11.sp * k.fontScale.coerceAtMost(1.15f), color = color.copy(alpha = 0.75f), fontFamily = k.font, maxLines = 1)
}

@Composable
fun TitleBar(k: Skin, right: String, status: String = "", corner: Dp = 0.dp) {
    // The strip runs the full width and the panel is clipped to the window's rounded corners, so its stripes and colour meet the
    // curved edge. What sits on it (the close box, the words, the buttons) moves in far enough to clear the curve.
    val inset = corner * 0.55f
    when (k.titleBar) {
        1 -> Row(Modifier.fillMaxWidth().padding(3.dp).background(Brush.horizontalGradient(listOf(k.title ?: k.panel, Color(0xFF3A4468)))).padding(horizontal = maxOf(8.dp, inset), vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("ISO Player" + if (right.isNotBlank()) " - $right" else "", Modifier.weight(1f), fontSize = 13.sp, fontWeight = FontWeight.Bold, color = Color.White, maxLines = 1)
            StatusText(k, status, Color.White); if (status.isNotBlank()) Spacer(Modifier.width(8.dp))
            listOf("_", "□", "×").forEach { s ->
                Box(Modifier.padding(start = 3.dp).size(18.dp).drawBehind { drawRect(k.btn); bevel(false) }, contentAlignment = Alignment.Center) { Text(s, fontSize = 11.sp, fontWeight = FontWeight.Bold, color = k.fg) }
            }
        }
        2 -> Box(Modifier.fillMaxWidth().height(24.dp).drawBehind {
            val ends = if (corner > 0.dp) 0f else 6.dp.toPx()
            var y = 5.dp.toPx(); while (y < size.height - 4.dp.toPx()) { drawLine(k.fg, Offset(ends, y), Offset(size.width - ends, y), 1.dp.toPx()); y += 3.dp.toPx() }
            drawLine(k.fg, Offset(0f, size.height), Offset(size.width, size.height), 1.5.dp.toPx())
        }) {
            // the close box sits on the stripes with a little panel colour around it, as on the old Mac
            Box(Modifier.align(Alignment.CenterStart).padding(start = maxOf(14.dp, inset + 4.dp)).background(k.panel).padding(horizontal = 3.dp)) {
                Box(Modifier.size(13.dp).background(k.panel).drawBehind { drawRect(k.fg, style = Stroke(1.5.dp.toPx())) })
            }
            if (status.isNotBlank()) Box(Modifier.align(Alignment.CenterEnd).padding(end = maxOf(10.dp, inset)).background(k.panel).padding(horizontal = 8.dp)) { StatusText(k, status, k.fg) }
            Text(if (right.isNotBlank()) right else "ISO Player", Modifier.align(Alignment.Center).background(k.panel).padding(horizontal = 12.dp), fontSize = 13.sp, fontWeight = FontWeight.Bold, color = k.fg, maxLines = 1)
        }
        3 -> Row(Modifier.fillMaxWidth().background(k.title ?: k.panel).padding(horizontal = maxOf(10.dp, inset), vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("ISO PLAYER", fontSize = 10.sp, color = k.text, fontFamily = k.font)
            Spacer(Modifier.weight(1f))
            StatusText(k, status); if (status.isNotBlank()) Spacer(Modifier.width(10.dp))
            Canvas(Modifier.size(54.dp, 12.dp)) {
                listOf(0.5f, 0.8f, 1f, 0.65f, 0.9f, 0.4f, 0.7f, 0.3f).forEachIndexed { i, v -> drawRect(k.fill, Offset(i * size.width / 8f, size.height * (1 - v)), Size(size.width / 8f - 2f, size.height * v)) }
            }
        }
        4 -> Row(Modifier.fillMaxWidth().padding(start = maxOf(16.dp, inset), end = maxOf(16.dp, inset), top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("ISO Player", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = Color.White)
            Spacer(Modifier.width(12.dp)); Text(right, Modifier.weight(1f), fontSize = 13.sp, color = k.text, maxLines = 1)
            StatusText(k, status)
        }
        // no title strip: just the status, small, at the top right
        else -> if (status.isNotBlank()) Row(Modifier.fillMaxWidth().padding(start = 24.dp, end = maxOf(28.dp, inset), top = 7.dp)) { Spacer(Modifier.weight(1f)); StatusText(k, status) }
    }
}

/** Short command words for looks that use text in place of icons. */
fun wordFor(label: String, playing: Boolean): String = when {
    label.startsWith("Play") -> if (playing) "PAUSE" else "PLAY"
    label.startsWith("Recenter") -> "CTR"; label.startsWith("Curve") -> "CRV"; label.startsWith("Follow") -> "FLW"; label.startsWith("Lock") -> "LCK"
    label.startsWith("Previous") -> "|<"; label.startsWith("Next") -> ">|"; label.startsWith("Audio") -> "TRK"; label.startsWith("Subtitles") -> "SUB"
    label.startsWith("Screen") -> "SCR"; label.startsWith("More") -> "OPT"; label.startsWith("Dim") -> "DIM"; label.startsWith("Volume") -> "VOL"; label.startsWith("Reset") -> "RST"; label.startsWith("Close") -> "QUIT"; label.startsWith("Settings") -> "SET"; label.startsWith("Network") -> "NET"; label.startsWith("Add") -> "+DIR"
    label.startsWith("List") -> "LIST"; label.startsWith("Gallery") -> "GRID"; label.startsWith("Details") -> "?"; label.startsWith("Back") -> "<-"
    else -> label.take(4).uppercase()
}
