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
    fun namesAreTakenFromTheServerAndMadeSafe() {
        assertEquals("report 2026.pdf", dispositionName("attachment; filename=\"report 2026.pdf\""))
        assertEquals("résumé.pdf", dispositionName("attachment; filename*=UTF-8''r%C3%A9sum%C3%A9.pdf"))
        assertEquals("a_b_c.txt", sanitize("a/b:c.txt"))
        assertEquals("download", sanitize("..."))
    }
}
