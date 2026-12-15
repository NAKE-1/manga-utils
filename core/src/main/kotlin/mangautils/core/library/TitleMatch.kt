/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package mangautils.core.library

/**
 * Title similarity for auto-matching a local series to a tracker entry. Pure + tested — no network.
 * Returns 0.0..1.0; the endpoint renders it as a percent and a strong/check/weak tier.
 */
object TitleMatch {
    /** lowercase, drop anything but letters/digits, collapse runs to single spaces. */
    fun normalize(s: String): String =
        buildString {
            var prevSpace = false
            for (c in s.lowercase()) {
                if (c.isLetterOrDigit()) { append(c); prevSpace = false }
                else if (!prevSpace) { append(' '); prevSpace = true }
            }
        }.trim()

    /** Similarity between a local title and one candidate title. */
    fun similarity(a: String, b: String): Double {
        val na = normalize(a); val nb = normalize(b)
        if (na.isEmpty() || nb.isEmpty()) return 0.0
        if (na == nb) return 1.0
        // Containment (one title is the other plus extra words, e.g. "...Viewpoint") scores high.
        if (na.contains(nb) || nb.contains(na)) return 0.92
        val dist = levenshtein(na, nb)
        return 1.0 - dist.toDouble() / maxOf(na.length, nb.length)
    }

    /** Best similarity of the local title against any of a candidate's titles (romaji/english/etc). */
    fun best(local: String, candidateTitles: List<String>): Double =
        candidateTitles.filter { it.isNotBlank() }.maxOfOrNull { similarity(local, it) } ?: 0.0

    private fun levenshtein(a: String, b: String): Int {
        val prev = IntArray(b.length + 1) { it }
        val cur = IntArray(b.length + 1)
        for (i in 1..a.length) {
            cur[0] = i
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                cur[j] = minOf(cur[j - 1] + 1, prev[j] + 1, prev[j - 1] + cost)
            }
            System.arraycopy(cur, 0, prev, 0, cur.size)
        }
        return prev[b.length]
    }
}
