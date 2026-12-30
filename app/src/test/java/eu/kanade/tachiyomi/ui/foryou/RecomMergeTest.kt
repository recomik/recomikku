package eu.kanade.tachiyomi.ui.foryou

import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.chapter.model.ChapterUpdate

class RecomMergeTest {

    private fun chapter(read: Boolean = false, page: Long = 0) =
        Chapter.create().copy(id = 1, mangaId = 2, chapterNumber = 3.0, read = read, lastPageRead = page)

    private fun remote(finished: Boolean, page: Long = 0) = listOf(ChapterState(3.0, finished, page))

    @Test
    fun `a chapter finished elsewhere is marked read once`() {
        val first = mergeRemote(listOf(chapter()), remote(finished = true), emptySet())
        first.updates shouldBe listOf(ChapterUpdate(1, read = true, lastPageRead = 0))

        // Marked unread here afterwards: the same cloud state must not undo that.
        mergeRemote(listOf(chapter()), remote(finished = true), first.seen).updates.shouldBeEmpty()
    }

    @Test
    fun `the furthest page wins`() {
        mergeRemote(listOf(chapter(page = 2)), remote(false, page = 10), emptySet()).updates shouldBe
            listOf(ChapterUpdate(1, lastPageRead = 9))
        mergeRemote(listOf(chapter(page = 12)), remote(false, page = 10), emptySet()).updates.shouldBeEmpty()
    }

    @Test
    fun `an older cloud state never unreads a chapter`() {
        mergeRemote(listOf(chapter(read = true)), remote(false, page = 10), emptySet()).updates.shouldBeEmpty()
    }

    @Test
    fun `applying the same state twice changes nothing`() {
        mergeRemote(listOf(chapter(read = true)), remote(finished = true), emptySet()).updates.shouldBeEmpty()
    }

    @Test
    fun `another account cannot sync this device automatically`() {
        mayAutoSync("", "a") shouldBe true
        mayAutoSync("a", "a") shouldBe true
        mayAutoSync("a", "b") shouldBe false
        mayAutoSync("a", null) shouldBe false
    }
}
