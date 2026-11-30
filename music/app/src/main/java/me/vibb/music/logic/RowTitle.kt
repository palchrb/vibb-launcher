package me.vibb.music.logic

/** What may sit between a series name and the part of an episode title that tells it apart. */
private const val SEPARATORS = "-–—:,.|·/"

/**
 * The title a list row shows (display only; the player, notifications, the launcher and Sonos keep the full one):
 * an episode title that starts with its entry's name ("Kokosbananas 3: Tittel" in "Kokosbananas") loses that name and
 * the separator after it ("3: Tittel"), so the part that tells the episodes apart isn't cut off on a narrow screen.
 * The full title stays when the name is blank, the title doesn't start with it (case aside), the name isn't followed by whitespace
 * or a separator ("Kokos" in "Kokosbananas 3", "Pippi" in "Pippi's eventyr"), or nothing with a letter or digit would remain.
 */
fun rowTitle(title: String, entryName: String): String {
    val name = entryName.trim()
    val full = title.trim()
    if (name.isEmpty() || !full.startsWith(name, ignoreCase = true)) return title
    val rest = full.substring(name.length)
    // the name must end at a word: whitespace or a separator follows (not "Kokos" in "Kokosbananas", not "Pippi" in "Pippi's")
    if (rest.firstOrNull()?.let { it.isWhitespace() || it in SEPARATORS } != true) return title
    val tail = rest.trimStart { it.isWhitespace() || it in SEPARATORS }
    return if (tail.any { it.isLetterOrDigit() }) tail else title
}
