import math
from PIL import Image, ImageDraw
# Writes the Frostbyte launcher icon layers (bg.xml, fg.xml, mono.xml, stat.xml) and preview.png to out/.
# Run: mkdir -p out && python3 tools/make_icon.py
# Pixel snowflake on a 15x15 grid, a bite out of the top right.
N=15; C=7
arm=[(0,-k) for k in range(1,8)] + [(-1,-5),(1,-5),(-2,-6),(2,-6)]
diag=[(k,-k) for k in range(1,6)] + [(5,-6),(6,-5)]
def rot(p,n):
    x,y=p
    for _ in range(n): x,y=-y,x
    return x,y
pts={(0,0)}
for n in range(4):
    for p in arm+diag: pts.add(rot(p,n))
cells=set((C+x,C+y) for x,y in pts if 0<=C+x<N and 0<=C+y<N)
CELL=4.0; OFF=54-N*CELL/2  # 108-dp canvas, 60 dp flake
bite=(78.0, 30.0, 15.0)  # centre x, y, radius in dp
def bitten(i,j):
    cx=OFF+(i+0.5)*CELL; cy=OFF+(j+0.5)*CELL
    return math.hypot(cx-bite[0],cy-bite[1])<bite[2]
cells={c for c in cells if not bitten(*c)}
white={c for c in cells if abs(c[0]-C)+abs(c[1]-C)<=1} | {c for c in cells if max(abs(c[0]-C),abs(c[1]-C))>=7}
blue=cells-white
BG="#0B1A2A"; RING="#13263A"; ICE="#4FC3F7"; WHITE="#FFFFFF"
def path(cs):
    return "".join(f"M{OFF+i*CELL:.1f},{OFF+j*CELL:.1f}h{CELL-0.6:.1f}v{CELL-0.6:.1f}h-{CELL-0.6:.1f}z" for i,j in sorted(cs))
NS='xmlns:android="http://schemas.android.com/apk/res/android"'
def vec(body): return f'<vector {NS}\n    android:width="108dp" android:height="108dp"\n    android:viewportWidth="108" android:viewportHeight="108">\n{body}</vector>\n'
bg=vec(f'    <path android:fillColor="{BG}" android:pathData="M0,0h108v108h-108z" />\n    <path android:fillColor="{RING}" android:pathData="M54,20a34,34 0 1,0 0.01,0z" />\n    <path android:fillColor="{BG}" android:pathData="M{bite[0]-bite[2]:.1f},{bite[1]:.1f}a{bite[2]:.1f},{bite[2]:.1f} 0 1,0 {2*bite[2]:.1f},0a{bite[2]:.1f},{bite[2]:.1f} 0 1,0 -{2*bite[2]:.1f},0z" />\n')
fg=vec(f'    <path android:fillColor="{ICE}" android:pathData="{path(blue)}" />\n    <path android:fillColor="{WHITE}" android:pathData="{path(white)}" />\n')
mono=vec(f'    <path android:fillColor="#FFFFFF" android:pathData="{path(cells)}" />\n')
open('out/bg.xml','w').write(bg); open('out/fg.xml','w').write(fg); open('out/mono.xml','w').write(mono)
# Status bar icon: 24 dp, white only.
s=24/(N*CELL+4)
stat=f'<vector {NS}\n    android:width="24dp" android:height="24dp"\n    android:viewportWidth="108" android:viewportHeight="108">\n    <path android:fillColor="#FFFFFFFF" android:pathData="{path(cells)}" />\n</vector>\n'
stat=stat.replace('android:viewportWidth="108" android:viewportHeight="108"',f'android:viewportWidth="{N*CELL+4:.0f}" android:viewportHeight="{N*CELL+4:.0f}"').replace(path(cells),"".join(f"M{2+i*CELL:.1f},{2+j*CELL:.1f}h{CELL-0.6:.1f}v{CELL-0.6:.1f}h-{CELL-0.6:.1f}z" for i,j in sorted(cells)))
open('out/stat.xml','w').write(stat)
# Preview: launcher circle mask at 512 px, plus a square version.
S=512; k=S/108
def render(mask):
    im=Image.new('RGBA',(S,S),(0,0,0,0)); d=ImageDraw.Draw(im)
    d.rectangle([0,0,S,S],fill=BG); d.ellipse([(54-34)*k,(54-34)*k,(54+34)*k,(54+34)*k],fill=RING); d.ellipse([(bite[0]-bite[2])*k,(bite[1]-bite[2])*k,(bite[0]+bite[2])*k,(bite[1]+bite[2])*k],fill=BG)
    for cs,col in ((blue,ICE),(white,WHITE)):
        for i,j in cs:
            x=(OFF+i*CELL)*k; y=(OFF+j*CELL)*k; d.rectangle([x,y,x+(CELL-0.6)*k,y+(CELL-0.6)*k],fill=col)
    if mask:
        m=Image.new('L',(S,S),0); ImageDraw.Draw(m).ellipse([(54-36)*k,(54-36)*k,(54+36)*k,(54+36)*k],fill=255)
        im=im.crop(((54-36)*k,(54-36)*k,(54+36)*k,(54+36)*k)); m=m.crop(((54-36)*k,(54-36)*k,(54+36)*k,(54+36)*k)); im.putalpha(m)
    return im
a=render(True); b=render(False).resize((300,300)).crop((0,0,300,300))
out=Image.new('RGBA',(a.width+40+300, max(a.height,300)+40),(245,245,245,255))
out.paste(a,(20,20),a); out.paste(b,(a.width+40,20+(a.height-300)//2))
out.save('out/preview.png')
print(len(cells),'pixels')
