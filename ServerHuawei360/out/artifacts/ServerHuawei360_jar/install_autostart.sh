#!/bin/sh
# Установка автозапуска сервера в systemd (Linux Mint / Ubuntu).
# Порт и остальные параметры задаются в config.sh.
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
UNIT_FILE="/etc/systemd/system/$SERVICE_NAME.service"
JAR="$SCRIPT_DIR/ServerHuawei360.jar"
RUN_SCRIPT="$SCRIPT_DIR/run-server.sh"

if [ ! -f "$JAR" ]; then
    echo "Не найден файл $JAR" >&2
    exit 1
fi
if [ ! -f "$RUN_SCRIPT" ]; then
    echo "Не найден файл $RUN_SCRIPT" >&2
    exit 1
fi
if ! command -v systemctl >/dev/null 2>&1; then
    echo "systemctl не найден. Нужна система с systemd (Linux Mint)." >&2
    exit 1
fi

# Пользователь службы.
RUN_USER=${SERVICE_USER:-}
if [ -z "$RUN_USER" ]; then
    if [ -n "${SUDO_USER:-}" ] && [ "$SUDO_USER" != "root" ]; then
        RUN_USER="$SUDO_USER"
    else
        RUN_USER=$(stat -c '%U' "$JAR" 2>/dev/null || true)
    fi
fi
if [ -z "$RUN_USER" ]; then
    RUN_USER=root
fi
if ! id "$RUN_USER" >/dev/null 2>&1; then
    echo "Пользователь '$RUN_USER' не найден. Проверьте SERVICE_USER в config.sh." >&2
    exit 1
fi
RUN_GROUP=$(id -gn "$RUN_USER")

# Каталог данных.
case "${DATA_DIR:-}" in
    "") DATA_DIR="$SCRIPT_DIR/server-data" ;;
    /*) ;;
    *) DATA_DIR="$SCRIPT_DIR/$DATA_DIR" ;;
esac
if [ ! -d "$DATA_DIR" ]; then
    mkdir -p "$DATA_DIR"
fi
chown "$RUN_USER:$RUN_GROUP" "$DATA_DIR"

# Поиск Java.
JAVA=""
if [ -n "${JAVA_BIN:-}" ]; then
    case "$JAVA_BIN" in
        */*) JAVA="$JAVA_BIN" ;;
        *) JAVA=$(command -v "$JAVA_BIN" 2>/dev/null || true) ;;
    esac
elif [ -n "${JAVA_HOME:-}" ] && [ -x "$JAVA_HOME/bin/java" ]; then
    JAVA="$JAVA_HOME/bin/java"
else
    JAVA=$(command -v java 2>/dev/null || true)
fi
if [ -z "$JAVA" ]; then
    for candidate in \
        /usr/bin/java \
        /usr/lib/jvm/default-java/bin/java \
        /usr/lib/jvm/java-17-openjdk-amd64/bin/java \
        /usr/lib/jvm/java-21-openjdk-amd64/bin/java
    do
        if [ -x "$candidate" ]; then
            JAVA="$candidate"
            break
        fi
    done
fi
if [ -z "$JAVA" ] || [ ! -x "$JAVA" ]; then
    echo "Java не найдена. Установите OpenJDK 17+ или укажите JAVA_BIN в config.sh." >&2
    exit 1
fi

JAVA_VERSION=$("$JAVA" -version 2>&1 | awk -F'"' '/version/ {print $2; exit}')
JAVA_MAJOR=${JAVA_VERSION%%.*}
if [ "$JAVA_MAJOR" = "1" ]; then
    JAVA_MAJOR=$(printf '%s' "$JAVA_VERSION" | awk -F. '{print $2}')
fi
case "$JAVA_MAJOR" in
    ''|*[!0-9]*)
        ;;
    *)
        if [ "$JAVA_MAJOR" -lt 17 ]; then
            echo "Найдена Java $JAVA_VERSION ($JAVA). Нужна Java 17 или новее." >&2
            echo "Установите OpenJDK 17+ или укажите JAVA_BIN в config.sh." >&2
            exit 1
        fi
        ;;
esac

# Знак % в systemd-юните имеет специальное значение.
sd_escape() {
    printf '%s' "$1" | sed 's/%/%%/g'
}
SD_RUN_SCRIPT=$(sd_escape "$RUN_SCRIPT")
SD_JAVA=$(sd_escape "$JAVA")

cat > "$UNIT_FILE" <<EOF
[Unit]
Description=Huawei360 / Pano360 Server
After=network-online.target
Wants=network-online.target

[Service]
Type=simple
User=$RUN_USER
Group=$RUN_GROUP
ExecStart=/bin/sh "$SD_RUN_SCRIPT"
Environment="HUAWEI360_JAVA=$SD_JAVA"
Environment="PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
Restart=on-failure
RestartSec=5
TimeoutStopSec=20
LimitNOFILE=65536
SyslogIdentifier=$SERVICE_NAME

[Install]
WantedBy=multi-user.target
EOF

# Скрипты должны быть читаемыми/исполняемыми для пользователя службы.
chmod 755 "$SCRIPT_DIR"/*.sh 2>/dev/null || true

systemctl daemon-reload
systemctl enable "$SERVICE_NAME.service" >/dev/null
systemctl restart "$SERVICE_NAME.service" || true
sleep 1

if systemctl is-active --quiet "$SERVICE_NAME.service"; then
    echo "Служба $SERVICE_NAME.service установлена и запущена."
else
    echo "Служба установлена, но не запустилась." >&2
    echo "Проверьте журнал: journalctl -u $SERVICE_NAME.service -n 80 --no-pager" >&2
    systemctl --no-pager --full status "$SERVICE_NAME.service" || true
    exit 1
fi

IP=$(hostname -I 2>/dev/null | awk '{print $1}')
echo "Автозапуск включён (systemd)."
echo "Служба:        $SERVICE_NAME.service"
echo "Пользователь:  $RUN_USER"
echo "Java:          $JAVA"
echo "Данные:        $DATA_DIR"
echo "Порты:         управление $HTTP_PORT, видео $VIDEO_PORT"
if [ -n "$IP" ]; then
    echo "Веб-интерфейс: http://$IP:$HTTP_PORT/"
fi
echo "Логи:          journalctl -u $SERVICE_NAME.service -f"
echo "Управление:    $SCRIPT_DIR/start.sh, $SCRIPT_DIR/stop.sh, $SCRIPT_DIR/restart.sh"
