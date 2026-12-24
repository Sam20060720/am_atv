package dev.amatv.ui.classic

import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Original AM for TV card geometry, shared by classic shelves and collection grids. */
internal object ClassicBrowseVisuals {
    val CardWidth = 168.dp
    val CardHeight = 220.dp
    val CardRadius = 14.dp
    val CardTitleSize = 15.sp
    val CardSubtitleSize = 13.sp
    val CardLift = 2.dp
    const val CardFocusScale = 1.035f
    val ShowcaseWidth = 210.dp
    /** Square, like the covers it shows: a shorter band crops their baked-in logos and text. */
    val ShowcaseArtworkHeight = ShowcaseWidth
    val ShowcaseCaptionHeight = 60.dp
    val ShowcaseEyebrowHeight = 24.dp
    val ShowcaseCardHeight = ShowcaseArtworkHeight + ShowcaseCaptionHeight
    val ShowcaseHeight = ShowcaseEyebrowHeight + ShowcaseCardHeight
    val ShowcaseRadius = 14.dp
    const val ShowcaseFocusScale = 1.03f
}
