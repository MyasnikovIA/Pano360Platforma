#!/bin/sh
# Внутренний скрипт: запускает сервер в текущем процессе (foreground).
# Обычно используется systemd-службой. Для ручного управления используйте
# start.sh / stop.sh / restart.sh / status.sh.
set -eu

SCRIPT_DIR=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
. "$SCRIPT_DIR/config.sh"

JAR="$SCRIPT_DIR/ServerHuawei360.jar"
if [ ! -f "$JAR" ]; then
    echo "Не найден файл $JAR" >&2
    exit 1
fi

# Каталог данных всегда передаём серверу абсолютным путём.
case "${DATA_DIR:-}" in
    "") DATA_DIR="$SCRIPT_DIR/server-data" ;;
    /*) ;;
    *) DATA_DIR="$SCRIPT_DIR/$DATA_DIR" ;;
esac
mkdir -p "$DATA_DIR"

# Поиск Java.
JAVA=""
if [ -n "${JAVA_BIN:-}" ]; then
    case "$JAVA_BIN" in
        */*) JAVA="$JAVA_BIN" ;;
        *) JAVA=$(command -v "$JAVA_BIN" 2>/dev/null || true) ;;
    esac
elif [ -n "${HUAWEI360_JAVA:-}" ] && [ -x "$HUAWEI360_JAVA" ]; then
    # Путь, сохранённый install_autostart.sh в systemd-службе.
    JAVA="$HUAWEI360_JAVA"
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

# Проверка портов.
for port in "$HTTP_PORT" "$VIDEO_PORT" "$TELEMETRY_PORT" "$STREAM_PORT" "$RELAY_PORT"; do
    case "$port" in
        ''|*[!0-9]*)
            echo "Некорректный порт в config.sh: $port" >&2
            exit 1
            ;;
    esac
    if [ "$port" -lt 1 ] || [ "$port" -gt 65535 ]; then
        echo "Порт вне диапазона 1..65535: $port" >&2
        exit 1
    fi
done

cd "$SCRIPT_DIR"
# JAVA_OPTS намеренно разбивается на отдельные аргументы.
# shellcheck disable=SC2086
exec "$JAVA" $JAVA_OPTS -jar "$JAR" \
    --http-port "$HTTP_PORT" \
    --video-port "$VIDEO_PORT" \
    --telemetry-port "$TELEMETRY_PORT" \
    --stream-port "$STREAM_PORT" \
    --relay-port "$RELAY_PORT" \
    --data-dir "$DATA_DIR" \
    --no-gui
