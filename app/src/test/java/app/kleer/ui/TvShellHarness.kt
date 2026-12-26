package app.kleer.ui

import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.test.ext.junit.rules.ActivityScenarioRule
import app.kleer.core.CoreFacade
import app.kleer.core.SafeDiagnostics
import kotlinx.serialization.json.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import java.lang.reflect.Proxy

/**
 * Drives the television shell ([TvShell]) on the JVM with a stand-in core, pressing the remote's keys and reading
 * where focus is. Shared by the television navigation tests.
 */
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
internal class TvShellDriver(private val compose: AndroidComposeTestRule<ActivityScenarioRule<ComponentActivity>, ComponentActivity>) {
    /** Content description (or text) of every focused node, joined; "(nothing)" when focus is nowhere. */
    fun focused(): String = compose.onAllNodes(isFocused(), useUnmergedTree = false).fetchSemanticsNodes().joinToString(" | ") { node ->
        (node.config.getOrNull(SemanticsProperties.ContentDescription)?.joinToString() ?: node.config.getOrNull(SemanticsProperties.Text)?.joinToString { it.text }).toString()
    }.ifEmpty { "(nothing)" }

    /** Waits, within reason, for the stand-in core's answer to put focus on [expected]. */
    fun awaitFocus(expected: String, settleAfter: Long = 1_000) {
        val deadline = System.currentTimeMillis() + 10_000
        while (focused() != expected && System.currentTimeMillis() < deadline) settle(100)
        assertEquals(expected, focused())
        settle(settleAfter)
    }

    /** Waits for focus to satisfy [check] and returns where it is. */
    fun awaitFocusWhere(check: (String) -> Boolean): String {
        val deadline = System.currentTimeMillis() + 10_000
        while (!check(focused()) && System.currentTimeMillis() < deadline) settle(100)
        assertTrue("focus on ${focused()}", check(focused()))
        return focused()
    }

    /** Lets [ms] of the screen's own time pass, with the stand-in core's updates delivered along the way. */
    fun settle(ms: Long) {
        var left = ms
        while (left > 0) {
            compose.mainClock.advanceTimeBy(minOf(50, left)); left -= 50
            Thread.sleep(5)
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
        }
    }

    fun press(key: Int, settleAfter: Long = 400) {
        val at = android.os.SystemClock.uptimeMillis()
        compose.runOnUiThread {
            // The activity's window only: Robolectric gives a dialog (a sheet on TV) no window focus, so sheets are
            // left to the television checks.
            compose.activity.dispatchKeyEvent(KeyEvent(at, at, KeyEvent.ACTION_DOWN, key, 0))
            compose.activity.dispatchKeyEvent(KeyEvent(at, at, KeyEvent.ACTION_UP, key, 0))
        }
        settle(settleAfter)
    }

    /** A real hold: one down, repeats flagged as a long press, one up. */
    fun hold(key: Int, repeats: Int = 6, settleAfter: Long = 1_200) {
        fun send(action: Int, repeat: Int = 0, flags: Int = 0) {
            val at = android.os.SystemClock.uptimeMillis()
            compose.runOnUiThread { compose.activity.dispatchKeyEvent(KeyEvent(at, at, action, key, repeat, 0, -1, 0, flags)) }
        }
        send(KeyEvent.ACTION_DOWN); settle(60)
        for (i in 1..repeats) { send(KeyEvent.ACTION_DOWN, i, if (i == 1) KeyEvent.FLAG_LONG_PRESS else 0); settle(50) }
        send(KeyEvent.ACTION_UP); settle(settleAfter)
    }

    /**
     * Presses a control by its spoken name through its click action. For a sheet's rows: a sheet is a dialog, and
     * Robolectric gives a dialog's window no focus, so no key reaches it here.
     */
    fun click(description: String, settleAfter: Long = 1_500) {
        compose.onAllNodes(androidx.compose.ui.test.hasContentDescription(description) or androidx.compose.ui.test.hasText(description))
            .onFirst().performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        settle(settleAfter)
    }

    /** Keys sent faster than a frame apart, the way a held D-pad repeats. */
    fun burst(key: Int, count: Int, gapMs: Long = 16) {
        repeat(count) { press(key, settleAfter = gapMs) }
        settle(400)
    }

    private var core: CoreFacade? = null

    /** Closes the stand-in core [start] was given. */
    fun close() { core?.close(); core = null; forgetSharedPlayer() }

    /** [initialFocus] null: any first focus will do. */
    fun start(core: CoreFacade = standInCore(), initialFocus: String? = "More info about Film 1") {
        this.core = core
        compose.mainClock.autoAdvance = false
        lateinit var inputMode: InputModeManager
        compose.setContent {
            inputMode = LocalInputModeManager.current
            KleerTheme(true) { TvShell(core, null, {}) }
        }
        compose.mainClock.advanceTimeByFrame()
        // A television is never in touch mode; Robolectric's window starts in it.
        compose.runOnUiThread { assertTrue(inputMode.requestInputMode(InputMode.Keyboard)) }
        settle(1_000)
        if (initialFocus != null) awaitFocus(initialFocus) else { awaitFocusWhere { it != "(nothing)" }; settle(1_000) }
    }

    companion object {
        /**
         * The app has one player per process, tied to the core it was first given. A test's core is closed when the test
         * ends, so the next test in the same JVM would get a player that can no longer save, and a false "Playback
         * history could not be saved" banner the first time anything stops playback (a profile switch does).
         */
        fun forgetSharedPlayer() {
            val runtime = app.kleer.playback.PlaybackRuntime
            runtime.javaClass.getDeclaredField("owner").apply { isAccessible = true }.set(runtime, null)
        }

        const val BASE = "https://provider.test/manifest.json"
        fun title(id: String, type: String, name: String) = buildJsonObject { put("id", id); put("type", type); put("name", name) }
        fun shelf(type: String, catalog: String, prefix: String, count: Int) = buildJsonArray { add(buildJsonObject {
            put("request", buildJsonObject { put("base", BASE); put("path", buildJsonObject { put("type", type); put("id", catalog) }) })
            put("content", buildJsonObject { put("type", "Ready"); put("content", buildJsonArray {
                repeat(count) { add(title("$catalog-$type-$it", type, "$prefix ${it + 1}")) } }) })
        }) }
        fun watching(id: String, type: String, name: String, video: String?, minute: Int, modified: String) = buildJsonObject {
            put("_id", id); put("type", type); put("name", name); put("_mtime", modified); put("_ctime", "2026-01-01T00:00:00Z")
            put("state", buildJsonObject { put("timeOffset", minute * 60_000L); put("duration", 50 * 60_000L); video?.let { put("video_id", it) } })
        }

        /** Titles with a viewing history, for Viewing stats: hours watched, times finished, last watched. */
        fun watchedHistory() = buildJsonObject {
            listOf(Triple("top-series-0", "series", "Show 1") to 30L, Triple("top-movie-0", "movie", "Film 1") to 3L,
                Triple("top-series-1", "series", "Show 2") to 12L, Triple("top-movie-1", "movie", "Film 2") to 2L).forEach { (t, hours) ->
                val (id, type, name) = t
                put(id, buildJsonObject {
                    put("_id", id); put("type", type); put("name", name); put("_mtime", "2026-11-12T05:00:00Z"); put("_ctime", "2026-01-01T00:00:00Z")
                    put("state", buildJsonObject { put("timeOffset", 0); put("duration", 50 * 60_000L); put("overallTimeWatched", hours * 3_600_000L)
                        put("timesWatched", if (type == "movie") 1 else hours.toInt()); put("lastWatched", "2026-11-12T05:00:00Z") })
                })
            }
        }

        /** A saved title with a Watched mark and nothing to resume. */
        fun finished(id: String, type: String, name: String, modified: String = "2026-10-01T05:00:00Z") = buildJsonObject {
            put("_id", id); put("type", type); put("name", name); put("_mtime", modified); put("_ctime", "2026-01-01T00:00:00Z")
            put("state", buildJsonObject { put("timeOffset", 0L); put("duration", 0L); put("timesWatched", 1) })
        }

        /** [seasons] seasons of [perSeason] episodes (two of eight by default), with ids "<series>:<season>:<episode>". */
        fun episodes(id: String, seasons: Int = 2, perSeason: Int = 8) = buildJsonArray {
            for (season in 1..seasons) for (episode in 1..perSeason) add(buildJsonObject {
                put("id", "$id:$season:$episode"); put("title", "Chapter $season.$episode"); put("season", season); put("episode", episode)
                put("released", "%04d-01-%02dT00:00:00Z".format(2000 + season, 1 + (episode - 1) % 28))
            })
        }

        /** The person the stand-in search knows: a search for her finds her films and series by credit, not by title. */
        const val PERSON = "Ava Stone"
        val personMovies = listOf("Night Train", "Harbor Lights", "Paper Moon", "Cold Water", "The Long Road", "Glass Houses", "Summer Rain", "Iron Bay")
        val personSeries = listOf("Northern Line", "The Firm", "Saltmarsh")

        private fun found(type: String, names: List<String>) = buildJsonObject {
            put("request", buildJsonObject { put("base", BASE); put("path", buildJsonObject { put("type", type); put("id", "top") }) })
            put("content", buildJsonObject { put("type", "Ready"); put("content", buildJsonArray {
                names.forEachIndexed { index, name -> add(title("found-$type-$index", type, name)) } }) })
        }

        /** Search rows as an addon answers them: titles carrying the query, or for [PERSON] her credits and one documentary. */
        fun searchAnswer(query: String): List<JsonObject> =
            if (query.trim().equals(PERSON, ignoreCase = true)) listOf(found("movie", personMovies + "$PERSON: A Life"), found("series", personSeries))
            else if (query.trim().equals(EXACT, ignoreCase = true)) listOf(found("movie", listOf("$EXACT Again", EXACT, "Return to $EXACT")))
            else listOf(found("movie", List(18) { "$query ${it + 1}" }))

        /** A title search whose answer holds the title itself, second, among near ones ("found-movie-1"). */
        const val EXACT = "Harbor Lights"

        /**
         * A core whose model is this document: four shelves, five titles in progress, whichever title's page was asked
         * for (series with [withEpisodes] get [seasons] seasons of [perSeason] episodes), three sources for any video, and search results for any query.
         * Every action the app sends is added to [dispatched], when given, as "<field> <action JSON>".
         */
        fun standInCore(withEpisodes: Boolean = false, seasons: Int = 2, perSeason: Int = 8, showAt: String? = null,
            dispatched: MutableList<String>? = null, signedInAs: String? = null,
            /** Every addon answers with no sources at all. */
            noSources: Boolean = false,
            /** The addon has no catalogs: Home has no shelves and offers "Manage addons". */
            noCatalogs: Boolean = false,
            /** Title pages list these actors (links of category "Cast"). */
            cast: List<String> = emptyList(),
            /** The library's titles carry a viewing history (time watched, times finished, last watched). */
            history: Boolean = false,
            /** More library items, keyed by their "_id" (see [watching], [finished]). */
            library: List<JsonObject> = emptyList(),
            /** Every title page carries these YouTube ids as its trailers (`trailerStreams`). */
            trailers: List<String> = emptyList(),
            emptyLibrary: Boolean = false): CoreFacade {
            var model = buildJsonObject {
                put("ctx", buildJsonObject { put("profile", buildJsonObject {
                    signedInAs?.let { email -> put("auth", buildJsonObject {
                        put("key", "kls_standin"); put("user", buildJsonObject { put("_id", "u1"); put("email", email) })
                    }) }
                    put("addons", buildJsonArray { add(buildJsonObject {
                    put("transportUrl", BASE)
                    put("manifest", buildJsonObject {
                        put("id", "provider"); put("name", "Provider"); put("types", buildJsonArray { add("movie"); add("series") })
                        put("resources", buildJsonArray { add("catalog"); add("meta"); add("stream") })
                        put("catalogs", if (noCatalogs) buildJsonArray { } else buildJsonArray {
                            add(buildJsonObject { put("type", "movie"); put("id", "top"); put("name", "Popular") })
                            add(buildJsonObject { put("type", "series"); put("id", "top"); put("name", "Popular") })
                            add(buildJsonObject { put("type", "movie"); put("id", "new"); put("name", "New") })
                            add(buildJsonObject { put("type", "series"); put("id", "new"); put("name", "New") })
                        })
                    })
                }) }) }) })
                put("board", buildJsonObject { put("catalogs", if (noCatalogs) buildJsonArray { } else buildJsonArray {
                    add(shelf("movie", "top", "Film", 14)); add(shelf("series", "top", "Show", 14))
                    add(shelf("movie", "new", "Premiere", 14)); add(shelf("series", "new", "Pilot", 14))
                }) })
                put("library", buildJsonObject { put("items", if (emptyLibrary) JsonObject(emptyMap()) else if (history) watchedHistory() else buildJsonObject {
                    put("w1", watching("w1", "series", "War", "w1:1:4", 2, "2026-11-12T05:00:00Z"))
                    put("w2", watching("w2", "series", "Dexter", "w2:1:7", 1, "2026-11-12T04:00:00Z"))
                    put("w3", watching("w3", "movie", "Interstellar", null, 20, "2026-11-11T05:00:00Z"))
                    put("w4", watching("w4", "movie", "Dune", null, 30, "2026-11-10T05:00:00Z"))
                    put("w5", watching("w5", "series", "Nocturne", "w5:1:1", 5, "2026-11-09T05:00:00Z"))
                    // Show 1 in progress at [showAt] (a video id "top-series-0:<season>:<episode>").
                    showAt?.let { put("top-series-0", watching("top-series-0", "series", "Show 1", it, 5, "2026-11-01T05:00:00Z")) }
                    library.forEach { put(it["_id"]!!.jsonPrimitive.content, it) }
                }) })
            }
            fun page(path: JsonObject): JsonObject {
                val id = path["id"]!!.jsonPrimitive.content; val type = path["type"]!!.jsonPrimitive.content
                val base = if (withEpisodes && type == "series") JsonObject(title(id, type, "The title's page") + ("videos" to episodes(id, seasons, perSeason)))
                    else title(id, type, "The title's page")
                val withTrailers = if (trailers.isEmpty()) base else JsonObject(base + ("trailerStreams" to buildJsonArray {
                    trailers.forEach { id -> add(buildJsonObject { put("ytId", id); put("title", "Trailer") }) }
                }))
                return if (cast.isEmpty()) withTrailers else JsonObject(withTrailers + ("links" to buildJsonArray {
                    cast.forEach { name -> add(buildJsonObject { put("name", name); put("category", "Cast"); put("url", "stremio:///search?search=$name") }) }
                }))
            }
            fun streams(path: JsonObject) = buildJsonArray { add(buildJsonObject {
                put("request", buildJsonObject { put("base", BASE); put("path", path) })
                put("content", buildJsonObject { put("type", "Ready"); put("content", buildJsonArray {
                    if (!noSources) for (quality in listOf("2160p", "1080p", "720p")) add(buildJsonObject {
                        put("name", "Provider $quality"); put("title", "Source $quality")
                        put("url", "https://media.test/${path["id"]!!.jsonPrimitive.content}/$quality.mkv")
                    })
                }) })
            }) }
            fun dispatch(field: String, action: JsonObject) {
                dispatched?.let { synchronized(it) { it += "$field $action" } }
                val args = (action["args"] as? JsonObject)?.get("args") as? JsonObject
                when (field) {
                    // A profile switch signs the core in with another session: the library becomes that person's.
                    "Ctx" -> if ((action["args"] as? JsonObject)?.get("action")?.jsonPrimitive?.content == "Authenticate") {
                        val token = args?.get("token")?.jsonPrimitive?.content
                        if (token != null) synchronized(this) {
                            val ctx = model["ctx"]!!.jsonObject; val profile = ctx["profile"]!!.jsonObject
                            val auth = JsonObject(profile["auth"]!!.jsonObject + ("key" to JsonPrimitive(token)))
                            model = JsonObject(model + ("ctx" to JsonObject(ctx + ("profile" to JsonObject(profile + ("auth" to auth))))) +
                                ("library" to buildJsonObject { put("items", buildJsonObject {
                                    put("s1", watching("s1", "series", "Bluey", "s1:2:3", 3, "2026-11-12T05:00:00Z"))
                                    put("s2", watching("s2", "movie", "Paddington", null, 25, "2026-11-11T05:00:00Z"))
                                }) }))
                        }
                    }
                    "MetaDetails" -> {
                        val path = args?.get("metaPath") as? JsonObject
                        val streamPath = args?.get("streamPath") as? JsonObject
                        val details = if (action["action"]?.jsonPrimitive?.content == "Load" && path != null) buildJsonObject {
                            put("selected", buildJsonObject { put("metaPath", path); streamPath?.let { put("streamPath", it) } })
                            put("metaItems", buildJsonArray { add(buildJsonObject {
                                put("request", buildJsonObject { put("base", BASE); put("path", path) })
                                put("content", buildJsonObject { put("type", "Ready"); put("content", page(path)) })
                            }) })
                            if (streamPath != null) put("streams", streams(streamPath))
                        } else JsonObject(emptyMap())
                        synchronized(this) { model = JsonObject(model + ("metaDetails" to details)) }
                    }
                    // A catalog page (Home's "See all", a genre): twenty titles of the catalog asked for.
                    "Discover" -> {
                        val request = args?.get("request") as? JsonObject
                        val discover = if (action["action"]?.jsonPrimitive?.content == "Load" && request != null) buildJsonObject {
                            put("selected", buildJsonObject { put("request", request) })
                            put("catalog", buildJsonArray { add(buildJsonObject {
                                put("request", request)
                                put("content", buildJsonObject { put("type", "Ready"); put("content", buildJsonArray {
                                    repeat(20) { add(title("catalog-$it", "movie", "Catalog title ${it + 1}")) } }) })
                            }) })
                        } else JsonObject(emptyMap())
                        synchronized(this) { model = JsonObject(model + ("discover" to discover)) }
                    }
                    "Search" -> if (action["action"]?.jsonPrimitive?.content == "Load") {
                        val query = (args?.get("extra") as? JsonArray)?.firstNotNullOfOrNull { (it as? JsonArray)?.getOrNull(1)?.jsonPrimitive?.content }.orEmpty()
                        val search = buildJsonObject {
                            put("selected", buildJsonObject { put("extra", buildJsonArray { add(buildJsonArray { add("search"); add(query) }) }) })
                            put("catalogs", JsonArray(searchAnswer(query).map { JsonArray(listOf(it)) }))
                        }
                        synchronized(this) { model = JsonObject(model + ("search" to search)) }
                    }
                }
            }
            // The facade's constructor and its driver are internal to the core module: reach them as the JVM sees them.
            val driverType = Class.forName("app.kleer.core.CoreDriver")
            val driver = Proxy.newProxyInstance(driverType.classLoader, arrayOf(driverType)) { _, method, arguments ->
                when (method.name) {
                    "snapshot" -> synchronized(this) { model }.toString()
                    // No native revision here: every poll looks at the model, which this stand-in changes in place.
                    "revision" -> -1L
                    "dispatch" -> { dispatch(arguments[0] as String, arguments[1] as JsonObject); null }
                    else -> null
                }
            }
            // The full constructor (driver, diagnostics, storage, then any tuning values, left at their defaults).
            val constructor = CoreFacade::class.java.declaredConstructors
                .filter { !it.isSynthetic && it.parameterTypes.firstOrNull() == driverType }.maxBy { it.parameterCount }
            constructor.isAccessible = true
            val tuning = constructor.parameterTypes.drop(3).map { type -> if (type == java.lang.Long.TYPE) 30_000L else error("unknown $type") }
            return constructor.newInstance(driver, SafeDiagnostics(), null, *tuning.toTypedArray()) as CoreFacade
        }
    }
}
