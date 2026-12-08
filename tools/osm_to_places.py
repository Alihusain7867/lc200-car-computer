"""Turn an osmium GeoJSON-sequence export into the app's places.csv.

Each output line is: type,lat,lon,name
type is bump, school, town, village, fuel or mosque. name may be empty.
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
    if props.get("amenity") == "fuel":
        return "fuel"
    if props.get("amenity") == "place_of_worship" and props.get("religion") == "muslim":
        return "mosque"
    return None


def name_of(props, k):
    n = props.get("name") or props.get("name:en") or ""
    if k == "fuel" and not n:
        n = props.get("brand") or props.get("operator") or ""
    return " ".join(n.replace(",", " ").split())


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
            rows.append(f"{k},{lat:.6f},{lon:.6f},{name_of(obj.get('properties') or {}, k)}")
            counts[k] += 1
    with open(dst, "w", encoding="utf-8") as f:
        f.write("\n".join(rows) + "\n")
    print("Wrote", dst, dict(counts))


if __name__ == "__main__":
    main(sys.argv[1], sys.argv[2])
