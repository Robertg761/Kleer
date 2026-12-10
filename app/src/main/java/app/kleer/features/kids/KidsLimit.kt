package app.kleer.features.kids

/**
 * The rungs a kids profile can be limited to, in plain words with the US certification names MDBList uses. A title is
 * allowed when its certification's rung is at or below the limit. Unknown or missing certifications are never allowed
 * (the owner's decision: a title with no age rating is hidden in a kids profile).
 */
internal enum class KidsLimit(val label: String) {
    LittleKids("Little kids (G, TV-Y)"),
    Kids("Kids (up to PG, TV-PG)"),
    Teens("Teens (up to PG-13, TV-14)");

    fun allows(certification: String?): Boolean = Certifications.rung(certification)?.let { it <= ordinal } ?: false
}

/** US film (MPA) and TV parental guideline certifications on one ladder. */
internal object Certifications {
    // 0 little kids, 1 kids, 2 teens, 3 adults. TV-Y7 sits with PG (older than "little"), TV-G with G.
    private val ladder = mapOf(
        "G" to 0, "TV-Y" to 0, "TV-G" to 0,
        "PG" to 1, "TV-Y7" to 1, "TV-Y7-FV" to 1, "TV-PG" to 1,
        "PG-13" to 2, "TV-14" to 2,
        "R" to 3, "NC-17" to 3, "TV-MA" to 3, "X" to 3,
    )

    /**
     * The rung of [certification], or null when it is missing or not a rating ("NR", "Unrated", "Not Rated", "",
     * anything else). Spelling is forgiven: case, spaces, "TVPG", "TV PG", "PG13", "Rated R".
     */
    fun rung(certification: String?): Int? {
        val raw = certification?.trim()?.uppercase() ?: return null
        val clean = raw.removePrefix("RATED ").replace(' ', '-').replace('_', '-')
        ladder[clean]?.let { return it }
        val squashed = clean.replace("-", "")
        return ladder.entries.firstOrNull { it.key.replace("-", "") == squashed }?.value
    }
}
