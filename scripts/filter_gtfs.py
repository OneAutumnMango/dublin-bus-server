"""Filters a static GTFS extract down to the agencies matching a regex and writes a
compact JSON bundle the server loads at startup.

Emitted bundle (schema version 3):
  stops         [{id, code, name, lat, lon}]
  routes        [{id, shortName, longName, agencyId}]
  trips         {tripId: {routeId, headsign, directionId, shapeId, serviceId}}
  shapes        {shapeId: googleEncodedPolyline}
  routePatterns {routeId: {directionId: [stopId, ...]}}
  stopRoutes    {stopId: [routeShortName, ...]}
  services      {serviceId: {weekdays: "1111100", start, end, added: [date,...], removed: [date,...]}}
  stopSchedule  {stopId: [{t: tripId, s: secondsSinceMidnight}, ...], sorted by s}

shapes.txt and stop_times.txt are hundreds of MB, so shapes are deduplicated and
polyline-encoded, and stop patterns are reduced to one representative trip per
route/direction rather than retaining every trip's stop times. stopSchedule is the
exception: it needs every kept trip's scheduled time at every stop, so the server can
fall back to "due at HH:MM" when a trip hasn't shown up in the realtime feed yet (e.g.
it hasn't left its terminus). That makes it the largest part of the bundle - use
--no-schedule to drop it on a tighter disk/memory budget.
"""
import argparse
import csv
import json
import os
import re
import sys
from array import array
from collections import defaultdict

# Some stop_times/shapes rows exceed the default field limit on certain platforms.
csv.field_size_limit(min(sys.maxsize, 2**31 - 1))

# The trips.txt columns the bundle uses; the rest (block, wheelchair, ...) would only cost memory.
TRIP_COLUMNS = ("trip_id", "route_id", "trip_headsign", "direction_id", "shape_id", "service_id")

# Cap on trips examined per route/direction when picking a representative stop pattern.
CANDIDATES_PER_PATTERN = 30


def read_csv(path):
    with open(path, newline="", encoding="utf-8-sig") as f:
        return list(csv.DictReader(f))


def stream_csv(path):
    with open(path, newline="", encoding="utf-8-sig") as f:
        yield from csv.DictReader(f)


def parse_gtfs_time(value):
    """GTFS allows hours >= 24 for a trip that runs past midnight under the previous
    service day, so this is plain seconds-since-midnight, not wall-clock time."""
    h, m, s = value.split(":")
    return int(h) * 3600 + int(m) * 60 + int(s)


def collect_services(gtfs_dir):
    """calendar.txt (weekly pattern) plus calendar_dates.txt (per-date exceptions).
    Either file may be absent - some feeds use only one of the two."""
    services = {}

    def service(service_id):
        return services.setdefault(
            service_id, {"weekdays": "0000000", "start": "", "end": "", "added": [], "removed": []}
        )

    try:
        for row in read_csv(f"{gtfs_dir}/calendar.txt"):
            svc = service(row["service_id"])
            svc["weekdays"] = "".join(
                row[day] for day in
                ("monday", "tuesday", "wednesday", "thursday", "friday", "saturday", "sunday")
            )
            svc["start"] = row["start_date"]
            svc["end"] = row["end_date"]
    except FileNotFoundError:
        pass

    try:
        for row in stream_csv(f"{gtfs_dir}/calendar_dates.txt"):
            svc = service(row["service_id"])
            key = "added" if row["exception_type"] == "1" else "removed"
            svc[key].append(row["date"])
    except FileNotFoundError:
        pass

    return services


def encode_polyline(points, precision=5):
    """Google encoded polyline, as consumed by the route/trip shape endpoints."""
    factor = 10**precision
    result = []
    prev_lat = prev_lon = 0
    for lat, lon in points:
        lat_i = int(round(lat * factor))
        lon_i = int(round(lon * factor))
        for delta in (lat_i - prev_lat, lon_i - prev_lon):
            delta = ~(delta << 1) if delta < 0 else (delta << 1)
            while delta >= 0x20:
                result.append(chr((0x20 | (delta & 0x1F)) + 63))
                delta >>= 5
            result.append(chr(delta + 63))
        prev_lat, prev_lon = lat_i, lon_i
    return "".join(result)


def select_agencies(gtfs_dir, pattern):
    agencies = [r for r in read_csv(f"{gtfs_dir}/agency.txt") if pattern.search(r["agency_name"])]
    if not agencies:
        raise SystemExit(f"no agency matched {pattern.pattern!r} - check agency.txt")
    return {r["agency_id"] for r in agencies}


def scan_stop_times(gtfs_dir, trip_route, trip_direction, route_short_names, candidates, collect_schedule):
    """Single pass over the largest file, collecting everything that depends on it."""
    served_stop_ids = set()
    stop_routes = defaultdict(set)
    candidate_sequences = defaultdict(list)
    # Per stop, two parallel unsigned-int arrays (trip index, seconds): ~8 bytes a call instead of a
    # tuple plus a fresh trip-id string per call, which cost >1 GB on the full feed.
    trip_index = {trip_id: i for i, trip_id in enumerate(trip_route)}
    stop_schedule = defaultdict(lambda: (array("I"), array("I")))

    # csv.reader + column positions, not DictReader: this file has ~8.7M rows and a dict per row was
    # most of the filter's CPU time.
    with open(f"{gtfs_dir}/stop_times.txt", newline="", encoding="utf-8-sig") as f:
        reader = csv.reader(f)
        header = next(reader)
        col = {name: i for i, name in enumerate(header)}
        i_trip, i_stop, i_seq = col["trip_id"], col["stop_id"], col["stop_sequence"]
        i_arr, i_dep = col.get("arrival_time"), col.get("departure_time")
        for row in reader:
            trip_id = row[i_trip]
            route_id = trip_route.get(trip_id)
            if route_id is None:
                continue
            stop_id = row[i_stop]
            served_stop_ids.add(stop_id)
            short_name = route_short_names.get(route_id)
            if short_name:
                stop_routes[stop_id].add(short_name)
            if trip_id in candidates:
                candidate_sequences[trip_id].append((int(row[i_seq]), stop_id))
            if collect_schedule:
                time_str = (row[i_arr] if i_arr is not None else "") or (row[i_dep] if i_dep is not None else "")
                if time_str:
                    trips_at, secs_at = stop_schedule[stop_id]
                    trips_at.append(trip_index[trip_id])
                    secs_at.append(parse_gtfs_time(time_str))

    patterns = defaultdict(dict)
    for trip_id, stops in candidate_sequences.items():
        route_id = trip_route[trip_id]
        direction = trip_direction.get(trip_id, "0")
        ordered = [stop_id for _, stop_id in sorted(stops)]
        existing = patterns[route_id].get(direction)
        # The longest variant is the best single answer to "what stops does this route serve".
        if existing is None or len(ordered) > len(existing):
            patterns[route_id][direction] = ordered

    return served_stop_ids, stop_routes, patterns, stop_schedule, list(trip_index)


def collect_shapes(gtfs_dir, wanted_shape_ids):
    # Per shape, three parallel arrays (sequence, lat, lon): ~20 bytes a point instead of a tuple of
    # three boxed numbers, which was most of the filter's peak memory on the full feed.
    points = defaultdict(lambda: (array("I"), array("d"), array("d")))
    with open(f"{gtfs_dir}/shapes.txt", newline="", encoding="utf-8-sig") as f:
        reader = csv.reader(f)
        header = next(reader)
        col = {name: i for i, name in enumerate(header)}
        i_id, i_seq, i_lat, i_lon = col["shape_id"], col["shape_pt_sequence"], col["shape_pt_lat"], col["shape_pt_lon"]
        for row in reader:
            shape_id = row[i_id]
            if shape_id not in wanted_shape_ids:
                continue
            seqs, lats, lons = points[shape_id]
            seqs.append(int(row[i_seq]))
            lats.append(float(row[i_lat]))
            lons.append(float(row[i_lon]))
    shapes = {}
    for shape_id, (seqs, lats, lons) in points.items():
        order = sorted(range(len(seqs)), key=lambda i: (seqs[i], lats[i], lons[i]))
        shapes[shape_id] = encode_polyline([(lats[i], lons[i]) for i in order])
    return shapes


def write_bundle(f, bundle, stop_schedule, trip_ids):
    """Writes the bundle with stopSchedule last, one stop at a time, so the ~8M calls are never all
    held as JSON-ready dicts. Calls are sorted by time (stable, so file order breaks ties)."""
    # Section by section, so no single string holds the whole bundle (same bytes as one json.dumps).
    f.write("{")
    for key, value in bundle.items():
        f.write(f'{json.dumps(key)}:{json.dumps(value, ensure_ascii=False, separators=(",", ":"))},')
    f.write('"stopSchedule":{')
    trip_json = [json.dumps(trip_id, ensure_ascii=False) for trip_id in trip_ids]
    for n, (stop_id, (trips_at, secs_at)) in enumerate(stop_schedule.items()):
        order = sorted(range(len(secs_at)), key=secs_at.__getitem__)
        calls = ",".join(f'{{"t":{trip_json[trips_at[i]]},"s":{secs_at[i]}}}' for i in order)
        f.write(f'{"," if n else ""}{json.dumps(stop_id, ensure_ascii=False)}:[{calls}]')
    f.write("}}")


def main():
    parser = argparse.ArgumentParser(description="Filter a GTFS extract into the server bundle.")
    parser.add_argument("gtfs_dir")
    parser.add_argument("out_file")
    parser.add_argument("agency_pattern")
    parser.add_argument("--no-shapes", action="store_true", help="skip route geometry (smaller bundle)")
    parser.add_argument("--no-patterns", action="store_true", help="skip per-route stop sequences")
    parser.add_argument(
        "--no-schedule", action="store_true",
        help="skip the scheduled-time fallback (by far the largest part of the bundle)",
    )
    args = parser.parse_args()

    pattern = re.compile(args.agency_pattern, re.IGNORECASE)
    agency_ids = select_agencies(args.gtfs_dir, pattern)

    routes = [r for r in read_csv(f"{args.gtfs_dir}/routes.txt") if r["agency_id"] in agency_ids]
    route_ids = {r["route_id"] for r in routes}
    # Tram (0), metro (1) and rail (2) routes share short names like "rail" or "Commuter", so they are
    # named by their long name ("Dublin - Galway"); buses keep their number.
    route_short_names = {
        r["route_id"]: (r.get("route_long_name") if r.get("route_type") in ("0", "1", "2") else None)
        or r.get("route_short_name") or r["route_id"]
        for r in routes
    }

    # Every column but trip_id repeats heavily (240k trips share a few hundred routes/services/shapes),
    # so interning keeps one copy of each string instead of one per trip.
    trips = [
        {k: (r[k] if k == "trip_id" else sys.intern(r[k])) for k in TRIP_COLUMNS if k in r}
        for r in stream_csv(f"{args.gtfs_dir}/trips.txt")
        if r["route_id"] in route_ids
    ]
    trip_route = {r["trip_id"]: r["route_id"] for r in trips}
    trip_direction = {r["trip_id"]: r.get("direction_id") or "0" for r in trips}

    candidates = set()
    if not args.no_patterns:
        grouped = defaultdict(list)
        for row in trips:
            grouped[(row["route_id"], row.get("direction_id") or "0")].append(row["trip_id"])
        for trip_ids in grouped.values():
            candidates.update(sorted(trip_ids)[:CANDIDATES_PER_PATTERN])

    served_stop_ids, stop_routes, patterns, stop_schedule, trip_ids = scan_stop_times(
        args.gtfs_dir, trip_route, trip_direction, route_short_names, candidates, not args.no_schedule
    )

    services = collect_services(args.gtfs_dir) if not args.no_schedule else {}

    stops = sorted(
        (
            {
                "id": row["stop_id"],
                "code": row.get("stop_code") or row["stop_id"],
                "name": row["stop_name"],
                "lat": float(row["stop_lat"]),
                "lon": float(row["stop_lon"]),
            }
            for row in read_csv(f"{args.gtfs_dir}/stops.txt")
            if row["stop_id"] in served_stop_ids
        ),
        key=lambda s: s["name"],
    )

    shapes = {}
    if not args.no_shapes:
        shapes = collect_shapes(args.gtfs_dir, {r["shape_id"] for r in trips if r.get("shape_id")})

    bundle = {
        "version": 3,
        "stops": stops,
        "routes": [
            {
                "id": r["route_id"],
                "shortName": route_short_names[r["route_id"]],
                "longName": r.get("route_long_name", ""),
                "agencyId": r["agency_id"],
                "type": int(r.get("route_type") or 3),  # GTFS route_type: 0 tram, 2 rail, 3 bus
            }
            for r in sorted(routes, key=lambda r: route_short_names[r["route_id"]])
        ],
        "trips": {
            r["trip_id"]: {
                "routeId": r["route_id"],
                "headsign": r.get("trip_headsign", ""),
                "directionId": r.get("direction_id") or "0",
                "shapeId": r.get("shape_id") or "",
                "serviceId": r.get("service_id") or "",
            }
            for r in trips
        },
        "shapes": shapes,
        "routePatterns": {route_id: dict(dirs) for route_id, dirs in patterns.items()},
        "stopRoutes": {stop_id: sorted(names) for stop_id, names in stop_routes.items()},
        "services": services,
    }

    # Write beside the target, then rename: a crash mid-write must never leave a half-written bundle.
    tmp_file = args.out_file + ".tmp"
    with open(tmp_file, "w", encoding="utf-8") as f:
        write_bundle(f, bundle, stop_schedule, trip_ids)
    os.replace(tmp_file, args.out_file)

    schedule_calls = sum(len(trips_at) for trips_at, _ in stop_schedule.values())
    print(
        f"stops={len(stops)} routes={len(bundle['routes'])} trips={len(bundle['trips'])} "
        f"shapes={len(shapes)} patterns={len(bundle['routePatterns'])} "
        f"services={len(services)} scheduledCalls={schedule_calls}"
    )


if __name__ == "__main__":
    main()
