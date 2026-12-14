package com.kidslauncher.mdm.ui

import com.kidslauncher.mdm.server.CachedPolicy

/*
 * Design 157 D5/D8 (docs/design/157-screen-rotation.md at the monorepo root): Advanced's "Alltid stående" keeps Home
 * upright - pure, tested in HomeOrientationTest; HomeActivity maps it to ActivityInfo's constants.
 */

/** How Home asks for its orientation. */
enum class HomeOrientation {
    /** The phone's natural orientation whatever auto-rotate says (`SCREEN_ORIENTATION_NOSENSOR`). */
    NATURAL,

    /** No request of its own: Home follows the kid's auto-rotate (`SCREEN_ORIENTATION_UNSPECIFIED`). */
    FOLLOW,
}

/** The rule is cosmetic (D8): only an accepted policy that turns the switch off lets Home follow; no policy, an
 * unreadable one or a missing key keeps it upright, the default. */
fun homeOrientation(cached: CachedPolicy): HomeOrientation {
    val portrait = (cached as? CachedPolicy.Ok)?.policy?.launcherUi?.homePortrait ?: true
    return if (portrait) HomeOrientation.NATURAL else HomeOrientation.FOLLOW
}
