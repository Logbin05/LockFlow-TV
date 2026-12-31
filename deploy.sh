#!/bin/bash
# Собрать LockFlow-TV и обновить её на телевизоре по сети.
#   ./deploy.sh 192.168.1.50          — первый раз телевизор покажет код подключения
#   ./deploy.sh 192.168.1.50 123456   — передать 6-значный код сразу (без интерактивного ввода)
# NO_BUILD=1 ./deploy.sh ...          — отправить уже собранный LockFlow-TV.apk
set -euo pipefail
cd "$(dirname "$0")"

TV="${1:?Укажите IP телевизора: ./deploy.sh 192.168.1.50}"
CODE="${2:-}"
BASE="http://$TV:8080"
APK="LockFlow-TV.apk"
JAR="$HOME/.config/lockflow-tv/$TV.cookies"
mkdir -p "$(dirname "$JAR")"

json_field() { sed -n "s/.*\"$1\":\"\\{0,1\\}\\([^\",}]*\\).*/\\1/p" <<< "$2"; }

if [ -z "${NO_BUILD:-}" ]; then
    ./build.sh
fi
[ -f "$APK" ] || { echo "Нет $APK — запустите ./build.sh"; exit 1; }

STATUS=$(curl -s -m 5 -b "$JAR" "$BASE/api/status") || { echo "Телевизор $TV не отвечает на порту 8080"; exit 1; }
if ! grep -q '"authorized":true' <<< "$STATUS"; then
    if [ -z "$CODE" ]; then
        RESP=$(curl -s -m 5 -X POST "$BASE/api/pair/start")
        if grep -q '"error"' <<< "$RESP"; then
            echo "$(json_field error "$RESP")."
            echo "Откройте на телевизоре: Настройки ТВ → Веб-пульт → «Подключить новое устройство»"
            echo "(или в веб-пульте на подключённом устройстве: Устройства → Подключить новое устройство)"
            exit 2
        fi
        if [ -t 0 ]; then
            read -rp "Введите код с экрана телевизора: " CODE
        else
            echo "Код подключения показан на экране ТВ. Запустите: ./deploy.sh $TV <код>"
            exit 2
        fi
    fi
    RESP=$(curl -s -m 10 -c "$JAR" -X POST -H 'Content-Type: application/json' \
        -d "{\"code\":\"$CODE\",\"name\":\"deploy.sh · $(hostname -s)\"}" "$BASE/api/pair/finish")
    if grep -q '"error"' <<< "$RESP"; then
        echo "Подключиться не удалось: $(json_field error "$RESP")"
        exit 1
    fi
    echo "==> Компьютер подключён к телевизору"
fi

echo "==> Отправка $APK на $TV"
RESP=$(curl -s -b "$JAR" -X POST --data-binary "@$APK" -H "X-File-Name: $APK" "$BASE/api/update")
if grep -q '"error"' <<< "$RESP"; then
    echo "Телевизор отказал: $(json_field error "$RESP")"
    exit 1
fi
CURRENT=$(json_field current_name "$RESP")
NEW=$(json_field version_name "$RESP")
echo "==> LockFlow-TV $CURRENT → $NEW"

RESP=$(curl -s -b "$JAR" -X POST "$BASE/api/update/confirm")
if grep -q '"error"' <<< "$RESP"; then
    echo "Не удалось запустить установку: $(json_field error "$RESP")"
    exit 1
fi
echo "==> На телевизоре открылось окно установки — выберите «Установить» и нажмите OK"

WENT_DOWN=""
for _ in $(seq 1 150); do
    sleep 2
    if STATUS=$(curl -s -m 3 "$BASE/api/status") && [ -n "$STATUS" ]; then
        VERSION=$(json_field version "$STATUS")
        if [ "$VERSION" = "$NEW" ] && { [ -n "$WENT_DOWN" ] || [ "$CURRENT" != "$NEW" ]; }; then
            echo "==> Готово: LockFlow-TV $NEW работает на телевизоре"
            exit 0
        fi
        if [ -n "$WENT_DOWN" ]; then
            echo "LockFlow-TV перезапустилась, но версия $VERSION — похоже, установку отменили"
            exit 1
        fi
    else
        [ -z "$WENT_DOWN" ] && echo "==> Устанавливается…"
        WENT_DOWN=1
    fi
done
echo "Телевизор долго не отвечает — проверьте экран ТВ"
exit 1
