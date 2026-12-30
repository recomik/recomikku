package eu.kanade.tachiyomi.ui.foryou

import android.app.Application
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.source.model.SManga
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import okhttp3.CacheControl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.domain.chapter.interactor.GetChaptersByMangaId
import tachiyomi.domain.chapter.interactor.UpdateChapter
import tachiyomi.domain.history.interactor.GetHistory
import tachiyomi.domain.manga.interactor.GetLibraryManga
import tachiyomi.domain.manga.interactor.GetManga
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.track.interactor.GetTracks
import tachiyomi.domain.updates.interactor.GetUpdates
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.util.concurrent.ConcurrentHashMap

private const val SITE = "https://getrecom.vercel.app"
private const val ANILIST = 2L
private const val LAST_SYNC_PREF = "recom_last_sync_at"
private const val OWNER_PREF = "recom_sync_user"
private const val SEEN_PREF = "recom_sync_seen"

private data class Progress(
    val anilistId: Long?,
    val title: String,
    val chapter: Int,
    val done: Boolean,
    val chapters: List<ChapterState>,
)

/** Syncs library and reading progress with the signed-in Recom account. Does nothing when signed out. */
object RecomSync {
    /** Set when Recom has new progress, so the For you tab reloads its picks. */
    var dirty = false

    private val mutex = Mutex()
    private val sent: MutableSet<Progress> = ConcurrentHashMap.newKeySet()
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var launched = false

    /** Call when the account may change, so the next push sends everything again. */
    fun forgetSent() = sent.clear()

    fun lastSyncAt(): Long = Injekt.get<PreferenceStore>().getLong(LAST_SYNC_PREF, 0L).get()

    private fun markSynced() {
        Injekt.get<PreferenceStore>().getLong(LAST_SYNC_PREF, 0L).set(System.currentTimeMillis())
    }

    fun isSignedIn(): Boolean = signedIn()

    private fun signedIn(): Boolean {
        // KMK -->
        moveRecomSession()
        if (RecomAuth.hasSession()) return true
        // KMK <--
        return Injekt.get<NetworkHelper>().cookieJar
            .get(SITE.toHttpUrl())
            .any { it.name.startsWith("sb-") && "auth-token" in it.name }
    }

    private fun owner() = Injekt.get<PreferenceStore>().getString(OWNER_PREF, "")

    /** Records the first account to sync this device. A different one has to ask with "Sync now". */
    private fun ownsDevice(): Boolean {
        val user = RecomAuth.userId()
        if (!mayAutoSync(owner().get(), user)) return false
        user?.let { owner().set(it) }
        return true
    }

    private fun retryLater() = RecomSyncWorker.schedule(Injekt.get<Application>())

    /** Uploads then downloads. False when it should be tried again. */
    suspend fun syncNow(): Boolean = withIOContext {
        if (!signedIn() || !ownsDevice()) return@withIOContext true
        pushLibrary(includeAll = true) != null && runCatching { pull() }.isSuccess
    }

    /** Runs once per app launch: syncs both ways and imports any cloud titles. */
    fun launchSync() {
        if (launched) return
        launched = true
        appScope.launch {
            if (!signedIn()) {
                launched = false
                return@launch
            }
            retryLater()
            runCatching { RecomImport.start() }
        }
    }

    /** [justRead] covers the chapter that may not be saved to the database yet. */
    suspend fun push(manga: Manga, justRead: Double? = null) = withIOContext {
        runCatching {
            if (signedIn() && ownsDevice()) send(listOfNotNull(progress(manga, justRead, allowEmpty = false)))
        }.onFailure { retryLater() }
    }

    /** Automatically syncs manga that received new chapter updates during a library update. */
    suspend fun pushUpdates(mangas: List<Manga>) = withIOContext {
        if (mangas.isEmpty() || !signedIn() || !ownsDevice()) return@withIOContext
        runCatching {
            val items = mangas.distinctBy { it.id }.mapNotNull { progress(it, justRead = null, allowEmpty = true) }
            send(items)
        }.onFailure { retryLater() }
    }

    /**
     * Pushes all library titles, reading history entries, and recent updates to Recom/Supabase.
     * Returns the count of items pushed, or null if signed out, another account's device, or failed.
     */
    suspend fun pushLibrary(includeAll: Boolean = true): Int? = withIOContext {
        if (!signedIn() || !ownsDevice()) return@withIOContext null
        runCatching {
            val library = Injekt.get<GetLibraryManga>().await().map { it.manga }
            val historyRows = Injekt.get<GetHistory>().subscribe(
                query = "",
                unfinishedManga = null,
                unfinishedChapter = null,
                nonLibraryEntries = null,
            ).firstOrNull().orEmpty()
            val getUpdates = Injekt.get<GetUpdates>()
            val after = System.currentTimeMillis() - (30L * 24 * 60 * 60 * 1000L)
            val updateIds = (
                getUpdates.await(read = false, after = after) +
                    getUpdates.await(read = true, after = after)
                ).map { it.mangaId }
            val getManga = Injekt.get<GetManga>()
            val extraMangas = (historyRows.map { it.mangaId } + updateIds)
                .distinct()
                .mapNotNull { id -> getManga.await(id) }

            val allMangas = (library + extraMangas).distinctBy { it.id }
            val items = allMangas.mapNotNull { progress(it, justRead = null, allowEmpty = includeAll) }
            send(items)
            if (items.isNotEmpty()) markSynced()
            items.size
        }.getOrNull()
    }

    /** "Sync now": hands this device to the signed-in account and syncs everything both ways. */
    suspend fun forceSyncAll(): Int? = withIOContext {
        forgetSent()
        RecomAuth.userId()?.let { owner().set(it) }
        val pushed = pushLibrary(includeAll = true)
        runCatching { pull() }
        pushed
    }

    /** Applies progress made on other devices to the titles in this library. */
    private suspend fun pull() = mutex.withLock {
        val byId = mutableMapOf<Long, MutableList<ChapterState>>()
        val byTitle = mutableMapOf<String, MutableList<ChapterState>>()
        var offset: Long? = 0L
        while (offset != null) {
            val request = Request.Builder().url("$SITE/api/sync?offset=$offset")
                .cacheControl(CacheControl.FORCE_NETWORK)
                .build()
            offset = Injekt.get<NetworkHelper>().client.newCall(request).execute().use { response ->
                check(response.isSuccessful) { "HTTP ${response.code}" }
                val page = Json.parseToJsonElement(response.body.string()).jsonObject
                page.getValue("items").jsonArray.forEach {
                    val item = it.jsonObject
                    val state = ChapterState(
                        item.getValue("number").jsonPrimitive.double,
                        item.getValue("finished").jsonPrimitive.boolean,
                        item.getValue("page").jsonPrimitive.long,
                    )
                    byId.getOrPut(item.getValue("anilistId").jsonPrimitive.long) { mutableListOf() } += state
                    byTitle.getOrPut(plain(item.getValue("title").jsonPrimitive.content)) { mutableListOf() } += state
                }
                page.getValue("next").jsonPrimitive.content.toLongOrNull()
            }
        }

        val seenPref = Injekt.get<PreferenceStore>().getStringSet("${SEEN_PREF}_${owner().get()}")
        var seen = seenPref.get()
        Injekt.get<GetLibraryManga>().await().map { it.manga }.distinctBy { it.id }.forEach { manga ->
            val remote = anilistId(manga)?.let(byId::get) ?: byTitle[plain(manga.title)] ?: return@forEach
            val merge = mergeRemote(Injekt.get<GetChaptersByMangaId>().await(manga.id), remote, seen)
            if (merge.updates.isNotEmpty()) Injekt.get<UpdateChapter>().awaitAll(merge.updates)
            seen = merge.seen
        }
        seenPref.set(seen)
        markSynced()
    }

    private fun plain(title: String) = title.lowercase().filter { it.isLetterOrDigit() }

    // KMK -->
    private suspend fun anilistId(manga: Manga) = Injekt.get<GetTracks>().await()
        .firstOrNull { it.mangaId == manga.id && it.trackerId == ANILIST }
        ?.remoteId

    private fun post(path: String, body: String) =
        Request.Builder().url("$SITE$path").header("X-Recomikku", "1")
            .post(body.toRequestBody("application/json".toMediaType())).build()

    /** 0 when unrated, signed out or unreachable. */
    suspend fun rating(manga: Manga): Int = withIOContext {
        runCatching {
            if (!signedIn()) return@runCatching 0
            val url = "$SITE/api/rate".toHttpUrl().newBuilder().addQueryParameter("title", manga.title)
            anilistId(manga)?.let { url.addQueryParameter("anilistId", it.toString()) }
            Injekt.get<NetworkHelper>().client.newCall(Request.Builder().url(url.build()).build()).execute().use {
                Json.parseToJsonElement(it.body.string()).jsonObject.getValue("rating").jsonPrimitive.content.toInt()
            }
        }.getOrDefault(0)
    }

    suspend fun rate(manga: Manga, rating: Int): Boolean = withIOContext {
        runCatching {
            if (!signedIn()) return@runCatching false
            val body = buildJsonObject {
                anilistId(manga)?.let { put("anilistId", it) }
                put("title", manga.title)
                put("rating", rating)
            }.toString()
            Injekt.get<NetworkHelper>().client.newCall(post("/api/rate", body)).execute().use { it.isSuccessful }
        }.getOrDefault(false)
    }

    /** [action] is like, pass or save. */
    suspend fun swipe(anilistId: Long, action: String): Boolean = withIOContext {
        runCatching {
            if (!signedIn()) return@runCatching false
            val body = buildJsonObject {
                put("anilistId", anilistId)
                put("action", action)
            }.toString()
            Injekt.get<NetworkHelper>().client.newCall(post("/api/swipe", body)).execute().use { it.isSuccessful }
        }.getOrDefault(false)
    }
    // KMK <--

    private suspend fun progress(manga: Manga, justRead: Double?, allowEmpty: Boolean): Progress? {
        val chapters = Injekt.get<GetChaptersByMangaId>().await(manga.id)
        val read = chapters.filter { it.read }.map { it.chapterNumber } + listOfNotNull(justRead)
        val states = chapters
            .filter { it.chapterNumber >= 0 }
            .groupBy { it.chapterNumber }
            .mapNotNull { (number, copies) ->
                val finished = number == justRead || copies.any { it.read }
                val page = copies.maxOf { it.lastPageRead }
                if (finished || page > 0) ChapterState(number, finished, if (finished) 0 else page + 1) else null
            }
        if (!allowEmpty && read.isEmpty() && states.isEmpty()) return null
        val latest = read.maxOrNull() ?: 0.0
        val last = chapters.maxOfOrNull { it.chapterNumber } ?: latest
        val finished = manga.status == SManga.COMPLETED.toLong() ||
            manga.status == SManga.PUBLISHING_FINISHED.toLong()
        val anilistId = Injekt.get<GetTracks>().await()
            .firstOrNull { it.mangaId == manga.id && it.trackerId == ANILIST }
            ?.remoteId
        return Progress(
            anilistId,
            manga.title,
            latest.toInt().coerceAtLeast(0),
            finished && read.isNotEmpty() && latest >= last,
            states,
        )
    }

    private suspend fun send(items: List<Progress>) = mutex.withLock {
        val pending = items.filter { it !in sent }
        if (pending.isEmpty()) return@withLock
        // The server matches only a few untracked titles per request, so ask again for the rest.
        val queue = pending.toMutableList()
        while (queue.isNotEmpty()) {
            val batch = queue.take(20)
            val body = buildJsonObject {
                putJsonArray("items") {
                    batch.forEach { item ->
                        addJsonObject {
                            item.anilistId?.let { put("anilistId", it) }
                            put("title", item.title)
                            put("chapter", item.chapter)
                            put("done", item.done)
                            putJsonArray("chapters") {
                                item.chapters.forEach {
                                    addJsonObject {
                                        put("number", it.number)
                                        put("finished", it.finished)
                                        put("page", it.page)
                                    }
                                }
                            }
                        }
                    }
                }
            }.toString().toRequestBody("application/json".toMediaType())
            val request = Request.Builder().url("$SITE/api/sync").header("X-Recomikku", "1").post(body).build()
            Injekt.get<NetworkHelper>().client.newCall(request).execute().use { response ->
                check(response.isSuccessful) { "HTTP ${response.code}" }
                val handled = Json.parseToJsonElement(response.body.string())
                    .jsonObject.getValue("handled").jsonArray
                    .map { it.jsonPrimitive.content }
                    .toSet()
                val done = batch.filter { it.title in handled }
                sent.addAll(done)
                queue.removeAll((done.ifEmpty { batch }).toSet())
                dirty = true
            }
        }
        markSynced()
    }
}
