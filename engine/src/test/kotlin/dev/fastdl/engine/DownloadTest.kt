package dev.fastdl.engine

import com.sun.net.httpserver.HttpServer
import okhttp3.OkHttpClient
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.Executors
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The engine against a local server: the same checks FastDL for Windows has (ranges, resume, changed file, no ranges, errors, pause). */
class DownloadTest {
    private val size = 6 * 1024 * 1024
    private val v1 = ByteArray(size) { ((it * 31 + 7) % 251).toByte() }
    private val v2 = ByteArray(size) { ((it * 17 + 3) % 251).toByte() } // same length, different bytes
    private val client = OkHttpClient()
    private val dir: File = Files.createTempDirectory("fastdl-test").toFile()
    private val servers = mutableListOf<HttpServer>()

    private inner class Server(files: Map<String, Pair<ByteArray, String>>, honorRanges: Boolean = true, chunkDelayMs: Long = 0) {
        val ranges: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val http: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        fun url(path: String) = "http://127.0.0.1:${http.address.port}$path"

        init {
            http.createContext("/") { ex ->
                val file = files[ex.requestURI.path]
                if (file == null) {
                    ex.sendResponseHeaders(404, -1)
                    ex.close()
                    return@createContext
                }
                val (body, etag) = file
                ex.responseHeaders.add("ETag", etag)
                val range = ex.requestHeaders.getFirst("Range")
                try {
                    if (range != null && honorRanges) {
                        ranges.add(range)
                        val (a, b) = Regex("""bytes=(\d+)-(\d+)""").matchEntire(range)!!.destructured
                        val from = a.toInt()
                        val to = minOf(b.toInt(), body.size - 1)
                        ex.responseHeaders.add("Content-Range", "bytes $from-$to/${body.size}")
                        ex.sendResponseHeaders(206, (to - from + 1).toLong())
                        ex.responseBody.use { out ->
                            var i = from
                            while (i <= to) {
                                val n = minOf(65536, to - i + 1)
                                out.write(body, i, n)
                                i += n
                                if (chunkDelayMs > 0) Thread.sleep(chunkDelayMs)
                            }
                        }
                    } else {
                        ex.sendResponseHeaders(200, body.size.toLong())
                        ex.responseBody.use { it.write(body) }
                    }
                } catch (_: Exception) {
                    // the client hung up (a paused download, a piece handed to another connection)
                } finally {
                    ex.close()
                }
            }
            http.executor = Executors.newCachedThreadPool()
            http.start()
            servers += http
        }
    }

    @AfterTest
    fun cleanup() {
        servers.forEach { it.stop(0) }
        dir.deleteRecursively()
    }

    private fun download(url: String, connections: Int = 4) = Download("t", url, dir, client, connections)

    @Test
    fun downloadsOverSeveralConnections() {
        val s = Server(mapOf("/v1.bin" to (v1 to "\"v1\"")))
        val d = download(s.url("/v1.bin"))
        d.run()
        assertEquals(Status.DONE, d.status, d.error)
        assertContentEquals(v1, d.file!!.readBytes())
        assertTrue(s.ranges.count { it != "bytes=0-0" } >= 4, "several pieces: ${s.ranges}")
        assertTrue(dir.listFiles()!!.none { it.name.endsWith(".part") || it.name.endsWith(".fdl") }, "no leftovers")
    }

    @Test
    fun serverWithoutRangesStillWorksOverOneConnection() {
        val s = Server(mapOf("/v1.bin" to (v1 to "\"v1\"")), honorRanges = false)
        val d = download(s.url("/v1.bin"))
        d.run()
        assertEquals(Status.DONE, d.status, d.error)
        assertContentEquals(v1, d.file!!.readBytes())
    }

    @Test
    fun cookiesStayWithTheirSite() {
        val seen = Collections.synchronizedMap(HashMap<String, MutableSet<String?>>())
        lateinit var http: HttpServer
        http = HttpServer.create(InetSocketAddress("0.0.0.0", 0), 0).apply {
            createContext("/") { ex ->
                seen.getOrPut(ex.requestURI.path) { Collections.synchronizedSet(HashSet()) } += ex.requestHeaders.getFirst("Cookie")
                when (ex.requestURI.path) {
                    "/same" -> ex.responseHeaders.add("Location", "/a.bin")
                    "/other" -> ex.responseHeaders.add("Location", "http://127.0.0.2:${http.address.port}/b.bin") // another host
                }
                if (ex.responseHeaders.containsKey("Location")) ex.sendResponseHeaders(302, -1) else {
                    val (from, to) = Regex("""bytes=(\d+)-(\d+)""").matchEntire(ex.requestHeaders.getFirst("Range"))!!.destructured.let { (a, b) -> a.toInt() to minOf(b.toInt(), size - 1) }
                    ex.responseHeaders.add("Content-Range", "bytes $from-$to/$size")
                    ex.sendResponseHeaders(206, (to - from + 1).toLong())
                    runCatching { ex.responseBody.write(v1, from, to - from + 1) }
                }
                ex.close()
            }
            executor = Executors.newCachedThreadPool()
            start()
        }
        servers += http
        for (path in listOf("/same", "/other")) {
            val d = Download("t", "http://127.0.0.1:${http.address.port}$path", dir, client, 4, mapOf("Cookie" to "session=secret"))
            d.run()
            assertEquals(Status.DONE, d.status, d.error)
        }
        assertEquals<Set<String?>?>(setOf("session=secret"), seen["/same"])
        assertEquals<Set<String?>?>(setOf("session=secret"), seen["/a.bin"], "the same site keeps its cookies")
        assertEquals<Set<String?>?>(setOf("session=secret"), seen["/other"])
        assertEquals<Set<String?>?>(setOf(null), seen["/b.bin"], "the probe and every piece go without them")
    }

    @Test
    fun aGivenNameCannotLeaveTheFolder() {
        val s = Server(mapOf("/v1.bin" to (v1 to "\"v1\"")))
        val d = Download("t", s.url("/v1.bin"), dir, client, 2, fileName = "video.f../../x.mp4")
        d.run()
        assertEquals(dir, d.file!!.parentFile)
    }

    @Test
    fun missingFileIsAnError() {
        val s = Server(emptyMap())
        val d = download(s.url("/gone.bin"))
        d.run()
        assertEquals(Status.ERROR, d.status)
        assertEquals("HTTP 404", d.error)
    }

    /** Half of the file is on disk from an earlier run: only the rest is fetched. */
    private fun resumeFromHalf(path: String, served: ByteArray, etag: String, savedValidator: String): Pair<Server, Download> {
        val s = Server(mapOf(path to (served to etag)))
        val dest = File(dir, path.removePrefix("/"))
        val half = size / 2
        File(dest.path + ".part").writeBytes(v1.copyOf(half) + ByteArray(size - half))
        File(dest.path + ".fdl").writeText("${s.url(path)}\n$size\n$savedValidator\n$half-${size - 1}\n")
        val d = download(s.url(path))
        d.run()
        assertEquals(Status.DONE, d.status, d.error)
        return s to d
    }

    @Test
    fun resumeFetchesOnlyWhatIsMissing() {
        val (s, d) = resumeFromHalf("/v1.bin", v1, "\"v1\"", "\"v1\"")
        assertContentEquals(v1, d.file!!.readBytes())
        val starts = s.ranges.filter { it != "bytes=0-0" }.map { it.removePrefix("bytes=").substringBefore('-').toLong() }
        assertTrue(starts.all { it >= size / 2 }, "re-downloaded finished bytes: ${s.ranges}")
    }

    @Test
    fun sameSizeButChangedFileStartsOver() {
        val (_, d) = resumeFromHalf("/v1.bin", v2, "\"v2\"", "\"v1\"")
        assertContentEquals(v2, d.file!!.readBytes(), "two versions must never be glued together")
    }

    @Test
    fun pauseKeepsProgressAndResumeFinishes() {
        val s = Server(mapOf("/v1.bin" to (v1 to "\"v1\"")), chunkDelayMs = 20)
        val first = download(s.url("/v1.bin"))
        val t = Thread { first.run() }
        t.start()
        while (first.done < 512 * 1024) Thread.sleep(10)
        first.pause()
        t.join(10_000)
        assertEquals(Status.PAUSED, first.status, first.error)
        assertTrue(first.done in 1 until size)
        assertNull(first.file)
        val second = download(s.url("/v1.bin")) // e.g. after the app was closed
        second.run()
        assertEquals(Status.DONE, second.status, second.error)
        assertContentEquals(v1, second.file!!.readBytes())
    }

    @Test
    fun droppedNetworkIsRetriedButARefusalIsNot() {
        val drops = java.util.concurrent.atomic.AtomicInteger(3) // the first three requests get no answer at all
        val http = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        servers += http
        http.createContext("/") { ex ->
            if (drops.getAndDecrement() > 0 || ex.requestURI.path == "/refused.bin") {
                if (ex.requestURI.path == "/refused.bin") ex.sendResponseHeaders(403, -1)
                ex.close() // dropped mid-request, like a stalled mobile connection
                return@createContext
            }
            ex.sendResponseHeaders(200, v1.size.toLong())
            ex.responseBody.use { it.write(v1) }
        }
        http.start()
        val oldWait = Download.RETRY_WAIT_MS
        Download.RETRY_WAIT_MS = 50
        try {
            val d = download("http://127.0.0.1:${http.address.port}/v1.bin")
            d.run()
            assertEquals(Status.DONE, d.status, d.error)
            assertContentEquals(v1, d.file!!.readBytes())
            val refused = download("http://127.0.0.1:${http.address.port}/refused.bin")
            val began = System.currentTimeMillis()
            refused.run()
            assertEquals(Status.ERROR, refused.status)
            assertEquals("HTTP 403", refused.error)
            assertTrue(System.currentTimeMillis() - began < 2_000, "a refusal must not be retried")
        } finally {
            Download.RETRY_WAIT_MS = oldWait
        }
    }

    @Test
    fun cappedRangesAndAFixedNameForVideoStreams() {
        val s = Server(mapOf("/videoplayback" to (v1 to "\"v1\"")))
        val d = Download("t", s.url("/videoplayback"), dir, client, 4, fileName = "video.f137.mp4")
        d.rangeCap = 1L shl 20
        d.run()
        assertEquals(Status.DONE, d.status, d.error)
        assertEquals("video.f137.mp4", d.file!!.name)
        assertContentEquals(v1, d.file!!.readBytes())
        val sizes = s.ranges.filter { it != "bytes=0-0" }.map {
            val (a, b) = it.removePrefix("bytes=").split('-').map(String::toLong)
            b - a + 1
        }
        assertTrue(sizes.all { it <= (1L shl 20) }, "a request asked for more than the cap: $sizes")
        assertTrue(sizes.size >= size / (1 shl 20), "the file came in capped pieces: ${sizes.size} requests")
    }

    @Test
    fun aWebPageIsNotSavedAsAFile() {
        val http = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        servers += http
        http.createContext("/") { ex ->
            val page = "<html><body>a video page</body></html>".toByteArray()
            ex.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
            ex.sendResponseHeaders(200, page.size.toLong())
            ex.responseBody.use { it.write(page) }
        }
        http.start()
        val d = download("http://127.0.0.1:${http.address.port}/watch?v=x")
        d.run()
        assertEquals(Status.ERROR, d.status)
        assertEquals("This link opens a web page, not a file", d.error)
        assertTrue(dir.listFiles()!!.isEmpty(), "nothing saved")
    }

    @Test
    fun discardDeletesTheHalfFinishedFiles() {
        val s = Server(mapOf("/v1.bin" to (v1 to "\"v1\"")), chunkDelayMs = 20)
        val d = download(s.url("/v1.bin"))
        val t = Thread { d.run() }
        t.start()
        while (d.done < 256 * 1024) Thread.sleep(10)
        d.discard()
        t.join(10_000)
        assertTrue(dir.listFiles()!!.isEmpty(), "left behind: ${dir.listFiles()!!.map { it.name }}")
    }

    @Test
    fun cancellingAfterARestartAlsoDeletesTheHalfFinishedFiles() {
        val s = Server(mapOf("/v1.bin" to (v1 to "\"v1\"")), chunkDelayMs = 20)
        val first = download(s.url("/v1.bin"))
        val t = Thread { first.run() }
        t.start()
        val deadline = System.currentTimeMillis() + 10_000 // never hang: a failed start ends the wait too
        while (first.done < 256 * 1024 && t.isAlive && System.currentTimeMillis() < deadline) Thread.sleep(10)
        first.pause()
        t.join(10_000)
        assertTrue(dir.listFiles()!!.any { it.name.endsWith(".part") }, "a half-finished file to clean up (${first.error})")
        val again = download(s.url("/v1.bin")) // the app restarted: this one never ran, so it doesn't know the file's name
        again.discard()
        assertTrue(dir.listFiles()!!.isEmpty(), "left behind: ${dir.listFiles()!!.map { it.name }}")
    }

    @Test
    fun namesAreTakenFromTheServerAndMadeSafe() {
        assertEquals("report 2026.pdf", dispositionName("attachment; filename=\"report 2026.pdf\""))
        assertEquals("résumé.pdf", dispositionName("attachment; filename*=UTF-8''r%C3%A9sum%C3%A9.pdf"))
        assertEquals("a_b_c.txt", sanitize("a/b:c.txt"))
        assertEquals("download", sanitize("..."))
    }

    @Test
    fun theProgressBarShowsHowFullEachSliceIs() {
        // 800 bytes in 8 slices of 100; missing: the back half of slice 0, all of slice 7
        assertEquals(listOf(0.5f, 1f, 1f, 1f, 1f, 1f, 1f, 0f), Download.fills(800, 0, listOf(50L to 99L, 700L to 799L)))
        // one connection from the start, 250 bytes in
        assertEquals(listOf(1f, 1f, 0.5f, 0f), Download.fills(400, 250, null, 4))
        assertEquals(emptyList(), Download.fills(0, 0, null))
    }

    /** A server whose answers depend on the requested range: [delayMs] per 64 KB, [fail] = drop the request. */
    private fun rangeServer(body: ByteArray, delayMs: (from: Int) -> Long, fail: (range: String) -> Boolean = { false }): String {
        val http = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        servers += http
        http.createContext("/") { ex ->
            try {
                val range = ex.requestHeaders.getFirst("Range")!!
                if (fail(range)) return@createContext
                val (a, b) = Regex("""bytes=(\d+)-(\d+)""").matchEntire(range)!!.destructured
                val from = a.toInt()
                val to = minOf(b.toInt(), body.size - 1)
                ex.responseHeaders.add("ETag", "\"x\"")
                ex.responseHeaders.add("Content-Range", "bytes $from-$to/${body.size}")
                ex.sendResponseHeaders(206, (to - from + 1).toLong())
                ex.responseBody.use { out ->
                    var i = from
                    while (i <= to) {
                        val n = minOf(65536, to - i + 1)
                        out.write(body, i, n)
                        i += n
                        Thread.sleep(delayMs(from))
                    }
                }
            } catch (_: Exception) {
                // the client hung up
            } finally {
                ex.close()
            }
        }
        http.executor = Executors.newCachedThreadPool()
        http.start()
        return "http://127.0.0.1:${http.address.port}/big.bin"
    }

    @Test
    fun aConnectionFarSlowerThanTheOthersIsReconnected() {
        val body = ByteArray(24 * 1024 * 1024) { (it % 253).toByte() }
        // the first piece's first answer comes from a "congested node": 20x slower; a new request is fast
        val url = rangeServer(body, delayMs = { from -> if (from == 0) 300L else 15L })
        val old = Download.SLOW_SCALE
        Download.SLOW_SCALE = 0.1
        try {
            val d = download(url, connections = 4)
            d.run()
            assertEquals(Status.DONE, d.status, d.error)
            assertContentEquals(body, d.file!!.readBytes())
            assertTrue(d.reconnects >= 1, "the slow connection was replaced")
        } finally {
            Download.SLOW_SCALE = old
        }
    }

    @Test
    fun oneConnectionGivingUpDoesNotStopTheDownload() {
        val fails = java.util.concurrent.atomic.AtomicInteger(7) // more than one connection's 6 tries
        val url = rangeServer(v1, delayMs = { 1L }, fail = { r -> r.startsWith("bytes=0-") && r != "bytes=0-0" && fails.getAndDecrement() > 0 })
        val (oldWait, oldRetries) = Download.FAIL_WAIT_MS to Download.RETRIES
        Download.FAIL_WAIT_MS = 10
        Download.RETRIES = 1 // the download itself must not need a second run
        try {
            val d = download(url, connections = 4)
            d.run()
            assertEquals(Status.DONE, d.status, d.error)
            assertContentEquals(v1, d.file!!.readBytes())
        } finally {
            Download.FAIL_WAIT_MS = oldWait
            Download.RETRIES = oldRetries
        }
    }

    @Test
    fun moreConnectionsAreAddedWhileTheyMakeItFaster() {
        val body = ByteArray(40 * 1024 * 1024) { (it % 251).toByte() }
        val url = rangeServer(body, delayMs = { 25L }) // each connection is held to ~2.5 MB/s: more of them help
        val (old, oldLeft) = Download.SLOW_SCALE to Download.GROW_MIN_LEFT
        Download.SLOW_SCALE = 0.1
        Download.GROW_MIN_LEFT = 4L shl 20
        try {
            val d = Download("g", url, dir, client, 8, grow = true)
            d.run()
            assertEquals(Status.DONE, d.status, d.error)
            assertContentEquals(body, d.file!!.readBytes())
            assertTrue(d.peakConnections > 8, "grew past 8: ${d.peakConnections}")
            assertTrue(d.peakConnections <= Download.MAX_CONNECTIONS)
        } finally {
            Download.SLOW_SCALE = old
            Download.GROW_MIN_LEFT = oldLeft
        }
    }

    @Test
    fun aFullSiteIsNamedInItsOwnWords() {
        val http = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        servers += http
        var why = """{"value":"max_concurrent_downloads","message":"Maximum number of connections reached."}"""
        http.createContext("/") { ex ->
            ex.sendResponseHeaders(403, why.length.toLong())
            ex.responseBody.write(why.toByteArray())
            ex.close()
        }
        http.start()
        val url = "http://127.0.0.1:${http.address.port}/f.bin"
        val full = runCatching { probe(client, url) }.exceptionOrNull() as HttpException
        assertTrue(full.tooMany && "Maximum number of connections reached." in full.message!!, full.message)
        why = """{"message":"Forbidden"}"""
        val dead = runCatching { probe(client, url) }.exceptionOrNull() as HttpException
        assertEquals("HTTP 403" to false, dead.message to dead.tooMany)
    }

    @Test
    fun aSiteThatAllowsFewConnectionsGetsThatMany() {
        val body = ByteArray(16 * 1024 * 1024) { (it % 249).toByte() }
        val busy = java.util.concurrent.atomic.AtomicInteger()
        val http = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        servers += http
        http.createContext("/") { ex ->
            val range = ex.requestHeaders.getFirst("Range")!!
            val (a, b) = Regex("""bytes=(\d+)-(\d+)""").matchEntire(range)!!.destructured
            if (range != "bytes=0-0" && busy.incrementAndGet() > 3) { // 3 at a time per visitor
                busy.decrementAndGet()
                if (ex.requestURI.path == "/says-so.bin") { // pixeldrain: 403, and the reason in JSON
                    val why = """{"success":false,"value":"max_concurrent_downloads","message":"Maximum number of connections reached."}""".toByteArray()
                    ex.sendResponseHeaders(403, why.size.toLong())
                    ex.responseBody.write(why)
                } else {
                    ex.sendResponseHeaders(503, -1)
                }
                ex.close()
                return@createContext
            }
            try {
                val from = a.toInt()
                val to = minOf(b.toInt(), body.size - 1)
                ex.responseHeaders.add("Content-Range", "bytes $from-$to/${body.size}")
                ex.sendResponseHeaders(206, (to - from + 1).toLong())
                ex.responseBody.use { out ->
                    var i = from
                    while (i <= to) {
                        val n = minOf(65536, to - i + 1)
                        out.write(body, i, n)
                        i += n
                        Thread.sleep(3)
                    }
                }
            } catch (_: Exception) {
            } finally {
                if (range != "bytes=0-0") busy.decrementAndGet()
                ex.close()
            }
        }
        http.executor = Executors.newCachedThreadPool()
        http.start()
        val oldWait = Download.FAIL_WAIT_MS
        Download.FAIL_WAIT_MS = 10
        try {
            for (name in listOf("few.bin", "says-so.bin")) {
                val d = download("http://127.0.0.1:${http.address.port}/$name", connections = 8)
                d.run()
                assertEquals(Status.DONE, d.status, d.error)
                assertContentEquals(body, d.file!!.readBytes())
                assertTrue(d.limitedTo != null && d.limitedTo!! <= 3, "$name limited to what works: ${d.limitedTo}")
            }
        } finally {
            Download.FAIL_WAIT_MS = oldWait
        }
    }

    @Test
    fun serversThatRefuseLibraryNamesStillServeFastDL() {
        val http = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        servers += http
        http.createContext("/") { ex ->
            if (ex.requestHeaders.getFirst("User-Agent").orEmpty().startsWith("okhttp")) {
                ex.close() // what Hetzner does: hang up without an answer
                return@createContext
            }
            ex.sendResponseHeaders(200, v1.size.toLong())
            ex.responseBody.use { it.write(v1) }
        }
        http.start()
        val (oldRetries) = listOf(Download.RETRIES)
        Download.RETRIES = 1
        try {
            val d = download("http://127.0.0.1:${http.address.port}/v1.bin")
            d.run()
            assertEquals(Status.DONE, d.status, d.error)
        } finally {
            Download.RETRIES = oldRetries
        }
    }

    @Test
    fun aFinishedDownloadIsFullEverywhere() {
        val s = Server(mapOf("/v1.bin" to (v1 to "\"v1\"")))
        val d = download(s.url("/v1.bin"))
        d.run()
        assertEquals(Status.DONE, d.status, d.error)
        assertEquals(List(8) { 1f }, d.snapshot().parts)
        assertEquals(0, d.snapshot().connections)
    }
}
