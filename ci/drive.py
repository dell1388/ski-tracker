# Plays a lift ride, a walk to the car and a drive west into the emulator, in real time.
import math, subprocess, time, datetime
log = open("drive.log", "w")
lat, lon, alt = 39.6055, -105.9437, 2850.0
def put(v):
    global log
    p = 1013.25 * (1 - alt / 44330) ** 5.255
    subprocess.run(["adb", "emu", "geo", "fix", f"{lon:.6f}", f"{lat:.6f}", f"{alt:.0f}", "12", f"{v*1.94384:.1f}"], stdout=subprocess.DEVNULL)
    subprocess.run(["adb", "emu", "sensor", "set", "pressure", f"{p:.3f}"], stdout=subprocess.DEVNULL)
def go(s, v, climb, dlat=0.0, dlon=-1.0):
    global lat, lon, alt
    t = time.time(); end = t + s
    while t < end:
        time.sleep(0.8); n = time.time(); d = v * (n - t)
        lat += dlat * d / 111320; lon += dlon * d / 111320 / math.cos(math.radians(lat)); alt += climb * (n - t); t = n
        put(v)
    log.write(f"{datetime.datetime.now()} {lat:.4f} {lon:.4f} {alt:.0f}\n"); log.flush()
go(20, 0, 0)
go(110, 3, 1.5, 0, 1)      # lift
go(50, 9, -3, 0, -1)       # run back down
go(80, 0.8, 0)             # to the car
open("car.txt", "w").write(subprocess.run(["adb", "shell", "date", "+%I:%M:%S %p"], capture_output=True, text=True).stdout)
go(900, 33, -0.3)          # home
