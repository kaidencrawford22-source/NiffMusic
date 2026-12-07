package com.music.bitchord.data

/** The app's own name as the user sees it: never the old BitChord or Dial brands. */
private val OLD_BRAND_TITLE = Regex("""^(\s*#*\s*)(?:BitChord(?: Dial)?|Dial)\b""")

/**
 * Release notes open with a title line naming the version. Older releases called
 * the app "BitChord Dial" or "Dial", and the update sheet shows that line as-is
 * under "What's new", so it is renamed here. Only the first line is touched:
 * mentions further down are talking about the old app on purpose.
 */
internal fun dialReleaseNotes(notes: String): String {
    val end = notes.indexOf('\n').let { if (it < 0) notes.length else it }
    val first = notes.substring(0, end).replaceFirst(OLD_BRAND_TITLE, "$1NiffMusic")
    return first + notes.substring(end)
}
