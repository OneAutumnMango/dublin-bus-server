package dev.dublinbustracker.server

import dev.dublinbustracker.data.GtfsStaticData
import dev.dublinbustracker.data.StaticDataRef
import dev.dublinbustracker.support.Fixtures
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GtfsUpdateWatcherTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val dir = Files.createTempDirectory("watcher-test").toFile()
    private val out = File(dir, "bundle.json")
    private val etagFile = File("${out.path}.etag")
    private val runs = File(dir, "runs")
    private val target = StaticDataRef(GtfsStaticData.parse("""{"version":2,"stops":[]}"""))

    @AfterTest
    fun tearDown() {
        scope.cancel()
    }

    /** Answers one entry of [answers] per call (null = could not tell), then repeats the last. */
    private class FakeSource(private val answers: List<String?>) : ZipVersionSource {
        var calls = 0
        override suspend fun currentVersion(): String? = answers[minOf(calls++, answers.size - 1)]
    }

    private fun script(body: String): String {
        val file = File(dir, "fetch.sh")
        file.writeText("#!/bin/bash\necho x >> '${runs.path}'\n$body\n")
        file.setExecutable(true)
        return file.path
    }

    private fun succeedingScript(writeEtag: String?): String {
        val fixture = File(dir, "fixture.json").apply { writeText(Fixtures.staticBundleJson()) }
        return script("cp '${fixture.path}' \"\$2\"\n" + (writeEtag?.let { "echo '$it' > \"\$2.etag\"\n" } ?: "") + "exit 0")
    }

    private fun refreshCount() = if (runs.exists()) runs.readLines().size else 0

    private fun watcher(source: ZipVersionSource, scriptPath: String = succeedingScript("\"v2\"")): GtfsUpdateWatcher {
        val refresher = StaticDataRefresher(target, out.path, intervalMs = 24 * 3_600_000L, scriptPath = scriptPath)
        refresher.start(scope)
        return GtfsUpdateWatcher(
            refresher, etagFile, source, pollMs = 900_000,
            retryDelaysMs = listOf(1), jitter = 0.0, refreshPollMs = 5,
        )
    }

    @Test
    fun `the first check records the published version and refreshes nothing`() = runBlocking {
        val w = watcher(FakeSource(listOf("\"v1\"")))

        assertTrue(w.checkOnce())

        assertEquals("\"v1\"", etagFile.readText().trim())
        assertEquals(0, refreshCount())
    }

    @Test
    fun `an unchanged version refreshes nothing`() = runBlocking {
        etagFile.writeText("\"v1\"\n")
        val w = watcher(FakeSource(listOf("\"v1\"")))

        assertTrue(w.checkOnce())

        assertEquals(0, refreshCount())
    }

    @Test
    fun `a republished zip is refreshed once, and the new version is then known`() = runBlocking {
        etagFile.writeText("\"v1\"\n")
        val w = watcher(FakeSource(listOf("\"v2\"")), succeedingScript("\"v2\""))

        assertTrue(w.checkOnce())
        assertTrue(target.current.allStops().isNotEmpty())
        assertEquals("\"v2\"", etagFile.readText().trim())

        assertTrue(w.checkOnce()) // same version again: nothing more to do
        assertEquals(1, refreshCount())
    }

    @Test
    fun `a failed refresh keeps the old version, reports failure, and is tried again`() = runBlocking {
        etagFile.writeText("\"v1\"\n")
        val w = watcher(FakeSource(listOf("\"v2\"")), script("exit 1"))

        assertFalse(w.checkOnce())
        assertEquals("\"v1\"", etagFile.readText().trim())
        assertFalse(w.checkOnce())

        assertEquals(2, refreshCount())
    }

    @Test
    fun `if the script records no version the watcher records the one it saw instead of looping`() = runBlocking {
        etagFile.writeText("\"v1\"\n")
        val w = watcher(FakeSource(listOf("\"v2\"")), succeedingScript(writeEtag = null))

        assertTrue(w.checkOnce())
        assertTrue(w.checkOnce())

        assertEquals("\"v2\"", etagFile.readText().trim())
        assertEquals(1, refreshCount())
    }

    @Test
    fun `a check that fails twice and then answers still succeeds`() = runBlocking {
        etagFile.writeText("\"v1\"\n")
        val source = FakeSource(listOf(null, null, "\"v1\""))

        assertTrue(watcher(source).checkOnce())

        assertEquals(3, source.calls)
    }

    @Test
    fun `a check that never answers gives up after the attempts and fails`() = runBlocking {
        etagFile.writeText("\"v1\"\n")
        val source = FakeSource(listOf(null))

        assertFalse(watcher(source).checkOnce())

        assertEquals(3, source.calls)
        assertEquals(0, refreshCount())
        assertEquals("\"v1\"", etagFile.readText().trim())
    }

    @Test
    fun `no answer and no record leaves no record behind`() = runBlocking {
        assertFalse(watcher(FakeSource(listOf(null))).checkOnce())

        assertFalse(etagFile.exists())
    }

    @Test
    fun `the wait doubles per consecutive failure up to an hour, then stays there`() {
        val w = GtfsUpdateWatcher(
            StaticDataRefresher(target, out.path, intervalMs = 1), etagFile, FakeSource(listOf(null)),
            pollMs = 900_000, jitter = 0.0,
        )

        assertEquals(
            listOf(15, 30, 60, 60, 60).map { it * 60_000L },
            (0..4).map { w.nextWaitMs(it) },
        )
    }

    @Test
    fun `jitter keeps the wait within ten percent of the base`() {
        val w = GtfsUpdateWatcher(
            StaticDataRefresher(target, out.path, intervalMs = 1), etagFile, FakeSource(listOf(null)),
            pollMs = 900_000, jitter = 0.1, random = Random(3),
        )

        repeat(100) { assertTrue(w.nextWaitMs(0) in 810_000..990_000) }
    }

    @Test
    fun `a missing etag file reads as unknown, not an error`() = runBlocking {
        assertNull(etagFile.takeIf { it.exists() })
        assertTrue(watcher(FakeSource(listOf("\"v9\""))).checkOnce())
        assertTrue(etagFile.exists())
    }

    @Test
    fun `the http source reads a HEAD response's etag, and says null for no etag, an error status or no server`() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/ok") { ex ->
            check(ex.requestMethod == "HEAD") { "should be a HEAD request, was ${ex.requestMethod}" }
            ex.responseHeaders.add("ETag", "\"abc-1\"")
            ex.sendResponseHeaders(200, -1)
            ex.close()
        }
        server.createContext("/noetag") { ex -> ex.sendResponseHeaders(200, -1); ex.close() }
        server.start()
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            assertEquals("\"abc-1\"", HttpZipVersionSource("$base/ok").currentVersion())
            assertNull(HttpZipVersionSource("$base/noetag").currentVersion())
            assertNull(HttpZipVersionSource("$base/missing").currentVersion())
            assertNull(HttpZipVersionSource("http://127.0.0.1:1/x").currentVersion())
        } finally {
            server.stop(0)
        }
    }
}
