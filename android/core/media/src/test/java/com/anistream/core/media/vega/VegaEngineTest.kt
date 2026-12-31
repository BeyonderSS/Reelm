package com.anistream.core.media.vega

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import com.anistream.domain.model.MediaType
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

class VegaEngineTest {
    @Test fun `NetMirror patch visits userver once, before the request, on old and new provider code`() {
        val visit = "openWebView(userverUrl,{timeoutMs:2e4})"
        val new = VegaSources.patch("try{initialRes=yield axios.get(userverUrl,{a:1})}catch(e){}return yield axios.get(userverUrl,{b:1})")
        assertEquals(1, new.split(visit).size - 1)
        assertTrue(new.contains("try{yield(") && new.contains(");initialRes=yield axios.get(userverUrl,{a:1})")) // initialRes stays the request
        val old = VegaSources.patch("x=`u`;yield axios.get(userverUrl,{c:1});while(Date.now()-startTime<45e3){}")
        assertEquals(1, old.split(visit).size - 1)
        assertTrue(old.contains("startTime<75e3"))
    }

    private val client = OkHttpClient.Builder().connectTimeout(10, java.util.concurrent.TimeUnit.SECONDS).readTimeout(20, java.util.concurrent.TimeUnit.SECONDS).build() // as MediaHttp
    private val engine = VegaEngine(client, { File("src/main/assets/vega-runtime.js").readText() }, ::println)

    @Test
    fun runtimeGlobals() = runBlocking {
        val out = engine.session(emptyMap()) {
            call(
                """[ctx.cheerio.load('<a href="/x">Hi</a>')('a').attr('href'), atob(btoa('ok')),
                   new URL('/p?q=1', 'https://h.io/a/').href, new URLSearchParams({a: 'b c'}).toString(),
                   new TextDecoder().decode(new TextEncoder().encode('é'))]"""
            )
        }.jsonArray.map { it.jsonPrimitive.content }
        assertEquals(listOf("/x", "ok", "https://h.io/p?q=1", "a=b+c", "é"), out)
    }

    /** Providers run in parallel runtimes; one finishing must not break the host calls of those still running. */
    @Test
    fun closingOneRuntimeLeavesOthersWorking() = runBlocking {
        val out = engine.session(emptyMap()) {
            engine.session(emptyMap()) { call("1") }
            call("new Promise(r => setTimeout(() => r('ok'), 1))")
        }.jsonPrimitive.content
        assertEquals("ok", out)
    }

    /** A promise nobody handles must not take down the runtime's other pending host calls (browsers just log it). */
    @Test
    fun unhandledRejectionIsHarmless() = runBlocking {
        val out = engine.session(emptyMap()) {
            call(
                """(async () => {
                     Promise.reject(new Error('a')); new Promise((_, no) => no(new Error('b'))); fetch('http://invalid.invalid/').finally(() => {});
                     const late = Promise.reject(new Error('c')); await new Promise(r => setTimeout(r, 50));
                     let caught = await late.catch(e => e.message);
                     try { await fetch('http://invalid.invalid/') } catch (e) { caught += ' ' + (e && e.message ? 'msg' : 'null') }
                     return caught + ' ' + (Promise.resolve(1) instanceof Promise) })()"""
            )
        }.jsonPrimitive.content
        assertEquals("c msg true", out)
    }

    /** kvStore is per provider and outlives the runtime (and the process, via the state file), as in the Vega app. */
    @Test
    fun kvStorePersists() = runBlocking {
        val file = File.createTempFile("vega-state", ".json").apply { delete(); deleteOnExit() }
        val a = VegaEngine(client, { File("src/main/assets/vega-runtime.js").readText() }, ::println, file)
        a.session(emptyMap(), "netflixMirror") { call("ctx.kvStore.set('t', {token: 'x', ts: 1})") }
        assertEquals("x", a.session(emptyMap(), "netflixMirror") { call("ctx.kvStore.get('t').then(v => v.token)") }.jsonPrimitive.content)
        assertEquals("none", a.session(emptyMap(), "primeMirror") { call("ctx.kvStore.get('t').then(v => v === undefined ? 'none' : 'leak')") }.jsonPrimitive.content)
        val b = VegaEngine(client, { File("src/main/assets/vega-runtime.js").readText() }, ::println, file)
        assertEquals("x", b.session(emptyMap(), "netflixMirror") { call("ctx.kvStore.get('t').then(v => v.token)") }.jsonPrimitive.content)
    }

    /** Server cookies fill in what the provider's own Cookie header lacks; the provider's win on a clash; other hosts get the jar only. */
    @Test
    fun cookieJarMergesWithProviderCookies() {
        val jar = VegaEngine.Jar()
        val site = "https://net52.cc/mobile/home".toHttpUrl()
        jar.save(site, listOfNotNull(
            okhttp3.Cookie.parse(site, "t_hash_t=server; Max-Age=600; path=/; domain=net52.cc"),
            okhttp3.Cookie.parse(site, "addhash=old; Max-Age=600; path=/")
        ))
        val call = jar.forCall(site, "addhash=mine; hd=on")
        fun names(u: String) = call.loadForRequest(u.toHttpUrl()).joinToString("; ") { "${it.name}=${it.value}" }
        assertEquals("addhash=mine; hd=on; t_hash_t=server", names("https://net52.cc/mobile/verify2.php"))
        assertEquals("t_hash_t=server", names("https://userver.net52.cc/"))
        call.saveFromResponse(site, listOfNotNull(okhttp3.Cookie.parse(site, "hd=off; Max-Age=60; path=/")))
        assertEquals("addhash=mine; hd=off; t_hash_t=server", names("https://net52.cc/x"))
    }

    /** The id search's pick wins over the title's; when it fails, the title search still decides and the breaker sees no failure. */
    @Test
    fun idSearch() = runBlocking {
        fun files(byTitle: String, byId: String) = mapOf(
            "posts" to "exports.getSearchPosts = async ({searchQuery: q}) => q.startsWith('tt') ? $byId : $byTitle",
            "meta" to "exports.getMeta = async ({link}) => ({imdbId: link === 'romaji' ? 'tt21209876' : '', type: 'movie', linkList: [{title: '1080p', directLinks: [{link}]}]})",
            "stream" to "exports.getStream = async ({link}) => [{server: 's', link: 'https://x.y/' + link + '.mp4', quality: '1080'}]"
        )
        val dead = "(await fetch('http://invalid.invalid/'), [])"
        suspend fun urls(p: String, byTitle: String, byId: String): Pair<Boolean, List<String>> {
            var searched = false
            val out = engine.streams(files(byTitle, byId), p, p, "Solo Leveling", 2024, MediaType.MOVIE, 0, 0, lowEnd = false, searched = { searched = true }, imdb = "tt21209876")
            return searched to out.map { it.url.substringAfterLast('/') }
        }
        val exact = "[{title: 'Solo Leveling (2024)', link: 'title'}]"
        assertEquals(true to listOf("romaji.mp4"), urls("a", exact, "[{title: 'Ore Dake Level Up na Ken', link: 'romaji'}]"))
        assertEquals(true to listOf("title.mp4"), urls("b", exact, dead))
        assertEquals(true to emptyList<String>(), urls("c", "[]", dead))
        // no page id: another instalment from the id search is refused
        assertEquals(true to listOf("title.mp4"), urls("e", exact, "[{title: 'Solo Leveling 2 (2024)', link: 'two'}]"))
        // a hanging id search is cut off after 8 s, and the runtime still answers the next calls
        java.net.ServerSocket(0).use { hang ->
            val t0 = System.currentTimeMillis()
            assertEquals(true to listOf("title.mp4"), urls("f", exact, "(await fetch('http://127.0.0.1:${hang.localPort}/').catch(() => fetch('http://127.0.0.1:${hang.localPort}/')), [])"))
            assertTrue(System.currentTimeMillis() - t0 in 7_500..11_000)
        }
        assertTrue(runCatching { urls("d", dead, "[]") }.exceptionOrNull() is VegaEngine.SearchFailed)
    }

    /** Live: hdhub4u search → meta → stream for Inception. Run with -Pvega.live. */
    @Test
    fun hdhub4uInception() = runBlocking {
        assumeTrue(System.getProperty("vega.live") == "true")
        val base = "https://cdn.jsdelivr.net/gh/Zenda-Cross/vega-providers@4ecbc98e12da870ffc06b41bd7affe4b1fe316f0/dist/hdhub4u"
        val files = listOf("posts", "meta", "stream").associateWith { f ->
            client.newCall(Request.Builder().url("$base/$f.js").build()).execute().use { it.body!!.string() }
        }
        val start = System.currentTimeMillis()
        val streams = engine.session(files) {
            val posts = call("posts.getSearchPosts({searchQuery:'Inception',page:1,providerValue:'hdhub4u',signal:new AbortController().signal,providerContext:ctx})").jsonArray
            println("posts: ${posts.size} ${posts.firstOrNull()}")
            val link = posts.first { "inception" in it.jsonObject["title"].toString().lowercase() }.jsonObject["link"]!!
            val meta = call("meta.getMeta({link:$link,provider:'hdhub4u',providerContext:ctx})").jsonObject
            val entry = (meta["linkList"] as JsonArray).map { it.jsonObject }.first { "1080" in it["title"].toString() }
            println("meta: ${meta["title"]} ${meta["type"]} -> $entry")
            val target = (entry["directLinks"] as? JsonArray)?.first()?.jsonObject?.get("link") ?: entry["episodesLink"]!!
            call("stream.getStream({link:$target,type:'movie',signal:new AbortController().signal,providerContext:ctx,isDownload:false})").jsonArray
        }
        println("streams in ${System.currentTimeMillis() - start} ms: $streams")
        assertTrue(streams.any { (it as JsonObject)["link"]!!.jsonPrimitive.content.startsWith("http") })
    }

    /** Live: the app's whole per-provider pipeline on the server's pinned commit + first 10 enabled. Run with -Pvega.live;
     *  -Pvega.commit / -Pvega.providers (comma list) test a candidate commit or other providers instead. */
    @Test
    fun pipeline() = runBlocking {
        assumeTrue(System.getProperty("vega.live") == "true")
        val reg = runCatching {
            client.newCall(Request.Builder().url("https://reelm-api.ssbeyonder.workers.dev/v1/sources").build()).execute()
                .use { VegaSources.parseRegistry(kotlinx.serialization.json.Json.parseToJsonElement(it.body!!.string()).jsonObject["vega"]) }
        }.getOrNull() ?: VegaSources.DEFAULT
        val commit = System.getProperty("vega.commit") ?: reg.commit
        val base = "https://cdn.jsdelivr.net/gh/Zenda-Cross/vega-providers@$commit/dist"
        val titles = listOf(Quad("Spider-Man: No Way Home", 2021, 0, 0, "tt10872600"), Quad("Breaking Bad", 2008, 2, 3, "tt0903747"))
        val results = coroutineScope {
            (System.getProperty("vega.providers")?.split(",") ?: reg.enabled.take(10)).map { p ->
                async(Dispatchers.IO) {
                    val files = listOf("posts", "meta", "stream", "episodes").mapNotNull { f ->
                        client.newCall(Request.Builder().url("$base/$p/$f.js").build()).execute().use { r -> if (r.isSuccessful) f to r.body!!.string() else null }
                    }.toMap()
                    titles.map { (title, year, s, e, id) ->
                        val start = System.currentTimeMillis()
                        val out = runCatching {
                            withTimeout(60_000) {
                                engine.streams(files, p, p, title, year, if (s > 0) MediaType.SERIES else MediaType.MOVIE, s, e, lowEnd = false, imdb = id)
                            }
                        }
                        "$p $title: ${System.currentTimeMillis() - start} ms " + out.fold(
                            { l -> "${l.size} streams ${l.map { "${it.qualityLabel} ${it.url.take(60)}" }}" }, { "FAIL $it".take(500) })
                    }
                }
            }.awaitAll().flatten()
        }
        println("=== vega $commit\n" + results.joinToString("\n"))
    }

    /** Live: the NetMirror providers unlock a session (~35 s ad-verify poll, then cached) and return HLS. Run with -Pvega.live. */
    @Test
    fun netMirrors() = runBlocking {
        assumeTrue(System.getProperty("vega.live") == "true")
        val base = "https://cdn.jsdelivr.net/gh/Zenda-Cross/vega-providers@988c7b6bfb3a6c8524f03c9dbb4c865a6c0e7168/dist"
        val cases = listOf(
            "netflixMirror" to Quad("Red Notice", 2021, 0, 0), "netflixMirror" to Quad("Stranger Things", 2016, 1, 1),
            "primeMirror" to Quad("The Tomorrow War", 2021, 0, 0), "primeMirror" to Quad("The Boys", 2019, 1, 1),
            "disneyMirror" to Quad("Loki", 2021, 1, 1)
        )
        val results = cases.map { (p, q) ->
            val files = listOf("posts", "meta", "stream", "episodes").mapNotNull { f ->
                client.newCall(Request.Builder().url("$base/$p/$f.js").build()).execute().use { r -> if (r.isSuccessful) f to VegaSources.patch(r.body!!.string()) else null }
            }.toMap()
            val start = System.currentTimeMillis()
            val out = runCatching {
                withTimeout(90_000) { engine.streams(files, p, p, q.a, q.b, if (q.c > 0) MediaType.SERIES else MediaType.MOVIE, q.c, q.d, lowEnd = false) }
            }
            val ms = System.currentTimeMillis() - start
            out.getOrNull()?.firstOrNull()?.let { s ->
                val code = client.newCall(Request.Builder().url(s.url).apply { s.headers.forEach { (k, v) -> header(k, v) } }.build()).execute()
                    .use { r -> "${r.code} ${r.body!!.string().lines().take(4)}" }
                println("$p ${q.a}: playlist -> $code")
            }
            "$p ${q.a}: $ms ms " + out.fold({ l -> "${l.size} streams ${l.map { "${it.qualityLabel} ${it.url.take(80)} ${it.headers.keys}" }}" }, { "FAIL $it".take(500) })
        }
        println("=== netmirror\n" + results.joinToString("\n"))
        assertTrue(results.joinToString(), results.all { "FAIL" !in it && !it.contains(" 0 streams") })
    }

    /** Live: Mirror mode's rows per mirror, then the first row title's streams by its mirror id (no search). Run with -Pvega.live. */
    @Test
    fun mirrorRowsAndPlay() = runBlocking {
        assumeTrue(System.getProperty("vega.live") == "true")
        val base = "https://cdn.jsdelivr.net/gh/Zenda-Cross/vega-providers@70f69e58af852bb39b7a24a57a000622dfc35d0b/dist"
        val out = listOf("netflixMirror", "primeMirror", "disneyMirror").map { p ->
            val files = listOf("catalog", "posts", "meta", "stream", "episodes").associateWith { f ->
                client.newCall(Request.Builder().url("$base/$p/$f.js").build()).execute().use { VegaSources.patch(it.body!!.string()) }
            }
            var t = System.currentTimeMillis()
            val rows = withTimeout(120_000) { engine.mirrorRows(files, p) }
            val rowsMs = System.currentTimeMillis() - t
            val first = rows.first().second.first()
            t = System.currentTimeMillis()
            val streams = withTimeout(120_000) {
                engine.streams(files, p, p, first["title"]!!.jsonPrimitive.content, null, MediaType.MOVIE, 0, 0, lowEnd = false, known = first)
                    .ifEmpty { engine.streams(files, p, p, first["title"]!!.jsonPrimitive.content, null, MediaType.SERIES, 1, 1, lowEnd = false, known = first) }
            }
            val playlist = streams.firstOrNull()?.let { s ->
                client.newCall(Request.Builder().url(s.url).apply { s.headers.forEach { (k, v) -> header(k, v) } }.build()).execute().use { r -> "${r.code} ${r.body!!.string().lines().take(2)}" }
            }
            "$p: ${rows.size} rows ${rows.map { "${it.first}(${it.second.size})" }} in $rowsMs ms; ${first["title"]} -> ${streams.size} streams in ${System.currentTimeMillis() - t} ms, playlist $playlist"
        }
        println("=== mirrors\n" + out.joinToString("\n"))
        assertTrue(out.joinToString(), out.none { "-> 0 streams" in it })
    }

    /**
     * Live: Mirror mode's stages from a cold engine (no stored unlock), then warm, plus the Cinemeta exact-title search
     * each row title used to wait for (8 at a time, as on a phone). Run with -Pvega.live.
     */
    @Test
    fun mirrorRowsTimings() = runBlocking {
        assumeTrue(System.getProperty("vega.live") == "true")
        val base = "https://cdn.jsdelivr.net/gh/Zenda-Cross/vega-providers@70f69e58af852bb39b7a24a57a000622dfc35d0b/dist"
        val cold = VegaEngine(client, { File("src/main/assets/vega-runtime.js").readText() }, {}, File.createTempFile("vega-state", ".json").apply { delete() })
        val gate = kotlinx.coroutines.sync.Semaphore(8)
        fun since(t: Long) = System.currentTimeMillis() - t
        val out = listOf("netflixMirror", "primeMirror", "disneyMirror").map { p ->
            val files = listOf("catalog", "posts").associateWith { f ->
                client.newCall(Request.Builder().url("$base/$p/$f.js").build()).execute().use { VegaSources.patch(it.body!!.string()) }
            }
            var t = System.currentTimeMillis()
            val first = withTimeout(120_000) { cold.mirrorRows(files, p) }
            val coldMs = since(t)
            t = System.currentTimeMillis()
            val rows = withTimeout(120_000) { cold.mirrorRows(files, p) }
            val warmMs = since(t)
            val titles = rows.flatMap { it.second }.mapNotNull { it["title"]?.jsonPrimitive?.content }.distinct()
            t = System.currentTimeMillis()
            val hits = coroutineScope {
                titles.map { title -> async(Dispatchers.IO) { gate.withPermit {
                    val q = java.net.URLEncoder.encode(com.anistream.core.media.Stremio.searchQuery(title), "UTF-8").replace("+", "%20")
                    listOf("movie", "series").map { type -> async { runCatching {
                        client.newCall(Request.Builder().url("${com.anistream.core.media.Stremio.CINEMETA_BASE}/catalog/$type/top/search=$q.json").build()).execute().use { it.body!!.string() }
                    }.getOrDefault("") } }.awaitAll().any { "\"name\":" in it }
                } } }.awaitAll()
            }
            "$p: cold ${first.size} rows in $coldMs ms; warm ${rows.size} rows in $warmMs ms; cinemeta ${titles.size} titles (${hits.count { it }} answered) in ${since(t)} ms"
        }
        println("=== mirror timings\n" + out.joinToString("\n"))
    }

    private data class Quad(val a: String, val b: Int, val c: Int, val d: Int, val id: String? = null)
}
