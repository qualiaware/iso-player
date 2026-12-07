package cc.qualia.depthplay

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.unit.dp

/** The handful of line icons the app uses, built from path strings so there is no icon library to ship. */
object Ic {
    private fun make(d: String, filled: Boolean = false): ImageVector =
        ImageVector.Builder(defaultWidth = 24.dp, defaultHeight = 24.dp, viewportWidth = 24f, viewportHeight = 24f).addPath(
            pathData = PathParser().parsePathString(d).toNodes(),
            fill = if (filled) SolidColor(Color.White) else null,
            stroke = if (filled) null else SolidColor(Color.White),
            strokeLineWidth = 1.7f, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round,
        ).build()

    val play = make("M8 5l11 7-11 7z", true)
    val pause = make("M7 5h3.5v14H7zM13.5 5H17v14h-3.5z", true)
    val prev = make("M6 5v14M19 5l-10 7 10 7z")
    val next = make("M18 5v14M5 5l10 7-10 7z")
    val center = make("M12 8.8a3.2 3.2 0 1 0 0 6.4a3.2 3.2 0 1 0 0-6.4zM12 2v4M12 18v4M2 12h4M18 12h4")
    val curve = make("M3 7c6 4 12 4 18 0M3 17c6-4 12-4 18 0M3 7v10M21 7v10")
    val lock = make("M7 11h10a2 2 0 0 1 2 2v5a2 2 0 0 1-2 2H7a2 2 0 0 1-2-2v-5a2 2 0 0 1 2-2zM8 11V8a4 4 0 0 1 8 0v3")
    val volume = make("M4 9h3l5-4v14l-5-4H4zM16 9a4 4 0 0 1 0 6M18.5 6.5a8 8 0 0 1 0 11")
    val resetView = make("M4 12a8 8 0 1 0 2.6-5.9M4 4v4.5h4.5M12 9.5a2.5 2.5 0 1 0 0 5a2.5 2.5 0 1 0 0-5z")
    val audioOld = make("M4 9h3l5-4v14l-5-4H4zM16 9a4 4 0 0 1 0 6M18.5 6.5a8 8 0 0 1 0 11")
    val audio = make("M5.5 5h13a2.5 2.5 0 0 1 2.5 2.5v9a2.5 2.5 0 0 1-2.5 2.5h-13A2.5 2.5 0 0 1 3 16.5v-9A2.5 2.5 0 0 1 5.5 5zM7 11v2M9.5 9v6M12 10.5v3M14.5 8.5v7M17 11v2")
    val subs = make("M5.5 5h13a2.5 2.5 0 0 1 2.5 2.5v9a2.5 2.5 0 0 1-2.5 2.5h-13A2.5 2.5 0 0 1 3 16.5v-9A2.5 2.5 0 0 1 5.5 5zM7 13h5M14 13h3M7 16h3M12 16h5")
    val screen = make("M4.5 5h15A1.5 1.5 0 0 1 21 6.5v9a1.5 1.5 0 0 1-1.5 1.5h-15A1.5 1.5 0 0 1 3 15.5v-9A1.5 1.5 0 0 1 4.5 5zM8 21h8")
    val gear = make("M12 9a3 3 0 1 0 0 6a3 3 0 1 0 0-6zM19.4 15a1.65 1.65 0 0 0 .33 1.82l.06.06a2 2 0 0 1 0 2.83 2 2 0 0 1-2.83 0l-.06-.06a1.65 1.65 0 0 0-1.82-.33 1.65 1.65 0 0 0-1 1.51V21a2 2 0 0 1-2 2 2 2 0 0 1-2-2v-.09A1.65 1.65 0 0 0 9 19.4a1.65 1.65 0 0 0-1.82.33l-.06.06a2 2 0 0 1-2.83 0 2 2 0 0 1 0-2.83l.06-.06a1.65 1.65 0 0 0 .33-1.82 1.65 1.65 0 0 0-1.51-1H3a2 2 0 0 1-2-2 2 2 0 0 1 2-2h.09A1.65 1.65 0 0 0 4.6 9a1.65 1.65 0 0 0-.33-1.82l-.06-.06a2 2 0 0 1 0-2.83 2 2 0 0 1 2.83 0l.06.06a1.65 1.65 0 0 0 1.82.33H9a1.65 1.65 0 0 0 1-1.51V3a2 2 0 0 1 2-2 2 2 0 0 1 2 2v.09a1.65 1.65 0 0 0 1 1.51 1.65 1.65 0 0 0 1.82-.33l.06-.06a2 2 0 0 1 2.83 0 2 2 0 0 1 0 2.83l-.06.06a1.65 1.65 0 0 0-.33 1.82V9a1.65 1.65 0 0 0 1.51 1H21a2 2 0 0 1 2 2 2 2 0 0 1-2 2h-.09a1.65 1.65 0 0 0-1.51 1z")
    val close = make("M6 6l12 12M18 6L6 18")
    val follow = make("M2 12s4-7 10-7 10 7 10 7-4 7-10 7S2 12 2 12zM12 9a3 3 0 1 0 0 6a3 3 0 1 0 0-6z")
    val list = make("M4 6h16M4 12h16M4 18h16")
    val grid = make("M4 4h6v6H4zM14 4h6v6h-6zM4 14h6v6H4zM14 14h6v6h-6z")
    val dim = make("M12 3a9 9 0 1 0 0 18a9 9 0 1 0 0-18zM12 3v18M12 7h7.5M12 12h9M12 17h7.5")
    val screenGear = make("M12 17H4.5A1.5 1.5 0 0 1 3 15.5v-9A1.5 1.5 0 0 1 4.5 5h15A1.5 1.5 0 0 1 21 6.5V10M7 21h5M18 14.5a2.5 2.5 0 1 0 0 5a2.5 2.5 0 1 0 0-5zM20.17 18.25L21.81 19.20M18.00 19.50L18.00 21.40M15.83 18.25L14.19 19.20M15.83 15.75L14.19 14.80M18.00 14.50L18.00 12.60M20.17 15.75L21.81 14.80")
    val info = make("M12 3a9 9 0 1 0 0 18a9 9 0 1 0 0-18zM12 11v6M12 7.5v.5")
    val network = make("M4 4h16v10H4zM12 14v4M5 20h14M8 18h8")
    val folder = make("M3 7a2 2 0 0 1 2-2h4l2 2h8a2 2 0 0 1 2 2v8a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2zM12 11v5M9.5 13.5h5")
    val back = make("M15 5l-7 7 7 7")
    val search = make("M10.5 4a6.5 6.5 0 1 0 0 13a6.5 6.5 0 1 0 0-13zM15.5 15.5L20 20")
    val update = make("M20 12a8 8 0 1 1-2.34-5.66M20 4v4.5h-4.5M12 8v6M9.5 11.5L12 14l2.5-2.5")
    val sortDown = make("M12 4v16M6 14l6 6 6-6")
    val sortUp = make("M12 20V4M6 10l6-6 6 6")
    val chevronDown = make("M7 10l5 5 5-5")
    val downloaded = make("M12 3.5a8.5 8.5 0 1 0 0 17a8.5 8.5 0 1 0 0-17zM8.2 12.3l2.6 2.6L15.9 9.6")
    val download = make("M12 4v11M7 10.5l5 5 5-5M5 20h14")
    val filter = make("M4 5h16l-6 7.5V19l-4-2v-4.5z")
}
