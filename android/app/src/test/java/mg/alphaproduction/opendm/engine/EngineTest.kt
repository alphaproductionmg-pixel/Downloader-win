package mg.alphaproduction.opendm.engine

import com.sun.net.httpserver.HttpServer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.random.Random

/**
 * Tests d'intégration du moteur (JVM, serveur HTTP local) —
 * miroir des tests Node côté web.
 */
class EngineTest {

    private lateinit var server: HttpServer
    private var port = 0
    private lateinit var data: ByteArray
    private var supportRange = true
    private var slow = false
    private var tmpDir: File = File.createTempFile("opendm", "dir").apply {
        delete()
        mkdirs()
    }

    @Before
    fun setUp() {
        data = Random.nextBytes(3 * 1024 * 1024)
        supportRange = true
        slow = false
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/file.bin") { exchange ->
            try {
                val method = exchange.requestMethod
                val range = exchange.requestHeaders.getFirst("Range")
                if (method == "HEAD") {
                    exchange.responseHeaders.add("Content-Disposition", "attachment; filename=\"rapport final.pdf\"")
                    exchange.responseHeaders.add("Accept-Ranges", if (supportRange) "bytes" else "none")
                    exchange.sendResponseHeaders(200, data.size.toLong())
                    exchange.close()
                    return@createContext
                }
                if (supportRange && range != null) {
                    val m = Regex("bytes=(\\d+)-(\\d*)").find(range)!!
                    val start = m.groupValues[1].toLong()
                    val end = if (m.groupValues[2].isEmpty()) data.size - 1L else m.groupValues[2].toLong()
                    if (start >= data.size) {
                        exchange.sendResponseHeaders(416, -1)
                        exchange.close()
                        return@createContext
                    }
                    val slice = data.copyOfRange(start.toInt(), (end + 1).toInt())
                    exchange.responseHeaders.add("Content-Range", "bytes $start-$end/${data.size}")
                    exchange.responseHeaders.add("Accept-Ranges", "bytes")
                    exchange.responseHeaders.add("Content-Disposition", "attachment; filename=\"rapport final.pdf\"")
                    exchange.sendResponseHeaders(206, slice.size.toLong())
                    writeSlow(exchange.responseBody, slice)
                } else {
                    exchange.responseHeaders.add("Accept-Ranges", if (supportRange) "bytes" else "none")
                    exchange.responseHeaders.add("Content-Disposition", "attachment; filename=\"rapport final.pdf\"")
                    exchange.sendResponseHeaders(200, data.size.toLong())
                    writeSlow(exchange.responseBody, data)
                }
            } catch (_: Exception) {
                // client déconnecté (pause/cancel) — normal
            } finally {
                try {
                    exchange.close()
                } catch (_: Exception) {
                }
            }
        }
        server.start()
        port = server.address.port
    }

    @After
    fun tearDown() {
        server.stop(0)
        tmpDir.deleteRecursively()
    }

    private fun awaitTerminal(task: DownloadTask, seconds: Long = 30): Status {
        val latch = CountDownLatch(1)
        val prev = task.onStateChange
        task.onStateChange = { t ->
            prev?.invoke(t)
            if (t.isTerminal) latch.countDown()
        }
        // si déjà terminal
        if (task.isTerminal) return task.status
        assertTrue(
            "délai dépassé (état=${task.status}, erreur=${task.error})",
            latch.await(seconds, TimeUnit.SECONDS)
        )
        return task.status
    }

    private fun sha256(bytes: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(bytes)

    /** Écrit par blocs de 16 Ko avec une pause si [slow] est actif. */
    private fun writeSlow(out: java.io.OutputStream, bytes: ByteArray) {
        if (!slow) {
            out.write(bytes)
            out.flush()
            out.close()
            return
        }
        var off = 0
        while (off < bytes.size) {
            val end = minOf(off + 16 * 1024, bytes.size)
            out.write(bytes, off, end - off)
            out.flush()
            off = end
            Thread.sleep(25)
        }
        out.close()
    }

    @Test
    fun multiSegmentDownloadMatchesContent() {
        val task = DownloadTask(
            id = "t1",
            url = "http://127.0.0.1:$port/file.bin",
            dirPath = tmpDir.absolutePath,
            filenameIn = null,
            segmentsWanted = 4,
            retriesLimit = 3
        )
        task.start()
        val status = awaitTerminal(task)
        assertEquals("erreur: ${task.error}", Status.COMPLETED, status)
        assertEquals(data.size.toLong(), task.total)
        assertEquals(data.size.toLong(), task.received)
        assertEquals("rapport final.pdf", task.filename)
        val out = File(task.finalPath!!)
        assertTrue(out.exists())
        assertArrayEquals(sha256(data), sha256(out.readBytes()))
        assertEquals(0, tmpDir.listFiles()!!.count { it.name.endsWith(".part") })
    }

    @Test
    fun noRangeServerFallsBackToSingleConnection() {
        supportRange = false
        val task = DownloadTask(
            id = "t2",
            url = "http://127.0.0.1:$port/file.bin",
            dirPath = tmpDir.absolutePath,
            filenameIn = null,
            segmentsWanted = 8,
            retriesLimit = 3
        )
        task.start()
        val status = awaitTerminal(task)
        assertEquals("erreur: ${task.error}", Status.COMPLETED, status)
        val out = File(task.finalPath!!)
        assertArrayEquals(sha256(data), sha256(out.readBytes()))
    }

    @Test
    fun pauseThenResumeCompletes() {
        slow = true
        val task = DownloadTask(
            id = "t3",
            url = "http://127.0.0.1:$port/file.bin",
            dirPath = tmpDir.absolutePath,
            filenameIn = null,
            segmentsWanted = 1,
            retriesLimit = 5
        )
        task.start()
        // attendre une progression non nulle
        val deadline = System.currentTimeMillis() + 15_000
        while (task.received < 32 * 1024 && System.currentTimeMillis() < deadline) {
            Thread.sleep(20)
        }
        assertTrue("aucune progression", task.received > 0)
        task.pause()
        val pausedLatch = CountDownLatch(1)
        task.onStateChange = { t -> if (t.status == Status.PAUSED) pausedLatch.countDown() }
        if (task.status != Status.PAUSED) {
            assertTrue(pausedLatch.await(10, TimeUnit.SECONDS))
        }
        assertEquals(Status.PAUSED, task.status)
        assertTrue(File(task.dirPath, ".${task.filename}.${task.id}.part").exists())

        task.start()
        val status = awaitTerminal(task, 60)
        assertEquals("erreur: ${task.error}", Status.COMPLETED, status)
        val out = File(task.finalPath!!)
        assertArrayEquals(sha256(data), sha256(out.readBytes()))
    }

    @Test
    fun urlNormalization() {
        assertEquals("https://a.b/c.zip", Files.normalizeUrl("https://a.b/c.zip"))
        assertEquals("https://example.com/f.zip", Files.normalizeUrl("example.com/f.zip"))
        assertEquals(null, Files.normalizeUrl("ftp://a.b/c"))
        assertEquals(null, Files.normalizeUrl("pas une url"))
        assertTrue(Files.looksLikeUrl("https://example.com"))
        assertTrue(Files.hasDownloadableExt("https://x.test/files/movie.mp4"))
        assertTrue(!Files.hasDownloadableExt("https://x.test/page.html"))
    }

    @Test
    fun sanitizeFilenames() {
        assertEquals("a_b_c_d_e_.pdf", Files.sanitize("a/b\\c:d*e?.pdf"))
        assertEquals("fichier", Files.sanitize(".."))
        assertEquals("fichier", Files.sanitize(null))
        assertEquals(
            "rapport final.pdf",
            Files.fromDisposition("attachment; filename=\"rapport final.pdf\"")
        )
    }
}
