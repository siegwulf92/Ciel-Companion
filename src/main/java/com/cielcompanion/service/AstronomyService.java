package com.cielcompanion.service;

import com.cielcompanion.CielState;
import com.cielcompanion.astronomy.*;
import com.cielcompanion.memory.Fact;
import com.cielcompanion.memory.MemoryService;
import com.cielcompanion.service.LineManager.DialogueLine;
import com.cielcompanion.util.AstroUtils;
import com.cielcompanion.util.EnglishNumber;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;

/**
 * Advanced Astronomy Service for Ciel.
 * Manages daily API fetches, persistent SQLite caching, and real-time altitude calculations
 * for planets, stars, and deep-sky objects.
 */
public class AstronomyService {

    private static AstronomyConfig config = null;
    private static final String LAST_FETCH_DATE_KEY = "ciel.astronomy.last_fetch_date";
    private static final String CACHED_DATA_KEY = "ciel.astronomy.last_combined_api_data";
    private static String locationKey(String key) {
        String position = String.format(java.util.Locale.ROOT, "%.2f,%.2f", LocationService.getLatitude(), LocationService.getLongitude());
        return key + "." + Integer.toHexString(position.hashCode());
    }
    
    private static CombinedAstronomyData todaysApiData = null;
    // Regulus is a fixed star, so AstronomyAPI's solar-system body list will
    // never return it. Keep its J2000 coordinates locally for named-star
    // groupings; its proper motion is negligible at this report precision.
    private static final CombinedAstronomyData.PlanetCoordinate REGULUS =
            new CombinedAstronomyData.PlanetCoordinate("regulus", "Regulus",
                    152.0929, 11.9672, Double.NaN, Double.NaN, 1.35,
                    Double.NaN, null, Double.NaN, 0L, "Leo");
    // One consolidated Astronomy API request per day is the normal path.
    // A six-hour refresh is only a recovery path when Ciel has remained up
    // across a location/time-zone change or a long-running session.  Between
    // refreshes altitude is recomputed locally from the captured RA/Dec.
    private static final long LIVE_POSITION_REFRESH_SECONDS = 6 * 60 * 60;
    private static LocalDate peakRefinementDate;
    private static int peakRefinementCalls;

    public record AstronomyReport(Map<String, String> sequentialEvents, List<String> reportAmbientLines, List<String> idleAmbientLines) {}

    private static boolean ensureConfigLoaded() {
        if (config == null) {
            try {
                config = AstronomyConfig.loadFromResource("/astronomy.properties");
            } catch (Exception e) {
                System.err.println("Ciel Error: FAILED to load astronomy configuration. Features disabled.");
                e.printStackTrace();
                return false;
            }
        }
        return true;
    }

    public static void initializeApiState() {
        System.out.println("Ciel Debug (AstronomyService): Initializing API state...");
        if (!LocationService.isLocationAvailable()) {
            todaysApiData = null;
            CielState.setNeedsAstronomyApiFetch(false);
            System.out.println("Ciel Debug (AstronomyService): Location policy provides no usable location; astronomy fetch disabled.");
            return;
        }
        if (!ensureConfigLoaded()) {
            CielState.setNeedsAstronomyApiFetch(false);
            return;
        }
        
        Optional<Fact> lastFetchDateFact = MemoryService.getFact(locationKey(LAST_FETCH_DATE_KEY));
        if (lastFetchDateFact.isPresent()) {
            LocalDate lastFetchDate = LocalDate.parse(lastFetchDateFact.get().value());
            if (lastFetchDate.equals(LocalDate.now())) {
                CielState.setNeedsAstronomyApiFetch(false);
                Optional<Fact> cachedDataFact = MemoryService.getFact(locationKey(CACHED_DATA_KEY));

                if (cachedDataFact.isPresent()) {
                     try {
                        byte[] data = Base64.getDecoder().decode(cachedDataFact.get().value());
                        ObjectInputStream ois = new ObjectInputStream(new ByteArrayInputStream(data));
                        todaysApiData = (CombinedAstronomyData) ois.readObject();
                        ois.close();
                        
                        boolean isCacheIncomplete = todaysApiData.sunMoonTimes == null || 
                                                    (todaysApiData.planetCoordinates == null) ||
                                                    (todaysApiData.prominentConstellationLines == null);

                        if (isCacheIncomplete) {
                            System.out.println("Ciel Warning: Cached data is incomplete/old format. Forcing refetch.");
                            CielState.setNeedsAstronomyApiFetch(true);
                            CielState.resetAstronomyFetchAttempts();
                        } else {
                            System.out.println("Ciel Debug: Loaded cached combined astronomy data for today.");
                        }
                    } catch (Exception e) {
                        System.err.println("Ciel Error: Failed to deserialize cached data. Forcing refetch.");
                        todaysApiData = null;
                        CielState.setNeedsAstronomyApiFetch(true);
                        CielState.resetAstronomyFetchAttempts();
                    }
                } else {
                     System.out.println("Ciel Warning: Last fetch date is today, but no cached data was found. Forcing refetch.");
                     todaysApiData = null;
                     CielState.setNeedsAstronomyApiFetch(true);
                     CielState.resetAstronomyFetchAttempts();
                }
            } else {
                 System.out.println("Ciel Debug: Last fetch was on a different date. A new fetch is required.");
                CielState.setNeedsAstronomyApiFetch(true);
                CielState.resetAstronomyFetchAttempts();
            }
        } else {
            System.out.println("Ciel Debug: No last fetch date found. A new fetch is required.");
            CielState.setNeedsAstronomyApiFetch(true);
            CielState.resetAstronomyFetchAttempts();
        }
    }

    public static Optional<CombinedAstronomyData> getTodaysApiData() {
        return Optional.ofNullable(todaysApiData);
    }

    /**
     * Eligibility for the automatic idle report only. Explicit astronomy
     * commands continue to use the full report API without this gate.
     */
    public static AstronomyVisibility.AutomaticReportDecision getAutomaticReportDecision() {
        ZoneId zone;
        try {
            zone = ZoneId.of(LocationService.getTimezone());
        } catch (RuntimeException e) {
            return AstronomyVisibility.evaluateAutomaticReport(
                    null, null, null, false, false, false, -1, Double.NaN, 30);
        }

        ZonedDateTime now = ZonedDateTime.now(zone);
        LocalTime sunrise = null;
        LocalTime sunset = null;
        if (todaysApiData != null && todaysApiData.sunMoonTimes != null) {
            sunrise = parseSolarTime(todaysApiData.sunMoonTimes.get("sunrise"));
            sunset = parseSolarTime(todaysApiData.sunMoonTimes.get("sunset"));
        }

        // Do not fetch weather while the authoritative solar window already
        // proves daylight or twilight; this remains a quiet scheduler gate.
        AstronomyVisibility.SolarWindow solar = AstronomyVisibility.evaluate(now, sunrise, sunset);
        if (solar == null || solar.daylight() || solar.twilight()) {
            return AstronomyVisibility.evaluateAutomaticReport(
                    now, sunrise, sunset, false, false, false, -1, Double.NaN, 30);
        }

        WeatherService.SkyConditions sky = WeatherService.getCurrentSkyConditions();
        long nowEpoch = now.toEpochSecond();
        boolean fresh = sky != null && nowEpoch >= sky.fetchedAtEpochSeconds()
                && nowEpoch - sky.fetchedAtEpochSeconds() <= 900;
        return AstronomyVisibility.evaluateAutomaticReport(
                now, sunrise, sunset, sky != null, fresh,
                sky != null && sky.daytime(),
                sky == null ? -1 : sky.cloudCoverPercent(),
                sky == null ? Double.NaN : sky.visibilityKm(),
                Integer.getInteger("ciel.astronomy.maxClearCloudPercent", 30));
    }

    private static LocalTime parseSolarTime(String value) {
        if (value == null || value.isBlank()) return null;
        try {
            DateTimeFormatter formatter = value.contains("AM") || value.contains("PM")
                    ? DateTimeFormatter.ofPattern("h:mm a")
                    : (value.length() == 5 ? DateTimeFormatter.ofPattern("HH:mm")
                    : DateTimeFormatter.ofPattern("HH:mm:ss"));
            return LocalTime.parse(value.toUpperCase(Locale.ROOT), formatter);
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    /**
     * CRITICAL FIX: Calculates if the sun is physically below the horizon.
     * This absolutely prevents the AI from reporting visible constellations or planets
     * in the middle of the afternoon.
     */
    private static boolean isNightTime() {
        CombinedAstronomyData.PlanetCoordinate sun = body("sun");
        if (sun != null) {
            long age = Math.max(0L, Instant.now().getEpochSecond() - sun.capturedAtEpochSeconds());
            if (age <= LIVE_POSITION_REFRESH_SECONDS * 2) {
                // Civil twilight is still too bright for dependable
                // constellation or meteor claims.
                double altitude = currentAltitude(sun, ZonedDateTime.now(ZoneId.of(LocationService.getTimezone())));
                if (Double.isFinite(altitude)) return altitude < -6.0;
            }
        }
        LocalTime now = LocalTime.now(ZoneId.of(LocationService.getTimezone()));
        
        if (todaysApiData != null && todaysApiData.sunMoonTimes != null) {
            String sunriseStr = todaysApiData.sunMoonTimes.get("sunrise");
            String sunsetStr = todaysApiData.sunMoonTimes.get("sunset");
            
            if (sunriseStr != null && sunsetStr != null) {
                try {
                    DateTimeFormatter formatter = sunriseStr.contains("AM") || sunriseStr.contains("PM") ? 
                        DateTimeFormatter.ofPattern("h:mm a") : DateTimeFormatter.ofPattern("HH:mm:ss");
                        
                    LocalTime sunrise = LocalTime.parse(sunriseStr.toUpperCase(), formatter);
                    LocalTime sunset = LocalTime.parse(sunsetStr.toUpperCase(), formatter);
                    
                    if (sunrise.isBefore(sunset)) {
                        return now.isBefore(sunrise) || now.isAfter(sunset);
                    } else {
                        return now.isAfter(sunset) && now.isBefore(sunrise);
                    }
                } catch (Exception e) {
                    System.err.println("Ciel Debug: Error parsing sunset/sunrise for night calculation: " + e.getMessage());
                }
            }
        }
        
        // Solid fallback if API is broken: Assume night is between 8 PM and 6 AM
        return now.getHour() < 6 || now.getHour() >= 20;
    }

    public static AstronomyReport getTodaysAstronomyReport() {
        Map<String, String> sequentialEvents = new LinkedHashMap<>();
        List<String> reportAmbientLines = new ArrayList<>();
        List<String> idleAmbientLines = new ArrayList<>();

        if (!ensureConfigLoaded()) {
            return new AstronomyReport(sequentialEvents, reportAmbientLines, idleAmbientLines);
        }
        if (!LocationService.isLocationAvailable()) {
            System.out.println("Ciel Debug (AstronomyService): Location unavailable or disabled; suppressing location-based astronomy speech.");
            return new AstronomyReport(sequentialEvents, reportAmbientLines, idleAmbientLines);
        }

        refreshLivePositionsIfStale();
        
        boolean isNight = isNightTime();
        
        if (todaysApiData == null) {
            System.out.println("Ciel Warning: No astronomy data available. Using static fallback.");
            if (isNight) {
                checkConstellations(sequentialEvents);
                checkVisiblePlanetsStatic(sequentialEvents); 
            }
            checkMeteorShowers(reportAmbientLines);
            return new AstronomyReport(sequentialEvents, reportAmbientLines, idleAmbientLines);
        }
        
        checkSunriseSunset(sequentialEvents);
        checkEclipses(sequentialEvents);
        checkUpcomingSkyEvents(sequentialEvents);
        
        // CRITICAL FIX: Only report on Deep Sky Objects if the sun is actually down
        if (isNight) {
            checkConstellations(sequentialEvents);
            checkVisiblePlanetsDynamic(sequentialEvents); 
            checkDeepSkyObjectsDynamic(sequentialEvents);
        }
        
        checkMoonPhase(reportAmbientLines);
        checkMoonVisibility(reportAmbientLines);
        if (isNight) checkNoteworthyAlignments(sequentialEvents);
        checkSeasonal(idleAmbientLines);  
        checkMeteorShowers(reportAmbientLines); 
        
        System.out.printf("Ciel Debug: Found %d sequential, %d report ambient, and %d idle ambient lines.%n", 
            sequentialEvents.size(), reportAmbientLines.size(), idleAmbientLines.size());

        return new AstronomyReport(sequentialEvents, reportAmbientLines, idleAmbientLines);
    }

    public static void performApiFetch() {
        if (!LocationService.isLocationAvailable()) {
            CielState.setNeedsAstronomyApiFetch(false);
            System.out.println("Ciel Debug (AstronomyService): Location unavailable or disabled; skipping astronomy API fetch.");
            return;
        }
        if (!ensureConfigLoaded() || !CielState.needsAstronomyApiFetch()) return;

        CielState.incrementAstronomyFetchAttempts();
        System.out.printf("Ciel Debug: Performing daily API fetch for combined astronomy data... (Attempt %d/3)%n", CielState.getAstronomyFetchAttempts());

        AstronomyApi.SunMoonSnapshot sunMoon = AstronomyApi.fetchSunMoonSnapshot(LocalDate.now());
        Map<String, String> sunMoonTimes = sunMoon == null ? null : sunMoon.sunMoonTimes();
        String moonPhase = sunMoon == null ? null : sunMoon.moonPhase();
        ZoneId zone = ZoneId.of(LocationService.getTimezone());
        ZonedDateTime now = ZonedDateTime.now(zone);
        LocalTime forecastTime = LocalTime.of(21, 0);
        Map<LocalDate, List<CombinedAstronomyData.PlanetCoordinate>> forecast = AstronomyApi.fetchPlanetForecast(
                now.toLocalDate(), config.getInt("astronomy.forecastDays", 3), forecastTime);
        List<CombinedAstronomyData.PlanetCoordinate> planetCoords = forecast.getOrDefault(now.toLocalDate(), List.of());
        List<String> constellationLines = AstronomyApi.getProminentConstellationLines(LocalDate.now());
        List<CombinedAstronomyData.SkyEvent> skyEvents = buildUpcomingSkyEvents(forecast, forecastTime);

        if (sunMoonTimes != null || moonPhase != null || !planetCoords.isEmpty() || !constellationLines.isEmpty()) {
            todaysApiData = new CombinedAstronomyData(sunMoonTimes, moonPhase, planetCoords, new ArrayList<>(), constellationLines, skyEvents, System.currentTimeMillis() / 1000L);
            cacheApiData();
            System.out.println("Ciel Debug: Primary API fetch successful and data cached.");
        } else {
            System.out.println("Ciel Warning: Primary API fetch failed. Attempting fallback fetch...");
            performFallbackApiFetch();
        }
    }

    private static void refreshLivePositionsIfStale() {
        if (todaysApiData == null) return;
        ZoneId zone = ZoneId.of(LocationService.getTimezone());
        ZonedDateTime now = ZonedDateTime.now(zone);
        long newest = todaysApiData.planetCoordinates == null ? 0L
                : todaysApiData.planetCoordinates.stream()
                    .mapToLong(CombinedAstronomyData.PlanetCoordinate::capturedAtEpochSeconds)
                    .max().orElse(0L);
        if (newest > 0 && now.toEpochSecond() - newest < LIVE_POSITION_REFRESH_SECONDS) return;

        List<CombinedAstronomyData.PlanetCoordinate> fresh = AstronomyApi.fetchPlanetCoordinates(
                now.toLocalDate(), now.toLocalTime());
        if (fresh.isEmpty()) {
            System.out.println("Ciel Debug (Astronomy): Live body refresh unavailable; retaining the last verified snapshot.");
            return;
        }
        Map<String, CombinedAstronomyData.PlanetCoordinate> merged = new LinkedHashMap<>();
        if (todaysApiData.planetCoordinates != null) {
            for (CombinedAstronomyData.PlanetCoordinate p : todaysApiData.planetCoordinates) {
                if (p != null && p.id() != null) merged.put(p.id().toLowerCase(Locale.ROOT), p);
            }
        }
        for (CombinedAstronomyData.PlanetCoordinate p : fresh) {
            if (p != null && p.id() != null) merged.put(p.id().toLowerCase(Locale.ROOT), p);
        }
        String moonPhase = todaysApiData.moonPhase;
        CombinedAstronomyData.PlanetCoordinate moon = merged.get("moon");
        if (moon != null && moon.hasMoonPhase()) moonPhase = moon.phaseName();
        todaysApiData = new CombinedAstronomyData(
                todaysApiData.sunMoonTimes, moonPhase,
                new ArrayList<>(merged.values()), todaysApiData.meteorShowerLines,
                todaysApiData.prominentConstellationLines, todaysApiData.upcomingSkyEvents, now.toEpochSecond());
        cacheApiData();
        System.out.println("Ciel Debug (Astronomy): Refreshed observer-time body positions at " + now);
    }
    
    private static void performFallbackApiFetch() {
        IpGeoLocationApi.AstronomyData sunMoonData = null;
        String ipGeoApiKey = Settings.getIpGeolocationApiKey();
        if (ipGeoApiKey != null && !ipGeoApiKey.isBlank()) {
            try {
                sunMoonData = IpGeoLocationApi.fetchAstronomyData(LocationService.getLatitude(), LocationService.getLongitude(), ipGeoApiKey);
            } catch (Exception e) {
                System.err.println("Ciel Error: Fallback IPGeolocation API call failed.");
            }
        }
        
        todaysApiData = new CombinedAstronomyData(
            sunMoonData != null && sunMoonData.sunrise() != null ? Map.of("sunrise", sunMoonData.sunrise().format(DateTimeFormatter.ofPattern("HH:mm:ss")), "sunset", sunMoonData.sunset().format(DateTimeFormatter.ofPattern("HH:mm:ss"))) : null,
            sunMoonData != null ? sunMoonData.moonPhase() : null,
            new ArrayList<>(), new ArrayList<>(), new ArrayList<>(), System.currentTimeMillis() / 1000L
        );
        cacheApiData();
        System.out.println("Ciel Debug: Fallback API fetch complete and data cached.");
    }

    private static void cacheApiData() {
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            ObjectOutputStream oos = new ObjectOutputStream(baos);
            oos.writeObject(todaysApiData);
            oos.close();
            String serializedData = Base64.getEncoder().encodeToString(baos.toByteArray());
            MemoryService.addFact(new Fact(locationKey(CACHED_DATA_KEY), serializedData, System.currentTimeMillis(), "system_cache", "system", 1));
            MemoryService.addFact(new Fact(locationKey(LAST_FETCH_DATE_KEY), LocalDate.now().toString(), System.currentTimeMillis(), "system_cache", "system", 1));
            CielState.setNeedsAstronomyApiFetch(false);
        } catch (Exception e) {
             System.err.println("Ciel Error: Failed to serialize combined astronomy data for caching.");
             e.printStackTrace();
        }
    }
    
    private static void checkVisiblePlanetsDynamic(Map<String, String> sequentialEvents) {
        if (!config.enabled("show.visiblePlanets", true)) return;
        
        if (todaysApiData.planetCoordinates != null && !todaysApiData.planetCoordinates.isEmpty()) {
            List<String> visibleLines = new ArrayList<>();
            ZonedDateTime now = ZonedDateTime.now(ZoneId.of(LocationService.getTimezone()));
            
            for (CombinedAstronomyData.PlanetCoordinate p : todaysApiData.planetCoordinates) {
                if (p == null || p.id() == null || p.id().equalsIgnoreCase("sun") || p.id().equalsIgnoreCase("moon")) continue;
                double alt = currentAltitude(p, now);
                if (alt < config.getDouble("astronomy.minPlanetAltitudeDeg", 10.0) || !isPlanetObservable(p)) continue;
                {
                    String meta = AstronomyMetaReferences.referenceFor(p.id());
                    String suffix = meta.isBlank() ? "" : " Meta reference: " + meta + ".";
                    visibleLines.add((p.name() == null ? p.id() : p.name()) + " is above the horizon." + dynamicBodyDetail(p, alt)
                            + suffix);
                }
            }
            

            for (int i = 0; i < visibleLines.size(); i++) {
                sequentialEvents.put("planet_" + i, visibleLines.get(i));
            }
            CombinedAstronomyData.PlanetCoordinate uranus = body("uranus");
            if (uranus != null && config.enabled("show.uranusPuns", true)
                    && LocalDate.now(ZoneId.of(LocationService.getTimezone())).getDayOfYear() % 7 == 0
                    && currentAltitude(uranus, now) >= 20.0 && isPlanetObservable(uranus)) {
                sequentialEvents.put("uranus_note",
                        "Uranus is up there tonight. It is not a naked-eye target, but a small telescope can help you find your Uranus.");
            }
        } else {
             checkVisiblePlanetsStatic(sequentialEvents);
        }
    }

    private static void checkDeepSkyObjectsDynamic(Map<String, String> sequentialEvents) {
        if (!config.enabled("show.deepSkyObjects", true) || skyTooObscured()) return;
        ZonedDateTime now = ZonedDateTime.now(ZoneId.of(LocationService.getTimezone()));
        List<CombinedAstronomyData.PlanetCoordinate> visible = fixedCatalogBodies(now).stream()
                .filter(p -> SkyCatalog.byId(p.id()) != null && SkyCatalog.byId(p.id()).kind() != SkyCatalog.Kind.STAR)
                .filter(p -> currentAltitude(p, now) >= config.getDouble("astronomy.minDeepSkyAltitudeDeg", 20.0))
                .filter(AstronomyService::isPlanetObservable)
                .sorted(Comparator.comparingDouble(p -> p.hasPhotometry() ? p.magnitude() : 99.0))
                .limit(2)
                .toList();
        for (int i = 0; i < visible.size(); i++) {
            CombinedAstronomyData.PlanetCoordinate p = visible.get(i);
            sequentialEvents.put("deep_sky_" + i,
                    (p.name() == null ? p.id() : p.name())
                            + " is above the " + AstroUtils.compassDirection(currentAzimuth(p, now))
                            + " horizon." + dynamicBodyDetail(p, currentAltitude(p, now)));
        }
    }

    private static CombinedAstronomyData.PlanetCoordinate body(String id) {
        if (todaysApiData == null || todaysApiData.planetCoordinates == null || id == null) return null;
        return todaysApiData.planetCoordinates.stream()
                .filter(p -> p != null && id.equalsIgnoreCase(p.id()))
                .findFirst().orElse(null);
    }

    private static CombinedAstronomyData.PlanetCoordinate bodyOrFixedStar(String id) {
        SkyCatalog.Object fixed = SkyCatalog.byId(id);
        if (fixed != null) return fixed.coordinate(ZonedDateTime.now(ZoneId.of(LocationService.getTimezone())).toEpochSecond());
        return body(id);
    }

    private static List<CombinedAstronomyData.PlanetCoordinate> fixedCatalogBodies(ZonedDateTime now) {
        long capturedAt = now == null ? System.currentTimeMillis() / 1000L : now.toEpochSecond();
        return SkyCatalog.notableObjects().stream().map(o -> o.coordinate(capturedAt)).toList();
    }

    private static List<CombinedAstronomyData.PlanetCoordinate> allTrackedBodies(ZonedDateTime now) {
        Map<String, CombinedAstronomyData.PlanetCoordinate> tracked = new LinkedHashMap<>();
        if (todaysApiData != null && todaysApiData.planetCoordinates != null) {
            for (CombinedAstronomyData.PlanetCoordinate p : todaysApiData.planetCoordinates) {
                if (p != null && p.id() != null) tracked.put(p.id().toLowerCase(Locale.ROOT), p);
            }
        }
        for (CombinedAstronomyData.PlanetCoordinate p : fixedCatalogBodies(now)) tracked.putIfAbsent(p.id(), p);
        return new ArrayList<>(tracked.values());
    }

    private static double currentAltitude(CombinedAstronomyData.PlanetCoordinate p, ZonedDateTime now) {
        if (p == null) return Double.NaN;
        if (Double.isFinite(p.ra()) && Double.isFinite(p.dec())) {
            return AstroUtils.getAltitude(p.ra(), p.dec(), LocationService.getLatitude(), LocationService.getLongitude(), now);
        }
        return p.hasHorizontalPosition() ? p.altitudeDeg() : Double.NaN;
    }

    private static double currentAzimuth(CombinedAstronomyData.PlanetCoordinate p, ZonedDateTime now) {
        if (p == null) return Double.NaN;
        if (Double.isFinite(p.ra()) && Double.isFinite(p.dec())) return AstroUtils.getAzimuth(p.ra(), p.dec(), LocationService.getLatitude(), LocationService.getLongitude(), now);
        return p.hasHorizontalPosition() ? p.azimuthDeg() : Double.NaN;
    }

    private static boolean isPlanetObservable(CombinedAstronomyData.PlanetCoordinate p) {
        WeatherService.SkyConditions sky = WeatherService.getCurrentSkyConditions();
        if (sky == null) return true;
        double magnitude = p.hasPhotometry() ? p.magnitude() : 2.0;
        if (sky.cloudCoverPercent() >= config.getInt("astronomy.noObjectCloudCoverPercent", 90)
                || (Double.isFinite(sky.visibilityKm()) && sky.visibilityKm() < config.getDouble("astronomy.noObjectVisibilityKm", 1.5))) return false;
        if (sky.cloudCoverPercent() >= config.getInt("astronomy.brightOnlyCloudCoverPercent", 75) && magnitude > -1.0) return false;
        return !(sky.cloudCoverPercent() >= config.getInt("astronomy.nakedEyeCloudCoverPercent", 60) && magnitude > 2.0);
    }

    private static String dynamicBodyDetail(CombinedAstronomyData.PlanetCoordinate p, double altitude) {
        double azimuth = currentAzimuth(p, ZonedDateTime.now(ZoneId.of(LocationService.getTimezone())));
        StringBuilder english = new StringBuilder(" Look ").append(AstroUtils.compassDirection(azimuth)).append(", about ").append(Math.round(altitude)).append(" degrees above the horizon");
        if (Double.isFinite(azimuth)) english.append(" at azimuth ").append(Math.round(azimuth)).append(" degrees");
        if (p.constellationName() != null && !p.constellationName().isBlank()) english.append(", in the constellation of ").append(p.constellationName());
        if (p.hasPhotometry()) english.append(" and has an apparent magnitude near ")
                .append(String.format(Locale.ROOT, "%.1f", p.magnitude()));
        english.append(".");
        return english.toString();
    }

    private static void checkVisiblePlanetsStatic(Map<String, String> sequentialEvents) {
        if (!config.enabled("show.visiblePlanets", true)) return;
        // A month-only almanac is not evidence of a planet's current position
        // or opposition in this year. Wait for ephemeris coordinates.
    }
    
    private static void checkSunriseSunset(Map<String, String> sequentialEvents) {
        if (!config.enabled("show.sunriseSunset", true) || todaysApiData.sunMoonTimes == null) return;
        String sunriseStr = todaysApiData.sunMoonTimes.get("sunrise");
        String sunsetStr = todaysApiData.sunMoonTimes.get("sunset");
        if (sunriseStr == null || sunsetStr == null) return;

        try {
            String sunriseSpeakable = EnglishNumber.convertTimeToWords(LocalTime.parse(sunriseStr).format(DateTimeFormatter.ofPattern("h:mm a")));
            String sunsetSpeakable = EnglishNumber.convertTimeToWords(LocalTime.parse(sunsetStr).format(DateTimeFormatter.ofPattern("h:mm a")));
            sequentialEvents.put("sunriseSunset", String.format("サンライズ イズ アット %s、アンド サンセット イズ アット %s。", sunriseSpeakable, sunsetSpeakable));
        } catch (Exception e) {
            System.err.println("Ciel Error: Could not parse sunrise/sunset times.");
        }
    }
    
    private static void checkConstellations(Map<String, String> sequentialEvents) {
        if (!config.enabled("show.constellations", true)) return;
        if (todaysApiData.prominentConstellationLines != null && !todaysApiData.prominentConstellationLines.isEmpty()) {
            List<String> candidates = todaysApiData.prominentConstellationLines.stream()
                .filter(Objects::nonNull)
                .map(String::trim)
                .filter(line -> !line.isBlank())
                .distinct()
                .toList();
            if (candidates.isEmpty()) return;
            // Keep the report concise but use more than the first API row. A
            // date-based rotation prevents the same ordering from dominating
            // every report while remaining deterministic for troubleshooting.
            int count = Math.min(3, candidates.size());
            int start = Math.floorMod(LocalDate.now(ZoneId.of(LocationService.getTimezone())).getDayOfYear(), candidates.size());
            List<String> selected = new ArrayList<>();
            for (int i = 0; i < count; i++) {
                String line = candidates.get((start + i) % candidates.size());
                sequentialEvents.put("constellation_" + i, line);
                selected.add(line);
            }
            System.out.println("Ciel Debug (Astronomy): Selected " + selected.size()
                + " time/location-aware constellation entries from API: " + String.join(" | ", selected));
        }
        ZonedDateTime now = ZonedDateTime.now(ZoneId.of(LocationService.getTimezone()));
        Map<String, CombinedAstronomyData.PlanetCoordinate> anchors = new LinkedHashMap<>();
        for (CombinedAstronomyData.PlanetCoordinate p : fixedCatalogBodies(now)) {
            double altitude = currentAltitude(p, now);
            if (altitude >= config.getDouble("astronomy.minConstellationAltitudeDeg", 20.0)
                    && isPlanetObservable(p) && p.constellationName() != null) {
                anchors.merge(p.constellationName(), p, (a, b) ->
                        (a.hasPhotometry() && b.hasPhotometry() && a.magnitude() <= b.magnitude()) ? a : b);
            }
        }
        if (!anchors.isEmpty()) {
            String names = anchors.values().stream()
                    .sorted(Comparator.comparingDouble(p -> p.hasPhotometry() ? p.magnitude() : 99.0))
                    .limit(6)
                    .map(CombinedAstronomyData.PlanetCoordinate::constellationName)
                    .distinct().reduce((a, b) -> a + ", " + b).orElse("");
            sequentialEvents.put("constellation_anchors",
                    "The strongest named-star anchors are in " + names + ".");
        }
    }

    private static void checkMoonPhase(List<String> ambientLines) {
        if (!config.enabled("show.moonPhase", true) || todaysApiData.moonPhase == null) return;
        CombinedAstronomyData.PlanetCoordinate moon = body("moon");
        if (moon == null) return;
        String factual = com.cielcompanion.astronomy.AstronomyNarrativeFacts.moonIllumination(currentMoonIllumination(moon));
        if (!factual.isBlank()) ambientLines.add(factual);
    }

    private static void checkMoonVisibility(List<String> ambientLines) {
        if (!config.enabled("show.moonVisibility", true)) return;
        CombinedAstronomyData.PlanetCoordinate moon = body("moon");
        double moonAltitude = currentAltitude(moon, ZonedDateTime.now(ZoneId.of(LocationService.getTimezone())));
        if (moon == null || !Double.isFinite(moonAltitude) || moonAltitude < 5.0 || skyTooObscured()) return;
        StringBuilder english = new StringBuilder("The Moon is currently ")
                .append(Math.round(moonAltitude)).append(" degrees above the horizon toward ")
                .append(AstroUtils.compassDirection(currentAzimuth(moon, ZonedDateTime.now(ZoneId.of(LocationService.getTimezone())))));
        double illumination = currentMoonIllumination(moon);
        if (Double.isFinite(illumination)) {
            english.append(" with approximately ").append(Math.round(illumination * 100.0)).append(" percent illumination");
        }
        english.append(".");
        ambientLines.add(english.toString());
    }

    private static double currentMoonIllumination(CombinedAstronomyData.PlanetCoordinate moon) {
        if (moon == null) return Double.NaN;
        long age = Instant.now().getEpochSecond() - moon.capturedAtEpochSeconds();
        if (age < 0 || age > 86400) return Double.NaN;
        // Elongation is the measured Sun-Moon angular distance. Provider
        // phase.fraction is retained as raw metadata but not trusted for TTS.
        return com.cielcompanion.astronomy.AstronomyNarrativeFacts
                .illuminationFromElongation(moon.elongation());
    }

    private static void checkNoteworthyAlignments(Map<String, String> sequentialEvents) {
        if (!config.enabled("show.specialAlignments", true) || skyTooObscured()) return;
        ZonedDateTime now = ZonedDateTime.now(ZoneId.of(LocationService.getTimezone()));
        CombinedAstronomyData.PlanetCoordinate moon = body("moon");
        if (moon != null && currentAltitude(moon, now) >= 10.0) {
            List<String> closePlanets = new ArrayList<>();
            for (String id : List.of("venus", "mars", "jupiter", "saturn")) {
                CombinedAstronomyData.PlanetCoordinate planet = body(id);
                if (planet == null || currentAltitude(planet, now) < 10.0) continue;
                double separation = angularSeparation(moon.ra(), moon.dec(), planet.ra(), planet.dec());
                if (Double.isFinite(separation) && separation <= 8.0) closePlanets.add(planet.name() == null ? id : planet.name());
            }
            if (!closePlanets.isEmpty()) {
                String joined = String.join(" and ", closePlanets);
                String english = closePlanets.size() > 1
                        ? "The Moon is close to " + joined + " tonight, making a striking grouping."
                        : "The Moon is close to " + joined + " tonight; look for them together.";
                sequentialEvents.put("special_alignment", english);
                return;
            }
        }
        List<CombinedAstronomyData.PlanetCoordinate> brightBodies = allTrackedBodies(now).stream()
                .filter(p -> !"sun".equalsIgnoreCase(p.id()))
                .filter(p -> currentAltitude(p, now) >= 10.0 && isPlanetObservable(p))
                .toList();
        double maxSpan = config.getDouble("astronomy.alignmentMaxSpanDeg", 15.0);
        for (int i = 0; i < brightBodies.size(); i++) {
            List<CombinedAstronomyData.PlanetCoordinate> group = new ArrayList<>();
            for (int j = i; j < brightBodies.size(); j++) {
                if (group.isEmpty() || angularSeparation(brightBodies.get(i).ra(), brightBodies.get(i).dec(), brightBodies.get(j).ra(), brightBodies.get(j).dec()) <= maxSpan) group.add(brightBodies.get(j));
            }
            if (group.size() >= 3) {
                String names = group.stream().map(p -> p.name() == null ? p.id() : p.name()).limit(4).reduce((a, b) -> a + ", " + b).orElse("");
                String references = group.stream().map(p -> AstronomyMetaReferences.referenceFor(p.id()))
                        .filter(s -> s != null && !s.isBlank()).distinct().reduce((a, b) -> a + "; " + b).orElse("");
                String metaSuffix = references.isBlank() ? "" : " If you are thinking of Re:Zero, the names echo " + references + ".";
                sequentialEvents.put("special_alignment", names + " form a loose line in the " + AstroUtils.compassDirection(currentAzimuth(group.get(0), now)) + " sky tonight." + metaSuffix);
                return;
            }
        }
        for (int i = 0; i < brightBodies.size(); i++) for (int j = i + 1; j < brightBodies.size(); j++) {
            CombinedAstronomyData.PlanetCoordinate a = brightBodies.get(i), b = brightBodies.get(j);
            double separation = angularSeparation(a.ra(), a.dec(), b.ra(), b.dec());
            if (Double.isFinite(separation) && separation <= 6.0) {
                sequentialEvents.put("special_alignment", (a.name() == null ? a.id() : a.name()) + " and " + (b.name() == null ? b.id() : b.name()) + " are close together tonight. Look toward " + AstroUtils.compassDirection(currentAzimuth(a, now)) + ".");
                return;
            }
        }
        CombinedAstronomyData.PlanetCoordinate pleiades = bodyOrFixedStar("pleiades");
        double pleiadesAltitude = currentAltitude(pleiades, now);
        double pleiadesSeparation = moon == null ? Double.NaN : angularSeparation(moon.ra(), moon.dec(), pleiades.ra(), pleiades.dec());
        if (pleiadesAltitude >= 10.0 && Double.isFinite(pleiadesSeparation) && pleiadesSeparation <= 8.0) sequentialEvents.put("special_alignment", "The Moon is close to the Pleiades, the Seven Sisters, tonight.");
    }

    private static double angularSeparation(double ra1, double dec1, double ra2, double dec2) {
        if (!Double.isFinite(ra1) || !Double.isFinite(dec1) || !Double.isFinite(ra2) || !Double.isFinite(dec2)) return Double.NaN;
        double r1 = Math.toRadians(ra1), r2 = Math.toRadians(ra2);
        double d1 = Math.toRadians(dec1), d2 = Math.toRadians(dec2);
        double cosine = Math.sin(d1) * Math.sin(d2) + Math.cos(d1) * Math.cos(d2) * Math.cos(r1 - r2);
        return Math.toDegrees(Math.acos(Math.max(-1.0, Math.min(1.0, cosine))));
    }

    private static List<CombinedAstronomyData.SkyEvent> buildUpcomingSkyEvents(
            Map<LocalDate, List<CombinedAstronomyData.PlanetCoordinate>> forecast, LocalTime viewingTime) {
        Map<String, CombinedAstronomyData.SkyEvent> best = new LinkedHashMap<>();
        for (Map.Entry<LocalDate, List<CombinedAstronomyData.PlanetCoordinate>> entry : forecast.entrySet()) {
            LocalDate date = entry.getKey();
            CombinedAstronomyData.PlanetCoordinate sun = entry.getValue().stream().filter(p -> p != null && "sun".equalsIgnoreCase(p.id())).findFirst().orElse(null);
            if (sun == null) continue;
            LocalTime dateViewingTime = recommendedViewingTime(date, sun, viewingTime);
            ZonedDateTime viewing = ZonedDateTime.of(date, dateViewingTime, ZoneId.of(LocationService.getTimezone()));
            if (currentAltitude(sun, viewing) >= -6.0) continue;
            CombinedAstronomyData.PlanetCoordinate moon = entry.getValue().stream().filter(p -> p != null && "moon".equalsIgnoreCase(p.id())).findFirst().orElse(null);
            if (moon != null && currentAltitude(moon, viewing) >= 10.0) {
                for (String id : List.of("venus", "mars", "jupiter", "saturn")) {
                    CombinedAstronomyData.PlanetCoordinate planet = entry.getValue().stream().filter(p -> p != null && id.equalsIgnoreCase(p.id())).findFirst().orElse(null);
                    if (planet == null || currentAltitude(planet, viewing) < 10.0) continue;
                    double separation = angularSeparation(moon.ra(), moon.dec(), planet.ra(), planet.dec());
                    if (Double.isFinite(separation) && separation <= 8.0) {
                        CombinedAstronomyData.SkyEvent candidate = new CombinedAstronomyData.SkyEvent(date.toString(), dateViewingTime.toString(), "Moon", planet.name() == null ? id : planet.name(), separation, currentAltitude(moon, viewing), currentAzimuth(moon, viewing), currentAltitude(planet, viewing), currentAzimuth(planet, viewing));
                        candidate = refinePeak(candidate, "moon", id);
                        best.merge("moon-" + id, candidate, (a, b) -> a.separationDeg() <= b.separationDeg() ? a : b);
                    }
                }
            }
            List<CombinedAstronomyData.PlanetCoordinate> brightBodies = new ArrayList<>(entry.getValue().stream().filter(p -> p != null && List.of("mercury", "venus", "mars", "jupiter", "saturn", "uranus", "neptune").contains(p.id().toLowerCase(Locale.ROOT))).filter(p -> currentAltitude(p, viewing) >= 10.0 && isPlanetObservable(p)).toList());
            for (CombinedAstronomyData.PlanetCoordinate fixed : fixedCatalogBodies(viewing)) {
                SkyCatalog.Object object = SkyCatalog.byId(fixed.id());
                if (object != null && (object.kind() != SkyCatalog.Kind.STAR || object.magnitude() <= 2.0)
                        && currentAltitude(fixed, viewing) >= 10.0 && isPlanetObservable(fixed)) brightBodies.add(fixed);
            }
            for (int i = 0; i < brightBodies.size(); i++) for (int j = i + 1; j < brightBodies.size(); j++) {
                CombinedAstronomyData.PlanetCoordinate a = brightBodies.get(i), b = brightBodies.get(j);
                double separation = angularSeparation(a.ra(), a.dec(), b.ra(), b.dec());
                if (Double.isFinite(separation) && separation <= 6.0) {
                    CombinedAstronomyData.SkyEvent candidate = new CombinedAstronomyData.SkyEvent(date.toString(), dateViewingTime.toString(), a.name() == null ? a.id() : a.name(), b.name() == null ? b.id() : b.name(), separation, currentAltitude(a, viewing), currentAzimuth(a, viewing), currentAltitude(b, viewing), currentAzimuth(b, viewing));
                    if (!SkyCatalog.isFixedObject(a.id()) && !SkyCatalog.isFixedObject(b.id())) candidate = refinePeak(candidate, a.id(), b.id());
                    best.merge("pair-" + a.id() + "-" + b.id(), candidate, (x, y) -> x.separationDeg() <= y.separationDeg() ? x : y);
                }
            }
            if (moon != null && currentAltitude(moon, viewing) >= 10.0) {
                CombinedAstronomyData.PlanetCoordinate pleiades = bodyOrFixedStar("pleiades");
                double pleiadesAltitude = currentAltitude(pleiades, viewing);
                double pleiadesSeparation = angularSeparation(moon.ra(), moon.dec(), pleiades.ra(), pleiades.dec());
                if (pleiadesAltitude >= 10.0 && Double.isFinite(pleiadesSeparation) && pleiadesSeparation <= 8.0) {
                    CombinedAstronomyData.SkyEvent candidate = new CombinedAstronomyData.SkyEvent(date.toString(), viewingTime.toString(), "Moon", "the Pleiades (Seven Sisters)", pleiadesSeparation, currentAltitude(moon, viewing), currentAzimuth(moon, viewing), pleiadesAltitude, currentAzimuth(pleiades, viewing));
                    best.merge("moon-pleiades", candidate, (a, b) -> a.separationDeg() <= b.separationDeg() ? a : b);
                }
            }
        }
        return new ArrayList<>(best.values());
    }

    private static CombinedAstronomyData.SkyEvent refinePeak(CombinedAstronomyData.SkyEvent candidate, String firstId, String secondId) {
        if (candidate == null || candidate.separationDeg() > config.getDouble("astronomy.refineThresholdDeg", 8.0)) return candidate;
        try {
            LocalDate date = LocalDate.parse(candidate.date()); LocalTime center = LocalTime.parse(candidate.time());
            CombinedAstronomyData.SkyEvent best = candidate;
            int window = config.getInt("astronomy.refinePeakMinutes", 60), step = Math.max(5, config.getInt("astronomy.refineStepMinutes", 15));
            for (int offset = -window; offset <= window; offset += step) {
                if (!consumePeakRefinementBudget()) break;
                LocalTime sample = center.plusMinutes(offset); Map<String, CombinedAstronomyData.PlanetCoordinate> bodies = new HashMap<>();
                for (CombinedAstronomyData.PlanetCoordinate p : AstronomyApi.fetchPlanetCoordinates(date, sample)) if (p != null && p.id() != null) bodies.put(p.id().toLowerCase(Locale.ROOT), p);
                CombinedAstronomyData.PlanetCoordinate a = bodies.get(firstId), b = bodies.get(secondId); if (a == null || b == null) continue;
                double separation = angularSeparation(a.ra(), a.dec(), b.ra(), b.dec());
                if (Double.isFinite(separation) && separation < best.separationDeg()) {
                    ZonedDateTime viewing = ZonedDateTime.of(date, sample, ZoneId.of(LocationService.getTimezone()));
                    best = new CombinedAstronomyData.SkyEvent(date.toString(), sample.toString(), best.primary(), best.secondary(), separation, currentAltitude(a, viewing), currentAzimuth(a, viewing), currentAltitude(b, viewing), currentAzimuth(b, viewing));
                }
            }
            return best;
        } catch (Exception ignored) { return candidate; }
    }

    private static synchronized boolean consumePeakRefinementBudget() {
        LocalDate today = LocalDate.now(ZoneId.of(LocationService.getTimezone()));
        if (!today.equals(peakRefinementDate)) { peakRefinementDate = today; peakRefinementCalls = 0; }
        int limit = config.getInt("astronomy.maxPeakRefinementApiCallsPerDay", 12);
        if (peakRefinementCalls >= Math.max(0, limit)) return false;
        peakRefinementCalls++;
        return true;
    }

    private static LocalTime recommendedViewingTime(LocalDate date, CombinedAstronomyData.PlanetCoordinate sun, LocalTime fallback) {
        ZoneId zone = ZoneId.of(LocationService.getTimezone());
        double twilight = config.getDouble("astronomy.viewingTwilightAltitudeDeg", -12.0);
        int offset = config.getInt("astronomy.viewingOffsetMinutes", 15);
        for (int minute = 16 * 60; minute <= 23 * 60 + 30; minute++) {
            LocalTime candidate = LocalTime.of(minute / 60, minute % 60);
            if (currentAltitude(sun, ZonedDateTime.of(date, candidate, zone)) <= twilight) return candidate.plusMinutes(offset);
        }
        return fallback;
    }

    private static void checkUpcomingSkyEvents(Map<String, String> sequentialEvents) {
        if (!config.enabled("show.upcomingSkyEvents", true) || todaysApiData.upcomingSkyEvents == null) return;
        LocalDate today = LocalDate.now(ZoneId.of(LocationService.getTimezone()));
        int added = 0;
        for (CombinedAstronomyData.SkyEvent event : todaysApiData.upcomingSkyEvents) {
            try {
                LocalDate date = LocalDate.parse(event.date());
                LocalTime time = LocalTime.parse(event.time());
                if (date.isBefore(today) || date.isAfter(today.plusDays(config.getInt("astronomy.forecastDays", 3) - 1L))) continue;
                if (!WeatherService.isSkyLikelyClear(date, time)) continue;
                String when = date.equals(today) ? "Tonight around " + time.format(DateTimeFormatter.ofPattern("h:mm a")) : "On " + date.format(DateTimeFormatter.ofPattern("MMM d")) + " around " + time.format(DateTimeFormatter.ofPattern("h:mm a"));
                String english = when + ", the " + event.primary() + " will be close to " + event.secondary() + ", about " + Math.round(event.separationDeg()) + " degrees apart. Look toward " + AstroUtils.compassDirection(event.primaryAzimuthDeg()) + ", roughly " + Math.round(event.primaryAltitudeDeg()) + " degrees above the horizon.";
                sequentialEvents.put("upcoming_sky_" + added++, english);
                if (added >= 2) break;
            } catch (Exception ignored) { }
        }
    }

    private static boolean skyTooObscured() {
        WeatherService.SkyConditions sky = WeatherService.getCurrentSkyConditions();
        return sky != null && (sky.cloudCoverPercent() >= config.getInt("astronomy.noObjectCloudCoverPercent", 90)
                || (Double.isFinite(sky.visibilityKm()) && sky.visibilityKm() < config.getDouble("astronomy.noObjectVisibilityKm", 1.5)));
    }

    private static void checkSeasonal(List<String> ambientLines) {
        DialogueLine seasonalLine = LineManager.getSeasonalLine(LocalDate.now().getMonth());
        if (seasonalLine != null) {
            ambientLines.add(seasonalLine.text());
        }
    }
    
    private static void checkMeteorShowers(List<String> ambientLines) {
        if (!config.enabled("show.meteorShowers", true)) return;
        // Meteor showers are night-sky events. This ambient path used to bypass
        // the report's daylight gate and could announce a shower while the sun
        // was up.
        if (!isNightTime()) return;
        try {
            ZoneId zone = ZoneId.of(LocationService.getTimezone());
            List<MeteorShowers.Candidate> showers = MeteorShowers.visibleFrom(
                LocationService.getLatitude(), LocationService.getLongitude(), zone,
                config.getInt("meteors.lookaheadDays", 7),
                config.getDouble("meteors.minZHR", 20.0),
                config.getDouble("meteors.minAltitudeDeg", 20.0)
            );
            if (!showers.isEmpty()) {
                MeteorShowers.Candidate candidate = showers.get(0);
                String factual = com.cielcompanion.astronomy.AstronomyNarrativeFacts.meteorWindow(
                        candidate.shower.name, candidate.date, LocalDate.now(zone));
                if (!factual.isBlank() && !skyTooObscured()) ambientLines.add(factual);
            }
        } catch (Exception e) {
            System.err.println("Ciel Error: Failed to check for meteor showers fallback. " + e.getMessage());
        }
    }

    private static void checkEclipses(Map<String, String> sequentialEvents) {
        if (!config.enabled("show.eclipses", true)) return;
        LocalDate today = LocalDate.now(ZoneId.of(LocationService.getTimezone()));
        Optional<EclipseData.Event> eclipseOpt = EclipseData.findNextEvent(today, 2, 2);
        eclipseOpt.ifPresent(event -> {
            boolean isVisible = event.visibility().toLowerCase().contains("america");
            String typeKey = event.type().toLowerCase().contains("lunar") ? "lunar" : "solar";
            long daysUntil = java.time.temporal.ChronoUnit.DAYS.between(today, event.date());
            String lineKey = (daysUntil == 0) ? "today" : (daysUntil > 0) ? "upcoming" : "aftermath";
            if (!isVisible) lineKey = "notvisible";
            String katakanaDesc = event.description();
            LineManager.getEclipseLine(typeKey + "_" + lineKey).ifPresent(line ->
                sequentialEvents.put("eclipse", line.text().replace("{event_desc}", katakanaDesc))
            );
        });
    }
}


