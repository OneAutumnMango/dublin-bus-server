package dev.dublinbustracker.server

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.io.File
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import kotlin.random.Random

/** Says which version of the static zip is currently published; null when it can't be determined. */
fun interface ZipVersionSource {
    suspend fun currentVersion(): String?
}

/** The zip's ETag, from a HEAD request (headers only, a few KB). Null on any failure or when there is no ETag. */
class HttpZipVersionSource(
    private val url: String,
    private val timeout: Duration = Duration.ofSeconds(15),
) : ZipVersionSource {
    private val logger = LoggerFactory.getLogger(HttpZipVersionSource::class.java)
    private val client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).connectTimeout(timeout).build()

    override suspend fun currentVersion(): String? = withContext(Dispatchers.IO) {
        runCatching {
            val request = HttpRequest.newBuilder(URI.create(url)).method("HEAD", HttpRequest.BodyPublishers.noBody()).timeout(timeout).build()
            val response = client.send(request, HttpResponse.BodyHandlers.discarding())
            check(response.statusCode() in 200..299) { "HTTP ${response.statusCode()}" }
            response.headers().firstValue("etag").orElse(null)
        }.onFailure { logger.debug("Checking {} failed: {}", url, it.message) }.getOrNull()
    }
}

/**
 * Notices when TFI republishes the static GTFS zip and refreshes the bundle. The version last built
 * from is kept in `<bundle>.etag`, written by scripts/fetch-gtfs-data.sh from the download's own
 * response headers, so it survives restarts and cannot race a republish between check and download.
 *
 * Failures (no answer, or a refresh that failed) are retried, then polled less often: the interval
 * doubles per consecutive failure up to [maxBackoffMs], and resets on the first success. A failed
 * refresh leaves the stored version alone, so it is tried again.
 *
 * With no stored version yet (first run, or the file was lost) the published version is recorded as
 * current and nothing is refreshed; the age-based and mismatch refreshes cover that case.
 * shortcut: a server that sends no ETag disables this check (the other refreshes still run).
 */
class GtfsUpdateWatcher(
    private val refresher: StaticDataRefresher,
    private val etagFile: File,
    private val source: ZipVersionSource,
    private val pollMs: Long,
    private val attempts: Int = 3,
    private val retryDelaysMs: List<Long> = listOf(5_000, 30_000),
    private val maxBackoffMs: Long = maxOf(pollMs, 3_600_000L),
    private val jitter: Double = 0.1,
    private val refreshPollMs: Long = 1_000,
    private val random: Random = Random.Default,
) {
    private val logger = LoggerFactory.getLogger(GtfsUpdateWatcher::class.java)

    /** One check, with retries. False if it could not tell, or a refresh it started failed. */
    suspend fun checkOnce(): Boolean {
        val published = publishedVersion() ?: run {
            logger.warn("Could not read the static GTFS zip's version after {} attempts", attempts)
            return false
        }
        val known = readKnown()
        if (known == null) {
            writeKnown(published)
            logger.info("Recording static GTFS zip version {} as current", published)
            return true
        }
        if (published == known) return true

        logger.info("Static GTFS zip was republished ({} -> {}); refreshing", known, published)
        // Already running (say the mismatch detector got there first): let it finish, look again next poll.
        if (!refresher.requestRefresh()) return true
        while (refresher.isRefreshing) delay(refreshPollMs)
        if (refresher.lastRefreshSucceeded != true) return false
        // The script records what it downloaded; if it did not (older script), record what we saw so we don't loop.
        if (readKnown() == known) writeKnown(published)
        return true
    }

    private suspend fun publishedVersion(): String? {
        repeat(attempts) { attempt ->
            source.currentVersion()?.let { return it }
            if (attempt < attempts - 1) delay(retryDelaysMs.getOrElse(attempt) { retryDelaysMs.lastOrNull() ?: 0L })
        }
        return null
    }

    /** Wait before the next check after [failures] consecutive failures: pollMs, 2x, 4x... up to the cap, +/- jitter. */
    fun nextWaitMs(failures: Int): Long {
        val base = minOf(pollMs shl minOf(failures, 20), maxBackoffMs)
        return (base * (1 + jitter * (random.nextDouble() * 2 - 1))).toLong()
    }

    fun start(scope: CoroutineScope) {
        scope.launch {
            var failures = 0
            while (isActive) {
                failures = if (runCatching { checkOnce() }.getOrDefault(false)) 0 else failures + 1
                delay(nextWaitMs(failures))
            }
        }
    }

    private fun readKnown(): String? = runCatching { etagFile.readText().trim().takeIf { it.isNotEmpty() } }.getOrNull()

    private fun writeKnown(version: String) {
        runCatching { etagFile.writeText(version + "\n") }
            .onFailure { logger.warn("Could not write {}: {}", etagFile, it.message) }
    }
}
