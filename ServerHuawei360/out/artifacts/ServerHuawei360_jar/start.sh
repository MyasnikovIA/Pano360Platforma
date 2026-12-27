#!/bin/sh
# Запуск сервера (systemd-служба). Порт задаётся в config.sh (HTTP_PORT).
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
    echo "Сначала выполните: sudo sh \"$SCRIPT_DIR/install_autostart.sh\"" >&2
    exit 1
fi

systemctl start "$SERVICE" || true
sleep 1
if systemctl is-active --quiet "$SERVICE"; then
    echo "Сервер запущен. Служба: $SERVICE, порты: управление $HTTP_PORT, видео $VIDEO_PORT."
else
    echo "Служба не активна. Проверьте журнал:" >&2
    echo "  journalctl -u $SERVICE -n 80 --no-pager" >&2
    systemctl --no-pager --full status "$SERVICE" || true
    exit 1
fi
