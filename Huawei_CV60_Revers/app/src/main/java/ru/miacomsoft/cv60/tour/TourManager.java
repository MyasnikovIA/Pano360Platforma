package ru.miacomsoft.cv60.tour;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

import ru.miacomsoft.cv60.AppSettings;
import ru.miacomsoft.cv60.sensors.MetadataStore;
import ru.miacomsoft.cv60.sensors.PanoMetadata;
import ru.miacomsoft.cv60.sensors.PoseSnapshot;

/**
 * Automatic panoramic tour builder.
 *
 * <p>Every photo in a tour gets a Pano360-compatible sidecar JSON and XMP.
 * When a new photo is captured, the previous photo receives a hotspot to the
 * new one and the new photo receives a hotspot back.  Directions come from
 * GPS when both photos have a true-north fix, otherwise from step/heading dead
 * reckoning.  Hotspots are placed below the horizon (-25 degrees) so they
 * appear "on the floor".</p>
 */
public final class TourManager {
    private static final double TRANSITION_PITCH_DEG = -25.0;
    private static final String MANIFEST_NAME = "tour.json";
    private static final String TOUR_NAME_PATTERN = "yyyy-MM-dd_HH-mm-ss";

    private final File mediaDirectory;
    private final AppSettings settings;
    private final JSONArray manifestScenes = new JSONArray();
    private final JSONArray manifestLinks = new JSONArray();

    private String mediaBaseUrl = "";
    private boolean active;
    private String tourId;
    private String tourName;
    private String description = "";
    private File tourDirectory;
    private String startFile = "";
    private double startPitch;
    private double startYaw;
    private double startHfov = 100.0;
    private int index = -1;
    private File lastJpeg;
    private PoseSnapshot lastPose;
    private long manifestCreatedAt;
    private long lastHotspotId;

    public TourManager(File mediaDirectory, AppSettings settings) {
        this.mediaDirectory = mediaDirectory;
        this.settings = settings;
    }

    public void setMediaBaseUrl(String mediaBaseUrl) {
        if (mediaBaseUrl == null) {
            this.mediaBaseUrl = "";
            return;
        }
        this.mediaBaseUrl = mediaBaseUrl.endsWith("/") ? mediaBaseUrl : mediaBaseUrl + "/";
    }

    public boolean isActive() {
        return active;
    }

    public String getTourId() {
        return tourId;
    }

    public int getIndex() {
        return index;
    }

    public static String defaultTourName() {
        return new SimpleDateFormat(TOUR_NAME_PATTERN, Locale.US).format(new Date());
    }

    public void startTour() throws IOException, JSONException {
        startTour(defaultTourName());
    }

    /**
     * Начинает тур в подкаталоге основного выбранного каталога. Все снимки
     * тура и их JSON-метаданные далее пишутся в этот подкаталог.
     */
    public synchronized void startTour(String requestedName)
            throws IOException, JSONException {
        String displayName = requestedName == null ? "" : requestedName.trim();
        if (displayName.isEmpty()) {
            displayName = defaultTourName();
        }
        File directory = uniqueDirectory(mediaDirectory, sanitizeDirectoryName(displayName));
        if (!directory.exists() && !directory.mkdirs()) {
            throw new IOException("Не удалось создать каталог тура: "
                    + directory.getAbsolutePath());
        }
        tourDirectory = directory;
        tourName = displayName;
        tourId = "tour_" + System.currentTimeMillis();
        index = -1;
        lastJpeg = null;
        lastPose = null;
        manifestCreatedAt = System.currentTimeMillis();
        startFile = "";
        startPitch = 0.0;
        startYaw = 0.0;
        startHfov = 100.0;
        removeJsonArray(manifestScenes);
        removeJsonArray(manifestLinks);
        active = true;
        writeManifest();
    }

    public void stopTour() {
        active = false;
        lastJpeg = null;
        lastPose = null;
        try {
            writeManifest();
        } catch (Exception ignored) {
        }
    }

    public File getTourDirectory() {
        return tourDirectory;
    }

    public String getTourName() {
        return tourName;
    }

    /**
     * Adds the current photo to the active tour and creates the automated
     * hotspot links.
     */
    public synchronized void onPhotoCaptured(File jpeg, PoseSnapshot currentPose)
            throws IOException, JSONException {
        if (!active || jpeg == null || currentPose == null) {
            return;
        }
        int currentIndex = index + 1;
        int previousIndex = index;

        File currentJsonFile = MetadataStore.jsonFileFor(jpeg);
        JSONObject current = MetadataStore.readJson(currentJsonFile);
        if (lastJpeg == null) {
            startFile = jpeg.getName();
            startPitch = current.optDouble("pitchCam", 0.0);
            startYaw = current.optDouble("yawCam", 0.0);
            startHfov = 100.0;
            JSONObject tour = getOrCreateTour(current);
            tour.put("id", tourId);
            tour.put("index", currentIndex);
            tour.put("previous", JSONObject.NULL);
            tour.put("next", JSONObject.NULL);
            tour.put("auto", true);
            current.put("tour", tour);
            MetadataStore.writePhoto(jpeg, currentJsonFile, current);
            addManifestScene(current, currentIndex);
            index = currentIndex;
            lastJpeg = jpeg;
            lastPose = currentPose;
            writeManifest();
            return;
        }

        File previousJsonFile = MetadataStore.jsonFileFor(lastJpeg);
        JSONObject previous = MetadataStore.readJson(previousJsonFile);
        Transition transition = computeTransition(lastPose, currentPose);
        String sourceName = lastJpeg.getName();
        String targetName = jpeg.getName();
        double sourceYaw = PoseSnapshot.normalizeDeg(
                transition.bearingDeg - transition.headingSource
                        - settings.panoramaYawOffsetDeg);
        double targetYaw = PoseSnapshot.normalizeDeg(
                transition.bearingDeg + 180.0 - transition.headingTarget
                        - settings.panoramaYawOffsetDeg);

        addHotspot(previous, targetName, sourceYaw,
                current.optDouble("yawCam", 0.0), current.optDouble("pitchCam", 0.0));
        addHotspot(current, sourceName, targetYaw,
                previous.optDouble("yawCam", 0.0), previous.optDouble("pitchCam", 0.0));

        long steps = Math.max(0L, currentPose.stepsSinceStart - lastPose.stepsSinceStart);

        JSONObject previousTour = getOrCreateTour(previous);
        previousTour.put("id", tourId);
        previousTour.put("index", previousIndex);
        previousTour.put("next", targetName);
        previousTour.put("auto", true);
        previousTour.put("stepsToNext", steps);
        previousTour.put("distanceToNextM", transition.distanceM);
        previousTour.put("bearingToNextDeg",
                PoseSnapshot.normalize360(transition.bearingDeg));
        previousTour.put("transitionSource", transition.source);
        previousTour.put("transitionTrueNorth", transition.trueNorth);
        previous.put("tour", previousTour);

        JSONObject currentTour = getOrCreateTour(current);
        currentTour.put("id", tourId);
        currentTour.put("index", currentIndex);
        currentTour.put("previous", sourceName);
        currentTour.put("next", JSONObject.NULL);
        currentTour.put("auto", true);
        currentTour.put("stepsFromPrevious", steps);
        currentTour.put("distanceFromPreviousM", transition.distanceM);
        currentTour.put("bearingFromPreviousDeg",
                PoseSnapshot.normalize360(transition.bearingDeg));
        currentTour.put("transitionSource", transition.source);
        currentTour.put("transitionTrueNorth", transition.trueNorth);
        current.put("tour", currentTour);

        MetadataStore.writePhoto(lastJpeg, previousJsonFile, previous);
        MetadataStore.writePhoto(jpeg, currentJsonFile, current);

        addManifestScene(current, currentIndex);
        addManifestLink(sourceName, targetName, transition, steps);
        writeManifest();

        index = currentIndex;
        lastJpeg = jpeg;
        lastPose = currentPose;
    }

    private Transition computeTransition(PoseSnapshot previous, PoseSnapshot current) {
        boolean useGps = previous.hasFreshGps() && current.hasFreshGps()
                && previous.headingTrueNorth && current.headingTrueNorth;
        Transition transition = new Transition();
        if (useGps) {
            transition.distanceM = previous.gpsDistanceTo(current);
            transition.bearingDeg = previous.gpsBearingTo(current);
            transition.headingSource = previous.headingDeg;
            transition.headingTarget = current.headingDeg;
            transition.source = "gps";
            transition.trueNorth = true;
            return transition;
        }

        transition.distanceM = previous.localDistanceTo(current);
        transition.bearingDeg = previous.localBearingTo(current);
        transition.headingSource = previous.headingAvailable
                ? previous.magneticHeadingDeg : 0.0;
        transition.headingTarget = current.headingAvailable
                ? current.magneticHeadingDeg : 0.0;
        transition.source = "dead_reckoning";
        transition.trueNorth = false;
        if (transition.distanceM < 0.05) {
            // No step-based displacement (e.g. the phone was turned in place).
            // At least point at the heading the operator used for the new
            // photo.
            transition.bearingDeg = transition.headingTarget;
            transition.source = "heading";
        }
        return transition;
    }

    private JSONObject getOrCreateTour(JSONObject root) throws JSONException {
        JSONObject tour = root.optJSONObject("tour");
        if (tour == null) {
            tour = new JSONObject();
            root.put("tour", tour);
        }
        return tour;
    }

    private void addHotspot(JSONObject root, String targetFile, double yaw,
                            double targetYaw, double targetPitch) throws JSONException {
        JSONArray hotspots = root.optJSONArray("hotSpots");
        if (hotspots == null) {
            hotspots = new JSONArray();
            root.put("hotSpots", hotspots);
        }
        JSONObject existing = null;
        for (int i = 0; i < hotspots.length(); i++) {
            JSONObject candidate = hotspots.optJSONObject(i);
            if (candidate == null) {
                continue;
            }
            String file = candidate.optString("panorama_file", "");
            if (file.isEmpty()) {
                String url = candidate.optString("panorama_url", "");
                int slash = url.lastIndexOf('/');
                file = slash >= 0 ? url.substring(slash + 1) : url;
            }
            if (targetFile.equals(file)) {
                existing = candidate;
                break;
            }
        }
        if (existing == null) {
            existing = new JSONObject();
            existing.put("id", nextHotspotId());
            existing.put("name", "Переход к " + targetFile);
            existing.put("type", "scene");
            existing.put("text", "Точка перехода");
            existing.put("createdAt", PanoMetadata.iso(System.currentTimeMillis()));
            hotspots.put(existing);
        }
        existing.put("pitch", TRANSITION_PITCH_DEG);
        existing.put("yaw", yaw);
        existing.put("targetPitch", targetPitch);
        existing.put("targetYaw", targetYaw);
        existing.put("panorama_url", panoramaUrl(targetFile));
        existing.put("panorama_file", targetFile);
    }

    private String panoramaUrl(String fileName) {
        // Переходы внутри тура хранятся только как имена файлов: каталог тура
        // можно скопировать целиком, и ссылки останутся рабочими.
        return fileName;
    }

    private long nextHotspotId() {
        long now = System.currentTimeMillis();
        if (now <= lastHotspotId) {
            now = lastHotspotId + 1;
        }
        lastHotspotId = now;
        return now;
    }

    private void addManifestScene(JSONObject metadata, int sceneIndex) throws JSONException {
        JSONObject scene = new JSONObject();
        scene.put("file", metadata.optString("file"));
        scene.put("json", metadata.optString("file").replaceAll("\\.[^.]+$", ".json"));
        scene.put("index", sceneIndex);
        scene.put("capturedAt", metadata.optString("capturedAt"));
        scene.put("heading", metadata.optDouble("heading", 0.0));
        scene.put("latitude", metadata.opt("latitude"));
        scene.put("longitude", metadata.opt("longitude"));
        scene.put("steps", metadata.optLong("steps", 0L));
        scene.put("yawCam", metadata.optDouble("yawCam", 0.0));
        scene.put("pitchCam", metadata.optDouble("pitchCam", 0.0));
        manifestScenes.put(scene);
    }

    private void addManifestLink(String from, String to, Transition transition, long steps)
            throws JSONException {
        JSONObject link = new JSONObject();
        link.put("from", from);
        link.put("to", to);
        link.put("distanceM", transition.distanceM);
        link.put("steps", steps);
        link.put("bearingDeg", PoseSnapshot.normalize360(transition.bearingDeg));
        link.put("transitionSource", transition.source);
        link.put("transitionTrueNorth", transition.trueNorth);
        manifestLinks.put(link);
    }

    private void writeManifest() throws IOException, JSONException {
        if (tourId == null || tourDirectory == null) {
            return;
        }
        JSONObject manifest = new JSONObject();
        manifest.put("id", tourId);
        manifest.put("type", "panorama_tour");
        manifest.put("version", 1);
        manifest.put("name", tourName == null ? "" : tourName);
        manifest.put("title", tourName == null ? "" : tourName);
        manifest.put("description", description == null ? "" : description);
        manifest.put("comment", description == null ? "" : description);
        manifest.put("createdAt", PanoMetadata.iso(manifestCreatedAt));
        manifest.put("updatedAt", PanoMetadata.iso(System.currentTimeMillis()));
        if (startFile != null && !startFile.isEmpty()) {
            JSONObject start = new JSONObject();
            start.put("panorama", startFile);
            start.put("pitch", startPitch);
            start.put("yaw", startYaw);
            start.put("hfov", startHfov);
            manifest.put("start", start);
        }
        manifest.put("scenes", manifestScenes);
        manifest.put("links", manifestLinks);
        File file = new File(tourDirectory, MANIFEST_NAME);
        MetadataStore.writeText(file, PanoMetadata.toJson(manifest));
    }

    private static String sanitizeDirectoryName(String raw) {
        String value = raw == null ? "" : raw.trim();
        value = value.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", "_");
        while (value.endsWith(".") || value.endsWith(" ")) {
            value = value.substring(0, value.length() - 1);
        }
        while (value.startsWith(".")) {
            value = value.substring(1);
        }
        if (value.isEmpty() || ".".equals(value) || "..".equals(value)) {
            value = "tour";
        }
        if (value.length() > 80) {
            value = value.substring(0, 80).trim();
        }
        return value.isEmpty() ? "tour" : value;
    }

    private static File uniqueDirectory(File base, String name) {
        File candidate = new File(base, name);
        if (!candidate.exists()) {
            return candidate;
        }
        int suffix = 2;
        while (true) {
            File next = new File(base, name + "_" + suffix);
            if (!next.exists()) {
                return next;
            }
            suffix++;
        }
    }

    private static void removeJsonArray(JSONArray array) {
        while (array.length() > 0) {
            array.remove(0);
        }
    }

    private static final class Transition {
        double distanceM;
        double bearingDeg;
        double headingSource;
        double headingTarget;
        String source;
        boolean trueNorth;
    }
}
