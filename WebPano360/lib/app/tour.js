(function () {
    'use strict';

    var state = {
        photos: [],
        videos: [],
        tours: [],
        currentPhoto: null,
        currentTour: null,
        currentTourEntry: null,
        currentProjectUrl: null,
        currentTourDirUrl: null,
        viewer: null,
        editMode: false,
        projectOpen: false,
        editingIndex: -1,
        busy: false,
        libraryLoaded: false,
        libraryError: '',
        libraryBase: '/files/',
        search: '',
        onlyTour: false,
        loadToken: 0,
        urlLocked: false,
        toastTimer: 0
    };

    var els = {};

    document.addEventListener('DOMContentLoaded', init);

    async function init() {
        cacheElements();
        bindEvents();
        var params = new URLSearchParams(window.location.search);
        state.urlLocked = Boolean(
            params.get('project') || params.get('tour') || params.get('manifest')
            || params.get('json') || params.get('start'));
        try {
            await loadLibrary();
        } catch (error) {
            state.libraryError = describeError(error);
            setLibraryStatus('Список файлов недоступен: ' + state.libraryError);
            if (els.filesLink) {
                els.filesLink.classList.add('hidden');
            }
        }
        try {
            await openInitialFromUrl(params);
        } catch (error) {
            showToast('Не удалось открыть панораму: ' + describeError(error), true);
            showEmpty(describeError(error));
            setLoading(false);
        }
        renderAll();
        syncButtons();
    }

    function cacheElements() {
        els = {
            search: document.getElementById('search'),
            onlyTour: document.getElementById('onlyTour'),
            refreshButton: document.getElementById('refreshButton'),
            tourList: document.getElementById('tourList'),
            fileList: document.getElementById('fileList'),
            filesLink: document.getElementById('filesLink'),
            libraryStatus: document.getElementById('libraryStatus'),
            viewer: document.getElementById('viewer'),
            currentTitle: document.getElementById('currentTitle'),
            currentSub: document.getElementById('currentSub'),
            projectToggle: document.getElementById('projectToggle'),
            editToggle: document.getElementById('editToggle'),
            loading: document.getElementById('loading'),
            empty: document.getElementById('empty'),
            editPanel: document.getElementById('editPanel'),
            editClose: document.getElementById('editClose'),
            targetSelect: document.getElementById('targetSelect'),
            hotspotName: document.getElementById('hotspotName'),
            hotspotText: document.getElementById('hotspotText'),
            hotspotYaw: document.getElementById('hotspotYaw'),
            hotspotPitch: document.getElementById('hotspotPitch'),
            targetYaw: document.getElementById('targetYaw'),
            targetPitch: document.getElementById('targetPitch'),
            addHotspot: document.getElementById('addHotspot'),
            takeCurrentView: document.getElementById('takeCurrentView'),
            cancelEdit: document.getElementById('cancelEdit'),
            hotspotList: document.getElementById('hotspotList'),
            projectPanel: document.getElementById('projectPanel'),
            projectClose: document.getElementById('projectClose'),
            projectName: document.getElementById('projectName'),
            projectDescription: document.getElementById('projectDescription'),
            projectStart: document.getElementById('projectStart'),
            projectStartYaw: document.getElementById('projectStartYaw'),
            projectStartPitch: document.getElementById('projectStartPitch'),
            saveProject: document.getElementById('saveProject'),
            projectInfo: document.getElementById('projectInfo'),
            toast: document.getElementById('toast')
        };
    }

    function bindEvents() {
        els.search.addEventListener('input', function () {
            state.search = els.search.value || '';
            renderTourList();
            renderFileList();
        });
        els.onlyTour.addEventListener('change', function () {
            state.onlyTour = els.onlyTour.checked;
            renderFileList();
        });
        els.refreshButton.addEventListener('click', refreshLibrary);
        els.editToggle.addEventListener('click', function () {
            setEditMode(!state.editMode);
        });
        els.editClose.addEventListener('click', function () {
            setEditMode(false);
        });
        els.projectToggle.addEventListener('click', function () {
            setProjectOpen(!state.projectOpen);
        });
        els.projectClose.addEventListener('click', function () {
            setProjectOpen(false);
        });
        els.targetSelect.addEventListener('change', function () {
            fillTargetAnglesFromSelection();
        });
        els.addHotspot.addEventListener('click', saveHotspotFromForm);
        els.takeCurrentView.addEventListener('click', takeCurrentViewIntoForm);
        els.cancelEdit.addEventListener('click', function () {
            prepareNewHotspotForm();
        });
        els.saveProject.addEventListener('click', saveProject);
        els.projectStart.addEventListener('change', fillProjectStartAngles);
    }

    // =====================================================================
    // Библиотека
    // =====================================================================

    async function loadLibrary() {
        var candidates = libraryCandidates();
        var lastError = null;
        for (var i = 0; i < candidates.length; i++) {
            try {
                var response = await fetch(candidates[i], { cache: 'no-store' });
                if (!response.ok) {
                    lastError = new Error('HTTP ' + response.status + ' для ' + candidates[i]);
                    continue;
                }
                var data = await response.json();
                applyLibrary(data);
                state.libraryLoaded = true;
                state.libraryError = '';
                setLibraryStatus('Файлов: ' + state.photos.length + ' · туров: '
                    + state.tours.length);
                return;
            } catch (error) {
                lastError = error;
            }
        }
        state.libraryLoaded = false;
        throw lastError || new Error('Список файлов недоступен');
    }

    function libraryCandidates() {
        var result = [];
        if (window.PANO_LIBRARY_URL) {
            result.push(absoluteUrl(window.PANO_LIBRARY_URL));
        }
        var fromQuery = new URLSearchParams(window.location.search).get('library');
        if (fromQuery) {
            result.push(absoluteUrl(fromQuery));
        }
        // Сначала относительно текущей страницы: это работает и при прямом
        // обращении к Android, и через /web/<device>/<port>/ прокси сервера.
        // fetch() запрещает URL с userinfo, поэтому absoluteUrl() убирает
        // логин/пароль из адресной строки прокси.
        result.push(absoluteUrl('api/library'));
        result.push(absoluteUrl('library.json'));
        result.push(absoluteUrl('/api/library'));
        return result.filter(function (value, index) {
            return value && result.indexOf(value) === index;
        });
    }

    function applyLibrary(data) {
        if (!data) {
            data = {};
        }
        if (typeof data.mediaBase === 'string' && data.mediaBase) {
            state.libraryBase = absoluteUrl(data.mediaBase);
        }
        state.libraryLoaded = true;
        state.photos = [];
        (Array.isArray(data.photos) ? data.photos : []).forEach(function (raw) {
            if (!raw) {
                return;
            }
            var url = raw.url ? absoluteUrl(raw.url)
                : libraryMediaUrl(raw.path || raw.name);
            if (!url) {
                return;
            }
            var jsonUrl = raw.jsonUrl ? absoluteUrl(raw.jsonUrl) : jsonUrlFor(url);
            state.photos.push(Object.assign({}, raw, {
                url: url,
                jsonUrl: jsonUrl,
                path: raw.path || raw.name || baseName(url),
                dir: raw.dir || ''
            }));
        });
        state.photos.sort(function (left, right) {
            return (right.mtime || 0) - (left.mtime || 0);
        });

        state.tours = [];
        (Array.isArray(data.tours) ? data.tours : []).forEach(function (raw) {
            if (!raw) {
                return;
            }
            var projectUrl = raw.projectUrl ? absoluteUrl(raw.projectUrl)
                : (raw.project ? libraryMediaUrl(raw.project) : '');
            if (!projectUrl) {
                return;
            }
            state.tours.push(Object.assign({}, raw, {
                projectUrl: projectUrl,
                name: raw.name || raw.title || raw.id || 'Тур'
            }));
        });
        state.tours.sort(function (left, right) {
            var lm = left.projectMtime || timestampOf(left.updatedAt)
                || timestampOf(left.createdAt) || 0;
            var rm = right.projectMtime || timestampOf(right.updatedAt)
                || timestampOf(right.createdAt) || 0;
            if (lm !== rm) {
                return rm - lm;
            }
            return String(left.name || '').localeCompare(String(right.name || ''));
        });

        if (els.filesLink) {
            els.filesLink.href = absoluteUrl(state.libraryBase || '/files/');
            els.filesLink.classList.remove('hidden');
        }
    }

    async function refreshLibrary() {
        if (state.busy) {
            return;
        }
        try {
            await loadLibrary();
            renderAll();
            showToast('Список обновлён');
        } catch (error) {
            setLibraryStatus('Список файлов недоступен: ' + describeError(error));
            showToast('Не удалось обновить список: ' + describeError(error), true);
        }
    }

    // =====================================================================
    // Старт по URL
    // =====================================================================

    async function openInitialFromUrl(params) {
        var project = params.get('project') || params.get('tour') || params.get('manifest');
        var json = params.get('json');
        var photo = params.get('photo');
        var start = params.get('start');

        if (start) {
            if (!photo && /\.(jpe?g)$/i.test(start)) {
                photo = start;
            } else if (!json && /\.json$/i.test(start)) {
                json = start;
            } else if (!project && !/\.json$/i.test(start) && !/\.(jpe?g)$/i.test(start)) {
                project = start;
            }
        }

        if (!project && !json && !photo) {
            if (state.tours.length) {
                await openTourEntry(state.tours[0]);
            } else if (state.photos.length) {
                await openPhotoUrl(state.photos[0].url, {});
            } else {
                showEmpty(state.libraryLoaded
                    ? 'Пока нет панорам и туров.'
                    : 'Список недоступен. Откройте панораму по ссылке: ?photo=... или ?project=...');
            }
            return;
        }
        if (project) {
            await openProjectParam(project, photo);
            return;
        }
        if (json) {
            await openJsonParam(json);
            return;
        }
        if (photo) {
            if (/\.json$/i.test(photo)) {
                await openJsonParam(photo);
            } else {
                await openPhotoUrl(resolvePhotoParam(photo, null), {});
            }
        }
    }

    async function openProjectParam(value, photoParam) {
        var resolved = await resolveProjectUrlAsync(value);
        var manifest = resolved.manifest;
        var photoUrl = null;
        if (photoParam) {
            photoUrl = resolvePhotoParam(photoParam, dirUrl(resolved.url));
        }
        await openTourManifest(manifest, resolved.url, { photoUrl: photoUrl });
    }

    async function resolveProjectUrlAsync(value) {
        var candidates = [];
        var clean = String(value || '').replace(/\\/g, '/').replace(/^\/+/, '');
        if (state.libraryLoaded) {
            var matched = state.tours.find(function (tour) {
                return normalizeRelative(tour.dir) === clean
                    || normalizeRelative(tour.project) === clean
                    || sameUrl(tour.projectUrl, mediaOrAbsoluteUrl(value))
                    || tour.name === value || tour.id === value;
            });
            if (matched && matched.projectUrl) {
                candidates.push(matched.projectUrl);
            }
        }
        if (isAbsoluteUrl(value) || String(value).startsWith('/')) {
            if (/\.json$/i.test(value)) {
                candidates.push(absoluteUrl(value));
            } else {
                var base = absoluteUrl(value.endsWith('/') ? value : value + '/');
                candidates.push(new URL('tour.json', base).href);
                candidates.push(new URL('project.json', base).href);
            }
        } else if (state.libraryLoaded) {
            if (/\.json$/i.test(value)) {
                candidates.push(libraryMediaUrl(value));
            } else {
                candidates.push(libraryMediaUrl(clean.replace(/\/+$/, '') + '/tour.json'));
                candidates.push(libraryMediaUrl(clean.replace(/\/+$/, '') + '/project.json'));
            }
        } else {
            if (/\.json$/i.test(value)) {
                candidates.push(absoluteUrl(value));
            } else {
                var relativeBase = absoluteUrl(value.endsWith('/') ? value : value + '/');
                candidates.push(new URL('tour.json', relativeBase).href);
                candidates.push(new URL('project.json', relativeBase).href);
            }
        }
        candidates = dedupe(candidates);
        var lastError = null;
        for (var i = 0; i < candidates.length; i++) {
            try {
                var manifest = await fetchJson(candidates[i]);
                if (manifest) {
                    return { url: candidates[i], manifest: manifest };
                }
            } catch (error) {
                lastError = error;
            }
        }
        throw lastError || new Error('Файл проекта не найден: ' + value);
    }

    async function openJsonParam(value) {
        var jsonUrl = resolveJsonUrl(value);
        var data = await fetchJson(jsonUrl);
        if (isProjectManifest(data)) {
            await openTourManifest(data, jsonUrl, {});
            return;
        }
        var photoUrl = null;
        if (data && data.file) {
            photoUrl = new URL(String(data.file).replace(/\\/g, '/'), dirUrl(jsonUrl)).href;
        } else {
            var base = baseName(jsonUrl).replace(/\.json$/i, '');
            photoUrl = new URL(base + '.jpg', dirUrl(jsonUrl)).href;
        }
        var known = findPhotoByUrl(photoUrl);
        if (known) {
            photoUrl = known.url;
        }
        await openPhotoUrl(photoUrl, {
            metadata: data,
            jsonUrl: known ? known.jsonUrl : jsonUrl,
            yaw: data && data.yawCam,
            pitch: data && data.pitchCam
        });
    }

    function resolveJsonUrl(value) {
        var clean = String(value || '').replace(/\\/g, '/').replace(/^\/+/, '');
        if (state.libraryLoaded) {
            var photo = state.photos.find(function (item) {
                return sameUrl(item.jsonUrl, mediaOrAbsoluteUrl(value))
                    || normalizeRelative(item.jsonPath) === clean;
            });
            if (photo && photo.jsonUrl) {
                return photo.jsonUrl;
            }
            var tour = state.tours.find(function (item) {
                return normalizeRelative(item.project) === clean
                    || sameUrl(item.projectUrl, mediaOrAbsoluteUrl(value));
            });
            if (tour && tour.projectUrl) {
                return tour.projectUrl;
            }
            return libraryMediaUrl(value);
        }
        return absoluteUrl(value);
    }

    // =====================================================================
    // Открытие тура и панорамы
    // =====================================================================

    async function openTourEntry(tour) {
        if (!tour) {
            return;
        }
        var projectUrl = tour.projectUrl;
        if (!projectUrl) {
            showToast('У тура не указан файл проекта', true);
            return;
        }
        var manifest = null;
        try {
            manifest = await fetchJson(projectUrl);
        } catch (error) {
            manifest = null;
        }
        if (!manifest) {
            manifest = cleanProjectCopy(tour);
        }
        await openTourManifest(manifest, projectUrl, {});
    }

    async function openTourManifest(manifest, projectUrl, options) {
        options = options || {};
        projectUrl = absoluteUrl(projectUrl);
        var dir = dirUrl(projectUrl);
        var sceneList = Array.isArray(manifest.scenes) ? manifest.scenes : [];

        sceneList.forEach(function (scene) {
            if (!scene || !scene.file) {
                return;
            }
            var file = String(scene.file).replace(/\\/g, '/');
            var url = new URL(file, dir).href;
            var jsonUrl = scene.json
                ? new URL(String(scene.json).replace(/\\/g, '/'), dir).href
                : jsonUrlFor(url);
            if (!findPhotoByUrl(url)) {
                state.photos.push({
                    name: baseName(url),
                    path: file,
                    dir: dirLabelFromUrl(dir),
                    url: url,
                    jsonUrl: jsonUrl,
                    metadata: null,
                    _direct: true
                });
            }
        });

        var tourEntry = findTourByProjectUrl(projectUrl);
        if (!tourEntry) {
            tourEntry = {};
            state.tours.unshift(tourEntry);
        }
        Object.keys(manifest).forEach(function (key) {
            tourEntry[key] = manifest[key];
        });
        tourEntry.projectUrl = projectUrl;
        tourEntry.name = manifest.name || manifest.title || tourEntry.name
            || baseName(projectUrl);

        var startUrl = null;
        var startYaw;
        var startPitch;
        var startHfov;
        if (options.photoUrl) {
            startUrl = options.photoUrl;
        } else if (manifest.start && manifest.start.panorama) {
            startUrl = new URL(String(manifest.start.panorama).replace(/\\/g, '/'), dir).href;
            if (isFiniteNumber(manifest.start.yaw)) {
                startYaw = Number(manifest.start.yaw);
            }
            if (isFiniteNumber(manifest.start.pitch)) {
                startPitch = Number(manifest.start.pitch);
            }
            if (isFiniteNumber(manifest.start.hfov)) {
                startHfov = Number(manifest.start.hfov);
            }
        } else if (sceneList.length && sceneList[0].file) {
            startUrl = new URL(String(sceneList[0].file).replace(/\\/g, '/'), dir).href;
        } else {
            var first = state.photos.find(function (photo) {
                return sameUrl(dirUrl(photo.url), dir);
            });
            if (first) {
                startUrl = first.url;
            }
        }
        if (!startUrl) {
            throw new Error('В проекте не указана стартовая панорама');
        }

        state.currentTour = manifest;
        state.currentTourEntry = tourEntry;
        state.currentProjectUrl = projectUrl;
        state.currentTourDirUrl = dir;
        state.onlyTour = true;
        els.onlyTour.checked = true;
        state.urlLocked = true;
        setProjectOpen(false);

        await openPhotoUrl(startUrl, {
            yaw: startYaw,
            pitch: startPitch,
            hfov: startHfov,
            keepTour: true
        });
    }

    async function openPhotoUrl(url, options) {
        options = options || {};
        url = absoluteUrl(url);
        var token = ++state.loadToken;
        setLoading(true);
        showEmpty('');
        try {
            var photo = findPhotoByUrl(url);
            if (!photo) {
                photo = {
                    name: baseName(url),
                    path: baseName(url),
                    dir: dirLabelFromUrl(dirUrl(url)),
                    url: url,
                    jsonUrl: jsonUrlFor(url),
                    metadata: null,
                    _direct: true
                };
                state.photos.push(photo);
            }
            var jsonUrl = options.jsonUrl
                ? absoluteUrl(options.jsonUrl) : photo.jsonUrl;
            photo.jsonUrl = jsonUrl || jsonUrlFor(url);

            var metadata = options.metadata || null;
            if (!metadata) {
                try {
                    metadata = await fetchJson(photo.jsonUrl);
                } catch (error) {
                    metadata = photo.metadata || {};
                }
            }
            if (!metadata) {
                metadata = {};
            }
            if (token !== state.loadToken) {
                return;
            }
            photo.metadata = metadata;
            state.currentPhoto = photo;

            var photoDir = dirUrl(photo.url);
            if (!(options.keepTour && state.currentTour
                    && sameUrl(state.currentTourDirUrl, photoDir))) {
                var matchedTour = findTourByDir(photoDir);
                if (matchedTour) {
                    state.currentTour = matchedTour;
                    state.currentTourEntry = matchedTour;
                    state.currentProjectUrl = matchedTour.projectUrl;
                    state.currentTourDirUrl = photoDir;
                } else {
                    state.currentTour = null;
                    state.currentTourEntry = null;
                    state.currentProjectUrl = null;
                    state.currentTourDirUrl = null;
                }
            }

            var metadataDirectionYaw = metadata.yawCam;
            var metadataDirectionPitch = metadata.pitchCam;
            var yaw = isFiniteNumber(options.yaw)
                ? Number(options.yaw) : numberOr(metadataDirectionYaw, 0);
            var pitch = isFiniteNumber(options.pitch)
                ? Number(options.pitch) : numberOr(metadataDirectionPitch, 0);
            var hfov = isFiniteNumber(options.hfov) ? Number(options.hfov) : 100;
            createViewer(photo.url, metadata, yaw, pitch, hfov);
            setLoading(false);

            if (!state.urlLocked) {
                try {
                    var currentUrl = new URL(window.location.href);
                    currentUrl.searchParams.delete('project');
                    currentUrl.searchParams.delete('tour');
                    currentUrl.searchParams.delete('manifest');
                    currentUrl.searchParams.delete('json');
                    currentUrl.searchParams.delete('start');
                    currentUrl.searchParams.set('photo', photo.url);
                    window.history.replaceState(null, '',
                        currentUrl.pathname + currentUrl.search + currentUrl.hash);
                } catch (ignored) {
                }
            }

            if (state.editMode) {
                prepareNewHotspotForm();
            } else {
                resetHotspotForm();
            }
            renderAll();
        } catch (error) {
            setLoading(false);
            showToast('Не удалось открыть панораму: ' + describeError(error), true);
            showEmpty(describeError(error));
            throw error;
        }
    }

    function createViewer(imageUrl, metadata, yaw, pitch, hfov) {
        destroyViewer();
        var hotspots = Array.isArray(metadata.hotSpots) ? metadata.hotSpots : [];
        var config = {
            default: {
                firstScene: 'scene1'
            },
            scenes: {
                scene1: {
                    type: 'equirectangular',
                    panorama: imageUrl,
                    yaw: yaw,
                    pitch: pitch,
                    hfov: hfov,
                    autoLoad: true,
                    hotSpots: hotspots.map(function (hotspot) {
                        var targetUrl = resolveTargetUrl(hotspot, imageUrl);
                        var targetFile = targetLabel(hotspot);
                        return {
                            pitch: numberOr(hotspot.pitch, 0),
                            yaw: numberOr(hotspot.yaw, 0),
                            type: hotspot.type || 'scene',
                            text: hotspot.text || hotspot.name || ('→ ' + targetFile),
                            sceneId: 'scene1',
                            panorama_url: targetUrl,
                            panorama_file: targetFile,
                            targetUrl: targetUrl,
                            targetPitch: numberOr(hotspot.targetPitch, 0),
                            targetYaw: numberOr(hotspot.targetYaw, 0),
                            targetHfov: numberOr(hotspot.targetHfov, 100)
                        };
                    })
                }
            },
            showControls: true,
            showZoomCtrl: true,
            showFullscreenCtrl: true,
            compass: false,
            draggable: true,
            mouseZoom: true,
            doubleClickZoom: true,
            hotSpotDebug: false,
            onClickHotSpot: function (hs) {
                if (hs && hs.targetUrl) {
                    openPhotoUrl(hs.targetUrl, {
                        yaw: numberOr(hs.targetYaw, 0),
                        pitch: numberOr(hs.targetPitch, 0),
                        hfov: numberOr(hs.targetHfov, 100),
                        keepTour: true
                    });
                    return true;
                }
                return false;
            }
        };
        if (typeof window.pannellum === 'undefined') {
            throw new Error('Библиотека Pannellum не загрузилась');
        }
        state.viewer = window.pannellum.viewer('viewer', config);
    }

    function destroyViewer() {
        if (state.viewer) {
            try {
                state.viewer.destroy();
            } catch (ignored) {
            }
            state.viewer = null;
        }
        if (els.viewer) {
            els.viewer.innerHTML = '';
        }
    }

    // =====================================================================
    // Отрисовка
    // =====================================================================

    function renderAll() {
        renderTourList();
        renderFileList();
        updateCurrentUi();
        renderHotspots();
        if (state.projectOpen) {
            fillProjectForm();
        }
        syncButtons();
    }

    function renderTourList() {
        if (!els.tourList) {
            return;
        }
        var query = (state.search || '').trim().toLowerCase();
        var tours = state.tours.filter(function (tour) {
            if (!query) {
                return true;
            }
            return String(tour.name || tour.title || tour.id || '')
                .toLowerCase().indexOf(query) !== -1
                || String(tour.dir || '').toLowerCase().indexOf(query) !== -1;
        });
        els.tourList.innerHTML = '';
        if (!tours.length) {
            var empty = document.createElement('div');
            empty.className = 'empty-side';
            empty.textContent = state.libraryLoaded
                ? 'Туров пока нет.' : 'Список туров недоступен.';
            els.tourList.appendChild(empty);
            return;
        }
        tours.forEach(function (tour) {
            var button = document.createElement('button');
            button.type = 'button';
            button.className = 'file-item tour-item';
            var projectUrl = tourProjectUrl(tour);
            if (state.currentProjectUrl
                    && sameUrl(projectUrl, state.currentProjectUrl)) {
                button.classList.add('active');
            }
            var icon = document.createElement('span');
            icon.className = 'file-icon';
            icon.textContent = 'TUR';
            button.appendChild(icon);

            var text = document.createElement('span');
            text.className = 'file-text';
            var name = document.createElement('span');
            name.className = 'file-name';
            name.textContent = tour.name || tour.title || 'Тур';
            text.appendChild(name);
            var sub = document.createElement('span');
            sub.className = 'file-sub';
            var count = Array.isArray(tour.scenes) ? tour.scenes.length : 0;
            if (!count) {
                count = state.photos.filter(function (photo) {
                    return sameUrl(dirUrl(photo.url), dirOfTour(tour));
                }).length;
            }
            if (count) {
                appendText(sub, count + ' панорам');
            }
            var when = tour.createdAt || tour.updatedAt;
            if (when) {
                appendText(sub, formatDate(when));
            }
            if (tour.dir) {
                appendText(sub, tour.dir);
            }
            text.appendChild(sub);
            button.appendChild(text);
            button.title = tour.name || tour.title || '';
            button.addEventListener('click', function () {
                openTourEntry(tour).catch(function (error) {
                    showToast('Не удалось открыть тур: ' + describeError(error), true);
                });
            });
            els.tourList.appendChild(button);
        });
    }

    function renderFileList() {
        if (!els.fileList) {
            return;
        }
        var query = (state.search || '').trim().toLowerCase();
        var filterDir = state.onlyTour ? state.currentTourDirUrl : null;
        var photos = state.photos.filter(function (photo) {
            if (filterDir && !sameUrl(dirUrl(photo.url), filterDir)) {
                return false;
            }
            if (!query) {
                return true;
            }
            return String(photo.name || '').toLowerCase().indexOf(query) !== -1
                || String(photo.path || '').toLowerCase().indexOf(query) !== -1
                || String(photo.dir || '').toLowerCase().indexOf(query) !== -1;
        });
        els.fileList.innerHTML = '';
        if (!photos.length) {
            var empty = document.createElement('div');
            empty.className = 'empty-side';
            if (state.libraryLoaded) {
                empty.textContent = state.photos.length
                    ? 'Нет файлов по фильтру.' : 'Фото пока нет.';
            } else {
                empty.textContent = 'Список файлов недоступен. Можно открыть тур по ссылке.';
            }
            els.fileList.appendChild(empty);
            return;
        }
        photos.forEach(function (photo) {
            var button = document.createElement('button');
            button.type = 'button';
            button.className = 'file-item';
            if (state.currentPhoto && sameUrl(photo.url, state.currentPhoto.url)) {
                button.classList.add('active');
            }
            var icon = document.createElement('span');
            icon.className = 'file-icon';
            icon.textContent = '360';
            button.appendChild(icon);

            var text = document.createElement('span');
            text.className = 'file-text';
            var name = document.createElement('span');
            name.className = 'file-name';
            name.textContent = photo.name || baseName(photo.url);
            text.appendChild(name);
            var sub = document.createElement('span');
            sub.className = 'file-sub';
            if (photo.dir) {
                appendText(sub, photo.dir);
            }
            if (photo.metadata && photo.metadata.capturedAt) {
                appendText(sub, formatDate(photo.metadata.capturedAt));
            } else if (photo.mtime) {
                appendText(sub, formatDate(photo.mtime));
            }
            if (photo.metadata && photo.metadata.tour && photo.metadata.tour.index !== undefined) {
                appendText(sub, 'точка ' + (numberOr(photo.metadata.tour.index, 0) + 1));
            }
            text.appendChild(sub);
            button.appendChild(text);
            button.title = photo.path || photo.name || '';
            button.addEventListener('click', function () {
                openPhotoUrl(photo.url, {}).catch(function (error) {
                    showToast('Не удалось открыть панораму: ' + describeError(error), true);
                });
            });
            els.fileList.appendChild(button);
        });
    }

    function updateCurrentUi() {
        var photo = state.currentPhoto;
        if (photo) {
            els.currentTitle.textContent = photo.name || baseName(photo.url);
        } else {
            els.currentTitle.textContent = 'Панорамные туры';
        }
        var parts = [];
        if (state.currentTour) {
            parts.push('Тур: ' + (state.currentTour.name || state.currentTour.title || ''));
        }
        if (photo) {
            var dir = dirLabelFromUrl(dirUrl(photo.url));
            if (dir) {
                parts.push(dir);
            }
            var when = photo.metadata && photo.metadata.capturedAt;
            if (when) {
                parts.push(formatDate(when));
            } else if (photo.mtime) {
                parts.push(formatDate(photo.mtime));
            }
        }
        els.currentSub.textContent = parts.join(' · ');
    }

    function renderHotspots() {
        if (!els.hotspotList) {
            return;
        }
        var photo = state.currentPhoto;
        var hotspots = photo && photo.metadata && Array.isArray(photo.metadata.hotSpots)
            ? photo.metadata.hotSpots : [];
        els.hotspotList.innerHTML = '';
        if (!hotspots.length) {
            var empty = document.createElement('div');
            empty.className = 'hotspot-empty';
            empty.textContent = 'У этой панорамы пока нет точек перехода.';
            els.hotspotList.appendChild(empty);
            return;
        }
        hotspots.forEach(function (hotspot, index) {
            if (!hotspot) {
                return;
            }
            var row = document.createElement('div');
            row.className = 'hotspot-item';
            var info = document.createElement('div');
            info.className = 'hotspot-info';
            var target = document.createElement('span');
            target.className = 'target';
            target.textContent = '→ ' + (targetLabel(hotspot) || 'точка');
            var coords = document.createElement('span');
            coords.className = 'coords';
            coords.textContent = 'вид ' + formatDegrees(hotspot.yaw) + '° / '
                + formatDegrees(hotspot.pitch) + '° → цель '
                + formatDegrees(hotspot.targetYaw) + '° / '
                + formatDegrees(hotspot.targetPitch) + '°';
            info.appendChild(target);
            info.appendChild(coords);
            row.appendChild(info);

            var buttons = document.createElement('span');
            buttons.className = 'hotspot-buttons';
            var edit = document.createElement('button');
            edit.type = 'button';
            edit.textContent = 'Изменить';
            edit.addEventListener('click', function () {
                openEditHotspot(index);
            });
            var remove = document.createElement('button');
            remove.type = 'button';
            remove.textContent = 'Удалить';
            remove.addEventListener('click', function () {
                removeHotspot(index);
            });
            buttons.appendChild(edit);
            buttons.appendChild(remove);
            row.appendChild(buttons);
            els.hotspotList.appendChild(row);
        });
    }

    function syncButtons() {
        if (!els.editToggle) {
            return;
        }
        els.editToggle.disabled = state.busy || !state.currentPhoto;
        els.projectToggle.disabled = state.busy || !state.currentTour;
        els.refreshButton.disabled = state.busy;
        els.addHotspot.disabled = state.busy || !state.currentPhoto
            || !els.targetSelect.value;
        els.takeCurrentView.disabled = state.busy || !state.currentPhoto;
        els.saveProject.disabled = state.busy || !state.currentTour;
    }

    // =====================================================================
    // Редактор точек
    // =====================================================================

    function setEditMode(enabled) {
        if (enabled && !state.currentPhoto) {
            showToast('Сначала откройте панораму.', true);
            return;
        }
        state.editMode = Boolean(enabled) && Boolean(state.currentPhoto);
        els.editPanel.classList.toggle('hidden', !state.editMode);
        els.editToggle.textContent = state.editMode ? 'Готово' : 'Редактировать точки';
        if (state.editMode) {
            setProjectOpen(false);
            prepareNewHotspotForm();
        }
        syncButtons();
    }

    function setProjectOpen(enabled) {
        if (enabled && !state.currentTour) {
            showToast('Параметры доступны только для открытого тура.', true);
            return;
        }
        state.projectOpen = Boolean(enabled) && Boolean(state.currentTour);
        els.projectPanel.classList.toggle('hidden', !state.projectOpen);
        if (state.projectOpen) {
            if (state.editMode) {
                state.editMode = false;
                els.editPanel.classList.add('hidden');
                els.editToggle.textContent = 'Редактировать точки';
            }
            fillProjectForm();
        }
        syncButtons();
    }

    function prepareNewHotspotForm() {
        state.editingIndex = -1;
        if (els.addHotspot) {
            els.addHotspot.textContent = 'Добавить точку';
        }
        if (els.hotspotName) {
            els.hotspotName.value = '';
        }
        if (els.hotspotText) {
            els.hotspotText.value = 'Точка перехода';
        }
        fillTargetOptions(null);
        takeCurrentViewIntoForm();
        fillTargetAnglesFromSelection();
        renderHotspots();
    }

    function fillTargetOptions(selectedUrl) {
        if (!els.targetSelect) {
            return;
        }
        var current = state.currentPhoto;
        els.targetSelect.innerHTML = '';
        if (!current) {
            els.targetSelect.disabled = true;
            syncButtons();
            return;
        }
        var currentDir = dirUrl(current.url);
        var currentName = baseName(current.url);
        var candidates = state.photos.filter(function (photo) {
            return sameUrl(dirUrl(photo.url), currentDir)
                && !sameUrl(photo.url, current.url)
                && baseName(photo.url) !== currentName;
        });
        candidates.sort(function (left, right) {
            return String(left.name || baseName(left.url))
                .localeCompare(String(right.name || baseName(right.url)));
        });
        if (!candidates.length) {
            var option = document.createElement('option');
            option.value = '';
            option.textContent = 'В этом каталоге нет других панорам';
            els.targetSelect.appendChild(option);
            els.targetSelect.disabled = true;
            syncButtons();
            return;
        }
        candidates.forEach(function (photo) {
            var option = document.createElement('option');
            option.value = photo.url;
            option.textContent = photo.name || baseName(photo.url);
            els.targetSelect.appendChild(option);
        });
        els.targetSelect.disabled = false;
        if (selectedUrl) {
            els.targetSelect.value = selectedUrl;
        }
        if (!els.targetSelect.value) {
            els.targetSelect.value = candidates[0].url;
        }
        syncButtons();
    }

    function fillTargetAnglesFromSelection() {
        if (!els.targetSelect || !els.targetSelect.value) {
            return;
        }
        var targetUrl = els.targetSelect.value;
        var target = findPhotoByUrl(targetUrl);
        if (!target) {
            return;
        }
        if (target.metadata) {
            applyTargetAngles(target.metadata, targetUrl, true);
        } else if (target.jsonUrl) {
            fetchJson(target.jsonUrl).then(function (metadata) {
                target.metadata = metadata || {};
                if (els.targetSelect.value === targetUrl
                        && state.editingIndex < 0) {
                    applyTargetAngles(target.metadata, targetUrl, true);
                }
            }).catch(function (ignored) {
            });
        }
    }

    function applyTargetAngles(metadata, targetUrl, onlyTargetPart) {
        if (!metadata) {
            return;
        }
        if (!onlyTargetPart && targetUrl !== els.targetSelect.value) {
            return;
        }
        if (targetUrl !== els.targetSelect.value) {
            return;
        }
        els.targetYaw.value = formatInput(numberOr(metadata.yawCam, 0));
        els.targetPitch.value = formatInput(numberOr(metadata.pitchCam, 0));
    }

    function takeCurrentViewIntoForm() {
        if (!state.viewer || !els.hotspotYaw || !els.hotspotPitch) {
            return;
        }
        try {
            els.hotspotYaw.value = formatInput(state.viewer.getYaw());
            els.hotspotPitch.value = formatInput(state.viewer.getPitch());
        } catch (ignored) {
        }
    }

    function openEditHotspot(index) {
        var photo = state.currentPhoto;
        var hotspots = photo && photo.metadata && Array.isArray(photo.metadata.hotSpots)
            ? photo.metadata.hotSpots : [];
        var hotspot = hotspots[index];
        if (!hotspot) {
            return;
        }
        if (!state.editMode) {
            setEditMode(true);
        }
        state.editingIndex = index;
        if (els.addHotspot) {
            els.addHotspot.textContent = 'Сохранить изменения';
        }
        if (els.hotspotName) {
            els.hotspotName.value = hotspot.name || '';
        }
        if (els.hotspotText) {
            els.hotspotText.value = hotspot.text || '';
        }
        els.hotspotYaw.value = formatInput(numberOr(hotspot.yaw, 0));
        els.hotspotPitch.value = formatInput(numberOr(hotspot.pitch, 0));
        els.targetYaw.value = formatInput(numberOr(hotspot.targetYaw, 0));
        els.targetPitch.value = formatInput(numberOr(hotspot.targetPitch, 0));

        var targetUrl = resolveTargetUrl(hotspot, photo.url);
        var targetPhoto = findPhotoByUrl(targetUrl);
        fillTargetOptions(targetPhoto ? targetPhoto.url : null);
        if (targetPhoto) {
            els.targetSelect.value = targetPhoto.url;
        }
        renderHotspots();
    }

    function resetHotspotForm() {
        state.editingIndex = -1;
        if (els.addHotspot) {
            els.addHotspot.textContent = 'Добавить точку';
        }
    }

    async function saveHotspotFromForm() {
        if (state.busy) {
            return;
        }
        var photo = state.currentPhoto;
        if (!photo) {
            showToast('Сначала откройте панораму.', true);
            return;
        }
        var targetUrl = els.targetSelect.value;
        var target = findPhotoByUrl(targetUrl);
        if (!target) {
            showToast('Выберите целевую панораму в этом же каталоге.', true);
            return;
        }
        var currentDir = dirUrl(photo.url);
        if (!sameUrl(dirUrl(target.url), currentDir)) {
            showToast('Переход можно создать только внутри одного каталога.', true);
            return;
        }
        var targetName = baseName(target.url);
        var metadata = cloneJson(photo.metadata || {});
        if (!Array.isArray(metadata.hotSpots)) {
            metadata.hotSpots = [];
        }
        var item = {
            name: (els.hotspotName.value || '').trim() || ('Переход к ' + targetName),
            type: 'scene',
            text: (els.hotspotText.value || '').trim() || 'Точка перехода',
            pitch: numberOr(parseFloat(els.hotspotPitch.value), 0),
            yaw: numberOr(parseFloat(els.hotspotYaw.value), 0),
            targetPitch: numberOr(parseFloat(els.targetPitch.value), 0),
            targetYaw: numberOr(parseFloat(els.targetYaw.value), 0),
            panorama_url: targetName,
            panorama_file: targetName,
            manual: true
        };
        if (state.editingIndex >= 0
                && state.editingIndex < metadata.hotSpots.length) {
            var existing = metadata.hotSpots[state.editingIndex] || {};
            item.id = existing.id || Date.now();
            item.createdAt = existing.createdAt || new Date().toISOString();
            metadata.hotSpots[state.editingIndex] = Object.assign({}, existing, item);
        } else {
            item.id = Date.now();
            item.createdAt = new Date().toISOString();
            metadata.hotSpots.push(item);
        }

        state.busy = true;
        syncButtons();
        var view = getCurrentView();
        try {
            var result = await savePhotoMetadata(photo, metadata);
            photo.metadata = metadata;
            await openPhotoUrl(photo.url, {
                metadata: metadata,
                jsonUrl: photo.jsonUrl,
                yaw: view.yaw,
                pitch: view.pitch,
                hfov: view.hfov,
                keepTour: true
            });
            if (result.saved) {
                showToast('Переход сохранён.');
            } else {
                showToast('Сервер не поддерживает запись: JSON скачан отдельным файлом.', true);
            }
        } catch (error) {
            showToast('Не удалось сохранить переход: ' + describeError(error), true);
        } finally {
            state.busy = false;
            syncButtons();
        }
    }

    async function removeHotspot(index) {
        if (state.busy) {
            return;
        }
        var photo = state.currentPhoto;
        var hotspots = photo && photo.metadata && Array.isArray(photo.metadata.hotSpots)
            ? photo.metadata.hotSpots : [];
        var hotspot = hotspots[index];
        if (!hotspot) {
            return;
        }
        var targetUrl = resolveTargetUrl(hotspot, photo.url);
        var target = findPhotoByUrl(targetUrl);
        var targetName = targetLabel(hotspot);
        if (!window.confirm('Удалить переход' + (targetName ? ' к ' + targetName : '')
                + '?')) {
            return;
        }
        var metadata = cloneJson(photo.metadata || {});
        metadata.hotSpots = hotspots.filter(function (item, itemIndex) {
            return itemIndex !== index;
        });
        state.busy = true;
        syncButtons();
        try {
            await savePhotoMetadata(photo, metadata);
            photo.metadata = metadata;
            if (target && target.jsonUrl) {
                try {
                    var targetMetadata = await fetchJson(target.jsonUrl);
                    if (targetMetadata && Array.isArray(targetMetadata.hotSpots)) {
                        var before = targetMetadata.hotSpots.length;
                        targetMetadata.hotSpots = targetMetadata.hotSpots.filter(function (item) {
                            return !sameUrl(resolveTargetUrl(item, target.url), photo.url);
                        });
                        if (targetMetadata.hotSpots.length !== before) {
                            await savePhotoMetadata(target, targetMetadata);
                            target.metadata = targetMetadata;
                        }
                    }
                } catch (error) {
                    showToast('Обратный переход не удалён: ' + describeError(error), true);
                }
            }
            var view = getCurrentView();
            await openPhotoUrl(photo.url, {
                metadata: metadata,
                jsonUrl: photo.jsonUrl,
                yaw: view.yaw,
                pitch: view.pitch,
                hfov: view.hfov,
                keepTour: true
            });
            showToast('Переход удалён.');
        } catch (error) {
            showToast('Не удалось удалить переход: ' + describeError(error), true);
        } finally {
            state.busy = false;
            syncButtons();
        }
    }

    function getCurrentView() {
        if (state.viewer) {
            try {
                return {
                    yaw: state.viewer.getYaw(),
                    pitch: state.viewer.getPitch(),
                    hfov: state.viewer.getHfov()
                };
            } catch (ignored) {
            }
        }
        return { yaw: 0, pitch: 0, hfov: 100 };
    }

    // =====================================================================
    // Параметры тура
    // =====================================================================

    function fillProjectForm() {
        if (!state.currentTour) {
            return;
        }
        var tour = state.currentTour;
        els.projectName.value = tour.name || tour.title || '';
        els.projectDescription.value = tour.description || tour.comment || '';
        els.projectInfo.textContent = state.currentProjectUrl
            ? 'Файл проекта: ' + state.currentProjectUrl : '';
        fillProjectStartOptions();
        var start = tour.start || {};
        els.projectStartYaw.value = formatInput(numberOr(start.yaw, 0));
        els.projectStartPitch.value = formatInput(numberOr(start.pitch, 0));
    }

    function fillProjectStartOptions() {
        if (!els.projectStart) {
            return;
        }
        var dir = state.currentTourDirUrl;
        var candidates = state.photos.filter(function (photo) {
            return !dir || sameUrl(dirUrl(photo.url), dir);
        });
        candidates.sort(function (left, right) {
            return String(left.name || '').localeCompare(String(right.name || ''));
        });
        els.projectStart.innerHTML = '';
        candidates.forEach(function (photo) {
            var option = document.createElement('option');
            option.value = photo.url;
            option.textContent = photo.name || baseName(photo.url);
            els.projectStart.appendChild(option);
        });
        var start = state.currentTour && state.currentTour.start
            ? state.currentTour.start : {};
        if (start.panorama) {
            var wanted = baseName(start.panorama);
            var match = candidates.find(function (photo) {
                return (photo.name || baseName(photo.url)) === wanted;
            });
            if (match) {
                els.projectStart.value = match.url;
            }
        } else if (state.currentPhoto) {
            var current = candidates.find(function (photo) {
                return sameUrl(photo.url, state.currentPhoto.url);
            });
            if (current) {
                els.projectStart.value = current.url;
            }
        }
    }

    function fillProjectStartAngles() {
        if (!els.projectStart || !els.projectStart.value) {
            return;
        }
        var url = els.projectStart.value;
        var photo = findPhotoByUrl(url);
        if (!photo) {
            return;
        }
        if (photo.metadata) {
            els.projectStartYaw.value = formatInput(numberOr(photo.metadata.yawCam, 0));
            els.projectStartPitch.value = formatInput(numberOr(photo.metadata.pitchCam, 0));
        } else if (photo.jsonUrl) {
            fetchJson(photo.jsonUrl).then(function (metadata) {
                photo.metadata = metadata || {};
                if (els.projectStart.value === url) {
                    els.projectStartYaw.value = formatInput(
                        numberOr(photo.metadata.yawCam, 0));
                    els.projectStartPitch.value = formatInput(
                        numberOr(photo.metadata.pitchCam, 0));
                }
            }).catch(function (ignored) {
            });
        }
    }

    async function saveProject() {
        if (state.busy || !state.currentTour || !state.currentProjectUrl) {
            return;
        }
        var manifest = cleanProjectCopy(state.currentTour);
        var name = (els.projectName.value || '').trim();
        if (!name) {
            name = manifest.name || manifest.title || 'Тур';
        }
        var description = (els.projectDescription.value || '').trim();
        manifest.id = manifest.id || 'tour_' + Date.now();
        manifest.type = manifest.type || 'panorama_tour';
        manifest.version = manifest.version || 1;
        manifest.name = name;
        manifest.title = name;
        manifest.description = description;
        manifest.comment = description;
        manifest.createdAt = manifest.createdAt || new Date().toISOString();
        manifest.updatedAt = new Date().toISOString();
        var startName = baseName(els.projectStart.value);
        if (startName) {
            manifest.start = {
                panorama: startName,
                pitch: numberOr(parseFloat(els.projectStartPitch.value), 0),
                yaw: numberOr(parseFloat(els.projectStartYaw.value), 0),
                hfov: numberOr(manifest.start && manifest.start.hfov, 100)
            };
        }
        state.busy = true;
        syncButtons();
        try {
            var result = await saveJsonWithFallback(state.currentProjectUrl,
                manifest, 'tour.json');
            state.currentTour = manifest;
            var entry = findTourByProjectUrl(state.currentProjectUrl);
            if (entry) {
                Object.keys(manifest).forEach(function (key) {
                    entry[key] = manifest[key];
                });
                entry.projectUrl = state.currentProjectUrl;
                entry.projectMtime = Date.now();
            }
            fillProjectForm();
            renderTourList();
            if (result.saved) {
                showToast('Параметры тура сохранены.');
            } else {
                showToast('Сервер не поддерживает запись: tour.json скачан.', true);
            }
        } catch (error) {
            showToast('Не удалось сохранить параметры: ' + describeError(error), true);
        } finally {
            state.busy = false;
            syncButtons();
        }
    }

    // =====================================================================
    // Сохранение JSON
    // =====================================================================

    async function savePhotoMetadata(photo, metadata) {
        var jsonUrl = photo.jsonUrl || jsonUrlFor(photo.url);
        metadata.file = metadata.file || baseName(photo.url);
        metadata.updatedAt = new Date().toISOString();
        return saveJsonWithFallback(jsonUrl, metadata, baseName(jsonUrl));
    }

    async function saveJsonWithFallback(url, object, downloadName) {
        var target = absoluteUrl(url);
        var text = JSON.stringify(object, null, 2);
        try {
            var response = await fetch(target, {
                method: 'PUT',
                headers: { 'Content-Type': 'application/json' },
                body: text
            });
            if (!response.ok) {
                throw new Error('HTTP ' + response.status);
            }
            return { saved: true };
        } catch (error) {
            downloadText(text, downloadName || baseName(url) || 'panorama.json');
            return { saved: false, error: error };
        }
    }

    function downloadText(text, fileName) {
        try {
            var blob = new Blob([text], { type: 'application/json' });
            var url = URL.createObjectURL(blob);
            var link = document.createElement('a');
            link.href = url;
            link.download = fileName;
            document.body.appendChild(link);
            link.click();
            document.body.removeChild(link);
            window.setTimeout(function () {
                URL.revokeObjectURL(url);
            }, 1000);
        } catch (ignored) {
        }
    }

    // =====================================================================
    // Вспомогательные функции
    // =====================================================================

    function resolveTargetUrl(hotspot, currentUrl) {
        if (!hotspot) {
            return '';
        }
        var rawUrl = hotspot.panorama_url || '';
        var file = hotspot.panorama_file || '';
        if (rawUrl) {
            if (isOnlyFileName(rawUrl)) {
                return new URL(rawUrl, dirUrl(currentUrl)).href;
            }
            return new URL(rawUrl, window.location.href).href;
        }
        if (file) {
            if (isOnlyFileName(file)) {
                return new URL(file, dirUrl(currentUrl)).href;
            }
            return new URL(file, window.location.href).href;
        }
        return '';
    }

    function targetLabel(hotspot) {
        if (!hotspot) {
            return '';
        }
        if (hotspot.panorama_file) {
            return baseName(hotspot.panorama_file);
        }
        if (hotspot.panorama_url) {
            return baseName(hotspot.panorama_url);
        }
        return '';
    }

    function isOnlyFileName(value) {
        return typeof value === 'string' && value.length > 0
            && !/^[a-zA-Z][a-zA-Z0-9+.-]*:/.test(value)
            && !value.startsWith('//')
            && value.indexOf('/') < 0
            && value.indexOf('\\') < 0;
    }

    function isAbsoluteUrl(value) {
        return /^[a-zA-Z][a-zA-Z0-9+.-]*:/.test(String(value || ''))
            || String(value || '').startsWith('//');
    }

    function normalizeRelative(value) {
        return String(value || '').replace(/\\/g, '/').replace(/^\/+/, '');
    }

    function absoluteUrl(value) {
        try {
            var url = new URL(value, window.location.href);
            url.username = '';
            url.password = '';
            return url.href;
        } catch (error) {
            return String(value || '');
        }
    }

    function libraryMediaUrl(value) {
        if (!value) {
            return '';
        }
        if (isAbsoluteUrl(value) || String(value).startsWith('/')) {
            return absoluteUrl(value);
        }
        if (state.libraryLoaded) {
            var base = new URL(state.libraryBase || '/files/', window.location.href);
            if (!base.pathname.endsWith('/')) {
                base = new URL(base.href + '/');
            }
            return absoluteUrl(new URL(value, base).href);
        }
        return absoluteUrl(value);
    }

    function mediaOrAbsoluteUrl(value) {
        if (!value) {
            return '';
        }
        if (isAbsoluteUrl(value) || String(value).startsWith('/')) {
            return absoluteUrl(value);
        }
        return libraryMediaUrl(value);
    }

    function resolvePhotoParam(value, projectDirUrl) {
        var clean = normalizeRelative(value);
        if (state.libraryLoaded) {
            var photo = state.photos.find(function (item) {
                return normalizeRelative(item.path) === clean
                    || item.name === value
                    || (normalizeRelative(item.dir) + '/' + item.name) === clean
                    || sameUrl(item.url, mediaOrAbsoluteUrl(value));
            });
            if (photo) {
                return photo.url;
            }
        }
        if (projectDirUrl && isOnlyFileName(String(value))) {
            return new URL(String(value), projectDirUrl).href;
        }
        if (state.libraryLoaded) {
            return libraryMediaUrl(value);
        }
        return absoluteUrl(value);
    }

    function dirUrl(value) {
        try {
            var url = new URL(value, window.location.href).href;
            var cut = url.lastIndexOf('/');
            return cut >= 0 ? url.substring(0, cut + 1) : url;
        } catch (error) {
            return '';
        }
    }

    function dirLabelFromUrl(value) {
        try {
            var path = new URL(value, window.location.href).pathname;
            var parts = path.split('/').filter(Boolean);
            if (parts.length < 2) {
                return '';
            }
            return decodeURIComponent(parts[parts.length - 2]);
        } catch (error) {
            return '';
        }
    }

    function baseName(value) {
        if (!value) {
            return '';
        }
        try {
            var url = new URL(value, window.location.href);
            var part = url.pathname.substring(url.pathname.lastIndexOf('/') + 1);
            return decodeURIComponent(part);
        } catch (error) {
            var text = String(value).replace(/\\/g, '/');
            return text.substring(text.lastIndexOf('/') + 1);
        }
    }

    function jsonUrlFor(imageUrl) {
        try {
            var url = new URL(absoluteUrl(imageUrl));
            url.pathname = url.pathname.replace(/\.[^./]+$/, '.json');
            return url.href;
        } catch (error) {
            return String(imageUrl || '').replace(/\.[^./]+$/, '.json');
        }
    }

    function sameUrl(left, right) {
        if (!left || !right) {
            return false;
        }
        try {
            return new URL(left, window.location.href).href
                === new URL(right, window.location.href).href;
        } catch (error) {
            return String(left) === String(right);
        }
    }

    function findPhotoByUrl(url) {
        if (!url) {
            return null;
        }
        var target = absoluteUrl(url);
        for (var i = 0; i < state.photos.length; i++) {
            if (sameUrl(state.photos[i].url, target)) {
                return state.photos[i];
            }
        }
        return null;
    }

    function findTourByProjectUrl(projectUrl) {
        if (!projectUrl) {
            return null;
        }
        for (var i = 0; i < state.tours.length; i++) {
            if (sameUrl(tourProjectUrl(state.tours[i]), projectUrl)) {
                return state.tours[i];
            }
        }
        return null;
    }

    function findTourByDir(dir) {
        if (!dirLabelFromUrl(dir)) {
            return null;
        }
        for (var i = 0; i < state.tours.length; i++) {
            var projectUrl = tourProjectUrl(state.tours[i]);
            if (projectUrl && sameUrl(dirUrl(projectUrl), dir)) {
                return state.tours[i];
            }
        }
        return null;
    }

    function tourProjectUrl(tour) {
        if (!tour) {
            return '';
        }
        if (tour.projectUrl) {
            return absoluteUrl(tour.projectUrl);
        }
        if (tour.project) {
            return libraryMediaUrl(tour.project);
        }
        return '';
    }

    function dirOfTour(tour) {
        var projectUrl = tourProjectUrl(tour);
        return projectUrl ? dirUrl(projectUrl) : '';
    }

    function cleanProjectCopy(manifest) {
        var copy = cloneJson(manifest || {});
        delete copy.dir;
        delete copy.project;
        delete copy.projectUrl;
        delete copy.projectMtime;
        delete copy._direct;
        return copy;
    }

    function isProjectManifest(data) {
        return Boolean(data) && (data.type === 'panorama_tour' || data.type === 'tour'
            || (data.start && data.start.panorama)
            || (Array.isArray(data.scenes) && data.scenes.length > 0
                && !Array.isArray(data.hotSpots)));
    }

    async function fetchJson(url) {
        var target = absoluteUrl(url);
        var response = await fetch(target, { cache: 'no-store' });
        if (!response.ok) {
            throw new Error('HTTP ' + response.status + ': ' + target);
        }
        return response.json();
    }

    function dedupe(values) {
        return values.filter(function (value, index) {
            return value && values.indexOf(value) === index;
        });
    }

    function appendText(parent, value) {
        if (value === undefined || value === null || value === '') {
            return;
        }
        var span = document.createElement('span');
        span.textContent = String(value);
        parent.appendChild(span);
    }

    function cloneJson(value) {
        return JSON.parse(JSON.stringify(value || {}));
    }

    function timestampOf(value) {
        if (!value) {
            return 0;
        }
        var parsed = new Date(value).getTime();
        return Number.isFinite(parsed) ? parsed : 0;
    }

    function numberOr(value, fallback) {
        var number = Number(value);
        return Number.isFinite(number) ? number : fallback;
    }

    function isFiniteNumber(value) {
        return value !== undefined && value !== null && Number.isFinite(Number(value));
    }

    function formatInput(value) {
        return String(Math.round(numberOr(value, 0) * 100) / 100);
    }

    function formatDegrees(value) {
        return numberOr(value, 0).toFixed(1);
    }

    function formatDate(value) {
        if (!value) {
            return '';
        }
        var date = value instanceof Date ? value : new Date(value);
        if (isNaN(date.getTime())) {
            return String(value);
        }
        return date.toLocaleString('ru-RU', {
            day: '2-digit',
            month: '2-digit',
            year: '2-digit',
            hour: '2-digit',
            minute: '2-digit'
        });
    }

    function describeError(error) {
        if (!error) {
            return 'неизвестная ошибка';
        }
        return error.message || String(error);
    }

    function setLoading(visible) {
        if (els.loading) {
            els.loading.classList.toggle('hidden', !visible);
        }
    }

    function setLibraryStatus(text) {
        if (els.libraryStatus) {
            els.libraryStatus.textContent = text || '';
        }
    }

    function showEmpty(message) {
        if (!els.empty) {
            return;
        }
        if (!message) {
            els.empty.classList.add('hidden');
            els.empty.textContent = '';
            return;
        }
        els.empty.textContent = message;
        els.empty.classList.remove('hidden');
    }

    function showToast(message, error) {
        if (!els.toast) {
            return;
        }
        els.toast.textContent = message;
        els.toast.classList.toggle('error', Boolean(error));
        els.toast.classList.remove('hidden');
        window.clearTimeout(state.toastTimer);
        state.toastTimer = window.setTimeout(function () {
            els.toast.classList.add('hidden');
        }, 4600);
    }
})();
