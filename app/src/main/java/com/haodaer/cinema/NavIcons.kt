package com.haodaer.cinema

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp

/**
 * v0.14.3: self-drawn bottom-navigation icon set. The Material
 * defaults read as stock grey glyphs; these are flat, rounded,
 * single-silhouette shapes drawn on the same 24dp grid, meant to be
 * tinted per tab (CinemaRoot gives every tab its own fixed color —
 * selected full color, unselected the same hue at low alpha), so the
 * paths themselves are plain black silhouettes and the tint does all
 * the coloring. Holes (film sprockets, TV screen, clock hands) are
 * real geometry via EvenOdd fill, since a tint color-filter would
 * paint over any "background-colored" detail.
 */

val NavIconHome: ImageVector by lazy {
    ImageVector.Builder("NavHome", 24.dp, 24.dp, 24f, 24f).apply {
        path(fill = SolidColor(Color.Black)) {
            // House silhouette; the door is a notch cut out of the
            // bottom edge (the boundary detours up around it).
            moveTo(12f, 3f)
            lineTo(2.6f, 11f)
            lineTo(4.8f, 12.7f)
            lineTo(6.4f, 11.5f)
            lineTo(6.4f, 20f)
            lineTo(9.9f, 20f)
            lineTo(9.9f, 14.6f)
            lineTo(14.1f, 14.6f)
            lineTo(14.1f, 20f)
            lineTo(17.6f, 20f)
            lineTo(17.6f, 11.5f)
            lineTo(19.2f, 12.7f)
            lineTo(21.4f, 11f)
            close()
        }
    }.build()
}

val NavIconFilm: ImageVector by lazy {
    ImageVector.Builder("NavFilm", 24.dp, 24.dp, 24f, 24f).apply {
        path(fill = SolidColor(Color.Black), pathFillType = PathFillType.EvenOdd) {
            // Film strip: rounded outer frame, sprocket holes punched
            // down both edges.
            moveTo(6.5f, 3f)
            lineTo(17.5f, 3f)
            quadTo(20f, 3f, 20f, 5.5f)
            lineTo(20f, 18.5f)
            quadTo(20f, 21f, 17.5f, 21f)
            lineTo(6.5f, 21f)
            quadTo(4f, 21f, 4f, 18.5f)
            lineTo(4f, 5.5f)
            quadTo(4f, 3f, 6.5f, 3f)
            close()
            for (y in listOf(5.2f, 9.4f, 13.6f, 17.8f)) {
                moveTo(5.3f, y)
                lineTo(7.1f, y)
                lineTo(7.1f, y - 2f)
                lineTo(5.3f, y - 2f)
                close()
                moveTo(16.9f, y)
                lineTo(18.7f, y)
                lineTo(18.7f, y - 2f)
                lineTo(16.9f, y - 2f)
                close()
            }
            // Two frame windows in the middle band.
            moveTo(9.3f, 5.4f)
            lineTo(14.7f, 5.4f)
            lineTo(14.7f, 10.8f)
            lineTo(9.3f, 10.8f)
            close()
            moveTo(9.3f, 13.2f)
            lineTo(14.7f, 13.2f)
            lineTo(14.7f, 18.6f)
            lineTo(9.3f, 18.6f)
            close()
        }
    }.build()
}

val NavIconTv: ImageVector by lazy {
    ImageVector.Builder("NavTv", 24.dp, 24.dp, 24f, 24f).apply {
        path(fill = SolidColor(Color.Black)) {
            // Antennae.
            moveTo(11.6f, 5.9f)
            lineTo(6.2f, 1.9f)
            lineTo(7.2f, 1f)
            lineTo(12.3f, 5f)
            close()
            moveTo(12.4f, 5.9f)
            lineTo(17.8f, 1.9f)
            lineTo(16.8f, 1f)
            lineTo(11.7f, 5f)
            close()
            // Stand.
            moveTo(8.8f, 21f)
            lineTo(15.2f, 21f)
            lineTo(14.3f, 18.4f)
            lineTo(9.7f, 18.4f)
            close()
        }
        path(fill = SolidColor(Color.Black), pathFillType = PathFillType.EvenOdd) {
            // Screen: rounded frame with the glass punched out.
            moveTo(5.2f, 6f)
            lineTo(18.8f, 6f)
            quadTo(21f, 6f, 21f, 8.2f)
            lineTo(21f, 16.2f)
            quadTo(21f, 18.4f, 18.8f, 18.4f)
            lineTo(5.2f, 18.4f)
            quadTo(3f, 18.4f, 3f, 16.2f)
            lineTo(3f, 8.2f)
            quadTo(3f, 6f, 5.2f, 6f)
            close()
            moveTo(5.4f, 8.4f)
            lineTo(18.6f, 8.4f)
            lineTo(18.6f, 16f)
            lineTo(5.4f, 16f)
            close()
        }
    }.build()
}

val NavIconClock: ImageVector by lazy {
    ImageVector.Builder("NavClock", 24.dp, 24.dp, 24f, 24f).apply {
        path(fill = SolidColor(Color.Black), pathFillType = PathFillType.EvenOdd) {
            // Disc (cubic-approximated circle) with the two hands
            // punched out as holes.
            moveTo(12f, 3.5f)
            curveTo(16.69f, 3.5f, 20.5f, 7.31f, 20.5f, 12f)
            curveTo(20.5f, 16.69f, 16.69f, 20.5f, 12f, 20.5f)
            curveTo(7.31f, 20.5f, 3.5f, 16.69f, 3.5f, 12f)
            curveTo(3.5f, 7.31f, 7.31f, 3.5f, 12f, 3.5f)
            close()
            // Hour hand (up).
            moveTo(11.1f, 7.2f)
            lineTo(12.9f, 7.2f)
            lineTo(12.9f, 12f)
            lineTo(11.1f, 12f)
            close()
            // Minute hand (right).
            moveTo(12f, 11.1f)
            lineTo(16.8f, 11.1f)
            lineTo(16.8f, 12.9f)
            lineTo(12f, 12.9f)
            close()
        }
    }.build()
}

val NavIconStar: ImageVector by lazy {
    ImageVector.Builder("NavStar", 24.dp, 24.dp, 24f, 24f).apply {
        path(fill = SolidColor(Color.Black)) {
            moveTo(12f, 2.5f)
            lineTo(14.29f, 8.85f)
            lineTo(21.04f, 9.06f)
            lineTo(15.71f, 13.21f)
            lineTo(17.59f, 19.69f)
            lineTo(12f, 15.9f)
            lineTo(6.41f, 19.69f)
            lineTo(8.29f, 13.21f)
            lineTo(2.96f, 9.06f)
            lineTo(9.71f, 8.85f)
            close()
        }
    }.build()
}

val NavIconPerson: ImageVector by lazy {
    ImageVector.Builder("NavPerson", 24.dp, 24.dp, 24f, 24f).apply {
        path(fill = SolidColor(Color.Black)) {
            // Head (cubic-approximated circle).
            moveTo(12f, 3.4f)
            curveTo(14.1f, 3.4f, 15.8f, 5.1f, 15.8f, 7.2f)
            curveTo(15.8f, 9.3f, 14.1f, 11f, 12f, 11f)
            curveTo(9.9f, 11f, 8.2f, 9.3f, 8.2f, 7.2f)
            curveTo(8.2f, 5.1f, 9.9f, 3.4f, 12f, 3.4f)
            close()
            // Shoulders.
            moveTo(4.6f, 20.6f)
            curveTo(4.6f, 15.9f, 7.9f, 13.7f, 12f, 13.7f)
            curveTo(16.1f, 13.7f, 19.4f, 15.9f, 19.4f, 20.6f)
            close()
        }
    }.build()
}
