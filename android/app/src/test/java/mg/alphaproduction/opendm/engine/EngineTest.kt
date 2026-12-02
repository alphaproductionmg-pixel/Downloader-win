package mg.alphaproduction.opendm.engine

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.random.Random

/**
 * Tests d'intégration du moteur (JVM, mini-serveur HTTP local écrit à la
 * main — aucune dépendance externe) — miroir des tests Node côté web.
 */
class EngineTest {

    /** Mini-serveur HTTP/1.1 : GET/HEAD, plages optionnelles, envoi lent. */
    private class MiniHttpServer(
        private val data: ByteArray,
        private val filename: String = "rapport final.pdf"
    ) {
        @Volatile var supportRange = true
        @Volatile var slow = false

        private val serverSocket =
            ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val port: Int get() = serverSocket.localPort

        @Volatile
        private var running = true

        fun start() {
            Thread({
                while (running) {
                    val sock = try {
                        serverSocket.accept()
                    } catch (_: Exception) {
                        break
                    }
                    Thread { handle(sock) }.apply { isDaemon = true }.start()
                }
            }, "mini-http-accept").apply { isDaemon = true }.start()
        }

        fun stop() {
            running = false
            try {
                serverSocket.close()
            } catch (_: Exception) {
            }
        }

        private fun handle(sock: Socket) {
            try {
                sock.use { s ->
                    val input = s.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                    val requestLine = input.readLine() ?: return
                    var range: String? = null
                    while (true) {
                        val line = input.readLine() ?: break
                        if (line.isEmpty()) break
                        if (line.startsWith("Range:", true)) {
                            range = line.substringAfter(':').trim()
                        }
                    }
                    val parts = requestLine.split(' ')
                    val method = parts.getOrElse(0) { "GET" }
                    val path = parts.getOrElse(1) { "/" }
                    val out = s.getOutputStream()

                    if (!path.startsWith("/file")) {
                        out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n".toByteArray())
                        out.flush()
                        return
                    }

                    val disp = "Content-Disposition: attachment; filename=\"$filename\"\r\n"
                    val ctype = "Content-Type: application/octet-stream\r\n"
                    val ranges = if (supportRange) "bytes" else "none"

                    if (method == "HEAD") {
                        val hdrs = "HTTP/1.1 200 OK\r\n" +
                            "Content-Length: ${data.size}\r\n" +
                            "Accept-Ranges: $ranges\r\n" +
                            disp + ctype + "\r\n"
                        out.write(hdrs.toByteArray())
                        out.flush()
                        return
                    }

                    if (supportRange && range != null && range.startsWith("bytes=")) {
                        val spec = range.removePrefix("bytes=")
                        val start = spec.substringBefore('-').toLongOrNull() ?: 0L
                        val endStr = spec.substringAfter('-', "")
                        val end = if (endStr.isEmpty()) data.size - 1L
                        else (endStr.toLongOrNull() ?: data.size - 1L)
                        if (start >= data.size) {
                            out.write(
                                ("HTTP/1.1 416 Range Not Satisfiable\r\n" +
                                    "Content-Range: bytes */${data.size}\r\n\r\n").toByteArray()
                            )
                            out.flush()
                            return
                        }
                        val endC = minOf(end, data.size - 1L)
                        val slice = data.copyOfRange(start.toInt(), (endC + 1).toInt())
                        val hdrs = "HTTP/1.1 206 Partial Content\r\n" +
                            "Content-Range: bytes $start-$endC/${data.size}\r\n" +
                            "Accept-Ranges: bytes\r\n" +
                            "Content-Length: ${slice.size}\r\n" +
                            disp + ctype + "\r\n"
                        out.write(hdrs.toByteArray())
                        out.flush()
                        writeBody(out, slice)
                    } else {
                        val hdrs = "HTTP/1.1 200 OK\r\n" +
                            "Content-Length: ${data.size}\r\n" +
                            "Accept-Ranges: $ranges\r\n" +
                            disp + ctype + "\r\n"
                        out.write(hdrs.toByteArray())
                        out.flush()
                        writeBody(out, data)
                    }
                }
            } catch (_: Exception) {
                // client déconnecté (pause/cancel) — normal
            }
        }

        private fun writeBody(out: OutputStream, bytes: ByteArray) {
            if (!slow) {
                out.write(bytes)
                out.flush()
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
        }
    }

    private lateinit var server: MiniHttpServer
    private lateinit var data: ByteArray
    private lateinit var tmpDir: File

    @Before
    fun setUp() {
        data = Random.nextBytes(3 * 1024 * 1024)
        tmpDir = File.createTempFile("opendm", "dir").apply {
            delete()
            mkdirs()
        }
        server = MiniHttpServer(data)
        server.start()
    }

    @After
    fun tearDown() {
        server.stop()
        tmpDir.deleteRecursively()
    }

    private fun awaitTerminal(task: DownloadTask, seconds: Long = 30): Status {
        val latch = CountDownLatch(1)
        val prev = task.onStateChange
        // handler AVANT la vérification : aucun événement ne peut être perdu.
        task.onStateChange = { t ->
            prev?.invoke(t)
            if (t.isTerminal) latch.countDown()
        }
        if (task.isTerminal) latch.countDown()
        assertTrue(
            "délai dépassé (état=${task.status}, erreur=${task.error})",
            latch.await(seconds, TimeUnit.SECONDS)
        )
        return task.status
    }

    private fun sha256(bytes: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(bytes)

    @Test
    fun multiSegmentDownloadMatchesContent() {
        val task = DownloadTask(
            id = "t1",
            url = "http://127.0.0.1:${server.port}/file.bin",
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
        server.supportRange = false
        val task = DownloadTask(
            id = "t2",
            url = "http://127.0.0.1:${server.port}/file.bin",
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
        server.slow = true
        val task = DownloadTask(
            id = "t3",
            url = "http://127.0.0.1:${server.port}/file.bin",
            dirPath = tmpDir.absolutePath,
            filenameIn = null,
            segmentsWanted = 1,
            retriesLimit = 5
        )
        task.start()
        val deadline = System.currentTimeMillis() + 15_000
        while (task.received < 32 * 1024 && System.currentTimeMillis() < deadline) {
            Thread.sleep(20)
        }
        assertTrue("aucune progression", task.received > 0)
        task.pause()
        // handler AVANT la vérification d'état : pas d'événement perdu.
        val pausedLatch = CountDownLatch(1)
        task.onStateChange = { t -> if (t.status == Status.PAUSED) pausedLatch.countDown() }
        if (task.status != Status.PAUSED) {
            assertTrue(
                "pause non observée (état=${task.status}, erreur=${task.error})",
                pausedLatch.await(10, TimeUnit.SECONDS)
            )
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
