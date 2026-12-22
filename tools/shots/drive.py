import os, re, subprocess, time
os.makedirs("shots", exist_ok=True)
def sh(*a, **k): return subprocess.run(["adb", *a], capture_output=True, timeout=60, **k).stdout
def shell(c): return sh("shell", c).decode(errors="replace")
n = 0
def shot(name):
    global n; n += 1
    open(f"shots/{n:02d}-{name}.png", "wb").write(sh("exec-out", "screencap", "-p"))
def dump():
    for _ in range(3):
        r = shell("rm -f /sdcard/u.xml; uiautomator dump /sdcard/u.xml 2>&1"); x = shell("cat /sdcard/u.xml")
        if "responding" in x:
            m = re.search(r'text="Wait"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', x)
            if m: shell(f"input tap {int(m[1])+20} {int(m[2])+20}"); print("ANR dialog", flush=True); time.sleep(3); continue
        if "<hierarchy" in x: return x
        print("dump:", r.strip()[:200], flush=True); time.sleep(1)
    return ""
def find(text, exact=False):
    for m in re.finditer(r'text="([^"]*)"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', dump()):
        if (m[1] == text) if exact else (text in m[1]):
            return (int(m[2]) + int(m[4])) // 2, (int(m[3]) + int(m[5])) // 2
def tap(text, exact=False, tries=5, scroll=False):
    for _ in range(tries):
        p = find(text, exact)
        if p: shell(f"input tap {p[0]} {p[1]}"); time.sleep(1.5); print("tap", text, flush=True); return True
        if scroll: swipe()
        time.sleep(1)
    print("MISSING", text, re.findall(r'text="([^"]+)"', dump())[:40], flush=True); shot("missing"); return False
def swipe(): shell("input swipe 540 1700 540 700 400"); time.sleep(1.2)
for p in ["ACCESS_FINE_LOCATION", "ACCESS_COARSE_LOCATION", "ACCESS_BACKGROUND_LOCATION", "POST_NOTIFICATIONS"]:
    shell(f"pm grant dev.skitracker android.permission.{p}")
shell("settings put global window_animation_scale 0"); 
shell("am start -n dev.skitracker/.MainActivity"); time.sleep(8); shot("start")
tap("Settings", True); tap("Add demo days", scroll=True)
for _ in range(40):
    if find("Added"): break
    time.sleep(2)
shot("demo")
tap("Days", True); time.sleep(4); shell("input tap 540 380"); time.sleep(6)
for i in range(16):
    x = dump()
    if "Fatigue trend" in x: shot(f"fade{i}")
    if 'text="Run 1 ' in x or 'text="Run 2 ' in x: break
    swipe()
shot("list")
if not tap("Run 2 ", tries=1): tap("Run 1 ", tries=2)
time.sleep(5)
for i in range(6): shot(f"run-{i}"); swipe()
shell("input keyevent BACK"); time.sleep(2)
tap("Table", True); time.sleep(1)
p = find("Trail", True) or (540, 1500)
shell(f"input swipe 1000 {p[1]} 100 {p[1]} 300"); time.sleep(1); shot("table")
open("shots/recording.txt","w").write("")
