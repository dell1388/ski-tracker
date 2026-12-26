P=dev.skitracker; S=/data/data/$P/files/sessions; NB=/data/data/$P/no_backup; D=/sdcard/Download/Frostbyte
sh_() { adb shell "$@" 2>/dev/null | tr -d '\r'; }
say() { echo; echo "=== $*"; }
ok() { if [ "$1" = "$2" ]; then echo "PASS $3"; else echo "FAIL $3: '$1' vs '$2'"; fi; }
yes_() { if eval "$1"; then echo "PASS $2"; else echo "FAIL $2"; fi; }
pid() { sh_ pidof $P; }
grant() { for p in ACCESS_FINE_LOCATION ACCESS_COARSE_LOCATION ACCESS_BACKGROUND_LOCATION POST_NOTIFICATIONS; do adb shell pm grant $P android.permission.$p 2>/dev/null; done; adb shell dumpsys deviceidle whitelist +$P >/dev/null; }
prefs() { adb shell am force-stop $P; adb shell "U=\$(stat -c %u /data/data/$P); mkdir -p /data/data/$P/shared_prefs; echo '<map>$1</map>' > /data/data/$P/shared_prefs/settings.xml; chown -R \$U:\$U /data/data/$P/shared_prefs; restorecon -R /data/data/$P/shared_prefs"; }
RAWON='<boolean name="raw_log" value="true" />'
own_() { adb shell "chown -R \$(stat -c %u:%g /data/data/$P) /data/data/$P/files; restorecon -R /data/data/$P/files" >/dev/null 2>&1; }
open_() { adb shell am start -W -n $P/.MainActivity >/dev/null; sleep 4; }
start() { open_; adb shell am start-foreground-service -n $P/.TrackingService >/dev/null; sleep 2; }
stop() { adb shell am startservice -n $P/.TrackingService -a dev.skitracker.STOP >/dev/null; sleep 4; }
gone() { adb shell am force-stop $P; adb shell "rm -rf $S/* $NB/recording $NB/digests"; adb logcat -b crash -c; }
look() { for q in 1 2 3; do adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1 && break; sleep 2; done; T=$( (sh_ cat /sdcard/ui.xml | grep '</hierarchy>' || adb exec-out uiautomator dump /dev/tty 2>/dev/null) | grep -oE '(text|content-desc)="[^"]+"' | cut -d'"' -f2 | tr '\n' '|'); [ -n "$1" ] && echo "[$1] $T" | cut -c1-${2:-400}; }
has() { look; echo "$T" | grep -qE "$1"; }
tap() { adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1; XY=$( (sh_ cat /sdcard/ui.xml | grep '</hierarchy>' || adb exec-out uiautomator dump /dev/tty 2>/dev/null) | grep -oE "(text|content-desc)=\"$1\"[^>]*bounds=\"[^\"]+\"" | head -1 | grep -oE '\[[0-9]+,[0-9]+\]\[[0-9]+,[0-9]+\]' | grep -oE '[0-9]+' | tr '\n' ' '); set -- $XY "$1"; [ -n "$5" ] && adb shell input tap $(( ($1+$3)/2 )) $(( ($2+$4)/2 )) || echo "(nothing to tap: $*)"; sleep 3; }
down_to() { for k in $(seq ${2:-8}); do has "$1" && return 0; adb shell input swipe 500 1600 500 900 300; sleep 1; done; has "$1"; }
notes() { sh_ dumpsys notification --noredact | awk -v p="pkg=$P" '/NotificationRecord/{on=index($0,p)>0} on&&/android.title=|android.text=/{print}' | sed 's/^ *//;s/String //' | tr '\n' ' '; }
alive() { [ -n "$(pid)" ] || { echo "app not running"; return 1; }; local a=$(lines motion.csv); sleep 13; local b=$(lines motion.csv); echo "motion lines $a -> $b"; [ "$b" -gt "$a" ]; }
crash() { local c; c=$(adb logcat -d -b crash | awk -v p="Process: $P" '/FATAL EXCEPTION/{on=0} index($0,p){on=1} on' | head -${1:-14} | cut -c1-220); [ -n "$c" ] && { echo "CRASHES:"; echo "$c"; }; adb logcat -b crash -c; }
lines() { sh_ "cat $S/*/$1 $S/*/part-*/$1 2>/dev/null | wc -l"; }
parts() { sh_ "ls -d $S/*/part-* 2>/dev/null | wc -l"; }
seed() { # seed <hz> <how many> [offset days]
  M=$(( ($(sh_ date -u +%s) / 86400 - 1 - ${3:-0}) * 86400 * 1000 + 15*3600000 )); FIRST=$(sed -n 2p kit/day$1/gps.csv | cut -d, -f1)
  adb shell "rm -rf /data/local/tmp/d; mkdir -p $S /data/local/tmp/d"; adb push kit/day$1/. /data/local/tmp/d/ >/dev/null
  : > seed.sh; for i in $(seq 0 $(($2-1))); do ID=$(( M - i*86400000 )); O=$(( ID - FIRST )); echo "D=$S/$ID; mkdir -p \$D
for f in gps baro motion; do awk -F, -v o=$O 'BEGIN{OFS=\",\"} NR==1{print;next}{\$1=sprintf(\"%.0f\",\$1+o);print}' /data/local/tmp/d/\$f.csv > \$D/\$f.csv; done
cp /data/local/tmp/d/pistes.json \$D/; echo t_ms > \$D/jumps.csv" >> seed.sh; done
  adb push seed.sh /data/local/tmp/ >/dev/null; adb shell sh /data/local/tmp/seed.sh; own_; }
avg_() { local l=$(sed -n $1p kit/day$HZ/avg.txt) nm c t; nm=${l%%;*}; c=$(echo "$l" | cut -d';' -f2); t=$(python3 -c "import sys;v=round(float(sys.argv[1]));print('%dm %02ds'%(v//60,v%60))" ${l##*;})
  echo "expected: $nm, $((c*$2))×, about $t; shown: $(echo "$T" | grep -oE "\|$nm\|[0-9]+×\|[^|]+")"; yes_ "echo \"\$T\" | grep -qF '|$nm|$((c*$2))×|'" "$3"; }
season_wait() { local t0=$(date +%s); while [ $(( $(date +%s) - t0 )) -lt ${1:-200} ] && [ -n "$(pid)" ]; do look; echo "$T" | grep -q 'Loading' || break; sleep 2; done; echo "season opened after $(( $(date +%s) - t0 )) s"; }
boot_() { timeout 300 adb wait-for-device; timeout 300 adb shell 'while [ "$(getprop sys.boot_completed)" != 1 ]; do sleep 2; done'; adb root >/dev/null; sleep 3; adb wait-for-device; }
feed() { ( i=0; while true; do i=$((i+1)); adb emu geo fix -105.94$((RANDOM%10)) 39.60$((RANDOM%10)) $((3000-i%500)) >/dev/null 2>&1; adb emu sensor set acceleration $((RANDOM%5)).$RANDOM:$((RANDOM%5)).$RANDOM:9.$RANDOM >/dev/null 2>&1; sleep 0.4; done ) & FEED=$!; }

boot_; adb shell settings put global hide_error_dialogs 1; sleep 20; adb shell input keyevent 82; adb shell input keyevent 224; adb shell wm dismiss-keyguard; adb shell input keyevent 3
adb shell settings put system accelerometer_rotation 0; adb shell svc power stayon true; adb shell locksettings set-disabled true >/dev/null 2>&1
for a in window_animation_scale transition_animation_scale animator_duration_scale; do adb shell settings put global $a 0; done
[ "$SC" = update ] || [ "$SC" = turns ] || { adb install kit/new.apk; grant; adb shell "mkdir -p $S"; own_; }

which convert >/dev/null || sudo apt-get install -y imagemagick >/dev/null 2>&1; shot() { adb exec-out screencap -p > s.png; convert s.png -resize 38% -quality 55 s.jpg; echo "PIC $1 $(base64 -w0 s.jpg)"; }

case $SC in
kill)
feed; prefs "$RAWON"
say "1a. killed while recording, screen on another app"
start; sleep 25; X=$(pid); L0=$(lines gps.csv); adb shell input keyevent 3; adb shell kill -9 $X; sleep 30; Y=$(pid)
echo "pid $X -> $Y; parts $(parts); lines $L0 -> $(lines gps.csv); notes: $(notes)"
yes_ "[ -n \"$Y\" ] && [ $(parts) = 1 ] && [ $(lines gps.csv) -gt $L0 ]" "recording goes on after a kill"
yes_ "alive" "in the foreground again"
yes_ "sh_ ls $S/*/part-*/ | grep -q raw.bin.gz" "raw log goes on too"
open_; look record 300; yes_ "has Recording" "record page shows the recording"
say "1b. five more kills in a row"
for k in 1 2 3 4 5; do adb shell input keyevent 3; adb shell kill -9 $(pid); sleep 1; for w in $(seq 130); do [ -n "$(pid)" ] && break; sleep 5; done; echo "kill $k: back after about $((w*5)) s"; sleep 8; echo "parts $(parts)"; done
yes_ "alive" "still recording after six kills"; ok "$(parts)" 6 "each a part of the day"
stop; yes_ "[ -z \"\$(sh_ ls $NB/recording)\" ]" "a real stop leaves no mark"; crash
say "1c. killed again after Stop: must stay stopped"
adb shell input keyevent 3; adb shell kill -9 $(pid); sleep 25; yes_ "! sh_ dumpsys activity services $P | grep -q isForeground=true" "stays stopped"
say "1d. force-stopped on purpose, then opened"
gone; start; sleep 15; adb shell am force-stop $P; sleep 3; open_; look opened 300
if [ $API -ge 30 ]; then yes_ "has 'Recording stopped at'" "asks instead of going on"; tap 'Go on recording'; sleep 3; yes_ "has 'Recording ·'" "goes on when told"; yes_ "[ $(parts) -ge 1 ]" "as a part of the same day"; else yes_ "has 'Recording ·'" "goes on when opened"; fi
stop
say "1e. cut off long ago"
gone; start; sleep 15; adb shell am force-stop $P; adb shell "touch -d @\$(( \$(date +%s) - 7200 )) $NB/recording"; open_; look "opened 2 h later" 300; yes_ "has 'Recording stopped at'" "asks after a long gap"; tap 'The day is done'; adb shell am force-stop $P; open_; yes_ "! has 'Recording stopped at'" "answer is kept"
say "1f. without 'Allow all the time'"
gone; adb shell pm revoke $P android.permission.ACCESS_BACKGROUND_LOCATION; sleep 2; start; sleep 15; adb shell input keyevent 3; adb shell kill -9 $(pid); sleep 40; echo "notes: $(notes)"
[ $API -ge 30 ] && yes_ "notes | grep -q 'Recording stopped at'" "says that it stopped"; grant; open_; sleep 3; yes_ "has 'Recording ·'" "goes on when opened"; stop
say "1g. update installed while recording"
gone; start; sleep 15; adb shell input keyevent 3; adb install -r kit/new.apk; sleep 25; echo "parts $(parts), notes: $(notes)"; yes_ "alive" "recording goes on after an update"; stop
say "1h. media service crash"
gone; prefs "$RAWON"; start; for k in 1 2 3 4 5 6; do sleep 12; sh_ "ps -A -o PID,NAME" | grep -E 'providers.media|process.media' | awk '{print $1}' | while read m; do adb shell kill -9 $m </dev/null; done; done; sleep 25; echo "parts $(parts)"; yes_ "alive" "still recording"; stop; crash ;;
reboot)
feed; prefs "$RAWON"; start; sleep 25; L0=$(lines gps.csv); kill $FEED
say "1i. phone restarts while recording"
adb reboot; sleep 25; boot_; sleep 60; adb shell input keyevent 82; feed; sleep 60
echo "parts $(parts), lines $L0 -> $(lines gps.csv), notes: $(notes)"; yes_ "alive" "recording goes on after a restart"; stop; crash ;;
loc)
feed; prefs ''; start; sleep 30; look before 300
say "3. Location switched off"
adb shell cmd location set-location-enabled false || adb shell settings put secure location_mode 0; sleep 14; look; echo "$T" | grep -q 'No location access' && tap Close; look off 300; echo "notes: $(notes)"
yes_ "has 'Location is off'" "record page says so"; yes_ "notes | grep -q 'Location is off'" "notification says so"
yes_ "sh_ dumpsys notification --noredact | grep -A3 'mId=\\?alerts\\|id=.alerts' | head -5 | grep -qE 'mImportance=4|importance=4' || sh_ dumpsys notification | grep -q 'alerts'" "loud channel"
adb shell cmd location set-location-enabled true || adb shell settings put secure location_mode 3; sleep 25; L1=$(lines gps.csv); sleep 22; echo "gps lines $L1 -> $(lines gps.csv), notes: $(notes)"
yes_ "[ $(lines gps.csv) -gt $L1 ]" "points come in again"; yes_ "! notes | grep -q 'Location is off'" "warning goes away"; yes_ "! has 'Location is off'" "page too"; stop
say "3b. started with Location already off"
adb shell cmd location set-location-enabled false || adb shell settings put secure location_mode 0; sleep 2; start; sleep 13; echo "notes: $(notes)"; yes_ "has 'Location is off'" "says so from the start"; adb shell cmd location set-location-enabled true || adb shell settings put secure location_mode 3; stop
say "3c. no GPS points, Location on"
start; sleep 15; adb shell appops set com.android.shell android:mock_location allow; adb shell cmd location providers add-test-provider gps; adb shell cmd location providers set-test-provider-enabled gps true; L1=$(lines gps.csv); sleep 200; echo "gps lines $L1 -> $(lines gps.csv)"; look "3 min without" 300; yes_ "has 'No GPS since'" "says so quietly"; yes_ "! notes | grep -q 'title=(No GPS since'" "no sound while still"
adb emu sensor set pressure 780; sleep 130; echo "notes: $(notes)"; yes_ "notes | grep -q 'title=(No GPS since'" "warns once height changes"; adb shell cmd location providers remove-test-provider gps; sleep 20; yes_ "! has 'No GPS since'" "goes away"; stop; crash
say "9. raw log switched on mid-recording"
gone; prefs ''; start; sleep 5; yes_ "[ -z \"\$(sh_ ls $S/*/*.gz)\" ]" "no raw log at first"; tap Settings; down_to 'Raw sensor log' 4
sw() { adb shell uiautomator dump /sdcard/ui.xml >/dev/null; Y=$(sh_ cat /sdcard/ui.xml | grep -oE 'text="Raw sensor log"[^>]*bounds="[^"]+"' | grep -oE '[0-9]+' | tail -3 | head -1); B=$(sh_ cat /sdcard/ui.xml | tr '>' '\n' | grep 'checkable="true"' | grep -oE '\[[0-9]+,[0-9]+\]\[[0-9]+,[0-9]+\]' | tr -d '[' | tr ',]' '  ' | awk -v y=$Y '{d=($2+$4)/2-y; if(d<0)d=-d; if(d<250) print d,int(($1+$3)/2),int(($2+$4)/2)}' | sort -n | head -1); set -- $B; adb shell input tap $2 $3; sleep 2; }
sw; look switched 600 | grep -o 'Logging now'; sleep 15; F1=$(sh_ "ls $S/*/*.gz"); echo "$F1"; Z1=$(sh_ "stat -c %s $F1"); sleep 15; yes_ "[ $(sh_ "stat -c %s $F1") -gt $Z1 ]" "raw log starts at once and grows"; yes_ "has 'Logging now'" "settings say so"
sw; sleep 5; Z2=$(sh_ "stat -c %s $F1"); sleep 12; ok "$(sh_ "stat -c %s $F1")" "$Z2" "switched off it ends"; sw; sleep 14; ok "$(sh_ "ls $S/*/*.gz | wc -l")" 2 "on again: a second file, the first kept"; stop; sleep 4
sh_ "ls -l $D"; for f in $(sh_ "ls $S/*/*.gz"); do adb pull $f r.gz >/dev/null; python3 -I tools/raw_to_csv.py r.gz out >/dev/null; wc -l out/accel.csv; H=$(sh_ sha256sum $f | cut -d' ' -f1); yes_ "sh_ sha256sum $D/* | grep -q $H" "same file in Download"; done; crash ;;
full)
feed; prefs "$RAWON"
say "low space warning"; start; sleep 5; F=$(sh_ df -k /data | tail -1 | awk '{print $4}'); adb shell fallocate -l $(( (F-230*1024)*1024 )) /data/local/tmp/fill; sleep 15; sh_ df -k /data | tail -1; sh_ mount | grep ' /data ' | cut -c1-60; echo "notes: $(notes)"; yes_ "notes | grep -q 'nearly full'" "warns before it's full"; adb shell rm -f /data/local/tmp/fill; sleep 13; yes_ "! notes | grep -q 'nearly full'" "goes away"; stop; gone
say "4. phone completely full while recording"
start; sleep 25; X=$(pid); M0=$(lines motion.csv)
fill() { F=$(sh_ df -k /data | tail -1 | awk '{print $4}'); adb shell fallocate -l $(( (F-20*1024)*1024 )) /data/local/tmp/fill; adb shell "dd if=/dev/zero of=/data/local/tmp/fill2 bs=65536 2>/dev/null"; adb shell "dd if=/dev/zero of=/data/local/tmp/fill3 bs=4096 2>/dev/null"; sh_ df -k /data | tail -1; }
room() { adb shell rm -f /data/local/tmp/fill /data/local/tmp/fill2 /data/local/tmp/fill3; }
fill; for k in 1 2 3 4 5 6 7 8; do echo "$((k*20)) s: pid '$(pid)' motion lines $(lines motion.csv) notes: $(notes | cut -c1-200)"; [ -z "$(pid)" ] && break; [ $k -gt 4 ] && adb shell "dd if=/dev/zero of=/data/local/tmp/fill3 bs=4096 oflag=append conv=notrunc 2>/dev/null"; sleep 20; done
ok "$(pid)" "$X" "still running after 160 s full"; yes_ "notes | grep -q 'Phone is full'" "says so"
room; sleep 25; echo "room again: motion lines $(lines motion.csv)"
H=$(sh_ "awk -F, 'NR>2 && \$1-p>3000 {n++} {p=\$1} END {print n+0}' $S/*/motion.csv"); ok "$H" 0 "nothing missing from the time it was full"
yes_ "! notes | grep -q 'Phone is full'" "warning goes away"; ok "$(pid)" "$X" "same recording"
say "4b. Stop while full"
fill; sleep 25; M1=$(lines motion.csv); stop; echo "notes: $(notes)"; yes_ "notes | grep -q \"isn't saved yet\"" "says it isn't saved"; ok "$(pid)" "$X" "stays up to save it"
open_; look record 300; tap START; sleep 1; yes_ "has 'The phone is full'" "won't start a recording it can't keep"; tap OK
room; sleep 25; echo "motion lines $M1 -> $(lines motion.csv)"; yes_ "[ $(lines motion.csv) -gt $M1 ]" "the rest is saved once there's room"; ok "$(sh_ "tail -c1 $S/*/baro.csv | xxd -p")" 0a "ends on a whole line"; echo "notes: $(notes)"; yes_ "! notes | grep -q saved" "and the warning goes"
crash ;;
season*)
HZ=${SC#season}
if [ $HZ = 1 ]; then NS="70 150"; else NS="25 60"; fi
echo "heap limit: $(sh_ getprop dalvik.vm.heapgrowthlimit)"; adb shell setprop dalvik.vm.heapgrowthlimit 192m; sleep 20; adb shell stop; adb shell start; boot_; sleep 25; grant; adb shell input keyevent 82; adb shell wm dismiss-keyguard; adb shell input keyevent 3; echo "heap limit now: $(sh_ getprop dalvik.vm.heapgrowthlimit)"
for n in $NS; do
say "2. $n days at $HZ GPS points a second"; gone; seed $HZ $n; echo "on the phone: $(sh_ du -sh $S | cut -f1)"
feed; start; sleep 5; X=$(pid); [ -n "$X" ] || echo "FAIL not recording"; tap Season; season_wait 280; look season 300; for k in 1 2 3 4 5 6 7; do adb shell input swipe 500 1700 500 700 250; sleep 2; look; echo "$T" | grep -o 'Heat map[^|]*|[^|]*'; done; sh_ dumpsys meminfo $P | grep -E 'Dalvik Heap|TOTAL PSS|TOTAL ' | head -3
for k in 1 2 3 4 5 6 7 8; do adb shell input swipe 500 1700 500 500 200; sleep 1; done; sleep 10; look bottom 600; sh_ dumpsys meminfo $P | grep -E 'Dalvik Heap' | head -1
ok "$(pid)" "$X" "season open with $n days while recording"
say "2b. averages over $n days"; for k in $(seq 25); do adb shell input swipe 500 700 500 1900 120; done; sleep 2; down_to 'Trail and lift averages' 8; tap 'Trail and lift averages →'; season_wait 60; look averages 500; shot averages$n
avg_ 1 $n "the trail skied most"; tap Lifts; sleep 3; look; avg_ 2 $n "the lift ridden most"; shot lifts$n; tap 'Avg time'; sleep 2; look bytime 300
for k in 1 2 3; do adb shell input swipe 500 1700 500 700 200; sleep 1; done; adb shell input tap 540 1130; sleep 3; look expanded 700; shot open$n; sh_ dumpsys meminfo $P | grep -E 'Dalvik Heap' | head -1; ok "$(pid)" "$X" "still recording with the averages open"; adb shell input keyevent 4; sleep 2
tap Days; sleep 5; look days 200; tap Season; season_wait 60; adb shell am force-stop $P; open_; tap Season; season_wait 120; echo "digests: $(sh_ du -sh $NB/digests | cut -f1)"; kill $FEED; crash; done ;;
other)
seed 1 2; open_
say "8. turning the phone, dark mode"
sleep 20; tap Days; adb shell input tap 500 500; sleep 6; yes_ "has '← Back'" "a day is open"; adb shell settings put system user_rotation 1; sleep 5; yes_ "has '← Back'" "still open sideways"; adb shell settings put system user_rotation 0; sleep 3; yes_ "has '← Back'" "and upright again"
down_to 'Edit segments' 8; tap 'Edit segments'; for k in 1 2 3 4; do has 'All segments|Split' && break; sleep 3; done; tap 'Next segment'; look editor 200; P1=$(echo "$T" | grep -oE '(Run [0-9]+|Lift|Lift line|Standing|Walking|Break)\|[0-9hms ]+' | head -1); adb shell settings put system user_rotation 1; sleep 5; look "editor sideways" 200; P2=$(echo "$T" | grep -oE '(Run [0-9]+|Lift|Lift line|Standing|Walking|Break)\|[0-9hms ]+' | head -1); yes_ "has 'Edit segments' && has '← Done'" "editor stays"; ok "$P2" "$P1" "same segment picked"; adb shell cmd uimode night yes; sleep 4; yes_ "has '← Done'" "dark mode too"; adb shell cmd uimode night no; adb shell settings put system user_rotation 0; sleep 3
tap '← Done'; tap Season; season_wait; adb shell settings put system user_rotation 1; sleep 4; yes_ "has 'Season' && has 'Days'" "season stays"; adb shell settings put system user_rotation 0; sleep 2
say "8b. killed in the background and opened again"; tap Days; adb shell input tap 500 500; sleep 5; adb shell input keyevent 3; sleep 3; adb shell am kill $P; sleep 2; echo "pid '$(pid)'"; adb shell monkey -p $P -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1; sleep 6; look back 120
say "11. time zones"
adb shell cmd alarm set-timezone America/Denver 2>/dev/null || adb shell setprop persist.sys.timezone America/Denver; gone; feed; prefs ''; start; sleep 40; stop; sh_ "cat $S/*/zone.txt"; echo; open_; look "in Denver" 400; TD=$(echo "$T" | grep -oE '[0-9]+:[0-9]+ [AP]M' | tail -1)
adb shell am force-stop $P; adb shell cmd alarm set-timezone America/New_York 2>/dev/null || adb shell setprop persist.sys.timezone America/New_York; sleep 2; open_; look "in New York" 400; TN=$(echo "$T" | grep -oE '[0-9]+:[0-9]+ [AP]M M[SD]T' | tail -1); ok "$TN" "$TD MST" "the day keeps its own times"
tap Days; adb shell input tap 500 400; sleep 5; look "the day" 300
say "5b. still recording the next morning"
gone; prefs "$RAWON"; start; sleep 20; D0=$(sh_ ls $S); adb shell settings put global auto_time 0; adb shell "date \$(date -d @\$(( \$(date +%s) + 86400 )) +%m%d0500%Y.00)" ; sh_ date; sleep 40; echo "days: $(sh_ ls $S | tr '\n' ' ')"; ok "$(sh_ "ls $S | wc -l")" 2 "a new day on the new date"; for d in $(sh_ ls $S); do echo "$d: $(sh_ "cat $S/$d/gps.csv | wc -l") gps lines, raw $(sh_ "stat -c %s $S/$d/raw.bin.gz")"; done; yes_ "has 'Recording ·' || { open_; has 'Recording ·'; }" "still recording"; stop; kill $FEED; crash ;;
backup)
say "7. Android's own backup"
adb shell bmgr enable true; adb shell bmgr transport com.android.localtransport/.LocalTransport; adb shell settings put secure backup_local_transport_parameters 'is_encrypted=true'
seed 1 30; adb shell "for d in \$(ls -d $S/* | tail -3); do dd if=/dev/urandom of=\$d/raw.bin.gz bs=1048576 count=30 2>/dev/null; done; mkdir -p /data/data/$P/files/tiles/x; dd if=/dev/urandom of=/data/data/$P/files/tiles/x/1.png bs=1048576 count=20 2>/dev/null; mkdir $S/\$(ls $S | tail -1)/part-5; echo hi > $S/\$(ls $S | tail -1)/part-5/gps.csv; echo 'trim 1 2' > $S/\$(ls $S | tail -1)/edits.txt"; own_; adb shell "chown -R \$(stat -c %u:%g /data/data/$P) /data/data/$P/files/tiles"
prefs "$RAWON"; open_; adb shell input keyevent 3; sleep 3; echo "on the phone: $(sh_ du -sm /data/data/$P/files | cut -f1) MB, $(sh_ "ls $S | wc -l") days"
adb logcat -c; R=$(sh_ bmgr backupnow $P); echo "$R" | tail -3; adb logcat -d | grep -E 'Frostbyte|[Qq]uota' | cut -c1-200 | tail -5; yes_ "echo \"\$R\" | grep -q \"$P with result: Success\"" "backup works"
yes_ "[ -z \"\$(sh_ ls /data/data/$P/files/backup)\" ]" "nothing left behind"
H=$(sh_ "cd $S && find . -name '*.csv' -o -name edits.txt | sort | xargs sha256sum | sort -k2"); echo "$H" > before.txt
adb uninstall $P >/dev/null; adb install kit/new.apk; TOK=$(sh_ dumpsys backup | grep -oE 'Current: [0-9a-f]+' | head -1 | cut -d' ' -f2); sleep 5; [ -z "$(sh_ "ls $S")" ] && { echo "restore by hand, token $TOK"; sh_ bmgr restore $TOK $P; }; sleep 10; adb logcat -d | grep 'Frostbyte' | cut -c1-200 | tail -5
N=$(sh_ "ls $S | wc -l"); echo "days back: $N"; sh_ "cd $S && find . -name '*.csv' -o -name edits.txt | sort | xargs sha256sum | sort -k2" > after.txt; yes_ "[ $N -ge 15 ]" "days come back"; yes_ "[ -s after.txt ] && [ -z \"\$(comm -13 <(sort before.txt) <(sort after.txt))\" ]" "each file as it was"; echo "files back: $(wc -l < after.txt) of $(wc -l < before.txt)"; yes_ "sh_ cat /data/data/$P/shared_prefs/settings.xml | grep -q raw_log" "settings back"; grant; open_; sleep 5; tap Days; sleep 5; look days 250; crash
say "backup made by 0.21.0, restored by this version"
adb uninstall $P >/dev/null; adb install kit/old.apk >/dev/null; grant; adb shell "mkdir -p $S"; own_; seed 1 1; open_; adb shell input keyevent 3; sleep 2; sh_ bmgr backupnow $P | tail -2; adb uninstall $P >/dev/null; adb install kit/new.apk >/dev/null; sleep 5; [ -z "$(sh_ "ls $S")" ] && sh_ bmgr restore $TOK $P; sleep 6; sh_ "ls $S/*"; yes_ "[ -n \"\$(sh_ ls $S/*/gps.csv)\" ]" "old backup still restores"; crash ;;
raws)
say "12. raw logs"
feed; prefs "$RAWON"; start; sleep 45; stop; start; sleep 20; stop; kill $FEED; sleep 3
sys() { adb logcat -d -b crash,main,system | grep -E 'IN SYSTEM PROCESS|WATCHDOG|init *: .*(zygote|system_server|surfaceflinger)|Fatal signal' -A20 | head -60 | cut -c1-200; }
echo "system_server $(sh_ pidof system_server)"; sys
say "10. two recordings in the same minute"
sh_ "ls $S/* $D"; open_; tap Days; adb shell input tap 500 450; sleep 5; down_to 'Export raw log' 20; look bottom 100000 | grep -o 'Export raw log[^|]*'; adb shell uiautomator dump /sdcard/ui.xml >/dev/null; LB=$(sh_ cat /sdcard/ui.xml | grep -oE 'Export raw log[^"]*' | head -1 | sed 's/[()]/\\&/g'); tap "$LB"; sleep 3; sh_ "ls -l /data/data/$P/cache/exports"; ok "$(sh_ "ls /data/data/$P/cache/exports | wc -l")" 2 "both files are exported"; ok "$(sh_ "sha256sum /data/data/$P/cache/exports/* | cut -d' ' -f1 | sort -u | wc -l")" 2 "and they differ"
adb shell input keyevent 4; sleep 1; adb shell input keyevent 4; sleep 2; open_
seed 1 1 3; RD=$(sh_ "ls $S | sort | head -1"); adb shell "dd if=/dev/urandom of=$S/$RD/raw.bin.gz bs=100000 count=7 2>/dev/null"; own_
R0=$(sh_ "find $S -name '*.gz' | wc -l"); tap Settings; down_to 'Raw logs in the app' 6; adb shell input swipe 500 1500 500 1000 300; U=$(sh_ stat -c %u /data/data/$P); sh_ "ls -lnZ $S/*/*.gz $S/*/part-*/*.gz; ls -ldnZ $S/* $S/*/part-*"; adb logcat -d | grep -i 'avc.*skitracker\|avc.*raw.bin' | tail -5; look storage 900; echo "$T" | grep -o 'Raw logs in the app|[^|]*'; tap 'Free up space'; sleep 6; look dialog 600; yes_ "has 'Delete 2 raw logs'" "offers only those with a copy"; ok "$(sh_ "find $S -name '*.gz' | wc -l")" $R0 "nothing deleted before the tap"; tap Cancel; ok "$(sh_ "find $S -name '*.gz' | wc -l")" $R0 "nor after Cancel"
C0=$(sh_ "ls $D | wc -l"); tap 'Free up space'; sleep 6; tap Delete; sleep 4; sh_ "find $S -name '*.gz'"; ok "$(sh_ "find $S -name '*.gz'")" "$S/$RD/raw.bin.gz" "the one without a copy stays"; ok "$(sh_ "ls $D | wc -l")" $C0 "copies in Download stay"; yes_ "[ $(lines gps.csv) -gt 100 ]" "the days stay"
look after 700 | grep -o 'Raw logs in the app|[^|]*|[^|]*'; tap 'Free up space'; sleep 4; yes_ "has 'No copies found'" "nothing more to delete"; tap 'Copy to Downloads'; sleep 5; sh_ "ls -l $D"; tap 'Free up space'; sleep 5; yes_ "has 'Delete 1 raw log '" "after copying it can go"; crash ;;
forgot)
say "5. forgotten stop"
prefs ''; adb emu sensor set pressure 700 >/dev/null; adb emu geo fix -105.9437 39.6055 2850 12 0 >/dev/null; start; sleep 10
python3 -I ci/drive.py & DRV=$!; for k in $(seq 34); do sleep 20; N=$(notes | grep -o 'Still skiing?.\{0,80\}'); [ $((k%3)) = 0 ] && { look "$((k*20)) s" 160; }; [ -n "$N" ] && break; done; echo "$N"; tail -3 drive.log
yes_ "[ -n \"\$N\" ]" "asks on the drive home"; open_; look page 700; yes_ "has 'Still skiing' && has 'End day at'" "record page asks too"
yes_ "alive" "still recording meanwhile"; TE=$(echo "$T" | grep -oE 'End day at [0-9:]+ [AP]M' | head -1); echo "$TE; into the car at $(cat car.txt 2>/dev/null)"
L=$(lines gps.csv); tap "$TE"; sleep 5; kill $DRV; sh_ "cat $S/*/edits.txt"; echo; yes_ "sh_ cat $S/*/edits.txt | grep -q '^trim'" "ended there by a trim"; yes_ "! sh_ dumpsys activity services $P | grep -q isForeground=true" "and stopped"; yes_ "[ $(lines gps.csv) -ge $L ]" "the recording itself is whole"; look after 400; crash ;;
pics)
seed 1 6 2; prefs "$RAWON"; start; sleep 14; adb shell am force-stop $P; sleep 2; open_; sleep 4; shot cut
tap 'Go on recording'; sleep 3; adb shell cmd location set-location-enabled false; sleep 14; shot locationoff; adb shell cmd statusbar expand-notifications; sleep 2; shot notifications; adb shell cmd statusbar collapse; sleep 1; adb shell cmd location set-location-enabled true; stop; open_
tap Settings; sleep 2; shot settings; down_to 'Raw logs in the app' 4; adb shell input swipe 500 1300 500 900 300; tap 'Free up space'; sleep 5; shot freeup; tap Cancel
tap Season; season_wait; shot season; for k in 1 2 3 4; do adb shell input swipe 500 1700 500 500 250; sleep 2; done; sleep 10; shot heat; tap Record; sleep 2; shot record; crash ;;
update)
say "update from 0.21.0"
adb install kit/old.apk; grant; adb shell "mkdir -p $S"; own_; feed; prefs "$RAWON"; seed 1 4; start; sleep 40; stop; start; sleep 25; adb shell input keyevent 3; adb shell kill -9 $(pid); sleep 5; open_; sleep 2
RD=$(sh_ "ls $S | sort | sed -n 2p"); G=$(sh_ "sed -n 2000p $S/$RD/gps.csv | cut -d, -f1"); G2=$(sh_ "sed -n 9000p $S/$RD/gps.csv | cut -d, -f1"); adb shell "printf 'mark $G $G2 BREAK $G $G2\ntrim $G $(( G + 15000000 )) $(( G2 + 80000000 ))' > $S/$RD/edits.txt"; own_
adb shell am force-stop $P; open_; tap Days; sleep 15; look; for k in 1 2; do adb shell input swipe 500 1500 500 700 300; sleep 1; O="$O$T"; look; done; O="$O$T"
nums() { echo "$1" | tr '|' '\n' | grep -E 'runs ·|ft$|20[0-9][0-9]' | sort -u; }
H=$(sh_ "cd $S && find . -type f | sort | xargs sha256sum"); HD=$(sh_ "sha256sum $D/*"); adb shell am force-stop $P
adb install -r kit/new.apk; sh_ "dumpsys package $P | grep versionName"; ok "$(sh_ "cd $S && find . -type f | sort | xargs sha256sum")" "$H" "days untouched by the update"
open_; tap Days; sleep 15; look; for k in 1 2; do adb shell input swipe 500 1500 500 700 300; sleep 1; NW="$NW$T"; look; done; NW="$NW$T"; ok "$(nums "$NW")" "$(nums "$O")" "the same numbers for every day"; nums "$NW" | head -12
for k in 1 2 3; do adb shell input keyevent 4 >/dev/null; done; open_; tap Season; season_wait; look season 300; ok "$(sh_ "cd $S && find . -type f | sort | xargs sha256sum")" "$H" "still untouched after opening everything"; ok "$(sh_ "sha256sum $D/*")" "$HD" "Download copies too"
start; sleep 20; stop; ok "$(sh_ "ls $S | wc -l")" 5 "recording again adds to today"; crash
yes_ "sh_ cat /data/data/$P/shared_prefs/settings.xml | grep -q raw_log" "settings kept" ;;
turns)
turnn() { tap Days; sleep 8; tap '16 runs[^"]*'; sleep 5; N=; for k in $(seq 26); do look; echo "$T" | grep -q "Time at speed" && [ -z "$SG" ] && [ -f new.on ] && { adb shell input swipe 500 1500 500 1000 300; shot speedgraph; SG=1; }; N=$(echo "$T" | grep -oE '\|Turns\|[0-9,]+' | head -1 | tr -dc 0-9); [ -n "$N" ] && break; adb shell input swipe 500 1600 500 900 300; sleep 1; done; }
say "T1. a 0.21.0 day whose gyroscope paused once"
adb install kit/old.apk; grant; adb shell "mkdir -p $S"; own_; seed 1 1; RD=$(sh_ "ls $S | head -1")
adb shell "cd $S/$RD; cp motion.csv /data/local/tmp/whole.csv"
open_; turnn; ALL=$N; adb shell am force-stop $P
adb shell "cd $S/$RD; n=\$(wc -l < motion.csv); awk -F, -v h=\$((n/2)) 'BEGIN{OFS=\",\"} NR==h||NR==h+1{\$2=\"\"}{print}' /data/local/tmp/whole.csv > motion.csv; touch motion.csv"; own_
open_; turnn; HOLE=$N; look "0.21.0 with a hole" 500; adb shell am force-stop $P; H=$(sh_ "cd $S && find . -type f | sort | xargs sha256sum")
adb install -r kit/new.apk; touch new.on; open_; turnn; look "0.22.0" 500; shot turnsafter; echo "turns: whole $ALL, 0.21.0 with a hole $HOLE, 0.22.0 $N"
yes_ "[ ${HOLE:-0} -gt 0 ] && [ $((${HOLE:-0}*10)) -lt $((${ALL:-0}*8)) ]" "0.21.0 loses the turns after the hole"; yes_ "[ $((${N:-0}+4)) -ge ${ALL:-9999} ]" "0.22.0 shows them"
ok "$(sh_ "cd $S && find . -type f | sort | xargs sha256sum")" "$H" "the day's files untouched"; crash
say "T1b. first lift"
E=$(( $(cat kit/day1/first.txt) - $(sed -n 2p kit/day1/gps.csv | cut -d, -f1) + RD )); W=$(sh_ "date -d @$((E/1000)) +%I:%M" | sed 's/^0//')
adb shell am force-stop $P; open_; tap Days; sleep 6; tap '16 runs[^"]*'; sleep 8; look "day" 500; shot firstlift; F=$(echo "$T" | tr '\n' '|' | grep -oE '\|First lift\|[^|]+' | cut -d'|' -f3)
echo "shown '$F', worked out $W"; yes_ "echo '$F' | grep -q '^$W'" "first lift time"
down_to '\|Averages\|' 12; adb shell input swipe 500 1500 500 1000 300; sleep 1; look averages 700; shot dayaverages; yes_ "echo \"\$T\" | grep -qF '|Schoolmarm|5×|'" "the day's own averages"; for k in $(seq 14); do adb shell input swipe 500 700 500 1900 120; done
adb shell input keyevent 4; tap Record; start; sleep 40; look "recording" 700; shot recording; yes_ "echo \"\$T\" | tr '\n' '|' | grep -qF '|First lift|–'" "a dash while recording without a lift"; stop; crash
say "T1c. a wipeout in a day recorded before 0.22.0"
wipes() { echo "$T" | grep -oE '\|Wipeouts\|[0-9–]+' | head -1 | cut -d'|' -f3; }
adb shell am force-stop $P; open_; tap Days; sleep 6; tap '16 runs[^"]*'; sleep 8; down_to '\|Wipeouts\|[0-9–]' 4; echo "before: $(wipes)"
ok "$(wipes)" 0 "none without a fall"; adb shell am force-stop $P
O=$(( RD - $(sed -n 2p kit/day1/gps.csv | cut -d, -f1) )); awk -F, -v o=$O 'BEGIN{OFS=","} NR==1{print;next}{$1=sprintf("%.0f",$1+o);print}' kit/day1/fall.csv > fall.csv; adb push fall.csv /data/local/tmp/ >/dev/null; adb shell "cat /data/local/tmp/fall.csv > $S/$RD/motion.csv"; own_
W=$(sh_ "date -d @$(( ($(cut -d' ' -f1 kit/day1/fall.txt) + O) / 1000 )) +%I:%M" | sed 's/^0//'); open_; tap Days; sleep 6; tap '16 runs[^"]*'; sleep 8; down_to '\|Wipeouts\|[0-9–]' 4; shot wipeoutcount
ok "$(wipes)" 1 "one counted"; down_to "$W [AP]M · Run" 6; look list 600; shot wipeouts; yes_ "has '$W [AP]M · Run'" "listed at $W"
L=$(echo "$T" | tr '|' '\n' | grep -m1 "$W [AP]M · Run"); tap "$L"; sleep 4; down_to '\|Wipeouts\|[0-9–]' 5; shot wipeoutrun; ok "$(wipes)" 1 "on its run"; crash
say "T2. gyroscope stuck, then fine"
gone; feed; prefs "$RAWON"; start; adb emu sensor set gyroscope 0:0:0; ( while true; do adb emu sensor set acceleration 0:0:$((RANDOM%25)).$RANDOM >/dev/null 2>&1; sleep 0.3; done ) & SH=$!; sleep 95; open_; look stuck 500; yes_ "has 'No turns since'" "says so"; yes_ alive "recording goes on"; adb logcat -d | grep 'switched it on again' | tail -3
( while true; do adb emu sensor set gyroscope 0.$RANDOM:-0.$RANDOM:0.$RANDOM >/dev/null 2>&1; sleep 0.2; done ) & GY=$!
sleep 35; open_; yes_ "! has 'No turns since'" "goes away"; stop; kill $GY $SH
say "T3. turns made again from the raw log, and undone"
RD=$(sh_ "ls $S | head -1"); adb shell am force-stop $P; adb shell "cd $S/$RD; head -40 motion.csv > m; cat m > motion.csv; rm m"; own_; H=$(sh_ "sha256sum $S/$RD/motion.csv $S/$RD/raw*")
open_; tap Days; sleep 5; tap '0 runs[^"]*'; sleep 6; down_to 'Rebuild turns from the raw log' 14; tap 'Rebuild turns from the raw log'; sleep 12; sh_ "wc -l $S/$RD/motion*"
yes_ "[ $(sh_ "wc -l < $S/$RD/motion-raw.csv") -gt 200 ]" "made again"; ok "$(sh_ "sha256sum $S/$RD/motion.csv $S/$RD/raw*")" "$H" "recorded files untouched"
down_to 'Use the turns as recorded' 14; tap 'Use the turns as recorded'; sleep 6; yes_ "[ -z \"\$(sh_ ls $S/$RD/motion-raw.csv)\" ]" "undone"; crash ;;
esac
kill $FEED 2>/dev/null; adb logcat -d -b crash,main,system | grep -E 'IN SYSTEM PROCESS|WATCHDOG|system_server.*(died|crash)|lowmemorykiller.*system_server|init *: .*zygote' -A25 | head -80 | cut -c1-220; say "crashes left"; crash 20; echo END
