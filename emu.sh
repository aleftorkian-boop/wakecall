#!/bin/bash
P=com.alef.wakecall; A="adb shell am start -W -n $P"; mkdir -p shots
shot(){ adb exec-out screencap -p > shots/$1.png; }
adb root; sleep 3; adb wait-for-device
adb install -r app.apk || exit 1
for p in RECORD_AUDIO POST_NOTIFICATIONS READ_CALENDAR; do adb shell pm grant $P android.permission.$p; done
python3 prefs.py > wakecall.xml
D=/data/data/$P/shared_prefs; adb shell mkdir -p $D; adb push wakecall.xml $D/wakecall.xml; U=$(adb shell stat -c %u /data/data/$P | tr -d '\r'); adb shell chown -R $U:$U $D; adb shell restorecon -R /data/data/$P
adb shell settings put global animator_duration_scale 0; adb shell svc wifi disable; adb shell svc data disable; sleep 4
adb logcat -c
$A/.MainActivity; sleep 5; shot 1_home
adb shell input keyevent HOME; sleep 1
$A/.AssistActivity -a android.intent.action.ASSIST; sleep 3; shot 2_sheet
adb shell uiautomator dump /sdcard/u.xml >/dev/null; adb pull /sdcard/u.xml u.xml >/dev/null
tapt(){ python3 - "$1" <<'P'
import re,sys
s=open('u.xml').read()
m=re.search(r'(?:text|content-desc)="'+re.escape(sys.argv[1])+r'[^"]*"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"',s)
print(*( [ (int(m[1])+int(m[3]))//2,(int(m[2])+int(m[4]))//2 ] if m else [0,0]))
P
}
dump(){ adb shell uiautomator dump /sdcard/u.xml >/dev/null 2>&1; adb pull /sdcard/u.xml u.xml >/dev/null 2>&1; }
tap(){ dump; X=$(tapt "$1"); echo "tap '$1' at $X"; [ "$X" != "0 0" ] && adb shell input tap $X; }
tap "What now?"; sleep 1; shot 3_whatnow
# the text notification, before the review is done
adb shell am broadcast -n $P/.AlarmReceiver --es mode routine_review; sleep 2; adb shell am broadcast -n $P/.AlarmReceiver --es mode planned; adb shell cmd statusbar expand-notifications; sleep 2; shot 14_text; adb shell cmd statusbar collapse; sleep 1
$A/.AssistActivity -a android.intent.action.ASSIST >/dev/null; sleep 2
# Gemma, no internet
M=/sdcard/Android/data/$P/files/models; adb shell mkdir -p $M; adb push /tmp/m.litertlm $M/gemma-4-E2B-it.litertlm | tail -1; adb shell chown -R $U /data/media/0/Android/data/$P 2>/dev/null; adb shell ls -la $M
ask(){ tap "Type to Athena"; sleep 1; adb shell input text "$(echo "$1" | sed 's/ /%s/g')"; adb shell input keyevent ENTER; }
ask "move the cover draft to friday 2pm"; for i in $(seq 1 24); do sleep 5; dump; grep -q 'Move it' u.xml && { echo "GEMMA OK after $((i*5)) s"; break; }; done; shot 4_gemma; grep -oE 'text="[^"]{3,}"' u.xml | head -20
tap "Yes"; sleep 1; shot 5_moved
ask "remind me to buy a sim card on saturday at 5"; for i in $(seq 1 25); do sleep 2; dump; grep -q 'Add this' u.xml && { echo "SECOND after $((i*2)) s"; break; }; done; shot 6_add
echo "--- chat"; adb shell cat $D/wakecall.xml | grep -oE '"mgrChat">[^<]*' | sed "s/&quot;/\"/g"
adb logcat -d | grep -E "litert|BrainService|tflite" | grep -iE "gpu|cpu|error|creat" | head -12
adb shell ps -A | grep wakecall

echo "--- brain log"; adb logcat -d | grep -E "AthenaGemma" | head -30; BP=$(adb logcat -d | grep -m1 "LiteRT environment" | awk '{print $3}'); adb logcat -d --pid=$BP | grep -vE "GC|Zygote" | cut -c1-260 | grep -v "buffer requirements" | tail -12
adb shell du -sh /data/data/$P/cache; adb shell ls -la /data/data/$P/cache | head
echo LABEND; exit 0
