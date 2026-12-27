Huawei360 / Pano360 Server — запуск на Linux Mint
=================================================

Требования
----------
* Linux Mint (systemd);
* Java 17 или новее (OpenJDK);
* файл ServerHuawei360.jar должен лежать в этой же папке;
* папка со скриптами и jar должна быть доступна пользователю службы.

1. Порт и настройки
------------------
Откройте файл config.sh. В самом начале файла задаётся основной HTTP-порт:

    HTTP_PORT=8000

Там же при необходимости задаются дополнительные порты VIDEO_PORT,
TELEMETRY_PORT, STREAM_PORT, RELAY_PORT, каталог данных DATA_DIR,
путь к Java JAVA_BIN и пользователь службы SERVICE_USER.

После изменения порта для уже установленной службы достаточно выполнить:

    sudo ./restart.sh

Порты и DATA_DIR читаются из config.sh при каждом запуске службы. Пользователь
службы (SERVICE_USER) фиксируется в systemd-юните при установке — после его
изменения запустите install_autostart.sh заново.

2. Права на скрипты
-------------------
После копирования на Linux выполните в этой папке:

    chmod +x *.sh

3. Установка автозапуска
------------------------
Служба устанавливается в systemd и запускается сразу:

    sudo ./install_autostart.sh

Скрипт создаст /etc/systemd/system/huawei360-server.service, включит
автозапуск при загрузке и запустит сервер. Порт, Java и каталог данных
читаются из config.sh; служба запускает run-server.sh в фоновом режиме.

4. Управление сервером
----------------------
Каждая операция — отдельный скрипт:

    ./start.sh      — запустить
    ./stop.sh       — остановить
    ./restart.sh    — перезапустить
    ./status.sh     — состояние

Скрипты start/stop/restart сами запрашивают sudo, если запущены не от root.
Служба называется huawei360-server (имя можно изменить в config.sh).

5. Логи и данные
----------------
Логи systemd:

    journalctl -u huawei360-server -f
    journalctl -u huawei360-server -n 80 --no-pager

Каталог данных по умолчанию: server-data рядом с jar.
Его можно изменить в config.sh (DATA_DIR).

6. Удаление автозапуска
-----------------------

    sudo ./uninstall_autostart.sh

Удаляется только systemd-служба. Jar, скрипты и каталог данных остаются.

7. Firewall
-----------
Если сервер должен быть доступен с других компьютеров, откройте порты
в ufw (номера должны совпадать с config.sh):

    sudo ufw allow 8000/tcp
    sudo ufw allow 9000/tcp
    sudo ufw allow 9001/tcp
    sudo ufw allow 8002/tcp
    sudo ufw allow 7000/tcp

Примечание: run-server.sh — внутренний скрипт для systemd (запуск в
переднем плане, с параметром --no-gui). Для ручного управления используйте
start.sh, stop.sh и restart.sh.
