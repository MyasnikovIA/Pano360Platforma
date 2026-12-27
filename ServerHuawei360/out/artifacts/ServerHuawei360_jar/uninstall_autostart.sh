#!/bin/sh
# Удаление автозапуска сервера (systemd-служба).
set -eu

if [ "$(id -u)" -ne 0 ]; then
    if command -v sudo >/dev/null 2>&1; then
        exec sudo -- /bin/sh "$0" "$@"
    fi
    echo "Запустите скрипт с правами root: sudo sh \"$0\"" >&2
    exit 1
fi

SCRIPT_DIR=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
. "$SCRIPT_DIR/config.sh"

SERVICE_NAME=${SERVICE_NAME:-huawei360-server}
SERVICE_NAME=${SERVICE_NAME%.service}
SERVICE="$SERVICE_NAME.service"
UNIT_FILE="/etc/systemd/system/$SERVICE"

if [ ! -f "$UNIT_FILE" ]; then
    echo "Служба $SERVICE не установлена."
    exit 0
fi

systemctl disable --now "$SERVICE" >/dev/null 2>&1 || true
rm -f "$UNIT_FILE"
systemctl daemon-reload
echo "Автозапуск службы $SERVICE удалён."
echo "Jar, скрипты и каталог данных не удалялись."
