package eu.kanade.tachiyomi.ui.foryou

import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.chapter.model.ChapterUpdate

internal data class ChapterState(val number: Double, val finished: Boolean, val page: Long)

internal data class Merge(val updates: List<ChapterUpdate>, val seen: Set<String>)

/**
 * Applies cloud progress to one title's local chapters. Progress only moves forward.
 *
 * [seen] holds the finished chapters this device has already taken from the cloud, so marking one
 * unread here isn't undone by the next download.
 */
internal fun mergeRemote(chapters: List<Chapter>, remote: List<ChapterState>, seen: Set<String>): Merge {
    val states = remote.associateBy { it.number }
    val nowSeen = mutableSetOf<String>()
    val updates = chapters.mapNotNull { chapter ->
        val state = states[chapter.chapterNumber] ?: return@mapNotNull null
        // Pages are sent one-based, so that zero can mean "no position".
        val page = state.page - 1
        when {
            state.finished -> {
                val key = "${chapter.mangaId}:${chapter.id}"
                nowSeen += key
                if (chapter.read || key in seen) null else ChapterUpdate(chapter.id, read = true, lastPageRead = 0)
            }
            !chapter.read && page > chapter.lastPageRead -> ChapterUpdate(chapter.id, lastPageRead = page)
            else -> null
        }
    }
    return Merge(updates, seen + nowSeen)
}

/** Whether automatic sync may run: a device's library is only ever sent to the account that owns it. */
internal fun mayAutoSync(owner: String, user: String?) = owner.isEmpty() || owner == user
