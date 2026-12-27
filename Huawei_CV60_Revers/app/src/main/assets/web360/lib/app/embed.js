/**
 * Pano360 embed API.
 *
 * Примеры:
 *   // Заменить содержимое элемента DOM панорамным туром:
 *   PanoTour.mount('#pano', 'img/tour_2026/tour.json');
 *
 *   // Если контейнер не указан — тур открывается на весь экран:
 *   PanoTour.mount({ start: 'img/tour_2026/tour.json' });
 *   PanoTour.mount('img/tour_2026/PIC_001.jpg');
 *
 *   // Автозапуск по атрибуту:
 *   <div data-pano-tour="img/tour_2026/tour.json"></div>
 *   <script src="lib/app/embed.js"></script>
 *
 * В качестве стартового файла можно указывать JPEG, файл проекта tour.json
 * или любой JSON (страница сама определит его тип). Если указан только каталог
 * тура (например, img/tour_2026), будет прочитан tour.json (или project.json)
 * внутри него.
 */
(function () {
    'use strict';

    var script = document.currentScript;
    var panoRoot = script
        ? new URL('../../', script.src)
        : new URL('./', window.location.href);

    function indexUrl() {
        return new URL('index.html', panoRoot).href;
    }

    function addValue(params, name, value) {
        if (value === undefined || value === null || value === '') {
            return;
        }
        params.set(name, value);
    }

    function buildUrl(options) {
        options = options || {};
        var params = new URLSearchParams();
        ['photo', 'project', 'tour', 'json', 'manifest', 'library'].forEach(function (key) {
            addValue(params, key, options[key]);
        });
        if (!options.photo && !options.project && !options.tour
                && !options.json && !options.manifest && options.start) {
            var start = String(options.start);
            if (/\.json$/i.test(start)) {
                addValue(params, 'json', start);
            } else if (/\.(jpe?g)$/i.test(start)) {
                addValue(params, 'photo', start);
            } else {
                addValue(params, 'tour', start);
            }
        }
        var query = params.toString();
        return indexUrl() + (query ? '?' + query : '');
    }

    function resolveContainer(container) {
        if (!container) {
            return null;
        }
        if (typeof container === 'string') {
            if (container.charAt(0) === '#' || container.charAt(0) === '.'
                    || /^[a-zA-Z][a-zA-Z0-9_-]*$/.test(container)) {
                return document.querySelector(container);
            }
            return null;
        }
        return container;
    }

    function mount(options, maybeStart) {
        if (typeof options === 'string' && maybeStart === undefined) {
            if (options.charAt(0) === '#' || options.charAt(0) === '.') {
                options = { container: options };
            } else {
                options = { start: options };
            }
        } else if (typeof options === 'string'
                || (typeof Element !== 'undefined' && options instanceof Element)) {
            var container = options;
            options = { container: container };
            if (typeof maybeStart === 'string') {
                options.start = maybeStart;
            } else if (maybeStart && typeof maybeStart === 'object') {
                Object.keys(maybeStart).forEach(function (key) {
                    options[key] = maybeStart[key];
                });
            }
        } else if (!options) {
            options = {};
        }
        if (maybeStart && typeof maybeStart === 'object'
                && !options.start && !options.photo && !options.project
                && !options.tour && !options.json) {
            Object.keys(maybeStart).forEach(function (key) {
                if (options[key] === undefined) {
                    options[key] = maybeStart[key];
                }
            });
        }

        var container = resolveContainer(options.container);
        var fullPage = !container;
        if (options.container && !container) {
            console.warn('PanoTour: контейнер не найден, панорама открывается на весь экран');
        }

        var iframe = document.createElement('iframe');
        iframe.src = buildUrl(options);
        iframe.style.border = '0';
        iframe.style.width = '100%';
        iframe.style.height = '100%';
        iframe.style.display = 'block';
        iframe.setAttribute('allowfullscreen', '');
        iframe.setAttribute('title', options.title || 'Pano360 panorama tour');

        if (fullPage) {
            var wrapper = document.createElement('div');
            wrapper.style.position = 'fixed';
            wrapper.style.inset = '0';
            wrapper.style.zIndex = '2147483000';
            wrapper.style.background = '#06090c';
            wrapper.appendChild(iframe);
            document.body.appendChild(wrapper);
            iframe.style.width = '100vw';
            iframe.style.height = '100vh';
            return iframe;
        }

        container.innerHTML = '';
        container.appendChild(iframe);
        if (options.height) {
            iframe.style.height = String(options.height);
        } else if (container.clientHeight < 60) {
            iframe.style.height = '70vh';
        }
        return iframe;
    }

    function autoMount() {
        var nodes = document.querySelectorAll('[data-pano-tour]');
        for (var i = 0; i < nodes.length; i++) {
            var element = nodes[i];
            if (element.getAttribute('data-pano-tour-mounted') === '1') {
                continue;
            }
            element.setAttribute('data-pano-tour-mounted', '1');
            var options = { container: element };
            var start = element.getAttribute('data-pano-tour');
            if (start) {
                options.start = start;
            }
            ['photo', 'project', 'tour', 'json', 'manifest', 'library'].forEach(function (key) {
                var value = element.getAttribute('data-pano-tour-' + key);
                if (value) {
                    options[key] = value;
                }
            });
            var height = element.getAttribute('data-pano-tour-height');
            if (height) {
                options.height = height;
            }
            mount(options);
        }
    }

    window.PanoTour = window.PanoTour || {};
    window.PanoTour.mount = mount;
    window.PanoTour.buildUrl = buildUrl;
    window.PanoTour.autoMount = autoMount;

    if (document.readyState === 'loading') {
        document.addEventListener('DOMContentLoaded', autoMount);
    } else {
        autoMount();
    }
})();
