#!/usr/bin/env bash
# Off-device gate: guest photo flow inside Nhan Ban Ao on an emulator.
set -ux
HOST_PKG=vn.nhanban.ao
GUEST_PKG=vn.nhanban.pickertest
LOG=/tmp/pickertest-logcat.txt

adb wait-for-device
adb shell getprop sys.boot_completed

HOST_APK=$(ls app/build/outputs/apk/debug/*x86_64*.apk 2>/dev/null | head -1)
[ -z "$HOST_APK" ] && HOST_APK=$(ls app/build/outputs/apk/debug/*universal*.apk | head -1)
GUEST_APK=$(ls picker-test-guest/build/outputs/apk/debug/*.apk | head -1)
echo "host=$HOST_APK guest=$GUEST_APK"

adb install -r -g "$HOST_APK" || exit 1

# Seed real photos into MediaStore like a real phone gallery.
python3 - <<'PY'
import struct, zlib
def png(path, w, h, rgb):
    def chunk(t, d):
        c = struct.pack(">I", len(d)) + t + d
        return c + struct.pack(">I", zlib.crc32(t + d) & 0xffffffff)
    raw = b"".join(b"\x00" + bytes(rgb) * w for _ in range(h))
    data = (b"\x89PNG\r\n\x1a\n"
            + chunk(b"IHDR", struct.pack(">IIBBBBB", w, h, 8, 2, 0, 0, 0))
            + chunk(b"IDAT", zlib.compress(raw))
            + chunk(b"IEND", b""))
    open(path, "wb").write(data)
for i, rgb in enumerate([(200, 40, 40), (40, 200, 40), (40, 40, 200), (200, 200, 40)]):
    png(f"/tmp/seed{i}.png", 320, 240, rgb)
PY
adb shell mkdir -p /sdcard/Pictures /sdcard/Download
for i in 0 1 2 3; do adb push /tmp/seed$i.png /sdcard/Pictures/seed$i.png; done
adb push "$GUEST_APK" /sdcard/Download/picker-test-guest.apk
adb shell cmd content call --uri content://media --method scan_volume --arg external_primary || true
sleep 3
adb shell content query --uri content://media/external/images/media \
  --projection _id:_display_name | head -20

# Host permissions = the state anh's phone already has.
for p in android.permission.READ_MEDIA_IMAGES android.permission.READ_MEDIA_VIDEO \
         android.permission.CAMERA android.permission.READ_EXTERNAL_STORAGE \
         android.permission.WRITE_EXTERNAL_STORAGE; do
  adb shell pm grant $HOST_PKG $p || true
done
adb shell appops set $HOST_PKG MANAGE_EXTERNAL_STORAGE allow || true

adb logcat -c
# First launch: init box + auto setup (bundled gallery stub etc).
adb shell am start -n $HOST_PKG/com.onebitmonochrome.blacksbbox.view.main.MainActivity || \
  adb shell monkey -p $HOST_PKG -c android.intent.category.LAUNCHER 1
sleep 20

# Install + launch the test guest inside the box (debug automation entry).
adb shell am start -n $HOST_PKG/top.niunaijun.blackboxa.automation.AutomationActivity \
  --es apk_path /sdcard/Download/picker-test-guest.apk \
  --es package_name $GUEST_PKG --ei user_id 0 --ez launch true

# Wait for the guest to reach the picker, then tap the first gallery item.
for i in $(seq 1 40); do
  sleep 4
  adb logcat -d > $LOG 2>/dev/null || true
  if grep -aq "PICKERTEST ALL-PASS" $LOG; then break; fi
  if grep -aq "STEP launching" $LOG; then
    echo "picker launched, tapping first item (try $i)"
    adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1 || true
    adb pull /sdcard/ui.xml /tmp/pickertest-ui.xml >/dev/null 2>&1 || true
    # First clickable grid cell: tap upper-left area below the toolbar.
    adb shell input tap 180 700
    sleep 3
    adb shell input tap 180 700
  fi
done

adb exec-out screencap -p > /tmp/pickertest-screen.png || true
adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1 || true
adb pull /sdcard/ui.xml /tmp/pickertest-ui.xml >/dev/null 2>&1 || true
adb logcat -d > $LOG 2>/dev/null || true

echo "===== PICKERTEST lines ====="
grep -a "PICKERTEST" $LOG || echo "(none)"
if grep -aq "PICKERTEST ALL-PASS" $LOG && ! grep -aq "PICKERTEST FAIL" $LOG; then
  echo "EMULATOR PICKER TEST: PASS"
  exit 0
fi
echo "EMULATOR PICKER TEST: FAIL"
exit 1
