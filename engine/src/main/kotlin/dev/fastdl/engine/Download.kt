package dev.fastdl.engine

import okhttp3.OkHttpClient
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

const val MIN_SPLIT = 1L shl 20  // the first split never makes pieces below 1 MB
const val TAIL_SPLIT = 1L shl 18 // the last pieces may be split down to 256 KB: one slow connection can't hold up the end

enum class Status { QUEUED, DOWNLOADING, PAUSED, DONE, ERROR }

/** What the app shows for a download. */
data class Info(
    val id: String, val url: String, val name: String?, val size: Long?, val done: Long,
    val status: Status, val error: String?, val file: File?,
    /** How full each eighth of the file is (0..1): the progress bar shows the connections filling the file side by side. */
    val parts: List<Float> = emptyList(),
    /** Connections receiving data right now. */
    val connections: Int = 0,
)

/** Anything the download list can run: a file ([Download]) or, in the app, a video. */
interface Task {
    val id: String
    val url: String
    val status: Status
    fun run()
    fun pause()
    fun discard()
    fun snapshot(): Info
    /** It failed on the network (not a refusal): worth trying again once the connection is back. */
    val retryable: Boolean get() = false
}

/** A piece still to download: [start] is the next byte, [end] the last. Another connection can take its back half. */
class Seg(@Volatile var start: Long, @Volatile var end: Long)

/**
 * One file over several connections, the same way FastDL for Windows does it: a 1-byte probe, then pieces; a connection
 * that finishes takes half of the biggest piece still left, so none sits idle. The progress is saved every second
 * (`.fdl` next to the `.part` file), so a paused or killed download continues where it stopped, unless the server's
 * file changed meanwhile (its ETag / Last-Modified), which starts it over instead of mixing two versions.
 *
 * [run] blocks; call it on a worker thread. [pause] can be called from any thread.
 */
class Download(
    override val id: String,
    override val url: String,
    private val dir: File,
    client: OkHttpClient,
    var connections: Int = 8,
    private val headers: Map<String, String> = emptyMap(),
    /** Save under this name instead of the server's (a video's stream parts need the names yt-dlp expects). */
    private val fileName: String? = null,
    /** Add connections (up to [MAX_CONNECTIONS]) while each step makes the whole download faster. */
    private val grow: Boolean = false,
) : Task {
    private val client = client.keepingCookiesHome()
    /** The server refused extra connections: this many work (the app remembers it for the site). Null = no limit seen. */
    @Volatile var limitedTo: Int? = null; private set
    /** Most connections used at once. */
    @Volatile var peakConnections = 0; private set
    override val retryable: Boolean get() = status == Status.ERROR && transient
    @Volatile override var status = Status.QUEUED; private set
    /** Most bytes one request asks for (null = the whole piece). */
    @Volatile var rangeCap: Long? = null
    @Volatile var name: String? = null; private set
    @Volatile var size: Long? = null; private set
    @Volatile var error: String? = null; private set
    @Volatile var file: File? = null; private set

    @Volatile private var dest: File? = null
    @Volatile private var discarded = false
    private val doneBytes = AtomicLong()
    private val stop = AtomicBoolean(false)
    private val lock = Any()
    private var segs = mutableListOf<Seg>()
    private val errors = ConcurrentLinkedQueue<Throwable>()

    val done: Long get() = doneBytes.get()

    @Volatile var active = 0; private set // connections working right now

    override fun snapshot() = Info(id, url, name, size, done, status, error, file, parts(), active)

    /** See [Info.parts]. */
    fun parts(n: Int = 8): List<Float> {
        val total = size ?: return emptyList()
        if (status == Status.DONE) return List(n) { 1f }
        val left = synchronized(lock) { segs.filter { it.start <= it.end }.map { it.start to it.end } }
        return fills(total, done, if (segs.isEmpty()) null else left, n)
    }

    override fun pause() = stop.set(true)

    /** Stop for good and delete the half-finished files (.part, .fdl). A finished file is left alone. */
    override fun discard() {
        discarded = true
        stop.set(true)
        if (status != Status.DOWNLOADING) deletePartials() // otherwise run() does it once its connections have stopped
    }

    /**
     * May [discard] look for this link's half-finished file by its progress file? The app says no when another download
     * of the same link is in the list: that file may be the other one's.
     */
    @Volatile var mayFindPartials = true

    private fun deletePartials() {
        // After an app restart the file's name is only known once the server is asked again; a cancel before that
        // finds the half-finished file through its progress file, whose first line is the link.
        val d = dest ?: if (!mayFindPartials) return else dir.listFiles { f -> f.name.endsWith(".fdl") }
            ?.firstOrNull { runCatching { it.useLines { lines -> lines.firstOrNull() } == url }.getOrDefault(false) }
            ?.let { File(it.path.removeSuffix(".fdl")) }
            ?: return
        File(d.path + ".part").delete()
        File(d.path + ".fdl").delete()
        File(d.path + ".fdl.tmp").delete()
    }

    override fun run() {
        if (discarded) return
        try {
            for (attempt in 0 until RETRIES) {
                runOnce()
                if (status == Status.ERROR) println("FastDL engine: $id try ${attempt + 1} failed: $error") // logcat on Android
                if (status != Status.ERROR || !transient || attempt == RETRIES - 1) break
                // The network dropped or stalled (mobile data does that): wait and carry on where it stopped. Shown as
                // still downloading, standing still; a real refusal (404, 403 ...) is not retried.
                status = Status.DOWNLOADING
                error = null
                sleepUnlessStopped(RETRY_WAIT_MS * (attempt + 1))
                if (stop.get()) {
                    status = Status.PAUSED
                    break
                }
            }
        } finally {
            active = 0
            if (discarded) deletePartials()
        }
    }

    @Volatile private var transient = false

    private fun runOnce() {
        stop.set(false)
        errors.clear()
        error = null
        status = Status.DOWNLOADING
        try {
            val p = probe(client, url, headers)
            name = p.name
            size = p.size
            dir.mkdirs()
            val dest = pickDest(dir, fileName?.let(::sanitize) ?: p.name, url) // a page chooses its formats' names: no "../"
            this.dest = dest
            val part = File(dest.path + ".part")
            val meta = File(dest.path + ".fdl")
            name = dest.name
            when {
                p.size == 0L -> part.writeBytes(ByteArray(0))
                p.ranged && p.size != null -> multi(p, p.size, part, meta)
                else -> single(p, part)
            }
            if (stop.get()) {
                status = Status.PAUSED
                return
            }
            Files.move(part.toPath(), dest.toPath(), StandardCopyOption.REPLACE_EXISTING)
            meta.delete()
            file = dest
            status = Status.DONE
        } catch (e: Throwable) {
            if (stop.get()) {
                status = Status.PAUSED
            } else {
                val code = (e as? HttpException)?.code
                // a web page instead of a file is an answer, not a network hiccup: retrying cannot change it
                transient = e !is WebPageException && (code == null || code >= 500 || code == 408 || (e as HttpException).tooMany)
                error = e.message ?: e.toString()
                status = Status.ERROR
            }
        }
    }

    // ---- one connection: servers without ranges (restarts from zero) ----
    private fun single(p: ProbeResult, part: File) {
        doneBytes.set(0)
        active = 1
        client.newCall(request(p.finalUrl, headers, owner = this.url)).execute().use { r ->
            if (!r.isSuccessful) throw refusal(r)
            val src = r.body!!.byteStream()
            part.outputStream().buffered(512 * 1024).use { out ->
                val buf = ByteArray(256 * 1024)
                while (!stop.get()) {
                    val n = src.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    doneBytes.addAndGet(n.toLong())
                }
            }
        }
        val expected = p.size
        if (!stop.get() && expected != null && done != expected) throw IOException("incomplete: $done of $expected bytes")
    }

    // ---- several connections ----
    /** One connection's figures, for [replaceSlow]. */
    private class Conn {
        @Volatile var got = 0L          // bytes it received
        @Volatile var receiving = false // a response is being read
        @Volatile var restart = false   // replaceSlow asks it to reconnect
        var restarts = 0
        var since = 0L; var t = 0L; var b = 0L; var v = -1.0 // samples, main loop only
    }

    /** Thrown inside a worker that is told to reconnect: not an error, its piece carries on. */
    private class Reconnect : IOException("reconnecting a slow connection")

    /** Slow connections replaced so far (see [replaceSlow]). */
    @Volatile var reconnects = 0; private set
    private val lastData = AtomicLong()
    @Volatile private var lastError: Throwable? = null
    private var sampled = 0L
    private var restarted = 0L
    private var peakMedian = 0.0

    private fun multi(p: ProbeResult, size: Long, part: File, meta: File) {
        segs = loadSegs(meta, part, size, p.validator) ?: freshSegs(size, part)
        doneBytes.set(size - left())
        val began = System.currentTimeMillis()
        lastData.set(began)
        FileChannel.open(part.toPath(), StandardOpenOption.WRITE).use { ch ->
            val owned = ConcurrentHashMap<Seg, Pair<Thread, Conn>>()
            var saved = 0L
            while (true) {
                owned.entries.removeIf { !it.value.first.isAlive }
                active = owned.size
                val now = System.currentTimeMillis()
                // A connection that gives up leaves its piece for a fresh one (below): one bad connection doesn't stop the
                // download. Only when nothing at all arrived for NO_DATA_MS (the network is down) does it stop, and run()
                // tries again a little later.
                if (errors.isEmpty() && now - lastData.get() > NO_DATA_MS) {
                    errors.add(lastError ?: IOException("no data received for ${NO_DATA_MS / 1000} s"))
                }
                while (owned.size < connections && !stop.get() && errors.isEmpty()) {
                    val seg = nextSeg(owned.keys) ?: break
                    val c = Conn()
                    val t = Thread({ worker(p.finalUrl, ch, seg, size, c) }, "fastdl-$id")
                    t.isDaemon = true
                    owned[seg] = t to c
                    t.start()
                }
                if (owned.isEmpty() || now - saved > 1000) {
                    saveMeta(meta, size, p.validator)
                    saved = now
                }
                if (owned.isEmpty()) break
                peakConnections = maxOf(peakConnections, owned.size)
                limitIfRefused(owned.values.count { it.second.receiving })
                if (grow) growIfFaster(now)
                replaceSlow(now, began, owned.values.map { it.second })
                Thread.sleep(100)
            }
            active = 0
        }
        if (stop.get()) return
        errors.peek()?.let { throw it }
        if (left() != 0L) throw IOException("incomplete: ${size - left()} of $size bytes")
    }

    /**
     * One connection far below the others is probably on a slow server node (a CDN gives some connections to a
     * congested one). Reconnecting it usually lands on a better one, and its piece carries on where it was. The same rule
     * as FastDL for Windows: sampled once a second over 3 s, needs 3+ receiving connections and a clear gap (under a
     * quarter of the median), one reconnect per 5 s, three per connection.
     */
    private fun replaceSlow(now: Long, began: Long, conns: List<Conn>) {
        val x = SLOW_SCALE
        if (now - sampled < 1000 * x) return
        sampled = now
        val speeds = mutableListOf<Pair<Double, Conn>>()
        for (c in conns) {
            if (!c.receiving) {
                c.since = 0
                c.v = -1.0
                continue
            }
            if (c.since == 0L) {
                c.since = now; c.t = now; c.b = c.got
            }
            if (now - c.t >= 3000 * x) {
                c.v = (c.got - c.b) * 1000.0 / (now - c.t)
                c.t = now
                c.b = c.got
            }
            if (c.v >= 0 && now - c.since >= 4000 * x) speeds += c.v to c
        }
        if (now - began < 8000 * x || now - restarted < 5000 * x) return
        if (speeds.isNotEmpty()) {
            val curMed = speeds.map { it.first }.sorted()[speeds.size / 2]
            if (curMed > peakMedian) peakMedian = curMed
        }
        if (left() < 4 * MIN_SPLIT) {
            // Tail stall rescue: in the last 4 MB, rescue only a genuinely stalled (< 8 KB/s) connection on a fast line (>= 500 KB/s)
            if (speeds.isNotEmpty() && peakMedian >= 500_000) {
                val (slowest, c) = speeds.minBy { it.first }
                if (slowest < 8_000 && c.restarts < 3) {
                    c.restart = true
                    c.restarts++
                    c.since = 0
                    c.v = -1.0
                    restarted = now
                    reconnects++
                }
            }
            return
        }
        if (speeds.size < 3) return
        val median = speeds.map { it.first }.sorted()[speeds.size / 2]
        val (slowest, c) = speeds.minBy { it.first }
        if (median >= 150_000 && slowest < median / 4 && c.restarts < 3) {
            c.restart = true
            c.restarts++
            c.since = 0
            c.v = -1.0
            restarted = now
            reconnects++
        }
    }

    /** Extra connections the server refused (429, 503, connection refused / reset) while others were receiving. */
    private val refusals = java.util.concurrent.atomic.AtomicInteger()
    private val receivingNow = java.util.concurrent.atomic.AtomicInteger()

    /**
     * Some servers allow only a few connections per visitor and refuse or drop the rest (and a few block the visitor for
     * a while if pushed). After 3 such refusals the download keeps to the connections that work, at least 2, and
     * [limitedTo] tells the app, which starts this site's next downloads with that many.
     */
    private fun limitIfRefused(receiving: Int) {
        if (refusals.get() < 3 || receiving == 0) return
        refusals.set(0)
        val keep = maxOf(2, receiving)
        if (keep < connections) {
            connections = keep
            limitedTo = keep
            growing = false
        }
    }

    // growIfFaster's state: the speed measured with the current number of connections, and when that window began
    private var growing = true
    private var windowStart = 0L
    private var windowDone = 0L
    private var lastSpeed = -1.0

    /**
     * More connections help when each one is held back (per-connection limits, a congested node) but not when the line
     * itself is full. So: measure 5 s, add 2 connections, measure again; keep going while each step is 15 % faster,
     * otherwise step back and stop. Only for big files (32 MB+ left) and up to [MAX_CONNECTIONS].
     */
    private fun growIfFaster(now: Long) {
        if (!growing) return
        if (windowStart == 0L) {
            windowStart = now
            windowDone = done
            return
        }
        if (now - windowStart < 5000 * SLOW_SCALE) return
        val speed = (done - windowDone) * 1000.0 / (now - windowStart)
        windowStart = now
        windowDone = done
        when {
            lastSpeed < 0 || speed > lastSpeed * 1.15 -> {
                lastSpeed = speed
                if (connections + 2 > MAX_CONNECTIONS || left() < GROW_MIN_LEFT) {
                    growing = false
                } else {
                    connections += 2
                }
            }
            else -> { // the last 2 didn't help: back to what was enough, and stop trying
                connections = maxOf(2, connections - 2)
                growing = false
            }
        }
    }

    private fun left(): Long = synchronized(lock) { segs.sumOf { maxOf(0L, it.end - it.start + 1) } }

    /** A piece nobody works on, or the back half of the biggest one (dynamic segmentation). */
    private fun nextSeg(owned: Set<Seg>): Seg? {
        synchronized(lock) {
            val free = segs.firstOrNull { it.start <= it.end && it !in owned }
            if (free != null) return free
            val big = segs.filter { it.start <= it.end }.maxByOrNull { it.end - it.start } ?: return null
            val left = big.end - big.start + 1
            if (left < 2 * TAIL_SPLIT) return null
            val seg = Seg(big.start + left / 2, big.end)
            big.end = seg.start - 1
            segs.add(seg)
            return seg
        }
    }

    private fun freshSegs(size: Long, part: File): MutableList<Seg> {
        RandomAccessFile(part, "rw").use { it.setLength(size) }
        val n = maxOf(1L, minOf(connections.toLong(), size / MIN_SPLIT))
        return (0 until n).map { i -> Seg(i * size / n, (i + 1) * size / n - 1) }.toMutableList()
    }

    private fun loadSegs(meta: File, part: File, size: Long, validator: String): MutableList<Seg>? {
        if (!meta.exists() || !part.exists() || part.length() != size) return null
        val lines = meta.readLines()
        if (lines.size < 4 || lines[0] != url || lines[1].toLongOrNull() != size) return null
        val saved = lines[2]
        if (saved.isNotEmpty() && validator.isNotEmpty() && saved != validator) return null // a different file now
        return lines[3].split(',').filter { it.isNotBlank() }.map {
            val (a, b) = it.split('-')
            Seg(a.toLong(), b.toLong())
        }.toMutableList()
    }

    private fun saveMeta(meta: File, size: Long, validator: String) {
        val live = synchronized(lock) { segs.filter { it.start <= it.end }.map { "${it.start}-${it.end}" } }
        val tmp = File(meta.path + ".tmp")
        tmp.writeText("$url\n$size\n$validator\n${live.joinToString(",")}\n")
        Files.move(tmp.toPath(), meta.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    private fun worker(url: String, ch: FileChannel, seg: Seg, total: Long, c: Conn) {
        var fails = 0
        while (fails < 6 && !stop.get() && errors.isEmpty() && seg.start <= seg.end) {
            val before = seg.start
            // Some servers (YouTube) slow down huge ranges: ask for at most rangeCap bytes at a time, then the next piece.
            val end = rangeCap?.let { minOf(seg.end, seg.start + it - 1) } ?: seg.end
            try {
                client.newCall(request(url, headers, "bytes=$before-$end", owner = this.url)).execute().use { r ->
                    if (r.code != 206) throw refusal(r) // 200 here = the server stopped honouring ranges
                    val m = Regex("""bytes (\d+)-(\d+)/(\d+)""", RegexOption.IGNORE_CASE)
                        .matchEntire(r.header("Content-Range")?.trim().orEmpty())
                        ?: throw IOException("server returned no valid Content-Range")
                    val (a, b, t) = m.destructured
                    if (a.toLong() != before || b.toLong() != end || t.toLong() != total) {
                        throw IOException("server returned a different range than asked for")
                    }
                    val src = r.body!!.byteStream()
                    // Coalesce received bytes in a 512 KB per-worker slab and commit every 512 KB or 200 ms.
                    // seg.start advances only when bytes are written, so resume state never outruns disk.
                    val slab = ByteArray(512 * 1024)
                    var buffered = 0
                    var flushedAt = System.nanoTime()
                    var readChunk = 64 * 1024
                    fun flushSlab() {
                        if (buffered <= 0) return
                        val n = buffered
                        buffered = 0
                        val (pos, take) = synchronized(lock) {
                            val at = seg.start
                            val take = maxOf(0L, minOf(n.toLong(), minOf(seg.end, end) - at + 1)).toInt()
                            seg.start += take
                            at to take
                        }
                        if (take > 0) {
                            val bb = ByteBuffer.wrap(slab, 0, take)
                            var at = pos
                            while (bb.hasRemaining()) at += ch.write(bb, at)
                            doneBytes.addAndGet(take.toLong())
                            c.got += take
                            lastData.set(System.currentTimeMillis())
                        }
                    }
                    c.receiving = true
                    receivingNow.incrementAndGet()
                    try {
                        while (!stop.get() && seg.start + buffered <= minOf(seg.end, end)) {
                            if (c.restart) {
                                c.restart = false
                                throw Reconnect()
                            }
                            val room = minOf(readChunk, slab.size - buffered)
                            val n = src.read(slab, buffered, room)
                            if (n < 0) throw IOException("connection closed early")
                            if (n == 0) continue
                            buffered += n
                            val nowNs = System.nanoTime()
                            val elapsedMs = (nowNs - flushedAt) / 1_000_000L
                            if (buffered >= slab.size || elapsedMs >= 200L) {
                                val rate = buffered * 1000.0 / maxOf(elapsedMs, 1L)
                                readChunk = when {
                                    rate >= 2_500_000 -> 256 * 1024
                                    rate >= 800_000 -> 128 * 1024
                                    else -> 64 * 1024
                                }
                                flushSlab()
                                flushedAt = nowNs
                            }
                        }
                    } finally {
                        flushSlab()
                    }
                }
                fails = 0
            } catch (_: Reconnect) {
                fails = 0 // replaceSlow asked for it: the piece continues on a new connection at once
            } catch (e: Throwable) {
                if (stop.get()) return
                val code = (e as? HttpException)?.code
                val tooMany = (e as? HttpException)?.tooMany == true
                if (code != null && code in 400..499 && code != 408 && !tooMany) {
                    errors.add(e) // gone or refused: no retry, the whole download stops
                    return
                }
                lastError = e
                // Only real refusals: the server saying "too many" (429/503) or turning the connection away. A dropped
                // connection ("reset") doesn't count: mobile networks drop them all the time, and counting them held
                // healthy sites to 2 connections on a shaky line.
                val refused = tooMany || code == 503 ||
                    (e is java.net.ConnectException && e.message.orEmpty().contains("refused", ignoreCase = true))
                if (refused && receivingNow.get() > 0) {
                    refusals.incrementAndGet() // the others work: this site limits connections per visitor
                    if (active > connections) return // a limit was set: this one steps back, its piece goes to the others
                }
                if (seg.start > before) {
                    fails = 0 // it was working, the connection just dropped
                } else {
                    fails++
                    if (fails < 6) sleepUnlessStopped(minOf(1L shl fails, 15L) * FAIL_WAIT_MS)
                }
            } finally {
                if (c.receiving) receivingNow.decrementAndGet()
                c.receiving = false
            }
        }
        // Gave up after 6 tries in a row: the piece stays in the list and multi() hands it to a fresh connection.
    }

    private fun sleepUnlessStopped(ms: Long) {
        val until = System.currentTimeMillis() + ms
        while (!stop.get() && System.currentTimeMillis() < until) Thread.sleep(50)
    }

    companion object {
        /**
         * How full each of [n] equal slices of a [size]-byte file is. [left]: the byte ranges still missing (several
         * connections); null = one connection from the start, so the first [done] bytes are there.
         */
        fun fills(size: Long, done: Long, left: List<Pair<Long, Long>>?, n: Int = 8): List<Float> {
            if (size <= 0) return emptyList()
            return (0 until n).map { i ->
                val a = i * size / n
                val b = (i + 1) * size / n - 1
                val len = (b - a + 1).coerceAtLeast(1)
                val missing = if (left == null) {
                    (b - maxOf(a, done) + 1).coerceIn(0, len)
                } else {
                    left.sumOf { (s, e) -> maxOf(0L, minOf(b, e) - maxOf(a, s) + 1) }
                }
                (1f - missing.toFloat() / len).coerceIn(0f, 1f)
            }
        }

        /** Tries in all when the network fails; the waits between them grow (5 s, 10 s, 15 s ...). */
        @JvmStatic var RETRIES = 6
        @JvmStatic var RETRY_WAIT_MS = 5_000L
        /** No data on any connection for this long = the network is down: stop and let run() retry later. */
        @JvmStatic var NO_DATA_MS = 60_000L
        /** Time scale of [replaceSlow]'s limits: 1 in real use, tests shrink it. */
        @JvmStatic var SLOW_SCALE = 1.0
        /** A failing connection waits 2, 4, 8, 15, 15 times this before trying again (tests shrink it). */
        @JvmStatic var FAIL_WAIT_MS = 1000L
        /** The most connections [grow] goes up to. */
        @JvmStatic var MAX_CONNECTIONS = 16
        /** [grow] only while at least this much is left (a small rest is over before more connections pay off). */
        @JvmStatic var GROW_MIN_LEFT = 32L shl 20

        /** A free name in [dir], or the half-finished one for this same [url] (resume). */
        fun pickDest(dir: File, name: String, url: String): File {
            val base = name.substringBeforeLast('.', name)
            val ext = if (name.contains('.')) "." + name.substringAfterLast('.') else ""
            for (n in 0 until 10_000) {
                val dest = File(dir, if (n == 0) name else "$base ($n)$ext")
                val meta = File(dest.path + ".fdl")
                if (meta.exists()) {
                    if (runCatching { meta.readLines().firstOrNull() }.getOrNull() == url) return dest
                } else if (!dest.exists() && !File(dest.path + ".part").exists()) {
                    return dest
                }
            }
            throw IOException("no free file name")
        }
    }
}
