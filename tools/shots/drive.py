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
def day(idx):
    tap("Days", True); time.sleep(4); shot("days")
    y = [700, 1050][idx]
    shell(f"input tap 540 {y}"); time.sleep(6)
    for i in range(11): shot(f"day{idx}-{i}"); swipe()
day(0)
if not tap("Run 3", scroll=False, tries=1):
    shell("input tap 540 1200"); time.sleep(3)
time.sleep(4)
for i in range(6): shot(f"run-{i}"); swipe()
shell("input keyevent BACK"); time.sleep(2); shell("input keyevent BACK"); time.sleep(2)
# A real recording on emulated sensors.
tap("Record", True); time.sleep(2); tap("START", True); tap("Start anyway", tries=3); time.sleep(3)
lat = 39.6
for i in range(40):
    lat -= 0.0001; sh("emu", "geo", "fix", "-106.0", f"{lat:.6f}", str(3000 - i * 2)); time.sleep(1)
    if i % 10 == 5: sh("emu", "sensor", "set", "acceleration", f"{i%3}:9.5:1"); sh("emu", "sensor", "set", "gyroscope", "0:0.4:0")
shot("live"); tap("Stop", True, scroll=True); tap("End day"); time.sleep(4); shot("after")
sh("root"); time.sleep(4)
open("shots/recording.txt", "w").write(shell("cd /data/data/dev.skitracker/files/sessions; ls -la; for d in *; do [ -f $d/demo ] || { ls -la $d; head -5 $d/motion.csv; tail -5 $d/motion.csv; wc -l $d/*.csv; }; done; dumpsys meminfo dev.skitracker | head -30"))
