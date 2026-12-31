package com.anistream.core.media.vega

import android.content.Context
import android.util.Log
import com.anistream.core.account.AccountApi
import com.anistream.core.common.LowEnd
import com.anistream.core.media.MediaHttp
import com.anistream.core.media.ReleaseLanguages
import com.anistream.core.media.StreamSource
import com.anistream.core.media.Stremio
import com.anistream.core.media.fourkhdhub.FourKHdHubParser
import com.anistream.domain.model.MediaStream
import com.anistream.domain.model.MediaType
import com.anistream.domain.model.SubtitleTrack
import com.anistream.domain.usecase.canPlayLowEnd
import com.anistream.domain.usecase.stripTags
import com.anistream.domain.usecase.titleScore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Request
import java.io.File
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Vega providers (github.com/Zenda-Cross/vega-providers), run unchanged in QuickJS. Which commit and providers come
 * from the Reelm API's /v1/sources (compiled-in default when unreachable); files are only ever fetched from that
 * commit's jsDelivr URL and cached on disk per commit.
 */
@Singleton
class VegaSources @Inject constructor(
    @ApplicationContext private val context: Context,
    private val http: MediaHttp,
    private val api: AccountApi
) : StreamSource {

    private val engine = VegaEngine(http.client, { runtimeJs }, { Log.d("Vega", it) }, File(context.noBackupFilesDir, "vega-state.json"),
        webView = { url, opts -> WebViewSolver.solve(context, url, opts) })
    private val runtimeJs by lazy { context.assets.open("vega-runtime.js").bufferedReader().use { it.readText() } }
    @Volatile private var registry: Registry? = null
    private val background = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    data class Registry(val commit: String, val enabled: List<String>)

    /** No one to hand late results to: wait for all providers (40 s at most), never return early. */
    override suspend fun streams(title: String, year: Int?, type: MediaType, season: Int, episode: Int) = lookup(title, year, type, season, episode, null, null)

    override suspend fun streams(title: String, year: Int?, type: MediaType, season: Int, episode: Int, late: suspend (List<MediaStream>) -> Unit, imdb: String?) =
        lookup(title, year, type, season, episode, imdb, late)

    /**
     * Every title provider, most reliable on this device first, 4 at a time (2 on a low-end TV). Returns once 3 sources at
     * 1080p (720p low-end) or 5 of any are in, or after 40 s; the rest keep going 2 at a time (1 low-end) into [late], 60 s at most.
     */
    private suspend fun lookup(title: String, year: Int?, type: MediaType, season: Int, episode: Int, imdb: String?, late: (suspend (List<MediaStream>) -> Unit)?): List<MediaStream> {
        val reg = registry()
        val lowEnd = LowEnd.isOn(context)
        val kinds = runCatching { kinds(reg.commit) }.getOrDefault(emptyMap())
        val now = System.currentTimeMillis()
        val stats = context.getSharedPreferences("src_stats", Context.MODE_PRIVATE) // SourceRank's, keyed by source name
        val providers = FanOut.order(reg.enabled.filter { kindOf(it, kinds[it]) !in OFF_TITLE && !(type == MediaType.MOVIE && it in SERIES_ONLY) && !FanOut.tripped(breakers.getString(it, null), now) }) {
            FanOut.reliability(stats.getString(DISPLAY[it] ?: it, null), now)
        }
        val target = if (lowEnd) 720 else 1080
        Log.d("Vega", "asking ${providers.size}: ${providers.joinToString(" ")}")
        return FanOut.run(providers, background, if (lowEnd) 2 else 4, if (lowEnd) 1 else 2, PROVIDER_TIMEOUT_MS, DEADLINE_MS, { late != null && FanOut.enough(it, target, MediaStream::height) }, late ?: {}) { p, emit ->
            one(reg.commit, p, title, year, type, season, episode, imdb, lowEnd, emit)
        }.also { Log.d("Vega", "returned ${it.size} after ${System.currentTimeMillis() - now} ms") }
    }

    private val breakers = context.getSharedPreferences("vega_breaker", Context.MODE_PRIVATE)

    private fun breaker(p: String, failed: Boolean) {
        val old = breakers.getString(p, null)
        val n = FanOut.nextBreaker(old, failed, System.currentTimeMillis())
        if (n != old) breakers.edit().apply { if (n == null) remove(p) else putString(p, n) }.apply()
        if (n != null && FanOut.tripped(n, System.currentTimeMillis())) Log.w("Vega", "$p: search failed $TRIPS times in a row, skipped for 6 h")
    }

    /**
     * One provider's playable streams, handed to [emit] in parts as they're verified: each quality is probed the moment
     * it resolves, and what answers within [PROBE_CAP_MS] goes out at once (see [FanOut.verify]). Returns when the
     * provider is done (or after [PROVIDER_TIMEOUT_MS]); never throws.
     */
    private suspend fun one(commit: String, p: String, title: String, year: Int?, type: MediaType, season: Int, episode: Int, imdb: String?, lowEnd: Boolean, emit: suspend (List<MediaStream>) -> Unit): List<MediaStream> {
        var searched = false
        var n = 0
        val out = Channel<List<MediaStream>>(Channel.UNLIMITED)
        // NetMirror's first lookup in 12 h spends ~35 s unlocking a session; past our budget it keeps going in the
        // background so the token it earns is saved (and what it finds still arrives late)
        val job = background.launch {
            try {
                // the probe sits inside the provider's budget: probing after the slowest provider pushed the whole
                // Vega source past the repository's per-source timeout, and every provider's streams were lost
                withTimeout(if (p in UNLOCKS) UNLOCK_MS else PROVIDER_TIMEOUT_MS) {
                    coroutineScope {
                        provider(commit, p, title, year, type, season, episode, imdb, lowEnd, { searched = true }) { quality ->
                            launch { FanOut.verify(quality, PROBE_CAP_MS, ::slowHost, { playable(it) }) { out.send(it) } }
                        }
                    }
                }
            } catch (e: Exception) {
                Log.w("Vega", "$p: ${e.message}")
                if (e is VegaEngine.SearchFailed) breaker(p, true)
            } finally { out.close() }
        }
        try {
            withTimeoutOrNull(PROVIDER_TIMEOUT_MS) { for (b in out) if (b.isNotEmpty()) { n += b.size; emit(b) } }
                ?: background.launch { for (b in out) if (b.isNotEmpty()) emit(b) } // only an unlock outlives the budget
        } finally { if (p !in UNLOCKS) job.cancel() }
        if (searched) breaker(p, false)
        Log.d("Vega", "$p: $n playable")
        return emptyList()
    }

    /**
     * NetMirror's session token (t_hash_t, 12 h) costs a ~35 s ad-verify poll, so the first mirror lookup after a cold
     * start used to come back empty. Earn it in the background at app start and again before it expires. Not on a
     * low-end TV: a second QuickJS runtime there competes with the UI for ~1 GB.
     */
    /** The pre-warm's unlock while it runs (completes when it ends either way). */
    @Volatile private var unlocking: kotlinx.coroutines.CompletableDeferred<Unit>? = null

    fun prewarm() {
        if (LowEnd.isOn(context)) return
        background.launch { while (true) delay(runCatching { warm() }.onFailure { Log.w("Vega", "pre-warm: ${it.message}") }.getOrDefault(RETRY_MS)) }
    }

    /** Unlocks when the token is missing or near expiry; returns how long until the next check. */
    private suspend fun warm(): Long {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
        @Suppress("DEPRECATION") if (cm.activeNetworkInfo?.isConnected != true) return RETRY_MS
        val reg = registry()
        val p = UNLOCKS.firstOrNull { it in reg.enabled } ?: return REFRESH_MS
        fun age() = System.currentTimeMillis() - (engine.kv(p, "t_hash_t_data")?.let {
            runCatching { kotlinx.serialization.json.Json.parseToJsonElement(it).jsonObject["ts"]?.jsonPrimitive?.content?.toLong() }.getOrNull()
        } ?: 0L)
        if (age() < REFRESH_MS) return REFRESH_MS - age()
        val t0 = System.currentTimeMillis()
        val files = listOf("posts").mapNotNull { f -> file(reg.commit, p, f)?.let { f to patch(it) } }.toMap()
        val done = kotlinx.coroutines.CompletableDeferred<Unit>().also { unlocking = it }
        try {
            withTimeout(UNLOCK_MS) {
                engine.session(files, p) { call("posts.getSearchPosts({searchQuery:'Red Notice',page:1,providerValue:${JsonPrimitive(p)},signal:new AbortController().signal,providerContext:ctx})") }
            }
        } finally { done.complete(Unit) }
        val ok = age() < REFRESH_MS
        Log.d("Vega", "pre-warm: $p ${if (ok) "unlocked" else "still locked"} in ${System.currentTimeMillis() - t0} ms")
        return if (ok) REFRESH_MS else RETRY_MS
    }

    /**
     * Mirror mode: a mirror's catalog.js rows, each `posts.getPosts({filter})` (20 titles, no paging), asked one after
     * another in one runtime so the mirror's home page is fetched once. A row listing the same titles as an earlier one is
     * dropped (Netflix answers two of its four filters with one list). Cold, the mirror may first unlock (~40 s).
     */
    suspend fun mirrorRows(p: String): List<Pair<String, List<JsonObject>>> {
        val commit = registry().commit
        val files = listOf("catalog", "posts").associateWith { f -> file(commit, p, f)?.let(::patch) ?: throw IOException("$p has no $f.js") }
        // opened while the pre-warm unlocks: ride on its token (shared through the cookie jar) rather than unlock again
        unlocking?.takeIf { !it.isCompleted }?.let { val t = System.currentTimeMillis(); it.await(); Log.d("Vega", "$p rows waited ${System.currentTimeMillis() - t} ms for the pre-warm unlock") }
        return withTimeout(UNLOCK_MS) { engine.mirrorRows(files, p, if (LowEnd.isOn(context)) LOW_END_MIRROR_HEAP else 0) }
    }

    /** A mirror title's meta (title, synopsis, image, type, tags, linkList) plus `counts`: each linkList entry's episode count. */
    suspend fun mirrorMeta(p: String, link: String): JsonObject {
        val commit = registry().commit
        val files = listOf("meta", "episodes").mapNotNull { f -> file(commit, p, f)?.let { f to patch(it) } }.toMap()
        return engine.session(files, p) {
            call("(async () => { const m = await meta.getMeta({link:${JsonPrimitive(link)},provider:${JsonPrimitive(p)},providerContext:ctx});" +
                " m.counts = await Promise.all((m.linkList || []).map(l => l.episodesLink ? episodes.getEpisodes({url:l.episodesLink,providerContext:ctx})" +
                ".then(e => (e || []).length).catch(() => 0) : 0)); return m })()").jsonObject
        }
    }

    /** A mirror title's own streams, straight from its link (no title search); empty when the mirror has none. Never throws. */
    suspend fun mirrorStreams(p: String, link: String, title: String, type: MediaType, season: Int, episode: Int): List<MediaStream> = runCatching {
        val commit = registry().commit
        val files = listOf("meta", "stream", "episodes").mapNotNull { f -> file(commit, p, f)?.let { f to patch(it) } }.toMap()
        withTimeout(UNLOCK_MS) {
            engine.streams(files, p, DISPLAY[p] ?: p, title, null, type, season, episode, LowEnd.isOn(context),
                known = JsonObject(mapOf("link" to JsonPrimitive(link), "title" to JsonPrimitive(title))))
        }
    }.onFailure { Log.w("Vega", "$p mirror: ${it.message}") }.getOrDefault(emptyList())

    /** Ask the way ExoPlayer does (open range): some hosts only serve bounded ranges and answer players with a 403 page. */
    private suspend fun playable(s: MediaStream): Boolean = !s.isDirectFile || withContext(Dispatchers.IO) {
        runCatching {
            val req = Request.Builder().url(s.url).apply { s.headers.forEach { (k, v) -> header(k, v) } }.header("Range", "bytes=0-").build()
            http.client.newCall(req).execute().use { r -> (r.code == 200 || r.code == 206) && r.header("Content-Type").orEmpty().let { !it.contains("html") && !it.contains("json") && !it.contains("xml") } }
        }.getOrDefault(false)
    }

    private suspend fun provider(
        commit: String, p: String, title: String, year: Int?, type: MediaType, season: Int, episode: Int, imdb: String?, lowEnd: Boolean, searched: () -> Unit,
        onQuality: (List<MediaStream>) -> Unit
    ): List<MediaStream> {
        // movies need episodes.js too: NetMirror's meta calls a film with seasons "series" and lists it via episodesLink
        val files = listOf("posts", "meta", "stream", "episodes")
            .mapNotNull { f -> file(commit, p, f)?.let { f to patch(it) } }.toMap()
        return engine.streams(files, p, DISPLAY[p] ?: p, title, year, type, season, episode, lowEnd, searched, imdb = imdb, onQuality = onQuality)
    }

    /** Google's "download only" files: 2–4.6 s to the first byte and no seeking (NoRange.kt), so never waited for and listed last. */
    private fun slowHost(s: MediaStream) = "download only" in s.qualityLabel.lowercase() || "video-downloads.googleusercontent.com" in s.url

    /** Provider file from the pinned commit, disk-cached; null when that provider doesn't ship it (404). */
    private suspend fun file(commit: String, p: String, f: String): String? = withContext(Dispatchers.IO) {
        val cached = File(context.cacheDir, "vega/$commit/$p/$f.js")
        if (cached.exists()) return@withContext cached.readText().ifEmpty { null }
        val url = "$CDN@$commit/dist/$p/$f.js"
        val text = http.client.newCall(Request.Builder().url(url).build()).execute().use { res ->
            when {
                res.code == 404 -> ""
                !res.isSuccessful -> throw IOException("HTTP ${res.code} for $url")
                else -> res.body!!.string()
            }
        }
        cached.parentFile?.mkdirs()
        File(cached.path + ".tmp").apply { writeText(text) }.renameTo(cached)
        text.ifEmpty { null }
    }

    /** provider → manifest type at [commit], disk-cached like the provider files. */
    private suspend fun kinds(commit: String): Map<String, String> = withContext(Dispatchers.IO) {
        val cached = File(context.cacheDir, "vega/$commit/manifest.json")
        val text = if (cached.exists()) cached.readText() else http.client.newCall(Request.Builder().url("$CDN@$commit/manifest.json").build()).execute().use { res ->
            if (!res.isSuccessful) throw IOException("HTTP ${res.code} for manifest")
            res.body!!.string().also { cached.parentFile?.mkdirs(); File(cached.path + ".tmp").apply { writeText(it) }.renameTo(cached) }
        }
        kotlinx.serialization.json.Json.parseToJsonElement(text).jsonArray.associate {
            it.jsonObject["value"]!!.jsonPrimitive.content to (it.jsonObject["type"]?.jsonPrimitive?.contentOrNull ?: "global")
        }
    }

    private suspend fun registry(): Registry {
        registry?.let { return it }
        val remote = if (!api.enabled) null else withTimeoutOrNull(REGISTRY_TIMEOUT_MS) {
            runCatching { parseRegistry(api.call("GET", "/v1/sources")?.get("vega")) }.getOrNull()
        }
        // ponytail: cached for the process; a commit bump reaches running apps on next launch.
        return remote?.also { registry = it } ?: DEFAULT
    }

    companion object {
        private const val CDN = "https://cdn.jsdelivr.net/gh/Zenda-Cross/vega-providers"
        private const val PROVIDER_TIMEOUT_MS = 40_000L // under MoviesRepositoryImpl's 45 s per-source budget (slow networks)
        private const val REGISTRY_TIMEOUT_MS = 3_000L
        /** how long a provider's streams wait for the playability probe before going out; slower ones follow when they answer */
        private const val PROBE_CAP_MS = 1_200L
        private const val UNLOCK_MS = 90_000L
        private const val DEADLINE_MS = 60_000L // nothing of one lookup runs longer (but a NetMirror unlock, which is saved)
        private const val REFRESH_MS = 11 * 3_600_000L // re-unlock an hour before the 12 h token expires
        private const val RETRY_MS = 15 * 60_000L
        private const val TRIPS = 3
        private val UNLOCKS = setOf("netflixMirror", "primeMirror", "disneyMirror")
        val DEFAULT = Registry("4ecbc98e12da870ffc06b41bd7affe4b1fe316f0", listOf("hdhub4u", "drive", "vega", "mod", "topmovies"))
        /** The manifest's type, corrected where it says "global" for a niche catalog (same table as web vega.ts). */
        private val KIND_FIX = mapOf("dramacool" to "kdrama", "kissKh" to "kdrama", "durbinLive" to "live", "liveTgTv" to "live", "youtube" to "video")
        fun kindOf(p: String, type: String?) = KIND_FIX[p] ?: type ?: "global"
        /** Never asked for a movie or series: anime (anime titles have their own sources), live TV, YouTube. */
        val OFF_TITLE = setOf("anime", "live", "video")
        /** Providers with no movies (kissKh is K-drama episodes only): asked for series alone. */
        val SERIES_ONLY = setOf("kissKh", "dramacool")
        private val DISPLAY = mapOf(
            "hdhub4u" to "HdHub4u", "drive" to "MoviesDrive", "vega" to "VMovies", "mod" to "MoviesMod", "topmovies" to "TopMovies"
        ) + com.anistream.domain.model.Mirrors.all.keys.associateWith(com.anistream.domain.model.Mirrors::source)
        /** a mirror's rows parse its whole home page, more than one title's search pages (96 MB) */
        private const val LOW_END_MIRROR_HEAP = 160L * 1024 * 1024

        /**
         * NetMirror's search always asks /mobile/search.php, which answers from the Netflix catalog whatever the ott
         * cookie says; Prime and Disney+ titles are only found at /mobile/pv/ and /mobile/hs/search.php. Without this
         * primeMirror matched Netflix ids and got playlists with broken audio URIs ("https:///files/…").
         * ponytail: string patch on the compiled provider; drop it once vega-providers searches the ott's own path.
         */
        // NetMirror's ad click only registers when a real browser visits userver and follows it to the ad page. Upstream opens
        // a WebView only when userver shows a Cloudflare challenge (not the case now: it 301s), so a cold unlock polls
        // "waiting for your ads click" and gives up. Visit it first. Pins before 0886f62 have the older code (and a shorter
        // verify poll). ponytail: drop the old-code branch once the pin is past it, the rest once upstream visits it always.
        private const val NM_NEW = "try{initialRes=yield axios.get(userverUrl,"
        private const val NM_OLD = "yield axios.get(userverUrl,"
        private const val NM_VISIT = "providerContext&&providerContext.openWebView?providerContext.openWebView(userverUrl,{timeoutMs:2e4}).catch(()=>{}):0"
        fun patch(code: String) = code
            .replace("/mobile/search.php?s=", "/mobile/\${prefix?prefix+\"/\":\"\"}search.php?s=")
            .let { c ->
                if (NM_NEW in c) c.replace(NM_NEW, "try{yield($NM_VISIT);initialRes=yield axios.get(userverUrl,")
                else c.replace(NM_OLD, "yield($NM_VISIT);$NM_OLD").replace("startTime<45e3", "startTime<75e3")
            }

        /** Only a full commit sha on the official jsDelivr path is accepted; anything else falls back to [DEFAULT]. */
        fun parseRegistry(vega: JsonElement?): Registry? {
            val o = vega as? JsonObject ?: return null
            val commit = o["commit"]?.jsonPrimitive?.contentOrNull ?: return null
            if (!Regex("[0-9a-f]{40}").matches(commit)) return null
            if (o["base"]?.jsonPrimitive?.contentOrNull?.trimEnd('/') != "$CDN@$commit/dist") return null
            val enabled = (o["enabled"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull }
                ?.filter { Regex("[A-Za-z0-9]+").matches(it) } ?: return null // camelCase too: autoEmbed, movieBoxWeb, kissKh… were silently dropped
            return Registry(commit, enabled)
        }
    }
}

/**
 * A provider's search pick and meta per (provider, title, year, IMDb id, season), 1 h: a second lookup (the next episode, a
 * prefetch then Play after the 4 min stream cache) only redoes the episode and stream steps. Stream links aren't kept:
 * they carry expiring tokens.
 */
private object PostCache {
    private const val TTL_MS = 3_600_000L
    private val map = java.util.concurrent.ConcurrentHashMap<String, Triple<Long, JsonObject, JsonObject>>()
    fun get(key: String) = map[key]?.takeIf { System.currentTimeMillis() - it.first < TTL_MS }?.let { it.second to it.third }
    fun put(key: String, post: JsonObject, meta: JsonObject) { map[key] = Triple(System.currentTimeMillis(), post, meta) }
}

/**
 * One provider's pipeline: search (IMDb id, then title) → first acceptable post and its meta → season/episode → up to two qualities → streams.
 * [onQuality] gets each quality's streams the moment that quality resolves (the other may still be working);
 * the returned list is all of them.
 */
internal suspend fun VegaEngine.streams(
    files: Map<String, String>, p: String, name: String, title: String, year: Int?, type: MediaType, season: Int, episode: Int,
    lowEnd: Boolean, searched: () -> Unit = {},
    /** the post itself (a mirror title's own link): no search */
    known: JsonObject? = null,
    imdb: String? = null,
    onQuality: (List<MediaStream>) -> Unit = {}
): List<MediaStream> {
    val series = type == MediaType.SERIES
    return session(files, p, if (lowEnd) LOW_END_HEAP else 0) {
        val cacheKey = if (known != null) "$p|${known["link"]}|${if (series) season else 0}" else "$p|$title|$year|$imdb|${if (series) season else 0}"
        val (post, meta) = PostCache.get(cacheKey)?.also { searched() } ?: run {
            suspend fun meta(post: JsonObject) = call("meta.getMeta({link:${post["link"]},provider:${JsonPrimitive(p)},providerContext:ctx})").jsonObject
            fun searchJs(q: String) =
                "posts.getSearchPosts({searchQuery:${JsonPrimitive(q)},page:1,providerValue:${JsonPrimitive(p)},signal:new AbortController().signal,providerContext:ctx})"
            suspend fun search(js: String) = call(js).jsonArray.map { it.jsonObject }
            // An extra search (by id, or with the season/year): 8 s at most, and it may fail without failing the provider. Its requests
            // are cut off in JS: after a cancelled call() the next one waits for the old request and gets its answer.
            suspend fun extra(q: String) = orNull {
                search("(async () => { const http = __host_http, end = Date.now() + $EXTRA_SEARCH_MS; limited = (...a) => { const left = end - Date.now();" +
                    " a[5] = Math.min(a[5] || left, left); return left > 0 ? http(...a) : Promise.resolve('{\"error\":\"search timed out\"}') };" +
                    " Object.defineProperty(globalThis, '__host_http', {value: limited, writable: true});" + // read-only as bound
                    " try { return await ${searchJs(q)} } finally { __host_http = http } })()")
            }.orEmpty()
            val (post, meta) = if (known != null) known to meta(known) else {
                val q = Stremio.searchQuery(title)
                val posts = try { search(searchJs(q)) } catch (e: VegaEngine.VegaException) { throw VegaEngine.SearchFailed(e.message) }
                if (posts.isEmpty() && httpFails > 0) throw VegaEngine.SearchFailed("$httpFails search requests failed")
                searched()
                if (p in com.anistream.domain.model.Mirrors.all) VegaPick.post(title, year, series, season, posts)?.let { it to meta(it) }
                else {
                    val tried = mutableSetOf<JsonElement?>()
                    // metas one at a time, rejected ones dropped at once: a low-end TV's heap is 96 MB
                    suspend fun first(posts: List<JsonObject>, byId: Boolean = false): Pair<JsonObject, JsonObject>? {
                        for (c in posts.take(3)) {
                            val name = (c["title"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                            fun ok(page: String?, post: String = name) = VegaPick.accept(title, year, series, imdb, post, page)
                            if (!tried.add(c["link"]) || (imdb == null && !ok(null))) continue
                            val m = orNull { meta(c) } ?: continue
                            val page = Regex("tt\\d+").find((m["imdbId"] as? JsonPrimitive)?.contentOrNull.orEmpty())?.value
                            // the title search's posts have passed the sequel filter already
                            if (byId && page == null && VegaPick.sequel(VegaPick.cleanTitle(name)) != VegaPick.sequel(title)) continue
                            if (ok(page, if (series) name else VegaPick.dated(name, m))) return c to m
                        }
                        return null
                    }
                    // The id search runs after the title search, not beside it: both share httpFails, which decides SearchFailed
                    // above.
                    imdb?.let { id -> first(VegaPick.ranked(title, year, series, season, extra(id), byId = true), byId = true) }
                        ?: first(VegaPick.ranked(title, year, series, season, posts))
                        ?: (if (series) "$q Season $season" else year?.let { "$q $it" })
                            ?.let { again -> first(VegaPick.ranked(title, year, series, season, extra(again))) }
                } ?: return@session emptyList()
            }
            PostCache.put(cacheKey, post, meta)
            post to meta
        }
        val entries = (meta["linkList"] as? JsonArray).orEmpty().map { it.jsonObject }
            .let { if (series) VegaPick.forSeason(it, season) else it }
        val qualities = VegaPick.qualities(entries, lowEnd)
        // the episode lists of both qualities in one go (was one after the other); a failed one is null
        fun direct(e: JsonObject) = (e["directLinks"] as? JsonArray)?.takeIf { it.isNotEmpty() }
        val lists = qualities.filter { direct(it) == null }.mapNotNull { it["episodesLink"] }
        val eps = if (lists.isEmpty()) emptyMap() else runCatching {
            lists.zip(call("Promise.all(${JsonArray(lists)}.map(url => (async () => episodes.getEpisodes({url,providerContext:ctx}))().catch(() => null)))").jsonArray).toMap()
        }.getOrDefault(emptyMap())
        val picks = qualities.mapNotNull { entry ->
            runCatching {
                val list = (direct(entry) ?: entry["episodesLink"]?.let { eps[it] } as? JsonArray)?.map { it.jsonObject }
                if (series) list?.let { VegaPick.episode(it, season, episode) }?.get("link") else list?.firstOrNull()?.get("link")
            }.getOrNull()?.let { entry to it }
        }
        if (picks.isEmpty()) return@session emptyList()
        fun convert(i: Int, streams: JsonElement?): List<MediaStream> {
            val pick = picks[i]
            val langs = ReleaseLanguages.parse("${(post["title"] as? JsonPrimitive)?.contentOrNull} ${(pick.first["title"] as? JsonPrimitive)?.contentOrNull}", title)
            // a file's own label wins: castle names its dubs per file ("Inception - Tamil") under a post that names none
            return (streams as? JsonArray).orEmpty().mapNotNull { (it as? JsonObject)?.let { s -> VegaPick.toStream(s, pick.first, name)?.let { m ->
                m.copy(languages = ReleaseLanguages.parse(m.qualityLabel, title).ifEmpty { langs }) } } }
        }
        // Both qualities resolve concurrently inside the one runtime; a failed one comes back as []. Each is handed to
        // onQuality as it lands, so the first can play without waiting for the second.
        // the Vega app passes the meta's own type (its player route carries info.type), not ours
        val kind = (meta["type"] as? JsonPrimitive)?.takeIf { it.isString } ?: JsonPrimitive(if (series) "series" else "movie")
        val links = JsonArray(picks.map { it.second })
        onEmit = { i, json -> runCatching { onQuality(convert(i, kotlinx.serialization.json.Json.parseToJsonElement(json))) } }
        call("Promise.all($links.map((link, i) => stream.getStream({link,type:$kind,signal:new AbortController().signal,providerContext:ctx,isDownload:false})" +
            ".catch(() => []).then(s => { __host_emit(i, JSON.stringify(s || [])); return s })))")
            .jsonArray.withIndex().flatMap { (i, streams) -> convert(i, streams) }
    }
}

/** [block]'s value, or null when it fails; a cancelled lookup still stops. */
private suspend fun <T> orNull(block: suspend () -> T): T? =
    try { block() } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { null }

/**
 * A mirror's catalog rows ([files]: catalog + posts); repeats dropped. The first filter goes alone (it unlocks and caches
 * the mirror's home page in the runtime), the rest then go together off that cached page.
 */
internal suspend fun VegaEngine.mirrorRows(files: Map<String, String>, p: String, heap: Long = 0): List<Pair<String, List<JsonObject>>> =
    VegaPick.distinctRows(session(files, p, heap) {
        call("(async () => { const get = c => posts.getPosts({filter:c.filter,page:1,providerValue:${JsonPrimitive(p)}," +
            "signal:new AbortController().signal,providerContext:ctx}).catch(() => []).then(r => [c.title, r]);" +
            " const [c0, ...rest] = catalog.catalog; if (!c0) return []; const first = await get(c0); return [first, ...await Promise.all(rest.map(get))] })()")
    }.jsonArray.map { r -> r.jsonArray[0].jsonPrimitive.content to (r.jsonArray[1] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject } })

private const val EXTRA_SEARCH_MS = 8_000

/** QuickJS heap per provider runtime on low-end TVs (2 run at once): pages are capped at 8 MB, cheerio's DOM of one stays well under. */
private const val LOW_END_HEAP = 96L * 1024 * 1024

/** Pure choices over provider JSON: which post, season entries, qualities and episode. */
internal object VegaPick {
    private val YEAR = Regex("""\b(19|20)\d{2}\b""")
    private val CUT = Regex("""[(\[{|]|\b(?:19|20)\d{2}\b|\bseason\b|\bS\d{1,2}\b""", RegexOption.IGNORE_CASE)
    private val SEASON_RANGE = Regex("""(?i)\bseasons?\s*:?\s*(\d{1,2})(?:\s*(?:-|–|to)\s*(\d{1,2}))?""")
    private val SEASON_LIST = Regex("""(?i)\bseasons?\s*:?\s*(\d{1,2}(?:\s*\+\s*\d{1,2})+)""")
    private val S_TAG = Regex("""(?i)\bS(\d{1,2})(?:\s*(?:-|–)\s*S?(\d{1,2}))?(?:E\d+)?\b""")
    // "Episode 12", "Episode-01 2.9 GB" (4khdhub), "E05", or numbered titles "11. White Lines" (autoEmbed)
    private val EPISODE = Regex("""(?i)(?:\bepisode|\bep|\bE)[\s._-]*0*(\d{1,4})\b|^\s*0*(\d{1,4})\b""")
    private val SXE = Regex("""(?i)\bS(\d{1,2})\s*E(\d{1,4})\b""")

    private fun JsonObject.str(k: String) = (this[k] as? JsonPrimitive)?.contentOrNull.orEmpty()

    /** "Breaking Bad (Season 1 - 5) Dual Audio…" → "Breaking Bad". */
    fun cleanTitle(t: String): String {
        val s = stripTags(t).replace(Regex("(?i)^\\s*download\\s+"), "")
        return s.substring(0, CUT.find(s)?.range?.first ?: s.length).trim()
    }

    /** Mirror rows minus empty ones and any listing the same titles (by link) as an earlier row. */
    fun distinctRows(rows: List<Pair<String, List<JsonObject>>>): List<Pair<String, List<JsonObject>>> {
        val seen = mutableSetOf<List<String>>()
        return rows.filter { (_, items) -> items.isNotEmpty() && seen.add(items.map { it.str("link") }.sorted()) }
    }

    /** Seasons a title covers ("Season 1-7", "S01", "Season: 1 +2+3"); empty when it doesn't say. */
    fun seasons(t: String): Set<Int> {
        SEASON_LIST.find(t)?.let { m -> return m.groupValues[1].split('+').map { it.trim().toInt() }.toSet() }
        val m = SEASON_RANGE.find(t) ?: S_TAG.find(t) ?: return emptySet()
        val a = m.groupValues[1].toInt()
        val b = m.groupValues[2].toIntOrNull() ?: a
        return (minOf(a, b)..maxOf(a, b)).toSet()
    }

    /** A mirror's pick: by title alone, without [accept]. */
    fun post(title: String, year: Int?, series: Boolean, season: Int, posts: List<JsonObject>) = ranked(title, year, series, season, posts, mirror = true).firstOrNull()

    /** The posts that may be this title, best first. [byId] (an IMDb id search): a loose title floor, and [accept] judges the movie year. */
    fun ranked(title: String, year: Int?, series: Boolean, season: Int, posts: List<JsonObject>, byId: Boolean = false, mirror: Boolean = false): List<JsonObject> {
        val own = if (mirror) emptyList() else years(title) // a year that is part of the name ("1917") doesn't date the post
        return posts.map { p ->
            if (own.isNotEmpty() && exact(title, p.str("title"))) return@map p to title
            // "Squid Game – Netflix Original (Season 1)": a tagline after a spaced dash, when the whole doesn't match
            val clean = cleanTitle(p.str("title"))
            p to (clean.split(DASH, 2)[0].trim().takeIf { it.isNotEmpty() && !fits(title, clean) && fits(title, it) } ?: clean)
        }
        .filter { (_, clean) -> if (byId) clean.isEmpty() || alike(title, clean) > 0.3 else clean.isNotEmpty() && fits(title, clean) && sequel(clean) == sequel(title) }
        .filter { (p, _) ->
            val t = p.str("title")
            val y = postYear(p, own)
            if (!series) return@filter byId || year == null || y == null || kotlin.math.abs(y - year) <= 1 || (!mirror && near(t, year))
            val ss = seasons(t)
            // a series post can't predate the show, and one for (at most) season 1 is dated within a year of its start:
            // drive's "Squid Game: The Challenge (2023) Season 1" stood in for Squid Game (2021); later seasons carry later years
            (ss.isEmpty() || season in ss) && (year == null || y == null || (y >= year - 1 && ((ss.maxOrNull() ?: season) > 1 || y <= year + 1)))
        }
        .sortedByDescending { (p, clean) ->
            // NetMirror lists "The Boys" the 2024 film and "The Boys" the 2019 series under one name; its tag has the year
            val sameYear = year != null && postYear(p, own)?.let { kotlin.math.abs(it - year) <= 1 } == true
            titleScore(title, clean) + titleScore(clean, title) + (if (series && season in seasons(p.str("title"))) 0.5 else 0.0) +
                (if (sameYear) 0.25 else 0.0)
        }.map { it.first }
    }

    /** A film post that names no year, with its page's year tag: movieBoxWeb's "King" is the 2002 film. Not for series: a tag there can be the latest season's year. */
    fun dated(post: String, meta: JsonObject): String = if (years(post).isNotEmpty()) post else
        (meta["tags"] as? JsonArray)?.firstNotNullOfOrNull { t -> (t as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(YEAR::matches) }?.let { "$post ($it)" } ?: post

    /** Whether [post] (its title), whose page names the IMDb id [page], is this title. Same rule as web's vega.ts (.handoff/ID_MATCH_CONTRACT.md). */
    fun accept(title: String, year: Int?, series: Boolean, imdb: String?, post: String, page: String?): Boolean {
        if (imdb != null && imdb == page) return true
        val want = norm(title)
        if (want.isEmpty()) return false
        val clean = cleanTitle(post)
        val same = exact(title, post)
        val y = year.takeIf { !series }
        val yearOk = near(post, y)
        val tagline = clean.split(DASH, 2)
        return when {
            imdb != null && !page.isNullOrEmpty() -> same && yearOk
            y != null && !yearOk && years(post).let { it.isNotEmpty() && !(same && years(title).containsAll(it)) } -> false
            same || (yearOk && norm(clean.split(SUBTITLE, 2)[0]) == want) -> true
            series && tagline.size == 2 && norm(tagline[0]) == want && tagline[1].trim().first().isLetter() -> true
            else -> want.split(' ').size >= 3 && alike(title, clean) >= 0.8
        }
    }

    /** The post names exactly [title]. [cleanTitle] cuts at a year, so for "1917" or "Blade Runner 2049" the post need only start with it. */
    private fun exact(title: String, post: String) = norm(title).let { want ->
        norm(cleanTitle(post)) == want || (years(title).isNotEmpty() && "${norm(post)} ".startsWith("$want "))
    }

    private fun years(t: String) = YEAR.findAll(t).map { it.value.toInt() }.toList()
    private fun near(post: String, year: Int?) = year != null && years(post).any { kotlin.math.abs(it - year) <= 1 }
    private val SUBTITLE = Regex(""":|\s[–—-]\s""")
    // marks (\p{M}) are kept: Hindi and Tamil vowels are marks
    private fun norm(t: String) = t.lowercase().replace("&", "and").replace(Regex("[^\\p{L}\\p{M}\\p{N}]+"), " ").trim()

    private val DASH = Regex("""\s[–—-]\s""")
    private fun alike(title: String, clean: String) = minOf(titleScore(title, clean), titleScore(clean, title))
    private fun fits(title: String, clean: String) = alike(title, clean) >= 0.6

    private val SEQUEL_WORDS =listOf("one", "two", "three", "four", "five", "six", "seven", "eight", "nine", "ten", "eleven", "twelve")
        .withIndex().associate { (i, w) -> w to i + 1 } +
        listOf("first", "second", "third", "fourth", "fifth").withIndex().associate { (i, w) -> w to i + 1 } +
        listOf("ii", "iii", "iv", "v", "vi", "vii", "viii", "ix").withIndex().associate { (i, w) -> w to i + 2 }

    /**
     * Which instalment a title names ("Part Two", "3", "Vol. 2", "III"); 1 when it names none. Title similarity alone
     * let "Dune: Part Two" stand in for "Dune: Part One" when the year was unknown. Lone "i"/"x" aren't counted (X-Men).
     */
    fun sequel(t: String): Int = t.lowercase().split(Regex("[^\\p{L}\\p{N}]+"))
        .firstNotNullOfOrNull { SEQUEL_WORDS[it] ?: it.toIntOrNull()?.takeIf { n -> n in 2..99 } } ?: 1

    /** Year in the post's title (but [own], the wanted name's), else its tag when that is a bare year (NetMirror). */
    private fun postYear(p: JsonObject, own: List<Int>) = years(p.str("title")).firstOrNull { it !in own } ?: YEAR.matchEntire(p.str("tag").trim())?.value?.toInt()

    /** linkList entries for [season]; all of them when none says which season it is. */
    fun forSeason(entries: List<JsonObject>, season: Int): List<JsonObject> {
        val tagged = entries.filter { seasons(it.str("title")).isNotEmpty() }
        return if (tagged.isEmpty()) entries else tagged.filter { season in seasons(it.str("title")) }
    }

    fun height(e: JsonObject) = Stremio.parseHeight("${e.str("quality")} ${e.str("title")}")

    /** Up to two entries: the best the device plays, plus one near 720p. */
    fun qualities(entries: List<JsonObject>, lowEnd: Boolean): List<JsonObject> {
        val ok = entries.filter { e ->
            (e["directLinks"] as? JsonArray)?.isNotEmpty() == true || e["episodesLink"] != null
        }.filter { e -> !lowEnd || canPlayLowEnd(MediaStream(url = "", qualityLabel = e.str("title"), height = height(e), sourceName = "")) }
        val best = ok.maxByOrNull { height(it) } ?: return emptyList()
        val mid = ok.filter { it !== best && height(it) in 1 until height(best) }.minByOrNull { kotlin.math.abs(height(it) - 720) }
        return listOfNotNull(best, mid)
    }

    fun episode(eps: List<JsonObject>, season: Int, episode: Int): JsonObject? = eps.firstOrNull { e ->
        val t = e.str("title")
        SXE.find(t)?.let { it.groupValues[1].toInt() == season && it.groupValues[2].toInt() == episode }
            ?: (EPISODE.find(t)?.groupValues?.drop(1)?.firstOrNull { it.isNotEmpty() }?.toInt() == episode)
    }

    /** Player configs or pages handed back as "streams" (autoEmbed's config-*.json), sometimes served as octet-stream. */
    private val NOT_MEDIA = Regex("\\.(json|txt|xml)([?#]|$)", RegexOption.IGNORE_CASE)

    /** Trial clips a provider labels itself (castle: "… - 1080p - preview"): a few minutes, not the film. Same as web's vega.ts. */
    private val TRIAL = Regex("\\b(preview|sample)\\b", RegexOption.IGNORE_CASE)

    fun toStream(s: JsonObject, entry: JsonObject, provider: String): MediaStream? {
        val url = s.str("link").takeIf { it.startsWith("http") && !NOT_MEDIA.containsMatchIn(it) } ?: return null
        if (TRIAL.containsMatchIn(s.str("server"))) return null
        val type = s.str("type").lowercase()
        val m3u8 = type == "m3u8" || url.substringBefore('?').endsWith(".m3u8")
        val h = s.str("quality").let { q -> q.toIntOrNull()?.takeIf { it in 144..4320 } ?: Stremio.parseHeight(q) }
            .takeIf { it > 0 } ?: height(entry)
        val headers = mapOf("User-Agent" to VegaEngine.USER_AGENT) +
            (s["headers"] as? JsonObject)?.mapValues { (it.value as? JsonPrimitive)?.contentOrNull.orEmpty() }.orEmpty()
        val title = entry.str("title")
        val codec = FourKHdHubParser.codec(title)
        // Providers' server names carry filler ("Unknown · CF Worker", "1080p · Pixeldrain"); the height is appended anyway.
        val server = s.str("server").split(" · ").filter { it.isNotBlank() && it != "Unknown" && !Regex("\\d{3,4}p").matches(it) }
        val label = (server + listOfNotNull(if (h > 0) "${h}p" else null)).joinToString(" ")
        return MediaStream(
            url = url,
            qualityLabel = label.ifBlank { "AUTO" }, // the provider is sourceName; the UI prints it once
            height = h,
            codec = if (codec != null && LowEnd.isHighBitDepth(title)) "$codec 10bit" else codec,
            headers = headers,
            subtitles = (s["subtitles"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }.mapNotNull { t ->
                val uri = t.str("uri").takeIf { it.startsWith("http") } ?: return@mapNotNull null
                val lang = t.str("language")
                SubtitleTrack(uri, lang, t.str("title").ifEmpty { lang }, t.str("type").ifEmpty {
                    if (uri.substringBefore('?').endsWith(".vtt")) "text/vtt" else "application/x-subrip"
                })
            },
            sourceName = provider,
            isDirectFile = !m3u8,
            mimeType = if (m3u8) "application/x-mpegURL" else null
        )
    }
}
