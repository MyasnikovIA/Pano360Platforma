#!/bin/sh
# Остановка сервера (systemd-служба).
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

if [ ! -f "/etc/systemd/system/$SERVICE" ]; then
    echo "Служба $SERVICE не установлена." >&2
    exit 1
fi

systemctl stop "$SERVICE" || true
if systemctl is-active --quiet "$SERVICE"; then
    echo "Не удалось остановить службу $SERVICE." >&2
    systemctl --no-pager --full status "$SERVICE" || true
    exit 1
fi
echo "Сервер остановлен. Автозапуск остался включённым."
