# Turns an icon SVG (stroked smooth flake on the left half, pixel rects on the right, navy cover
# rectangles) into the adaptive icon layers. Run: python3 tools/svg_to_icon.py icon.svg app/src/main/res/drawable
import re, sys
src, out = sys.argv[1], sys.argv[2]
s = re.sub(r'<metadata.*</metadata>', '', open(src).read(), flags=re.S)
NAVY = "#13233f"
paths = []
for m in re.finditer(r'<path ([^>]*?)/>', s):
    a = dict(re.findall(r'([\w-]+)="([^"]*)"', m.group(1)))
    rot, sc = "0", "1"
    t = a.get("transform", "")
    if (r := re.search(r'rotate\(([-\d.]+)\)', t)): rot = r.group(1)
    if (r := re.search(r'scale\(([-\d.]+)\)', t)): sc = r.group(1)
    paths.append((a["d"], rot, sc, a.get("stroke", "#FFFFFF"), a.get("stroke-width", "1")))
rects = re.findall(r'<rect x="([-\d.]+)" y="([-\d.]+)" width="([\d.]+)" height="([\d.]+)"(?: rx="[\d.]+")? fill="(#\w+)"', s)
navy = [r for r in rects if r[4].lower() == NAVY and float(r[2]) < 150]
clip_x = min(float(r[0]) for r in navy) if navy else 0.0  # smooth half lives left of the covers
pix = {}
for x, y, w, h, c in rects:
    if c.lower() == NAVY: continue
    pix.setdefault(c, []).append(f"M{float(x):.2f},{float(y):.2f}h{w}v{h}h-{w}z")
V = 204  # viewport so the ±57 flake sits inside the 66 dp safe zone of a 108 dp icon
NS = 'xmlns:android="http://schemas.android.com/apk/res/android"'
def vec(mono):
    g = [f'<vector {NS}\n    android:width="108dp" android:height="108dp"\n    android:viewportWidth="{V}" android:viewportHeight="{V}">',
         f'    <group android:translateX="{V/2}" android:translateY="{V/2}">',
         '        <group>',
         f'            <clip-path android:pathData="M-{V/2},-{V/2}H{clip_x}V{V/2}H-{V/2}z" />']
    for d, rot, sc, col, sw in paths:
        g.append(f'            <group android:rotation="{rot}" android:scaleX="{sc}" android:scaleY="{sc}">')
        g.append(f'                <path android:pathData="{d}" android:strokeColor="{"#FFFFFF" if mono else col}" android:strokeWidth="{sw}" android:strokeLineCap="round" android:fillColor="#00000000" />')
        g.append('            </group>')
    g.append('        </group>')
    for c, ds in pix.items():
        g.append(f'        <path android:fillColor="{"#FFFFFF" if mono else c}" android:pathData="{"".join(ds)}" />')
    g += ['    </group>', '</vector>', '']
    return "\n".join(g)
open(out + "/ic_launcher_foreground.xml", "w").write(vec(False))
open(out + "/ic_launcher_monochrome.xml", "w").write(vec(True))
open(out + "/ic_launcher_background.xml", "w").write(f'<vector {NS}\n    android:width="108dp" android:height="108dp"\n    android:viewportWidth="108" android:viewportHeight="108">\n    <path android:fillColor="{NAVY}" android:pathData="M0,0h108v108h-108z" />\n</vector>\n')
print(len(paths), "stroke paths, clip at x =", clip_x, {c: len(v) for c, v in pix.items()})
