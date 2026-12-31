# Емулятор для ручного тестування. Підключати після qa.sh:  . qa/tools/qa.sh <тека звіту> && . qa/tools/emu.sh
# Один віртуальний телефон; розміри екрана змінює команда screen, тож окремі образи по кілька гігабайтів не потрібні.
SDK=${ANDROID_HOME:-/d/Android/Sdk}; SDK=${SDK//\\//}; command -v cygpath >/dev/null && SDK=$(cygpath -u "$SDK")
export ANDROID_AVD_HOME=${ANDROID_AVD_HOME:-$(dirname "$SDK")/avd}; command -v cygpath >/dev/null && ANDROID_AVD_HOME=$(cygpath -m "$ANDROID_AVD_HOME")
AVD=chytanka_qa; IMAGE='system-images;android-35;google_apis;x86_64'
_sdk(){ local t; t=$(ls -d "$SDK"/cmdline-tools/*/bin 2>/dev/null | head -1); local n=$1; shift; if [ -f "$t/$n.bat" ]; then "$t/$n.bat" "$@"; else "$t/$n" "$@"; fi; }
_emu(){ ls "$SDK"/emulator/emulator.exe "$SDK"/emulator/emulator 2>/dev/null | head -1; }
is_emu(){ "$A" shell getprop ro.boot.qemu 2>/dev/null | grep -q 1 || "$A" shell getprop ro.kernel.qemu 2>/dev/null | grep -q 1; }

# Що вже є й чого бракує. Нічого не змінює.
emu_check(){
  [ -n "$(_emu)" ] && echo "емулятор: є" || echo "емулятор: НЕМАЄ (emu_install)"
  [ -d "$SDK/${IMAGE//;//}" ] && echo "образ Android: є" || echo "образ Android: НЕМАЄ (emu_install)"
  [ -f "$ANDROID_AVD_HOME/$AVD.ini" ] && echo "віртуальний телефон $AVD: є" || echo "віртуальний телефон $AVD: НЕМАЄ (emu_install)"
  echo "вільно на диску SDK: $(df -h "$SDK" | awk 'NR==2{print $4}')"; "$A" devices | grep -E '^emulator-' || echo "запущеного емулятора немає"; }

# Лише після згоди користувача: завантажує кілька гігабайтів і приймає ліцензію Android SDK.
emu_install(){
  local free; free=$(df -k "$SDK" | awk 'NR==2{print int($4/1048576)}'); [ "$free" -ge 9 ] || { echo "СТОП: на диску SDK вільно $free ГБ, потрібно щонайменше 9"; return 1; }
  # Старий sdkmanager у нових інструментах завершується без помилки, нічого не встановивши; беремо android, а його - лише коли немає.
  # Тимчасові файли - на диск SDK: на системному може бракувати місця.
  local x t; x=$(ls "$SDK"/cmdline-tools/*/bin/android.exe "$SDK"/cmdline-tools/*/bin/android 2>/dev/null | head -1); t=$(dirname "$SDK")/tmp; mkdir -p "$t"; command -v cygpath >/dev/null && t=$(cygpath -w "$t")
  for k in emulator "$IMAGE"; do if [ -n "$x" ]; then yes | TMP=$t TEMP=$t ANDROID_HOME=$(cygpath -w "$SDK" 2>/dev/null || echo "$SDK") "$x" sdk install "$k"; else yes | _sdk sdkmanager "$k"; fi 2>&1 | tr '\r' '\n' | grep -v '^ *$' | tail -2; done
  [ -n "$(_emu)" ] && [ -d "$SDK/${IMAGE//;//}" ] || { echo "СТОП: не завантажилося"; return 1; }
  mkdir -p "$ANDROID_AVD_HOME"; [ -f "$ANDROID_AVD_HOME/$AVD.ini" ] || echo no | _sdk avdmanager create avd -n $AVD -k "$IMAGE" -d pixel_6 >/dev/null
  local c="$ANDROID_AVD_HOME/$AVD.avd/config.ini"; [ -f "$c" ] || { echo "СТОП: віртуальний телефон не створено"; return 1; }
  sed -i -E '/^(disk.dataPartition.size|hw.ramSize|hw.keyboard|sdcard.size|hw.camera.*)=/d' "$c"; printf 'disk.dataPartition.size=3G\nhw.ramSize=2048\nhw.keyboard=yes\n' >> "$c"; emu_check; }

# Запускає емулятор, ставить на нього збірку й дає доступ до файлів. Викликати кілька разів безпечно.
emu_start(){ local e; e=$(_emu); [ -n "$e" ] && [ -f "$ANDROID_AVD_HOME/$AVD.ini" ] || { emu_check; return 1; }
  ANDROID_SERIAL=$("$A" devices | grep -oE '^emulator-[0-9]+' | head -1)
  if [ -z "$ANDROID_SERIAL" ]; then
    (command -v cygpath >/dev/null && e=$(cygpath -m "$e"); export ANDROID_SDK_ROOT=$(cygpath -m "$SDK" 2>/dev/null || echo "$SDK"); nohup "$e" -avd $AVD -no-snapshot -no-boot-anim -no-audio -gpu auto > "$OUT/emulator.log" 2>&1 &) ; echo "емулятор запускається, повторіть emu_start за хвилину"
    for _ in $(seq 1 20); do sleep 4; ANDROID_SERIAL=$("$A" devices | grep -oE '^emulator-[0-9]+' | head -1); [ -n "$ANDROID_SERIAL" ] && break; done
    [ -n "$ANDROID_SERIAL" ] || { tail -3 "$OUT/emulator.log"; return 1; }; fi
  export ANDROID_SERIAL; for _ in $(seq 1 12); do [ "$("$A" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = 1 ] && break; sleep 2; done
  [ "$("$A" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = 1 ] || { echo "ще завантажується"; return 1; }
  echo "готово: export ANDROID_SERIAL=$ANDROID_SERIAL"; "$A" shell 'input keyevent 82; settings put global window_animation_scale 0; settings put global transition_animation_scale 0; settings put secure immersive_mode_confirmations confirmed'; }

# Збірка на емулятор: emu_app [шлях до apk]
emu_app(){ is_emu || { echo "СТОП: це не емулятор"; return 1; }; local k=${1:-$(dirname "$QA")/app/build/outputs/apk/release/app-release.apk}; [ -f "$k" ] || { echo "Немає $k: спершу зібрати застосунок"; return 1; }
  "$A" install -r "$k" | tail -1; "$A" shell "appops set $P MANAGE_EXTERNAL_STORAGE allow; pm grant $P android.permission.POST_NOTIFICATIONS" 2>/dev/null; device; }

# Розмір екрана емулятора: screen small|phone|fold|tablet|land|port|big|font|reset. На справжньому телефоні не діє.
screen(){ is_emu || { echo "СТОП: розмір екрана змінюємо лише на емуляторі"; return 1; }
  case $1 in
    small) "$A" shell 'wm size 720x1280; wm density 320';;      # 360x640 dp, старий малий телефон
    phone) "$A" shell 'wm size 1080x2400; wm density 420';;     # 411x914 dp, звичайний телефон
    fold) "$A" shell 'wm size 1840x2208; wm density 420';;      # 701x841 dp, розкладений складаний
    tablet) "$A" shell 'wm size 1600x2560; wm density 320';;    # 800x1280 dp, планшет
    land) "$A" shell 'settings put system accelerometer_rotation 0; settings put system user_rotation 1';;
    port) "$A" shell 'settings put system accelerometer_rotation 0; settings put system user_rotation 0';;
    big) "$A" shell 'settings put system font_scale 1.5';;      # великий системний шрифт
    font) "$A" shell 'settings put system font_scale 1.0';;
    reset) "$A" shell 'wm size reset; wm density reset; settings put system font_scale 1.0; settings put system user_rotation 0';;
    *) echo "small|phone|fold|tablet|land|port|big|font|reset"; return 1;; esac; sleep 3; wh; }
emu_stop(){ is_emu && "$A" emu kill; }      # лише той емулятор, який запустив ти
