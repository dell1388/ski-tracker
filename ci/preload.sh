P=dev.skitracker; F=/data/data/$P/files; S=$F/sessions; N=/data/data/$P/no_backup
sh_() { adb shell "$@" | tr -d '\r'; }
say() { echo; echo "=== $*"; }
ok() { if [ "$1" = "$2" ]; then echo "PASS $3"; else echo "FAIL $3: '$1' vs '$2'"; fi; }
yes_() { if eval "$1"; then echo "PASS $2"; else echo "FAIL $2 [$1]"; fi; }
grant() { for p in ACCESS_FINE_LOCATION ACCESS_COARSE_LOCATION ACCESS_BACKGROUND_LOCATION POST_NOTIFICATIONS; do adb shell pm grant $P android.permission.$p 2>/dev/null; done; }
app() { adb shell am force-stop $P; adb shell am start -W -n $P/.MainActivity >/dev/null; sleep 4; }
rec() { adb shell am start-foreground-service -n $P/.TrackingService >/dev/null; }
stop() { adb shell am startservice -n $P/.TrackingService -a dev.skitracker.STOP >/dev/null; sleep 5; }
pid() { sh_ pidof $P; }
cpu() { sh_ "cat /proc/$1/stat" | awk '{print $14+$15}'; }
dump() { for i in 1 2 3 4; do adb shell rm -f /sdcard/ui.xml; adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1; sh_ cat /sdcard/ui.xml > ui.xml 2>/dev/null; grep -q hierarchy ui.xml && return; sleep 1; done; }
look() { dump; T=$(grep -oE 'text="[^"]+"' ui.xml | cut -d'"' -f2 | tr -d "'" | tr '\n' '|'); echo "$1: $T" | cut -c1-1200; adb exec-out screencap -p > pics/$SC$API-$1.png; }
has() { yes_ "echo '$T' | grep -qE '$1'" "$2"; }
tap() { dump; XY=$(python3 - "$1" "${2:-1}" <<'PY'
import re,sys
n=0
for m in re.finditer(r'<node [^>]*>',open('ui.xml').read()):
    t=re.search(r'text="([^"]*)"',m[0])[1]; b=list(map(int,re.findall(r'\d+',re.search(r'bounds="([^"]*)"',m[0])[1])))
    if t==sys.argv[1] or (sys.argv[1].endswith('*') and t.startswith(sys.argv[1][:-1])):
        n+=1
        if n==int(sys.argv[2]): print((b[0]+b[2])//2,(b[1]+b[3])//2); break
PY
); [ -z "$XY" ] && { echo "FAIL no '$1' to tap"; return 1; }; adb shell input tap $XY; sleep 1.5; }
offline() { adb shell cmd connectivity airplane-mode enable 2>/dev/null; adb shell svc wifi disable; adb shell svc data disable; sleep 4; adb shell ping -c1 -W2 8.8.8.8 >/dev/null 2>&1 && echo "FAIL still online" || echo "offline"; }
online() { adb shell cmd connectivity airplane-mode disable 2>/dev/null; adb shell svc wifi enable; adb shell svc data enable; for i in $(seq 30); do adb shell ping -c1 -W2 8.8.8.8 >/dev/null 2>&1 && { sleep 3; echo online; return; }; sleep 2; done; echo "FAIL not online"; }
search() { tap "Resort or town" || tap "Resort or town*"; sleep 2; W=$(echo $1 | sed 's/%s/ /g'); for n in 1 2 3; do adb shell input text "$1"; sleep 2; dump; grep -q "text=\"$W\"" ui.xml && break; echo "typing again"; adb shell input keyevent 123; for b in $(seq 20); do adb shell input keyevent 67; done; done; adb shell input keyevent 111; sleep 1; tap Search; for i in $(seq 25); do sleep 2; dump; grep -q 'text="Searching' ui.xml || break; done; look "search-$1"; }
ready() { for i in $(seq 60); do sleep 4; dump; grep -qE 'Ready without signal|Not saved|missing' ui.xml && ! grep -q 'Getting' ui.xml && break; done; }
down() { for i in $(seq $1); do adb shell input swipe 500 1700 500 600 300; sleep 1; done; }

timeout 300 adb wait-for-device; timeout 300 adb shell 'while [ "$(getprop sys.boot_completed)" != 1 ]; do sleep 2; done'
adb root; sleep 3; adb wait-for-device; adb shell settings put global hide_error_dialogs 1; sleep 8; adb shell input keyevent 82
for a in window_animation_scale transition_animation_scale animator_duration_scale; do adb shell settings put global $a 0; done; adb shell svc power stayon true; adb shell locksettings set-disabled true 2>/dev/null; mkdir -p pics
echo "39.603916 -105.953871" > here
( while true; do set -- $(cat here); adb emu geo fix $2 $1 2830 10 0 >/dev/null 2>&1; adb emu sensor set acceleration 0:0:9.81 >/dev/null 2>&1; sleep 0.5; done ) & FEED=$!

if [ $SC = offline ]; then
adb shell settings put global stylus_handwriting_enabled 0; sleep 60
say "update over 0.19.0 with a day on it"
echo "39.0 -100.0" > here
adb install old.apk >/dev/null; grant; app; rec; sleep 15; stop; adb shell am force-stop $P
H=$(sh_ "cd $S && find . -type f -name '*.csv' | sort | xargs sha256sum")
adb install -r new.apk; app; ok "$(sh_ "cd $S && find . -type f -name '*.csv' | sort | xargs sha256sum")" "$H" "days untouched by the update"
# a full past day at Keystone, with no trail map of its own
F0=$(sed -n 2p core/build/day/gps.csv | cut -d, -f1); OFF=$(( ($(date -u +%s) / 86400 - 3) * 86400000 + 15*3600000 - F0 )); FIRST=$((F0+OFF)); mkdir -p seed/$FIRST
for f in gps baro motion; do awk -F, -v o=$OFF 'BEGIN{OFS=","} NR==1{print;next}{$1=sprintf("%.0f",$1+o);print}' core/build/day/$f.csv > seed/$FIRST/$f.csv; done
awk -F, -v o=$OFF 'BEGIN{OFS=","} NR==1{print;next}{$1=sprintf("%.0f",$1+o);$2=sprintf("%.0f",$2+o);print}' core/build/day/jumps.csv > seed/$FIRST/jumps.csv
adb push seed/$FIRST /data/local/tmp/ >/dev/null; adb shell "cp -r /data/local/tmp/$FIRST $S/; chown -R \$(stat -c %u:%g $F) $S; restorecon -R $S"
app; look record

say "preload Keystone"
tap Choose; look choose; grep -q "Resort or town" ui.xml || { sleep 15; tap Choose; sleep 5; look choose; }; search Keystone; has 'Ski area' "finds the ski area"
T0=$(date +%s); tap Save; sleep 6; look saving; ready; echo "took $(( $(date +%s)-T0 )) s"; look saved; has 'Ready without signal' "saved"
sh_ "ls -l $N/resorts; du -sk $N; du -sk $N/tiles/*"; tap "See map"; sleep 6; down 1; sleep 3; look map
adb shell am force-stop $P

say "no signal: everything after a restart and another update"
adb install -r new.apk >/dev/null; offline; echo "39.603916 -105.953871" > here; app; look record-saved; has 'Keystone' "still saved"
rec; sleep 12; look live; has '[0-9]+ lifts mapped' "lifts known at once"
sleep 65; look live-line; has 'Lift line' "says Lift line at a lift"; stop
app; tap Days; sleep 3; look days; dump
tap "$(grep -oE 'text="[0-9]+ runs[^"]*"' ui.xml | cut -d'"' -f2 | sort -rn | head -1)"; sleep 8; look day; sh_ "ls -l $S/$FIRST"
yes_ "adb shell test -s $S/$FIRST/pistes.json" "day got its trail map from the saved resort"
C0=$(cpu $(pid)); down 3; sleep 4; look day2; down 2; sleep 5; look day3; down 2; sleep 5; look day4; down 3; look day5; down 3; look day6; down 3; look day7
grep -q . ui.xml; C0=$(cpu $(pid)); sleep 20; C1=$(cpu $(pid)); echo "cpu ticks in 20 s, day page, offline: $((C1-C0))"
adb shell am force-stop $P
say "no signal: search"
app; tap Resorts; search Vail; has 'No internet connection' "search says why it failed"

fi
if [ $SC = cut ]; then adb install new.apk >/dev/null; grant; app; tap Choose; search Keystone; tap Save; ready; look first
say "signal lost halfway, then finished"
online; app; tap Resorts; search Killington; has 'Killington' "finds Killington"; tap Save
for i in $(seq 60); do C=$(sh_ "find $N/tiles/terrain -name '*.img' | wc -l"); [ -n "$C0T" ] || C0T=$C; [ $C -gt $((C0T+25)) ] && break; sleep 0.5; done; offline
ready; look cut; has 'part of the map is missing' "says the map is unfinished"; has 'Finish map' "offers to finish"
adb shell am force-stop $P; app; look cut-restarted; tap Resorts; online; tap "Finish map"; ready; look finished; ok "$(grep -c 'Ready without signal' ui.xml)" 2 "both resorts complete"
say "remove"
app; tap Resorts; tap Remove 1; sleep 3; look removed; sh_ "ls $N/resorts; du -sk $N"; ok "$(grep -c 'Ready without signal' ui.xml)" 1 "the other one stays whole"
fi
if [ $SC = zoom ]; then adb install new.apk >/dev/null; grant; app; adb shell mkdir -p $S
F0=$(sed -n 2p core/build/day/gps.csv | cut -d, -f1); OFF=$(( ($(date -u +%s) / 86400 - 3) * 86400000 + 15*3600000 - F0 )); FIRST=$((F0+OFF)); mkdir -p seed/$FIRST
for f in gps baro motion; do awk -F, -v o=$OFF 'BEGIN{OFS=","} NR==1{print;next}{$1=sprintf("%.0f",$1+o);print}' core/build/day/$f.csv > seed/$FIRST/$f.csv; done
awk -F, -v o=$OFF 'BEGIN{OFS=","} NR==1{print;next}{$1=sprintf("%.0f",$1+o);$2=sprintf("%.0f",$2+o);print}' core/build/day/jumps.csv > seed/$FIRST/jumps.csv
adb push seed/$FIRST /data/local/tmp/ >/dev/null; adb shell "cp -r /data/local/tmp/$FIRST $S/; chown -R \$(stat -c %u:%g $F) $S; restorecon -R $S"
adb shell settings put global stylus_handwriting_enabled 0; adb shell settings put secure stylus_handwriting_enabled 0
app; tap Choose; tap "Resort or town"; sleep 4; app; tap Choose; search Keystone; tap Save || { app; tap Choose; search Keystone; tap Save || exit 1; }; ready; offline
app; tap Days; sleep 3; tap "20 runs*"; sleep 6; down 11
tap "Run 2 *"; sleep 7; look run; down 1; sleep 5; look run2; adb shell input keyevent 4; sleep 3; down 1; for k in 1 2 3; do dump; grep -q 'text="Run 5 ' ui.xml && break; down 1; done; tap "Run 5 *"; sleep 6; look run5; down 1; sleep 5; look run5b; X=$(pid); yes_ "[ -n '$X' ]" "still running"; fi
if [ $SC = names ]; then adb install new.apk >/dev/null; grant
for q in Stowe Okemo Sunday%sRiver Mount%sSnow Camelback; do app; tap Choose; search $q; done; fi
kill $FEED
say "crashes"; adb logcat -d -b crash | grep -A12 $P | head -60
