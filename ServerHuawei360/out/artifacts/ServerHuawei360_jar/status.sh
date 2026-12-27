#!/bin/sh
# Состояние сервера (systemd-служба).
set -eu

SCRIPT_DIR=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
. "$SCRIPT_DIR/config.sh"

SERVICE_NAME=${SERVICE_NAME:-huawei360-server}
SERVICE_NAME=${SERVICE_NAME%.service}
SERVICE="$SERVICE_NAME.service"

if [ ! -f "/etc/systemd/system/$SERVICE" ]; then
    echo "Служба $SERVICE не установлена." >&2
    exit 1
fi

systemctl --no-pager --full status "$SERVICE" || true
if systemctl is-active --quiet "$SERVICE"; then
    echo
    echo "Порты: управление $HTTP_PORT, видео $VIDEO_PORT"
    echo "Логи:      journalctl -u $SERVICE -f"
fi
