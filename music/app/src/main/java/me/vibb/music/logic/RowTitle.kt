package me.vibb.music.logic

/** The separators a publisher puts between a series name and an episode's own title ("Serie - Tittel", "Serie: Tittel"). */
private const val SEPARATORS = "-–—:|·"

/**
 * The title a list row shows (display only; the player, notifications, the launcher and Sonos keep the full one).
 * Only a title that repeats its entry's name as a prefix, "<name> <separator> <own title>" ("Serie - Tittel",
 * "Serie: Tittel"), loses that prefix, so the part that tells the episodes apart isn't cut off on a narrow screen. A
 * title that merely starts with the name ("Kokosbananas og hemmeligheten", "Serie 3", "Ole-Bole") is the episode's own
 * title and stays whole (the owner, 2026-11-30). The full title also stays when the name is blank, the title doesn't
 * start with it (case aside), or nothing with a letter or digit would remain.
 */
fun rowTitle(title: String, entryName: String): String {
    val name = entryName.trim()
    val full = title.trim()
    if (name.isEmpty() || !full.startsWith(name, ignoreCase = true)) return title
    // optional space, one separator, then space: "Serie - Tittel", "Serie: Tittel"; never "Ole-Bole" or "Serie og ..."
    val rest = full.substring(name.length).trimStart()
    if (rest.length < 2 || rest[0] !in SEPARATORS || !rest[1].isWhitespace()) return title
    val tail = rest.substring(1).trim()
    return if (tail.any { it.isLetterOrDigit() }) tail else title
}
