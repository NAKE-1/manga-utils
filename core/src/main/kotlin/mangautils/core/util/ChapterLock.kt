/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package mangautils.core.util

/**
 * Is a chapter locked (not downloadable yet)? Two source conventions:
 *  - a FUTURE date_upload — Tapas/Webtoons list a scheduled/paywalled chapter with a date in the future;
 *  - a LOCK MARKER in the name — some scanlators (e.g. Philia Scans) prefix a paywalled chapter with 🔒.
 *
 * Locked chapters must not be queued (their pages 403/are empty, and it isn't a permanent failure), must not
 * count as "missing" in the scan-versions plan, and should show a lock instead of a download button. When the
 * source frees the chapter (date passes, or the 🔒 is dropped) a later scan sees it unlocked and downloads it.
 */
object ChapterLock {
    // 🔒 U+1F512, 🔐 U+1F510. NOT 🔓 U+1F513 (that's the UNLOCKED glyph).
    private val MARKERS = listOf("🔒", "🔐")

    fun hasLockMarker(name: String): Boolean = MARKERS.any { name.contains(it) }

    fun isLocked(name: String, dateUpload: Long, now: Long = System.currentTimeMillis()): Boolean =
        dateUpload > now || hasLockMarker(name)
}
