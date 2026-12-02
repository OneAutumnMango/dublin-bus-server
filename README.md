> This is all vibe coded. Be warned. NEVER expose this server publicly.

# Dublin Bus Server

Caching API server for Irish public transport realtime data, built for the
[Dublin Bus Tracker](../dublin-bus) app but usable by anything.

It polls the NTA GTFS-Realtime feeds on its own rate-limited schedule, keeps the results in
memory, and answers questions about them. Clients get an ordinary JSON API with no rate limit
of their own, because one upstream poll serves every client and every stop.

Covers Dublin Bus, Bus Éireann and Go-Ahead Ireland, plus Luas and Irish Rail (DART, commuter and intercity). Rail and tram arrivals are scheduled times plus the live trip updates NTA publishes; the feed has no train or tram positions, so there is no GPS for them. Override which operators are bundled with `GTFS_AGENCY_PATTERN` (a regex on the agency name).

## Quick start (Docker)

```bash
cp server.env.example server.env    # fill in GTFSR_API_KEY
docker compose up -d
```

`docker compose up -d --build` starts only the server. To also build and start the sibling `../dublin-bus-analytics` checkout (UI on `127.0.0.1:8081`; settings via `ANALYTICS_*` variables) run `docker compose --profile analytics up -d --build`.

On first start the container downloads the static GTFS feed and filters it into a bundle on
the `/data` volume. That takes a few minutes and only happens once; afterwards startup is
seconds. Then:

```bash
curl localhost:8080/v1/status
```

There is no server-side auth; this is meant to sit behind something that already gates access
(e.g. a Cloudflare Access / Tunnel in front of it), not to be exposed directly. The compose file therefore publishes the port on `127.0.0.1` only; change it in `docker-compose.yml` if your gateway runs on another host.

Pushing a version tag (`1.2.3`) publishes an image to `ghcr.io/oneautumnmango/dublin-bus-server` (tags `1.2.3`, `1.2`, `1`, `latest`).
To use it instead of building, set `image:` in `docker-compose.yml` to one of those and drop `build: .`.

Set `REFRESH_GTFS_ON_START=true` to rebuild the bundle (timetables change periodically).

### Running without Docker

```bash
./scripts/fetch-gtfs-data.sh    # writes src/main/resources/gtfs_static.json
./scripts/run-server.sh         # or --build for a standalone installDist
./scripts/test.sh               # unit tests, no network needed
./scripts/live-smoke-test.sh    # runs the real server against the live NTA API and checks the data
```

### Behind a TLS-inspecting proxy

Drop the proxy's root CAs into `certs/` before building; they are installed into both the OS
and JVM trust stores. See `certs/README.md`. Leave it empty on a normal network.

## Configuration

All configuration is environment variables (see `server.env.example`). A variable that is empty or blank counts as unset,
so Compose and shell wrappers can pass `""` safely. An invalid value stops the server at startup with a message naming it.

**Server**

| Variable | Type | Default | Purpose |
| --- | --- | --- | --- |
| `GTFSR_API_KEY` | string | *required* | NTA key ([sign up](https://developer.nationaltransport.ie/signup)) |
| `GTFSR_API_KEY_SECONDARY` | string | unset | Optional second key, doubling the upstream budget |
| `GTFSR_BASE_URL` | URL | `https://api.nationaltransport.ie/gtfsr/v2` | NTA realtime endpoint; override for testing |
| `PORT` | integer, 1-65535 | `8080` | Listen port |
| `FEEDS` | comma-separated list of `TRIP_UPDATES`, `VEHICLES`, `COMBINED` | `TRIP_UPDATES,VEHICLES` | Which feeds to poll (see below) |
| `POLL_INTERVAL_MS` | integer, > 0 (milliseconds) | `60000` x feeds / keys (fastest safe value) | Length of one poll cycle |
| `ALLOW_UNSAFE_POLL_RATE` | boolean (`true` enables; anything else is false) | `false` | Without it, a `POLL_INTERVAL_MS` below the safe minimum stops the server at startup; with it, that is only a warning |
| `HISTORY_DEPTH` | integer, >= 1 | `30` | Past snapshots of the Vehicles feed kept in memory (other feeds keep only their latest) |
| `NTFY_URL` | URL | unset (alerting off) | Push URL for a self-hosted [ntfy](https://ntfy.sh) topic |
| `NTFY_LEVEL` | `off`, `error`, `warn` or `info` (case-insensitive) | `info` | How much to push (see below) |

**Static GTFS bundle** (see [Static GTFS bundle](#static-gtfs-bundle))

| Variable | Type | Default | Purpose |
| --- | --- | --- | --- |
| `GTFS_STATIC_PATH` | file path | bundled resource (`/data/gtfs_static.json` in the Docker image) | Where the static bundle lives |
| `GTFS_ZIP_URL` | URL | `https://www.transportforireland.ie/transitData/Data/GTFS_Realtime.zip` | Where the static zip is downloaded from and checked for republishes |
| `GTFS_UPDATE_CHECK_MINUTES` | integer, >= 0 (minutes) | `15` | How often to check whether TFI has republished the zip, and refresh the bundle if so. `0` turns it off |
| `GTFS_REFRESH_INTERVAL_HOURS` | integer, >= 1 (hours) | `24` | Age after which the bundle re-fetches itself regardless |
| `GTFS_MISMATCH_PERCENT` | integer, 1-100 (percent) | `20` | Refresh the bundle early when at least this percent of live trip updates (100+ of them, 5 polls in a row) have no trip in it. About 9% is normal on a correct bundle |
| `GTFS_AGENCY_PATTERN` | regex, matched case-insensitively against agency names | `Dublin Bus\|Bus.?Éireann\|Bus.?Eireann\|Go.?Ahead\|LUAS\|Irish Rail` | Which operators go into the bundle. Read by `fetch-gtfs-data.sh` |

**Docker image and scripts** (not read by the server process itself)

| Variable | Type | Default | Purpose |
| --- | --- | --- | --- |
| `REFRESH_GTFS_ON_START` | boolean (only exactly `true` enables) | `false` | Rebuild the bundle at container start instead of reusing the one in `/data` |
| `JAVA_OPTS` | string of JVM flags | `-XX:+UseSerialGC -XX:MaxRAMPercentage=50` | JVM options for the server |
| `TMPDIR` | directory path | `/tmp` | Where a bundle refresh puts its temporary files (~700 MB unpacked); see [Running on a Raspberry Pi](#running-on-a-raspberry-pi) |

### What it fetches

`FEEDS` selects which GTFS-Realtime feeds are polled:

- `TRIP_UPDATES` — predicted arrival times. Powers arrivals and trip progress.
- `VEHICLES` — live positions. Powers vehicle endpoints and history tracks.
- `COMBINED` — the NTA's combined feed, and **the only source of service alerts**. Add it if
  you want `/v1/alerts` to return anything.

### How often, and the rate limit

The NTA fair-usage policy allows **one call per 60 seconds per key**, and the limit is per
key rather than per feed. One poll cycle fetches every enabled feed once, so:

```
upstream calls per minute = feeds x 60000 / POLL_INTERVAL_MS
budget                    = number of keys per minute
```

The default `POLL_INTERVAL_MS` is the fastest value that stays inside the budget, i.e.
`60000 x feeds / keys`. Worked examples:

| Feeds | Keys | Default interval | Effect |
| --- | --- | --- | --- |
| 1 | 1 | 60s | Arrivals refresh every minute |
| 2 | 1 | 120s | Arrivals and positions every two minutes |
| 2 | 2 | 60s | Both feeds every minute |
| 1 | 2 | 30s | Arrivals every 30s, the fastest useful setup |

Setting `POLL_INTERVAL_MS` below the safe minimum aborts startup, because the practical result
is HTTP 429s. Override with `ALLOW_UNSAFE_POLL_RATE=true` only if your keys have a raised
limit. `/v1/status` reports the configured rate, the safe minimum, and the running call count.

A failed poll is not retried within the cycle: the NTA may already have counted the call against the key's budget, so a retry risks a 429. The next cycle is the retry.

### Alerting

Set `NTFY_URL` to a self-hosted [ntfy](https://ntfy.sh) topic URL to get a push notification
when things go wrong. `NTFY_LEVEL` controls how much, like a log level — each level includes
everything more severe than it:

| Level | Sends |
| --- | --- |
| `off` | Nothing |
| `error` | The server failed to start |
| `warn` | + a feed has failed 3 cycles in a row (likely stale) or just recovered |
| `info` (default) | + every single poll failure |

### Backlog

`HISTORY_DEPTH` is how many past snapshots of the Vehicles feed are kept in memory (the other feeds keep only their
latest snapshot, since nothing reads their history, and a TripUpdates snapshot is tens of MB). This is what makes
historical queries possible without a database — `/v1/vehicles/{id}/history` replays the
retained snapshots into a track. Reachable history is roughly
`HISTORY_DEPTH x POLL_INTERVAL_MS`, so the default 30 snapshots on a 60s cycle covers the last
30 minutes. Raising it costs memory roughly linearly (a Vehicles snapshot is a few MB).

## API

There is no auth on this server — see the note under Quick start. Routes accept either a GTFS
route id or a bus number (`15`, `40D`), and stops accept either a GTFS stop id or the number
printed at the roadside. `limit` defaults to 50 and caps at 500.

| Endpoint | Returns |
| --- | --- |
| `GET /health` | Liveness |
| `GET /v1/status` | Poll rate, backlog depth, feed freshness, bundle stats, `staticRefreshRunning` |
| `POST /v1/static/refresh` | Re-download and rebuild the static bundle now (see below). `202` started, `409` one is already running |
| `GET /v1/stops?query=&limit=` | Stop search by name or number |
| `GET /v1/stops/nearby?lat=&lon=&radius=&limit=` | Stops near a point (radius in metres, default 500) |
| `GET /v1/stops/{stop}` | One stop, with the routes serving it |
| `GET /v1/stops/{stop}/arrivals?route=&limit=&includeCancelled=` | Live arrivals, optionally for one bus number. `includeCancelled=true` also returns cancelled trips and skipped stops at their scheduled time with `"cancelled":true` (omitted otherwise, so default responses are unchanged) |
| `GET /v1/routes?query=&limit=` | Route search |
| `GET /v1/routes/{route}` | Route variants sharing a bus number |
| `GET /v1/routes/{route}/stops?direction=` | Ordered stops along the route, per direction |
| `GET /v1/routes/{route}/shape?direction=&format=points` | Route geometry as an encoded polyline |
| `GET /v1/routes/{route}/arrivals?limit=&includeCancelled=` | Live arrivals at every stop on the route, by stop id (stops with none left out) |
| `GET /v1/routes/{route}/vehicles` | Every bus currently running that route |
| `GET /v1/vehicles?route=&bbox=&limit=` | Live positions, filterable by route or bounding box |
| `GET /v1/vehicles/{id}` | One bus, with its route and trip |
| `GET /v1/vehicles/{id}/history` | That bus's recent track from the backlog |
| `GET /v1/trips/{id}` | Trip detail: route, headsign, live vehicle, remaining stop calls |
| `GET /v1/trips/{id}/shape` | That trip's geometry |
| `GET /v1/alerts?route=&stop=` | Service disruptions (needs `COMBINED` in `FEEDS`) |

`bbox` is `minLat,minLon,maxLat,maxLon`. Shapes return a
[Google encoded polyline](https://developers.google.com/maps/documentation/utilities/polylinealgorithm);
add `format=points` to also get expanded `[lat, lon]` pairs.

Every arrival (stop and route endpoints) and every `stopCalls[]` entry of `/v1/trips/{id}`
carries `scheduledEpochSeconds`: the timetable time of that call, before any live delay
(`expectedEpochSeconds` minus `delaySeconds` for a delayed bus; equal to `expectedEpochSeconds`
for a scheduled-only arrival). It is omitted (null) when no timetable call matches, when the nearest call is more than
1800 s from the live time less its delay, and for a delay-less or delay-only event on a trip
that calls at that stop more than once (a loop: the event cannot say which visit it is).
Consumers must treat a missing key as "unknown", never as "on time".

`GET /arrivals?stopId=` and `GET /stops?query=` are kept unversioned and unchanged for the
Android app that already ships against them.

### Example

```bash
curl "localhost:8080/v1/stops?query=Trinity"     # find a stop
curl "localhost:8080/v1/stops/1001/arrivals"     # what's due there
curl "localhost:8080/v1/routes/15/stops"         # where route 15 goes
curl "localhost:8080/v1/routes/15/vehicles"      # where its buses are now
curl "localhost:8080/v1/vehicles/226/history"    # where one has been
```

## Static GTFS bundle

Memory: the bundle is parsed into millions of objects, and a refresh briefly holds the old and new bundles together, so size the container's RAM for two copies (the image's default `JAVA_OPTS` is `-XX:+UseSerialGC -XX:MaxRAMPercentage=50`). The filter script itself peaks at roughly 650 MB on the full feed; the loaded bundle is a few hundred MB of heap. (Measured on a desktop, so treat these as ballpark figures for a Pi.) Check with `python3 -m unittest scripts/test_filter_gtfs.py` after touching the filter.

`scripts/fetch-gtfs-data.sh` downloads the ~700MB static GTFS zip and filters it to the bundled
agencies (see `GTFS_AGENCY_PATTERN`), producing a JSON bundle of roughly 230MB (about 210MB of it the per-stop timetable). `shapes.txt` and `stop_times.txt` dominate that zip,
so the script deduplicates and polyline-encodes shapes, and reduces stop times to one
representative stop pattern per route and direction rather than retaining all 248k trips'
timetables. Use `--no-shapes` or `--no-patterns` for a smaller bundle.

NTA revises the static schedule periodically, and when it does, the GTFS-Realtime feed's trip
ids stop matching the bundle - trip headsigns go blank and `/v1/trips/{id}` 404s, even though
stops, routes and vehicle positions are unaffected (they resolve by route/stop id, not trip id).
The server re-runs this same pipeline on its own every `GTFS_REFRESH_INTERVAL_HOURS` (default
24, counted from the bundle file's age, so restarts don't delay it) and hot-swaps the result in, so this self-heals without a restart. It also refreshes early when the live feed has trips the bundle doesn't know for 5 polls in a row (at least `GTFS_MISMATCH_PERCENT` of 100+ trip updates; at most once per 6 hours); `/v1/status` shows `unmatchedTripUpdates` and `lastStaticRefreshEpochMs`. A failed refresh just
logs (and pushes a `warn`-level alert if `NTFY_URL` is set) and keeps serving the old bundle.

TFI republishes the zip several times a day, so the server also checks it every `GTFS_UPDATE_CHECK_MINUTES` (default 15) with a
cheap `HEAD` request and refreshes as soon as its ETag changes. The ETag the bundle was built from is kept next to it as
`<bundle>.etag` (written by `fetch-gtfs-data.sh` from the download's own headers), so it survives restarts. A check that gets no
answer is retried 3 times, and after that the check backs off (15, 30, then 60 minutes) until one succeeds; a refresh that fails
is retried the same way and leaves the old ETag in place. With no `.etag` file yet (first start after upgrading) the current
version is recorded and nothing is refreshed. If the server sends no ETag the check does nothing. This sits alongside the
age-based and mismatch refreshes above, which still run, so a stale bundle is bounded even if the check is off or failing.

### Running on a Raspberry Pi

A refresh unpacks ~700 MB of temporary files. On an SD card those small random reads and writes saturate the
disk (iowait ~97%) and the whole Pi, including ssh, stops responding, even with plenty of free RAM. Put the temp
files and the bundle on an SSD: mount it (say at `/mnt/ssd`) and give the container `- /mnt/ssd/dbus/tmp:/tmp` and
`- /mnt/ssd/dbus/gtfs-data:/data` as volumes (owned by the container's user, 1000:1000 in the example compose file).
If you add a swap file, put it on the SSD too (`CONF_SWAPFILE` in `/etc/dphys-swapfile`).

### Forcing a refresh

```
docker exec dublin-bus-server curl -s -X POST localhost:8080/v1/static/refresh
docker exec dublin-bus-server curl -s localhost:8080/v1/status   # staticRefreshRunning, lastStaticRefreshEpochMs
```

It starts straight away, ignoring the cooldown and the bundle's age, and the server keeps serving the old bundle until the new one is ready. It downloads and filters ~700MB, so expect high memory use for a few minutes on a small machine (see the memory note above). Like every endpoint here it has no auth: keep the port off the public internet.

## Notes

- The design assumes one upstream poll serves everyone: adding clients, stops or routes costs
  nothing upstream. Only adding *feeds* or polling *faster* does.
- The bundle is regenerated, not migrated. After changing the filter script, re-run it.
- No database. State is the in-memory backlog, so a restart loses history but nothing else.
