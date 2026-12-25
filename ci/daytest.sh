P=dev.skitracker; S=/data/data/$P/files/sessions; D=/sdcard/Download/Frostbyte
sh_() { adb shell "$@" | tr -d '\r'; }
say() { echo; echo "=== $*"; }
ok() { if [ "$1" = "$2" ]; then echo "PASS $3"; else echo "FAIL $3: '$1' vs '$2'"; fi; }
yes_() { if eval "$1"; then echo "PASS $2"; else echo "FAIL $2 [$1]"; fi; }
boot() {
  timeout 300 adb wait-for-device; timeout 300 adb shell 'while [ "$(getprop sys.boot_completed)" != 1 ]; do sleep 2; done'
  adb root; sleep 3; adb wait-for-device; adb shell settings put global hide_error_dialogs 1
  for i in $(seq 40); do adb shell ls /sdcard/Download >/dev/null 2>&1 && break; sleep 2; done; adb shell input keyevent 82; sleep 8; }
grant() { for p in ACCESS_FINE_LOCATION ACCESS_COARSE_LOCATION ACCESS_BACKGROUND_LOCATION POST_NOTIFICATIONS; do adb shell pm grant $P android.permission.$p 2>/dev/null; done; adb shell appops set $P android:fine_location allow 2>/dev/null; }
rawon() { adb shell "am force-stop $P; U=\$(stat -c %u /data/data/$P); mkdir -p /data/data/$P/shared_prefs; echo '<map><boolean name=\"raw_log\" value=\"true\" /></map>' > /data/data/$P/shared_prefs/settings.xml; chown -R \$U:\$U /data/data/$P/shared_prefs; chmod 660 /data/data/$P/shared_prefs/settings.xml; restorecon -R /data/data/$P/shared_prefs"; }
start() { adb shell am start -W -n $P/.MainActivity >/dev/null; sleep 3; adb shell am start-foreground-service -n $P/.TrackingService; }
stop() { adb shell am startservice -n $P/.TrackingService -a dev.skitracker.STOP >/dev/null; sleep 5; }
pid() { sh_ pidof $P; }
newest() { sh_ "ls -t $D | head -1"; }
nsess() { sh_ "ls $S | sort | tail -1"; }
last() { sh_ "ls -d $S/*/part-* $S/*/ 2>/dev/null | grep part- | sort | tail -1"; }
size() { sh_ "stat -c %s $1"; }
dec() { rm -rf out; python3 -I tools/raw_to_csv.py "$1" out && tail -qn1 out/*.csv | cut -c1-60; }
cpu() { sh_ "cat /proc/$1/stat" | awk '{print $14+$15}'; }
boot
adb shell settings put system accelerometer_rotation 0; adb shell svc power stayon true; adb shell locksettings set-disabled true 2>/dev/null
# moving GPS and changing sensors
( i=0; while true; do i=$((i+1)); adb emu geo fix -105.94$((RANDOM%10)) 39.60$((RANDOM%10)) $((3000-i%500)) >/dev/null 2>&1
  adb emu sensor set acceleration $((RANDOM%5)).$RANDOM:$((RANDOM%5)).$RANDOM:9.$RANDOM >/dev/null 2>&1; adb emu sensor set gyroscope 0.$RANDOM:0.$RANDOM:0.$RANDOM >/dev/null 2>&1; sleep 0.3; done ) & FEED=$!

mkdir -p pics
look() { adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1; T=$(sh_ cat /sdcard/ui.xml | grep -oE 'text="[^"]+"' | cut -d'"' -f2 | tr -d "'" | tr '\n' '|'); echo "$1: $T" | cut -c1-900; adb exec-out screencap -p > pics/$API-$1.png; }
has() { yes_ "echo '$T' | grep -qE '$1'" "$2"; }
sums() { sh_ "cd $1 && find . -type f -not -name '*.txt' -not -name '*.json' -not -name '*.box' | sort | xargs sha256sum"; }
down() { for i in $(seq $1); do adb shell input swipe 500 1700 500 500 300; sleep 1; done; }
say "a day begun with 0.20.0 goes on after the update"
adb install old.apk; grant; rawon; start; sleep 30; stop; adb shell am force-stop $P; D1=$(nsess); H=$(sums $S/$D1)
adb install -r new.apk; adb shell am start -W -n $P/.MainActivity >/dev/null; sleep 4; look record-tab; has 'adds to today' "start button says it adds to today"
start; sleep 6; look live-early; has 'Recording' "live page up"; has 'Vertical' "stats on the live page"
sleep 40; look live-later; has 'today since' "says since when"
ok "$(sh_ "ls $S | wc -l")" 1 "still one day"; PT=$(last); echo "part: $PT"; sh_ "ls -l $S/$D1 $PT"
say "killed, then started again"
adb shell kill -9 $(pid); sleep 2; start; sleep 40; stop; look after-stop
ok "$(sh_ "ls $S | wc -l")" 1 "still one day"; ok "$(sh_ "ls -d $S/$D1/part-* | wc -l")" 2 "two more recordings in it"
ok "$(cd /; sh_ "cd $S/$D1 && find . -maxdepth 1 -name '*.csv' -o -maxdepth 1 -name 'raw.bin.gz' | sort | xargs sha256sum")" "$(echo "$H" | grep -v part-)" "first recording's files untouched"
i=0; for f in $(sh_ "ls $S/$D1/raw.bin.gz $S/$D1/part-*/raw.bin.gz"); do adb pull $f r$i.bin.gz >/dev/null; i=$((i+1)); done; python3 -I tools/raw_to_csv.py r0.bin.gz r1.bin.gz r2.bin.gz out; wc -l out/*.csv
sh_ "ls -l $D"
say "a big day so far, then recording again"
adb shell am force-stop $P; adb shell rm -rf $S/*
M=$(( $(date -u +%s) / 86400 * 86400 * 1000 )); FIRST=$(sed -n 2p core/build/day/gps.csv | cut -d, -f1); OFF=$(( M + 8*3600000 - FIRST )); ID=$((FIRST+OFF)); mkdir -p seed/$ID
for f in gps baro motion; do awk -F, -v o=$OFF 'BEGIN{OFS=","} NR==1{print;next}{$1=sprintf("%.0f",$1+o);print}' core/build/day/$f.csv > seed/$ID/$f.csv; done
awk -F, -v o=$OFF 'BEGIN{OFS=","} NR==1{print;next}{$1=sprintf("%.0f",$1+o);$2=sprintf("%.0f",$2+o);print}' core/build/day/jumps.csv > seed/$ID/jumps.csv
cat core/build/day/expect.txt; R=$(awk '{print $2}' core/build/day/expect.txt)
read MA MB < core/build/day/mark.txt; echo "mark $((MA+OFF)) $((MB+OFF)) WALKING $((MA+OFF)) $((MB+OFF))" > seed/$ID/edits.txt; cat seed/$ID/edits.txt; R=$((R-1)); H2=$(cat seed/$ID/*.csv | sha256sum)
adb push seed/$ID /data/local/tmp/ >/dev/null; adb shell "cp -r /data/local/tmp/$ID $S/; chown -R \$(stat -c %u:%g /data/data/$P/files) $S; restorecon -R $S"
start; sleep 12; look big-top; has "Runs\|$R\|" "the $R runs of today on the recording page, one made walking by hand"
C0=$(cpu $(pid)); sleep 60; C1=$(cpu $(pid)); echo "cpu ticks in 60 s, page open: $((C1-C0))"
adb shell input keyevent 26; sleep 3; C0=$(cpu $(pid)); sleep 60; C1=$(cpu $(pid)); echo "cpu ticks in 60 s, screen off: $((C1-C0))"; adb shell input keyevent 224; adb shell input keyevent 82; sleep 3
sh_ "dumpsys meminfo $P" | grep -E 'TOTAL|Java Heap' | head -3
T=""; for k in 1 2 3; do down 1; look big-top$k; echo "$T" | grep -q 'Stop recording to edit' && break; done; has 'Stop recording to edit' "says when segments can be edited"; echo "$T" | grep -q 'Edit segments' && echo "FAIL editor offered while recording"
for k in 1 2 3 4 5 6 7; do down 2; look big-$k; done
X=$(pid); [ -n "$X" ] && echo "PASS alive after scrolling through everything" || echo "FAIL died while scrolling"
sleep 35; look big-after-refresh
for i in $(seq 25); do adb shell input swipe 500 500 500 1900 150; done; sleep 2; look big-back-up
stop; sleep 3; look big-stopped; ok "$(sh_ "ls $S | wc -l")" 1 "one day"
adb shell am force-stop $P; adb shell am start -W -n $P/.MainActivity >/dev/null; sleep 6; look reopened; has "$R runs" "the saved day has all $R runs"
adb shell input swipe 500 1700 500 700 300; sleep 1; adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1; XY=$(sh_ cat /sdcard/ui.xml | grep -oE 'text="[0-9,]+ ft"[^>]*bounds="[^"]+"' | head -1 | grep -oE '[0-9]+' | tail -4 | tr '\n' ' '); set -- $XY; adb shell input tap $(( ($1+$3)/2 )) $(( ($2+$4)/2 )); sleep 5; look day-page; for k in 1 2 3; do look day-page$k; echo "$T" | grep -q 'Edit segments' && break; down 1; done; has 'Edit segments .edited.' "editor offered on the finished day"; down 30; look day-end; has "Export raw log" "raw export on the finished day"
ok "$(sh_ "cat $S/$ID/baro.csv $S/$ID/gps.csv $S/$ID/jumps.csv $S/$ID/motion.csv" | sha256sum)" "$(echo "$H2")" "recording files as they were"
kill $FEED
say "crashes"; adb logcat -d -b crash | grep -A14 $P | head -60; adb logcat -d | grep -E "Frostbyte|Stats round" | tail -20
