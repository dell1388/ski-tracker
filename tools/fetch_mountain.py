#!/usr/bin/env python3
"""Fetch a real ski area's lifts and trails from OpenStreetMap (Overpass), add elevations from
USGS NED 10 m (opentopodata.org), and write the Overpass-style JSON DemoData uses.

    python3 tools/fetch_mountain.py Keystone 39.555 -105.99 39.62 -105.89 mountain.json [overpass.json]

If overpass-api.de can't be reached, save the Overpass answer in a browser and pass it as the
last argument; only the elevations are then fetched.

Geometry is resampled to about every 25 m so the elevation profile is smooth.
"""
import json, math, sys, time, urllib.parse, urllib.request

SKIP_AERIAL = {"station", "pylon", "goods", "zip_line"}
STEP_M = 25.0
# Public Overpass servers listed on the OSM wiki; tried in turn when one is down.
OVERPASS = ["https://overpass-api.de/api/interpreter",
            "https://overpass.private.coffee/api/interpreter",
            "https://overpass.kumi.systems/api/interpreter"]

def http(url, data=None, tries=4, fatal=True):
    for k in range(tries):
        try:
            req = urllib.request.Request(url, data=data, headers={"User-Agent": "ski-tracker-demo-builder"})
            with urllib.request.urlopen(req, timeout=120) as r:
                return r.read()
        except Exception as e:
            print("retry", url[:60], e, file=sys.stderr)
            time.sleep(5 * (k + 1))
    if fatal:
        raise SystemExit("failed: " + url[:80])
    return None

def dist(a, b):
    k = 111320.0
    return math.hypot((a[0] - b[0]) * k, (a[1] - b[1]) * k * math.cos(math.radians(a[0])))

def resample(pts):
    out = [pts[0]]
    for a, b in zip(pts, pts[1:]):
        n = max(1, int(dist(a, b) // STEP_M))
        out += [(a[0] + (b[0] - a[0]) * i / n, a[1] + (b[1] - a[1]) * i / n) for i in range(1, n + 1)]
    return out

def elevations(points):
    pts = [(round(la, 6), round(lo, 6)) for la, lo in points]
    uniq = sorted(set(pts))
    ele = {}
    for i in range(0, len(uniq), 100):
        chunk = uniq[i:i + 100]
        r = json.loads(http("https://api.opentopodata.org/v1/ned10m?locations=" + "|".join(f"{a},{b}" for a, b in chunk)))
        for p, x in zip(chunk, r["results"]):
            ele[p] = x["elevation"]
        print(f"elevations {i + len(chunk)}/{len(uniq)}", file=sys.stderr)
        time.sleep(1.1)  # public API: 1 call a second
    return [ele[p] for p in pts]

def main():
    name, s, w, n, e, out = sys.argv[1], *map(float, sys.argv[2:6]), sys.argv[6]
    box = f"{s},{w},{n},{e}"
    q = f'[out:json][timeout:90];(way["piste:type"="downhill"]({box});way["aerialway"]({box}););out geom;'
    if len(sys.argv) > 7:
        with open(sys.argv[7]) as f:
            raw = json.load(f)
    else:
        body = urllib.parse.urlencode({"data": q}).encode()
        for url in OVERPASS:
            got = http(url, body, tries=3, fatal=False)
            try:
                raw = json.loads(got)
                break
            except (TypeError, ValueError):
                print("not JSON from", url, (got or b"")[:200], file=sys.stderr)
        else:
            raise SystemExit("no Overpass server answered")
    ways = []
    for el in raw["elements"]:
        tags = el.get("tags", {})
        geom = [(g["lat"], g["lon"]) for g in el.get("geometry", []) if g]
        if len(geom) < 2:
            continue
        aerial = tags.get("aerialway")
        if aerial:
            if aerial in SKIP_AERIAL:
                continue
            keep = {"aerialway": aerial}
        elif tags.get("piste:type") == "downhill":
            if tags.get("area") == "yes" or geom[0] == geom[-1]:
                continue  # slope areas, not lines
            keep = {"piste:type": "downhill"}
            if "piste:difficulty" in tags:
                keep["piste:difficulty"] = tags["piste:difficulty"]
        else:
            continue
        nm = tags.get("name") or tags.get("piste:name")
        if nm:
            keep["name"] = nm
        ways.append((el["id"], keep, resample(geom)))
    allpts = [p for _, _, g in ways for p in g]
    print(f"{len(ways)} ways, {len(allpts)} points", file=sys.stderr)
    eles = iter(elevations(allpts))
    elements = [{"type": "way", "id": wid, "tags": tags,
                 "geometry": [{"lat": round(la, 6), "lon": round(lo, 6), "ele": round(next(eles), 1)} for la, lo in g]}
                for wid, tags, g in ways]
    doc = {"name": name, "attribution": "Map data (c) OpenStreetMap contributors, ODbL. Elevation: USGS NED 10 m.",
           "elements": elements}
    with open(out, "w") as f:
        json.dump(doc, f, separators=(",", ":"))
    print("wrote", out, file=sys.stderr)

if __name__ == "__main__":
    main()
