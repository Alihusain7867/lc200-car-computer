"""Turn an osmium GeoJSON-sequence export into the app's places.csv.

Each output line is: type,lat,lon   where type is bump, school, town or village.
Usage: python3 osm_to_places.py filtered.geojsonseq places.csv
"""
import json
import sys
from collections import Counter

BUMP_KINDS = {"bump", "hump", "table", "cushion", "yes", "rumble_strip", "dip", "speed_bump", "speed_hump"}


def all_points(geom):
    t, c = geom.get("type"), geom.get("coordinates", [])
    if t == "Point":
        return [c]
    if t in ("LineString", "MultiPoint"):
        return c
    if t in ("Polygon", "MultiLineString"):
        return [p for ring in c for p in ring]
    if t == "MultiPolygon":
        return [p for poly in c for ring in poly for p in ring]
    return []


def kind(props):
    if props.get("traffic_calming") in BUMP_KINDS:
        return "bump"
    if props.get("amenity") == "school":
        return "school"
    if props.get("place") in ("city", "town"):
        return "town"
    if props.get("place") == "village":
        return "village"
    return None


def main(src, dst):
    rows, counts = [], Counter()
    with open(src, encoding="utf-8") as f:
        for line in f:
            line = line.strip().lstrip("\x1e")
            if not line:
                continue
            obj = json.loads(line)
            k = kind(obj.get("properties") or {})
            pts = all_points(obj.get("geometry") or {})
            if not k or not pts:
                continue
            lon = sum(p[0] for p in pts) / len(pts)
            lat = sum(p[1] for p in pts) / len(pts)
            rows.append(f"{k},{lat:.6f},{lon:.6f}")
            counts[k] += 1
    with open(dst, "w", encoding="utf-8") as f:
        f.write("\n".join(rows) + "\n")
    print("Wrote", dst, dict(counts))


if __name__ == "__main__":
    main(sys.argv[1], sys.argv[2])
