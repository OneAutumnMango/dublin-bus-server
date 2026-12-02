"""Run with: python3 -m unittest scripts/test_filter_gtfs.py"""
import io
import json
import os
import sys
import tempfile
import unittest

sys.path.insert(0, os.path.dirname(__file__))
import filter_gtfs as f


class FilterGtfsTest(unittest.TestCase):
    def test_schedule_is_sorted_by_time_with_file_order_breaking_ties(self):
        with tempfile.TemporaryDirectory() as d:
            with open(f"{d}/stop_times.txt", "w") as out:
                out.write("trip_id,arrival_time,departure_time,stop_id,stop_sequence\n")
                out.write("tB,08:00:00,08:00:00,s1,1\n")
                out.write("tA,07:00:00,07:00:00,s1,1\n")
                out.write("tC,08:00:00,08:00:00,s1,1\n")
                out.write("tX,09:00:00,09:00:00,s1,1\n")  # not a kept trip
            trips = {"tA": "r", "tB": "r", "tC": "r"}
            _, _, _, schedule, trip_ids = f.scan_stop_times(d, trips, {}, {"r": "1"}, set(), True)
        buf = io.StringIO()
        f.write_bundle(buf, {"version": 3}, schedule, trip_ids)
        calls = json.loads(buf.getvalue())["stopSchedule"]["s1"]
        self.assertEqual([(c["t"], c["s"]) for c in calls], [("tA", 25200), ("tB", 28800), ("tC", 28800)])

    def test_empty_schedule_still_writes_the_key(self):
        buf = io.StringIO()
        f.write_bundle(buf, {"version": 3}, {}, [])
        self.assertEqual(json.loads(buf.getvalue()), {"version": 3, "stopSchedule": {}})

    def test_shape_points_are_ordered_by_sequence_not_file_order(self):
        with tempfile.TemporaryDirectory() as d:
            with open(f"{d}/shapes.txt", "w") as out:
                out.write("shape_id,shape_pt_lat,shape_pt_lon,shape_pt_sequence\n")
                out.write("a,53.2,-6.2,2\na,53.1,-6.1,1\nb,0,0,1\n")
            shapes = f.collect_shapes(d, {"a"})
        self.assertEqual(shapes, {"a": f.encode_polyline([(53.1, -6.1), (53.2, -6.2)])})


if __name__ == "__main__":
    unittest.main()
