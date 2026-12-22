# Turns an icon SVG (rotated stroked arms on the left half, pixel rects on the right, navy covers)
# into the adaptive icon layers. Run: python3 tools/svg_to_icon.py icon.svg app/src/main/res/drawable
import re, sys
src, out = sys.argv[1], sys.argv[2]
s = open(src).read()
paths = re.findall(r'<path d="([^"]+)" transform="rotate\(([-\d.]+)\) scale\(([\d.]+)\)" stroke="(#\w+)" stroke-width="([\d.]+)"', s)
rects = re.findall(r'<rect x="([-\d.]+)" y="([-\d.]+)" width="([\d.]+)" height="([\d.]+)" fill="(#\w+)"', s)
NAVY = "#13233f"
pix = {}
for x, y, w, h, c in rects:
    if c.lower() == NAVY: continue
    pix.setdefault(c, []).append(f"M{x},{y}h{w}v{h}h-{w}z")
V = 204  # viewport so the ±57 flake sits inside the 66 dp safe zone of a 108 dp icon
NS = 'xmlns:android="http://schemas.android.com/apk/res/android"'
def vec(mono):
    g = [f'<vector {NS}\n    android:width="108dp" android:height="108dp"\n    android:viewportWidth="{V}" android:viewportHeight="{V}">',
         f'    <group android:translateX="{V/2}" android:translateY="{V/2}">',
         '        <group>',
         f'            <clip-path android:pathData="M-{V/2},-{V/2}H-0.2V{V/2}H-{V/2}z" />']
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
print(len(paths), "strokes,", {c: len(v) for c, v in pix.items()})
