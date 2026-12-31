# Інструменти ручного тестування. Підключати на початку кожного виклику Bash:  . qa/tools/qa.sh <тека звіту>
# Кілька пристроїв: спершу export ANDROID_SERIAL=<серійний номер з `adb devices`>.
export PYTHONIOENCODING=utf8 MSYS_NO_PATHCONV=1
QA=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && { pwd -W 2>/dev/null || pwd; })
A=$(command -v adb || ls "${ANDROID_HOME:-/d/Android/Sdk}"/platform-tools/adb* 2>/dev/null | head -1)
P=io.github.goropai.chytanka
PHONE_DIR=/sdcard/Books/ChytankaQA
OUT=${1:-$QA/reports/tmp}; case $OUT in /*|?:*) ;; *) OUT="$(dirname "$QA")/$OUT";; esac; mkdir -p "$OUT"

device(){ "$A" devices -l; "$A" shell 'getprop ro.product.model; getprop ro.build.version.release; wm size'; "$A" shell dumpsys package $P | grep -m2 -E 'versionName|versionCode'; }
locked(){ "$A" shell dumpsys window | grep -q 'mDreamingLockscreen=true' && echo "ЕКРАН ЗАБЛОКОВАНО"; }
front(){ "$A" shell dumpsys window | grep -m1 mCurrentFocus; }
ours(){ "$A" shell dumpsys activity activities | grep -E 'topResumedActivity|mResumedActivity' | grep -q "$P/" || { echo "СТОП: активний не застосунок, введення не надіслано"; return 1; }; }
popup(){ "$A" shell dumpsys activity service com.android.systemui 2>/dev/null | grep -qE 'mHeadsUpPinnedMode=true|headsUpPinned=true'; }   # спливне сповіщення поверх застосунку
safe(){ ours || return 1; for _ in 1 2 3 4 5 6 7 8 9 10; do popup || { ours; return; }; sleep 1; done; echo "СТОП: спливне сповіщення не зникає, введення не надіслано"; return 1; }
start(){ "$A" shell input keyevent KEYCODE_WAKEUP; "$A" shell am start -n $P/.MainActivity >/dev/null 2>&1; sleep ${1:-3}; front; }
stop(){ "$A" shell am force-stop $P; }
_dump(){ "$A" shell 'uiautomator dump /data/local/tmp/qa.xml >/dev/null 2>&1; cat /data/local/tmp/qa.xml; rm -f /data/local/tmp/qa.xml' > "$OUT/.ui.xml"; }
texts(){ _dump; python "$QA/tools/ui.py" "$OUT/.ui.xml"; }                       # усі написи з координатами
has(){ _dump; [ -n "$(python "$QA/tools/ui.py" "$OUT/.ui.xml" "$1")" ]; }          # чи є напис
_at(){ ours || return 1; _dump; xy=$(python "$QA/tools/ui.py" "$OUT/.ui.xml" "$1"); [ -n "$xy" ] || { echo "НЕМАЄ НА ЕКРАНІ: $1"; return 1; }; }
tap(){ _at "$1" && safe && "$A" shell input tap $xy && sleep ${2:-1.5}; }                   # tap "напис" [пауза]
hold(){ _at "$1" && safe && "$A" shell input swipe $xy $xy 900 && sleep ${2:-1.5}; }        # довге натискання
xy(){ safe || return 1; "$A" shell input tap $1 $2; sleep ${3:-1.5}; }
# Розмір екрана зараз (з урахуванням повороту) і жести у відсотках: працюють на будь-якому екрані.
wh(){ "$A" shell dumpsys window displays | grep -m1 -oE 'cur=[0-9]+x[0-9]+' | cut -c5- | tr x ' '; }
pxy(){ local w h; read -r w h < <(wh); xy $((w * $1 / 100)) $((h * $2 / 100)) ${3:-1.5}; }                      # pxy 50 50 - торкнутися центру
psw(){ local w h; read -r w h < <(wh); swipe $((w * $1 / 100)) $((h * $2 / 100)) $((w * $3 / 100)) $((h * $4 / 100)) ${5:-300} ${6:-1}; }   # psw 50 80 50 30 - прокрутити вниз
swipe(){ safe || return 1; "$A" shell input swipe $1 $2 $3 $4 ${5:-300}; sleep ${6:-1}; }
key(){ case $1 in *MEDIA_*) ;; *) ours || return 1;; esac; "$A" shell input keyevent "$1"; sleep ${2:-1}; }                             # BACK, VOLUME_DOWN, MEDIA_PLAY_PAUSE...
kb_hide(){ "$A" shell dumpsys input_method | grep -q 'mInputShown=true' && key BACK; true; }   # свайп по відкритій клавіатурі набирає зайвий текст
typ(){ ours || return 1; "$A" shell input text "$1"; sleep ${2:-1}; kb_hide; }                       # лише латиниця, без пробілів; ховає клавіатуру
shot(){ "$A" exec-out screencap -p > "$OUT/$1.png"; python -c "
from PIL import Image;import sys
i=Image.open(sys.argv[1]).convert('RGB');i.thumbnail((620,1340));i.save(sys.argv[1])" "$OUT/$1.png"; echo "$OUT/$1.png"; }
logs_clear(){ "$A" logcat -b all -c 2>/dev/null; }
crash(){ "$A" logcat -d -b crash | grep -A${1:-25} "$P"; "$A" logcat -d | grep -E "ANR in $P|Renderer process .* crash|V8 process OOM"; true; }
books_push(){ "$A" shell mkdir -p $PHONE_DIR; for f in "$QA"/books/*; do "$A" push "$f" $PHONE_DIR/ >/dev/null || return 1; done; "$A" shell ls $PHONE_DIR; }
books_clean(){ "$A" shell ls $PHONE_DIR; "$A" shell rm -r $PHONE_DIR; }              # лише власна тека тестів
# Тихі тестові аудіокниги: дві доріжки по хвилині, коротка на 12 с, з пошкодженою першою доріжкою.
AUDIO_DIR=/sdcard/Audiobooks
audio_push(){ python "$QA/tools/make_audio.py" "$QA/reports/.audio" || return 1; "$A" shell mkdir -p $AUDIO_DIR; for d in "$QA/reports/.audio"/QA*; do "$A" push "$d" $AUDIO_DIR/ >/dev/null || return 1; done; "$A" shell ls $AUDIO_DIR | grep '^QA Audio'; }
audio_clean(){ for d in Long Short Damaged; do "$A" shell "rm -r '$AUDIO_DIR/QA Audio $d'"; done; }   # лише власні теки тестів
playing(){ "$A" shell dumpsys media_session | grep -A14 "$P" | grep -oE 'state=[A-Z]+\([0-9]\), position=[0-9]+' | head -1; }     # стан програвача
busy(){ "$A" shell dumpsys activity services $P | grep -B40 'isForeground=true' | grep -oE 'ServiceRecord\{.*\}'; }                 # фонова робота: переклад, розпізнавання, озвучення
# Відкрити тестову книгу зі списку. Завжди писати `open_qa "QA ..." || exit`: інакше наступні торкання можуть потрапити в книгу користувача.
open_qa(){ case $1 in QA\ *|qa_*) ;; *) echo "СТОП: не тестова книга: $1"; return 1;; esac
  has "$1" || { tap "Меню" && tap "Книги та документи" 2; } || return 1
  for _ in 1 2 3 4 5; do has "$1" && { tap "$1" ${2:-4}; return; }; psw 50 78 50 40 700; done; echo "СТОП: книгу не знайдено: $1"; return 1; }
dbl(){ safe || return 1; "$A" shell "input tap $1 $2 & sleep 0.12; input tap $1 $2; wait"; sleep ${3:-2}; }   # подвійне торкання: два послідовні input можуть не вкластися в 300 мс
