package dev.dublinbustracker.server

import dev.dublinbustracker.data.DEFAULT_GTFSR_BASE_URL
import dev.dublinbustracker.data.FeedKind

/** Each NTA key allows one upstream call per this window. */
const val RATE_LIMIT_WINDOW_MS = 60_000L

/** Cycles cannot be closer together than this without exceeding the fair-usage limit. */
private fun safePollIntervalMs(feedCount: Int, keyCount: Int): Long = RATE_LIMIT_WINDOW_MS * feedCount / keyCount

data class ServerConfig(
    val port: Int,
    val ntaApiKeys: List<String>,
    val feeds: List<FeedKind>,
    val pollIntervalMs: Long,
    val historyDepth: Int,
    val gtfsStaticPath: String?,
    val gtfsBaseUrl: String,
    val allowUnsafePollRate: Boolean,
    val gtfsRefreshIntervalHours: Long,
    /** Refresh the static bundle early when at least this percent of live trip updates have no trip in it. */
    val gtfsMismatchPercent: Int = DEFAULT_GTFS_MISMATCH_PERCENT,
    /**
     * How often to check whether TFI has republished the static zip, in minutes; 0 turns the check off.
     * Off here so code building a config by hand (tests) never touches the network; [fromEnv] defaults to 15.
     */
    val gtfsUpdateCheckMinutes: Long = 0,
    /** Where the static zip is downloaded from, and checked for updates. */
    val gtfsZipUrl: String = DEFAULT_GTFS_ZIP_URL,
) {
    /**
     * One cycle spends `feeds.size` calls, and the pool provides `ntaApiKeys.size` calls per
     * window, so cycles cannot be closer together than this without exceeding the fair-usage limit.
     */
    val minimumSafePollIntervalMs: Long
        get() = safePollIntervalMs(feeds.size, ntaApiKeys.size)

    val upstreamCallsPerMinute: Double
        get() = feeds.size * RATE_LIMIT_WINDOW_MS.toDouble() / pollIntervalMs

    fun validate(): List<String> {
        val warnings = mutableListOf<String>()
        if (pollIntervalMs < minimumSafePollIntervalMs) {
            warnings += "POLL_INTERVAL_MS=$pollIntervalMs is below the safe minimum of " +
                "${minimumSafePollIntervalMs}ms for ${feeds.size} feed(s) and ${ntaApiKeys.size} key(s); " +
                "expect HTTP 429s from the NTA"
        }
        return warnings
    }

    companion object {
        const val DEFAULT_HISTORY_DEPTH = 30
        const val DEFAULT_GTFS_REFRESH_INTERVAL_HOURS = 24L
        const val DEFAULT_GTFS_MISMATCH_PERCENT = 20
        const val DEFAULT_GTFS_UPDATE_CHECK_MINUTES = 15L
        // Also the default in scripts/fetch-gtfs-data.sh; keep the two in step.
        const val DEFAULT_GTFS_ZIP_URL = "https://www.transportforireland.ie/transitData/Data/GTFS_Realtime.zip"

        fun fromEnv(rawEnv: (String) -> String? = System::getenv): ServerConfig {
            // Compose and shell wrappers routinely pass "" for unset values; treat those as absent.
            val env: (String) -> String? = { name -> rawEnv(name)?.takeIf { it.isNotBlank() } }

            val ntaApiKeys = listOfNotNull(env("GTFSR_API_KEY"), env("GTFSR_API_KEY_SECONDARY"))
            require(ntaApiKeys.isNotEmpty()) { "GTFSR_API_KEY is required (GTFSR_API_KEY_SECONDARY is optional)" }

            val feeds = parseFeeds(env("FEEDS"))
            val historyDepth = env("HISTORY_DEPTH")?.let {
                it.toIntOrNull()?.takeIf { depth -> depth >= 1 }
                    ?: error("HISTORY_DEPTH must be a positive integer, got '$it'")
            } ?: DEFAULT_HISTORY_DEPTH

            val defaultInterval = safePollIntervalMs(feeds.size, ntaApiKeys.size)
            val pollIntervalMs = env("POLL_INTERVAL_MS")?.let {
                it.toLongOrNull()?.takeIf { interval -> interval > 0 }
                    ?: error("POLL_INTERVAL_MS must be a positive integer, got '$it'")
            } ?: defaultInterval

            return ServerConfig(
                port = env("PORT")?.let {
                    it.toIntOrNull()?.takeIf { port -> port in 1..65535 }
                        ?: error("PORT must be 1-65535, got '$it'")
                } ?: 8080,
                ntaApiKeys = ntaApiKeys,
                feeds = feeds,
                pollIntervalMs = pollIntervalMs,
                historyDepth = historyDepth,
                gtfsStaticPath = env("GTFS_STATIC_PATH"),
                gtfsBaseUrl = env("GTFSR_BASE_URL") ?: DEFAULT_GTFSR_BASE_URL,
                allowUnsafePollRate = env("ALLOW_UNSAFE_POLL_RATE").toBoolean(),
                gtfsRefreshIntervalHours = env("GTFS_REFRESH_INTERVAL_HOURS")?.let {
                    it.toLongOrNull()?.takeIf { hours -> hours >= 1 }
                        ?: error("GTFS_REFRESH_INTERVAL_HOURS must be a positive integer, got '$it'")
                } ?: DEFAULT_GTFS_REFRESH_INTERVAL_HOURS,
                gtfsMismatchPercent = env("GTFS_MISMATCH_PERCENT")?.let {
                    it.toIntOrNull()?.takeIf { pct -> pct in 1..100 }
                        ?: error("GTFS_MISMATCH_PERCENT must be an integer from 1 to 100, got '$it'")
                } ?: DEFAULT_GTFS_MISMATCH_PERCENT,
                gtfsUpdateCheckMinutes = env("GTFS_UPDATE_CHECK_MINUTES")?.let {
                    it.toLongOrNull()?.takeIf { minutes -> minutes >= 0 }
                        ?: error("GTFS_UPDATE_CHECK_MINUTES must be 0 (off) or a positive integer, got '$it'")
                } ?: DEFAULT_GTFS_UPDATE_CHECK_MINUTES,
                gtfsZipUrl = env("GTFS_ZIP_URL") ?: DEFAULT_GTFS_ZIP_URL,
            )
        }

        private fun parseFeeds(raw: String?): List<FeedKind> {
            if (raw.isNullOrBlank()) return listOf(FeedKind.TRIP_UPDATES, FeedKind.VEHICLES)
            val feeds = raw.split(",")
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .map { name -> FeedKind.parse(name) ?: error("unknown feed '$name'; valid: ${FeedKind.entries.joinToString()}") }
                .distinct()
            require(feeds.isNotEmpty()) { "FEEDS must name at least one feed" }
            return feeds
        }
    }
}
