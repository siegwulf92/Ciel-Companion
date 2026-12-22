package com.cielcompanion.service;

import com.cielcompanion.util.RuntimeProfile;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Properties;
import java.util.Locale;

public class Settings {

    private static long parseLong(String raw, long fallback, long min, long max) {
        try {
            long value = Long.parseLong(raw == null ? "" : raw.trim());
            return Math.max(min, Math.min(max, value));
        } catch (RuntimeException ex) {
            return fallback;
        }
    }

    private static final Object SETTINGS_LOCK = new Object();
    private static volatile long profileLastModified = Long.MIN_VALUE;
    private static volatile long secretsLastModified = Long.MIN_VALUE;
    private static volatile long lastReloadCheck;
    private static String COMPANION_NAME;
    private static String COMPANION_PERSONA;
    private static String TTS_PRIMARY_PROVIDER;
    private static String TTS_FALLBACK_PROVIDER;
    private static String TTS_INSTRUCTIONS;
    private static String LOCAL_TTS_VOICE_NAME;
    private static String LOCAL_TTS_LANGUAGE_CODE;
    private static String LOCAL_TTS_REFERENCE_FILE_NAME;
    private static String LOCAL_TTS_REFERENCE_DIRECTORY;
    private static String LOCAL_TTS_KOBOLD_ENDPOINT;
    private static boolean LOCAL_TTS_KOBOLD_ENABLED;
    private static String LOCAL_TTS_KOBOLD_RUNNER;
    private static String LOCAL_TTS_KOBOLD_MODEL;
    private static String LOCAL_TTS_KOBOLD_DIRECTORY;
    private static String LOCAL_TTS_KOBOLD_RUNNER_SHA256;
    private static String LOCAL_TTS_KOBOLD_MODEL_SHA256;
    private static String LOCAL_TTS_REFERENCE_SHA256;
    private static String FIXED_LINE_CACHE_VOICE_ID;
    private static int LOCAL_TTS_RATE;
    private static boolean LOCAL_TTS_FALLBACK_BEFORE_AZURE;
    private static boolean FIXED_LINE_MAINTENANCE_ENABLED;
    private static String FIXED_LINE_CACHE_DIRECTORY;
    private static int FIXED_LINE_MAINTENANCE_MAX_LINES;

    private static String VOICE_NAME_HINT;
    private static String VOICE_LANGUAGE_CODE;
    private static int TTS_RATE;
    private static int TTS_RATE_ANNOYED;
    private static long CHECK_INTERVAL_MS;
    private static boolean LOGGING_SHOW_VERBOSE_STATUS;
    private static long FIRST_GREETING_DELAY_SECONDS;
    private static long LOGIN_GREETING_DELAY_SECONDS;
    private static long UPDATE_STATUS_DELAY_SECONDS;
    private static int MIN_GLOBAL_GAP_SEC;
    
    private static int PHASE1_THRESHOLD_MIN;
    private static int PHASE2_THRESHOLD_MIN;
    private static int PHASE3_THRESHOLD_MIN;
    private static int PHASE4_THRESHOLD_MIN;
    private static volatile boolean IDLE_AUTO_LOCK_ENABLED;
    private static int PHASE1_MIN_GAP_SEC;
    private static int PHASE1_MAX_GAP_SEC;
    private static int PHASE2_MIN_GAP_SEC;
    private static int PHASE2_MAX_GAP_SEC;
    private static int PHASE3_MIN_GAP_SEC;
    private static int PHASE3_MAX_GAP_SEC;
    private static int PHASE4_MIN_GAP_SEC;
    private static int PHASE4_MAX_GAP_SEC;
    
    private static int SPECIAL_EVENT_INTER_SPEECH_MIN_SEC;
    private static int SPECIAL_EVENT_INTER_SPEECH_MAX_SEC;
    
    private static int RARE_CHANCE_PHASE1;
    private static int RARE_CHANCE_PHASE2;
    private static int RARE_CHANCE_PHASE3;
    private static int PHASE3_GAME_RARE_CHANCE;
    
    private static String BROWSER_PROCESSES_REGEX;
    private static String STREAMING_TITLE_REGEX;
    private static String PLAYER_PROCESSES_REGEX;
    private static volatile List<String> HARD_MUTE_PROCS;
    private static volatile List<String> AWARENESS_EXCLUSIONS;
    private static int MUTE_PERSISTENCE_THRESHOLD_MS;

    private static boolean HOTKEY_ENABLED;
    private static String HOTKEY_KEY;
    private static boolean HOTKEY_ALT_FALLBACK;
    private static boolean HOTKEY_CTRL_ALT_FALLBACK;
    private static boolean HOTKEY_VOLUME_MUTE_FALLBACK;
    private static long HOTKEY_RELEASE_TIMEOUT_MS;
    
    private static String DND_CAMPAIGN_PATH;
    private static String DND_KNOWLEDGE_MODE;
    private static String DND_LIVE_STATE_PATH;

    private static String ASTRONOMY_API_APPLICATION_ID;
    private static String ASTRONOMY_API_APPLICATION_SECRET;
    private static String IPGEOLOCATION_API_KEY;
    private static String WEATHER_API_KEY;

    // Location privacy is explicit and safe by default.  The configured mode
    // uses the user's local astronomy.properties/profile value only; it never
    // infers a location from the network or a VPN egress address.
    private static String LOCATION_MODE;
    private static boolean LOCATION_SPEAK_AREA;
    private static boolean LOCATION_SHARE_COORDINATES;
    private static boolean LOCATION_ALLOW_VPN_EGRESS;

    private static boolean HOLIDAY_NOTIFICATIONS_ENABLED;
    private static boolean HOLIDAY_NOTIFY_TODAY;
    private static boolean HOLIDAY_NOTIFY_TOMORROW;
    private static boolean HOLIDAY_INCLUDE_IDLE_REPORT;
    private static String HOLIDAY_CUSTOM_DATES;

    private static String AZURE_SPEECH_KEY;
    private static String AZURE_SPEECH_REGION;
    private static String AZURE_VOICE_NAME;
    private static long AZURE_MONTHLY_LIMIT_HOURS; 
    private static long AZURE_MONTHLY_LIMIT_CHARACTERS;

    // BreezeBlue is deliberately environment-first: API keys must not be
    // committed to ciel_secrets.properties or copied into paired releases.
    private static String BREEZE_API_KEY;
    private static String BREEZE_VOICE_ID;
    private static String BREEZE_MODEL;
    private static String BREEZE_LANGUAGE_CODE;
    private static boolean BREEZE_ENABLED;
    private static boolean BREEZE_PREFER_ALL;
    private static boolean BREEZE_CACHE_ENABLED;
    private static boolean BREEZE_PREFETCH_ENABLED;
    private static boolean BREEZE_REPORT_SYNTHESIS_ENABLED;
    private static boolean BREEZE_DYNAMIC_PRIMARY;
    private static long BREEZE_WARMUP_MIN_ENTRIES;
    private static boolean BREEZE_PRIME_OUTPUT;
    private static long BREEZE_DAILY_CREDIT_LIMIT;
    private static boolean BREEZE_LOCAL_FALLBACK_WHEN_PEER_OFFLINE;

    // --- NEW: AI ORCHESTRATION SETTINGS ---
    private static String LLM_PERSONALITY_URL; 
    private static String LLM_PERSONALITY_MODEL; 
    private static String LLM_EVALUATOR_URL; 
    private static String LLM_EVALUATOR_MODEL; 
    private static String LLM_LOGIC_URL; 
    private static String LLM_LOGIC_MODEL; 
    
    private static String LLM_LOCAL_LOGIC_FALLBACK_URL; 
    private static String LLM_LOCAL_LOGIC_FALLBACK_MODEL; 
    
    private static String LLM_ONLINE_FALLBACK_URL; 
    private static String LLM_ONLINE_FALLBACK_KEY;
    private static boolean AI_OBSERVER_ENABLED;

    // APC PowerChute monitoring is local-only. Credentials are never read
    // from a paired release; the observer fails closed when PowerChute is
    // absent or its files are stale.
    private static boolean UPS_ENABLED;
    private static String UPS_HOST;
    private static int UPS_PORT;
    private static String UPS_STATUS_URL;
    private static String UPS_LOG_PATH;
    private static String UPS_DATA_LOG_PATH;
    private static int UPS_POLL_INTERVAL_SECONDS;
    private static int UPS_CONFIRMATION_SAMPLES;
    private static int UPS_SHUTDOWN_DELAY_SECONDS;
    private static int UPS_STATUS_FRESH_SECONDS;
    private static int UPS_FORCE_SHUTDOWN_BATTERY_PERCENT;
    private static int UPS_FORCE_SHUTDOWN_REMAINING_SECONDS;
    private static boolean UPS_FORCE_SHUTDOWN_ENABLED;
    private static boolean UPS_RESTORE_ON_POWER;
    private static String UPS_BATTERY_REFERENCE_DATE;
    private static int UPS_BATTERY_REMINDER_YEARS;
    private static boolean UPS_BATTERY_REMINDER_ENABLED;
    private static int DEVICE_BATTERY_FORCE_SHUTDOWN_PERCENT;
    private static int DEVICE_BATTERY_FORCE_SHUTDOWN_REMAINING_SECONDS;
    private static boolean DEVICE_BATTERY_FORCE_SHUTDOWN_ENABLED;

    // Product capability policy is non-secret and may be overridden per
    // installation. Owner defaults preserve the full local capability set.
    private static String PRODUCT_TIER;
    private static String PRODUCT_CAPABILITIES;
    private static String PRODUCT_DENIED_CAPABILITIES;
    private static String PRODUCT_POLICY_VERSION;

    public static void initialize() {
        synchronized (SETTINGS_LOCK) {
            loadSettings();
        }
    }

    private static void loadSettings() {
        Properties props = new Properties();
        
        try (InputStream is = Settings.class.getResourceAsStream("/ciel_settings.properties")) {
            if (is == null) throw new RuntimeException("ciel_settings.properties not found on classpath");
            try (InputStreamReader isr = new InputStreamReader(is, StandardCharsets.UTF_8)) {
                props.load(isr);
            }
        } catch (Exception e) {
            System.err.println("Ciel FATAL ERROR: Failed to load settings from ciel_settings.properties.");
            throw new RuntimeException(e);
        }

        // Secrets are external to the application/release tree. An explicit
        // CIEL_SECRETS_PATH may be supplied for paired machines; otherwise
        // use the per-user location protected by Windows ACLs.
        String configuredSecrets = System.getenv("CIEL_SECRETS_PATH");
        Path externalSecrets = configuredSecrets != null && !configuredSecrets.isBlank()
                ? Path.of(configuredSecrets)
                : Path.of(System.getProperty("user.home"), ".cielcompanion", "secrets.properties");
        try {
            if (Files.isRegularFile(externalSecrets)) {
                try (InputStream isSecrets = Files.newInputStream(externalSecrets);
                     InputStreamReader isrSecrets = new InputStreamReader(isSecrets, StandardCharsets.UTF_8)) {
                    props.load(isrSecrets);
                    System.out.println("Ciel Debug: External secrets file loaded (path withheld).");
                }
            } else {
                System.out.println("Ciel Warning: External secrets file unavailable; API features may be disabled.");
            }
        } catch (Exception e) {
            System.err.println("Ciel Warning: Failed to load external secrets file; API features may be disabled.");
        }

        // Non-secret user overrides live outside the JAR so a profile can be
        // customized per person/device. Secret-looking keys are rejected from
        // this layer and remain restricted to the protected secrets file.
        Path profile = resolveProfilePath();
        try {
            if (Files.isRegularFile(profile)) {
                Properties overrides = new Properties();
                try (InputStream input = Files.newInputStream(profile);
                     InputStreamReader reader = new InputStreamReader(input, StandardCharsets.UTF_8)) {
                    overrides.load(reader);
                }
                for (String key : overrides.stringPropertyNames()) {
                    if (!isSensitiveProperty(key)) props.setProperty(key, overrides.getProperty(key));
                }
                System.out.println("Ciel Debug: External companion profile loaded.");
            }
        } catch (Exception e) {
            System.err.println("Ciel Warning: Failed to load companion profile; using prior settings: "
                    + e.getClass().getSimpleName());
        }

        try {
            COMPANION_NAME = props.getProperty("ciel.companion.name", "Ciel");
            COMPANION_PERSONA = props.getProperty("ciel.companion.persona",
                    "warm, attentive, expressive personal AI companion");
            TTS_PRIMARY_PROVIDER = props.getProperty("ciel.tts.primaryProvider", "breeze");
            TTS_FALLBACK_PROVIDER = props.getProperty("ciel.tts.fallbackProvider", "azure");
            TTS_INSTRUCTIONS = props.getProperty("ciel.tts.instructions", "");
            VOICE_NAME_HINT = props.getProperty("ciel.voiceNameHint", "Microsoft Haruka Desktop");
            VOICE_LANGUAGE_CODE = props.getProperty("ciel.voice.LanguageCode", "ja-JP");
            TTS_RATE = Integer.parseInt(props.getProperty("ciel.ttsRate", "0"));
            TTS_RATE_ANNOYED = Integer.parseInt(props.getProperty("ciel.ttsRate.annoyed", "-2"));
            CHECK_INTERVAL_MS = Long.parseLong(props.getProperty("ciel.checkIntervalMs", "50"));
            LOGGING_SHOW_VERBOSE_STATUS = Boolean.parseBoolean(props.getProperty("ciel.logging.showVerboseStatus", "false"));
            FIRST_GREETING_DELAY_SECONDS = Long.parseLong(props.getProperty("ciel.firstGreetingDelaySeconds", "5"));
            LOGIN_GREETING_DELAY_SECONDS = Long.parseLong(props.getProperty("ciel.loginGreetingDelaySeconds", "120"));
            UPDATE_STATUS_DELAY_SECONDS = Math.max(5, Math.min(10,
                    Long.parseLong(props.getProperty("ciel.updateStatusDelaySeconds", "7"))));
            MIN_GLOBAL_GAP_SEC = Integer.parseInt(props.getProperty("ciel.minGlobalGapSec", "5"));

            PHASE1_THRESHOLD_MIN = Integer.parseInt(props.getProperty("ciel.phase1ThresholdMin", "5"));
            PHASE2_THRESHOLD_MIN = Integer.parseInt(props.getProperty("ciel.phase2ThresholdMin", "10"));
            PHASE3_THRESHOLD_MIN = Integer.parseInt(props.getProperty("ciel.phase3ThresholdMin", "20"));
            PHASE4_THRESHOLD_MIN = Integer.parseInt(props.getProperty("ciel.phase4ThresholdMin", "27"));
            IDLE_AUTO_LOCK_ENABLED = Boolean.parseBoolean(props.getProperty("ciel.idleAutoLock.enabled",
                    Boolean.toString(!RuntimeProfile.isPublicBuild())).trim());

            PHASE1_MIN_GAP_SEC = Integer.parseInt(props.getProperty("ciel.phase1MinGapSec", "240"));
            PHASE1_MAX_GAP_SEC = Integer.parseInt(props.getProperty("ciel.phase1MaxGapSec", "360"));
            PHASE2_MIN_GAP_SEC = Integer.parseInt(props.getProperty("ciel.phase2MinGapSec", "180"));
            PHASE2_MAX_GAP_SEC = Integer.parseInt(props.getProperty("ciel.phase2MaxGapSec", "300"));
            PHASE3_MIN_GAP_SEC = Integer.parseInt(props.getProperty("ciel.phase3MinGapSec", "120"));
            PHASE3_MAX_GAP_SEC = Integer.parseInt(props.getProperty("ciel.phase3MaxGapSec", "240"));
            PHASE4_MIN_GAP_SEC = Integer.parseInt(props.getProperty("ciel.phase4MinGapSec", "3"));
            PHASE4_MAX_GAP_SEC = Integer.parseInt(props.getProperty("ciel.phase4MaxGapSec", "5"));

            SPECIAL_EVENT_INTER_SPEECH_MIN_SEC = Integer.parseInt(props.getProperty("ciel.specialEventInterSpeechMinGapSec", "2"));
            SPECIAL_EVENT_INTER_SPEECH_MAX_SEC = Integer.parseInt(props.getProperty("ciel.specialEventInterSpeechMaxSec", "5"));

            RARE_CHANCE_PHASE1 = Integer.parseInt(props.getProperty("ciel.rareChancePhase1", "4"));
            RARE_CHANCE_PHASE2 = Integer.parseInt(props.getProperty("ciel.rareChancePhase2", "7"));
            RARE_CHANCE_PHASE3 = Integer.parseInt(props.getProperty("ciel.rareChancePhase3", "20"));
            PHASE3_GAME_RARE_CHANCE = Integer.parseInt(props.getProperty("ciel.phase3GameRareChance", "10"));

            BROWSER_PROCESSES_REGEX = props.getProperty("ciel.browserProcessesRegex", "(?i)chrome\\.exe|msedge\\.exe|firefox\\.exe");
            STREAMING_TITLE_REGEX = props.getProperty("ciel.streamingTitleRegex", "(?i)YouTube|Netflix|Twitch");
            PLAYER_PROCESSES_REGEX = props.getProperty("ciel.playerProcessesRegex", "(?i)vlc\\.exe|mpv\\.exe");
            HARD_MUTE_PROCS = Arrays.asList(props.getProperty("ciel.hardMuteProcs", "").split(","));
            AWARENESS_EXCLUSIONS = Arrays.asList(props.getProperty("ciel.awareness.excludeProcs", "steam.exe,explorer.exe").toLowerCase().split(","));
            MUTE_PERSISTENCE_THRESHOLD_MS = Integer.parseInt(props.getProperty("ciel.mutePersistenceThresholdMs", "1500"));
            
            HOTKEY_ENABLED = Boolean.parseBoolean(props.getProperty("ciel.hotkey.enabled", "true"));
            HOTKEY_KEY = props.getProperty("ciel.hotkey.key", "F12");
            HOTKEY_ALT_FALLBACK = Boolean.parseBoolean(props.getProperty("ciel.hotkey.altFallback", "true"));
            HOTKEY_CTRL_ALT_FALLBACK = Boolean.parseBoolean(props.getProperty("ciel.hotkey.ctrlAltFallback", "true"));
            HOTKEY_VOLUME_MUTE_FALLBACK = Boolean.parseBoolean(props.getProperty("ciel.hotkey.volumeMuteFallback", "true"));
            HOTKEY_RELEASE_TIMEOUT_MS = parseLong(props.getProperty("ciel.hotkey.releaseTimeoutMs", "1200"), 1200L, 250L, 10000L);
            
            DND_CAMPAIGN_PATH = props.getProperty("dnd.campaignPath", "");
            DND_KNOWLEDGE_MODE = props.getProperty("dnd.knowledgeMode", "player").trim().toLowerCase(Locale.ROOT);
            if (!DND_KNOWLEDGE_MODE.equals("player") && !DND_KNOWLEDGE_MODE.equals("dm")) {
                DND_KNOWLEDGE_MODE = "player";
            }
            DND_LIVE_STATE_PATH = props.getProperty("dnd.liveStatePath", "").trim();
            
            ASTRONOMY_API_APPLICATION_ID = props.getProperty("astronomy.api.applicationId", "");
            ASTRONOMY_API_APPLICATION_SECRET = props.getProperty("astronomy.api.applicationSecret", "");
            IPGEOLOCATION_API_KEY = props.getProperty("api.ipgeolocation.key", ""); 
            WEATHER_API_KEY = firstNonBlank(System.getenv("WEATHER_API_KEY"),
                    firstNonBlank(props.getProperty("weather.apiKey", ""),
                            props.getProperty("WEATHER_API_KEY", "")));

            LOCATION_MODE = props.getProperty("ciel.location.mode", "configured").trim().toLowerCase(Locale.ROOT);
            if (!LOCATION_MODE.equals("configured") && !LOCATION_MODE.equals("physical")
                    && !LOCATION_MODE.equals("network") && !LOCATION_MODE.equals("none")) {
                System.err.println("Ciel Warning: Unknown ciel.location.mode; using configured mode.");
                LOCATION_MODE = "configured";
            }
            LOCATION_SPEAK_AREA = Boolean.parseBoolean(props.getProperty("ciel.location.speakArea", "false"));
            LOCATION_SHARE_COORDINATES = Boolean.parseBoolean(props.getProperty("ciel.location.shareCoordinates", "false"));
            LOCATION_ALLOW_VPN_EGRESS = Boolean.parseBoolean(props.getProperty("ciel.location.allowVpnEgress", "false"));

            HOLIDAY_NOTIFICATIONS_ENABLED = Boolean.parseBoolean(
                    props.getProperty("ciel.holidays.enabled", "true"));
            HOLIDAY_NOTIFY_TODAY = Boolean.parseBoolean(
                    props.getProperty("ciel.holidays.notifyToday", "true"));
            HOLIDAY_NOTIFY_TOMORROW = Boolean.parseBoolean(
                    props.getProperty("ciel.holidays.notifyTomorrow", "true"));
            HOLIDAY_INCLUDE_IDLE_REPORT = Boolean.parseBoolean(
                    props.getProperty("ciel.holidays.includeInIdleReport", "true"));
            HOLIDAY_CUSTOM_DATES = props.getProperty("ciel.holidays.customDates", "").trim();

            AZURE_SPEECH_KEY = props.getProperty("azure.speech.key", "");
            AZURE_SPEECH_REGION = props.getProperty("azure.speech.region", "");
            AZURE_VOICE_NAME = props.getProperty("azure.speech.voiceName", "ja-JP-NanamiNeural");
            AZURE_MONTHLY_LIMIT_HOURS = Long.parseLong(props.getProperty("azure.speech.limitHours", "5"));
            AZURE_MONTHLY_LIMIT_CHARACTERS = Long.parseLong(props.getProperty("azure.speech.limitCharacters", "450000"));

            // Local SAPI is an explicit, forward-facing option.  It never
            // receives credentials and falls back to the configured hosted
            // providers when the requested Windows voice is unavailable.
            LOCAL_TTS_VOICE_NAME = props.getProperty("ciel.localTts.voiceName", "Microsoft Haruka Desktop").trim();
            LOCAL_TTS_LANGUAGE_CODE = props.getProperty("ciel.localTts.languageCode", "ja-JP").trim();
            LOCAL_TTS_REFERENCE_FILE_NAME = props.getProperty(
                    "ciel.localTts.referenceFileName", "session restored...wav").trim();
            LOCAL_TTS_REFERENCE_DIRECTORY = props.getProperty(
                    "ciel.localTts.referenceDirectory", "Music").trim();
            LOCAL_TTS_KOBOLD_ENDPOINT = props.getProperty("ciel.localTts.koboldEndpoint", "").trim();
            LOCAL_TTS_KOBOLD_ENABLED = Boolean.parseBoolean(props.getProperty("ciel.localTts.koboldEnabled", "false"));
            LOCAL_TTS_KOBOLD_RUNNER = props.getProperty("ciel.localTts.koboldRunner", "").trim();
            LOCAL_TTS_KOBOLD_MODEL = props.getProperty("ciel.localTts.koboldModel", "").trim();
            LOCAL_TTS_KOBOLD_DIRECTORY = props.getProperty("ciel.localTts.koboldDirectory", "").trim();
            LOCAL_TTS_KOBOLD_RUNNER_SHA256 = props.getProperty("ciel.localTts.koboldRunnerSha256", "").trim();
            LOCAL_TTS_KOBOLD_MODEL_SHA256 = props.getProperty("ciel.localTts.koboldModelSha256", "").trim();
            LOCAL_TTS_REFERENCE_SHA256 = props.getProperty("ciel.localTts.referenceSha256", "").trim();
            FIXED_LINE_CACHE_VOICE_ID = props.getProperty(
                    "ciel.fixedLineCache.voiceId", "shuna-qwen-phonokana").trim();
            LOCAL_TTS_RATE = (int) parseLong(props.getProperty("ciel.localTts.rate", "0"), 0L, -10L, 10L);
            LOCAL_TTS_FALLBACK_BEFORE_AZURE = Boolean.parseBoolean(props.getProperty(
                    "ciel.localTts.fallbackBeforeAzure", Boolean.toString(!RuntimeProfile.isPublicBuild())));
            FIXED_LINE_MAINTENANCE_ENABLED = Boolean.parseBoolean(props.getProperty(
                    "ciel.fixedLineCache.maintenanceEnabled", "false"));
            FIXED_LINE_CACHE_DIRECTORY = props.getProperty(
                    "ciel.fixedLineCache.directory", "voice_cache/Shuna").trim();
            FIXED_LINE_MAINTENANCE_MAX_LINES = (int) parseLong(props.getProperty(
                    "ciel.fixedLineCache.maintenanceMaxLines", "2"), 2L, 1L, 4L);

            // Accept both the documented lowercase property and the
            // conventional uppercase secret-file name. Environment wins.
            BREEZE_API_KEY = firstNonBlank(System.getenv("BREEZE_API_KEY"),
                    firstNonBlank(props.getProperty("breeze.api.key", ""),
                            props.getProperty("BREEZE_API_KEY", "")));
            BREEZE_VOICE_ID = firstNonBlank(System.getenv("BREEZE_VOICE_ID"),
                    props.getProperty("breeze.tts.voiceId", ""));
            BREEZE_MODEL = props.getProperty("breeze.tts.model", "breeze-tts-2");
            BREEZE_LANGUAGE_CODE = props.getProperty("breeze.tts.languageCode", "en");
            BREEZE_ENABLED = Boolean.parseBoolean(props.getProperty("breeze.tts.enabled", "true"));
            BREEZE_PREFER_ALL = Boolean.parseBoolean(props.getProperty("breeze.tts.preferAll", "true"));
            BREEZE_CACHE_ENABLED = Boolean.parseBoolean(props.getProperty("breeze.tts.cache", "true"));
            BREEZE_PREFETCH_ENABLED = Boolean.parseBoolean(props.getProperty("breeze.tts.prefetch", "false"));
            BREEZE_REPORT_SYNTHESIS_ENABLED = Boolean.parseBoolean(props.getProperty("breeze.tts.reportSynthesis", "false"));
            BREEZE_DYNAMIC_PRIMARY = Boolean.parseBoolean(props.getProperty("breeze.tts.dynamicPrimary", "false"));
            BREEZE_WARMUP_MIN_ENTRIES = Long.parseLong(props.getProperty("breeze.tts.warmupMinEntries", "50"));
            BREEZE_PRIME_OUTPUT = Boolean.parseBoolean(props.getProperty("breeze.tts.primeOutput", "false"));
            BREEZE_DAILY_CREDIT_LIMIT = Long.parseLong(props.getProperty("breeze.tts.dailyCreditLimit", "400"));
            BREEZE_LOCAL_FALLBACK_WHEN_PEER_OFFLINE = Boolean.parseBoolean(
                    props.getProperty("breeze.tts.localFallbackWhenPeerOffline", "true"));

            AzureUsageTracker.setLimit(AZURE_MONTHLY_LIMIT_HOURS * 3600);
            AzureUsageTracker.setCharacterLimit(AZURE_MONTHLY_LIMIT_CHARACTERS);

            // --- AI ORCHESTRATION ---
            LLM_PERSONALITY_URL = props.getProperty("ciel.ai.personalityUrl", "http://localhost:11434/v1"); 
            LLM_PERSONALITY_MODEL = props.getProperty("ciel.ai.personalityModel", "gemma3:12b"); 
            
            LLM_EVALUATOR_URL = props.getProperty("ciel.ai.evaluatorUrl", "http://localhost:11434/v1"); 
            LLM_EVALUATOR_MODEL = props.getProperty("ciel.ai.evaluatorModel", "qwen3:8b");
            
            LLM_LOGIC_URL = props.getProperty("ciel.ai.logicUrl", "http://localhost:11434/v1");
            LLM_LOGIC_MODEL = props.getProperty("ciel.ai.logicModel", "deepseek-v3.1:671b-cloud");
            
            LLM_LOCAL_LOGIC_FALLBACK_URL = props.getProperty("ciel.ai.localLogicFallbackUrl", "http://localhost:1234/v1");
            LLM_LOCAL_LOGIC_FALLBACK_MODEL = props.getProperty("ciel.ai.localLogicFallbackModel", "phi-4-reasoning-plus");
            
            LLM_ONLINE_FALLBACK_URL = props.getProperty("ciel.ai.fallbackUrl", "https://api.openai.com/v1");
            LLM_ONLINE_FALLBACK_KEY = props.getProperty("ciel.ai.fallbackKey", "");
            AI_OBSERVER_ENABLED = Boolean.parseBoolean(props.getProperty("ciel.ai.observerEnabled", "true"));

            UPS_ENABLED = Boolean.parseBoolean(props.getProperty("ciel.ups.enabled", "true"));
            UPS_HOST = props.getProperty("ciel.ups.host", "127.0.0.1").trim();
            UPS_PORT = (int) parseLong(props.getProperty("ciel.ups.port", "6547"), 6547L, 1L, 65535L);
            UPS_STATUS_URL = props.getProperty("ciel.ups.statusUrl", "https://127.0.0.1:6547/REST/status").trim();
            UPS_LOG_PATH = props.getProperty("ciel.ups.logPath", "C:\\Program Files\\APC\\PowerChute Serial Shutdown\\agent\\log\\pcss.log").trim();
            UPS_DATA_LOG_PATH = props.getProperty("ciel.ups.dataLogPath", "C:\\Program Files\\APC\\PowerChute Serial Shutdown\\agent\\DataLog").trim();
            UPS_POLL_INTERVAL_SECONDS = (int) parseLong(props.getProperty("ciel.ups.pollIntervalSeconds", "15"), 15L, 5L, 300L);
            UPS_CONFIRMATION_SAMPLES = (int) parseLong(props.getProperty("ciel.ups.confirmationSamples", "2"), 2L, 1L, 10L);
            // The guardrail is intentionally bounded to the requested
            // 120-180 second window; user settings cannot weaken it.
            UPS_SHUTDOWN_DELAY_SECONDS = (int) parseLong(props.getProperty("ciel.ups.shutdownDelaySeconds", "180"), 180L, 120L, 180L);
            UPS_STATUS_FRESH_SECONDS = (int) parseLong(props.getProperty("ciel.ups.statusFreshSeconds", "120"), 120L, 15L, 3600L);
            UPS_FORCE_SHUTDOWN_BATTERY_PERCENT = (int) parseLong(props.getProperty("ciel.ups.forceShutdown.batteryPercent", "50"), 50L, 1L, 100L);
            UPS_FORCE_SHUTDOWN_REMAINING_SECONDS = (int) parseLong(props.getProperty("ciel.ups.forceShutdown.remainingSeconds", "60"), 60L, 15L, 3600L);
            UPS_FORCE_SHUTDOWN_ENABLED = Boolean.parseBoolean(props.getProperty("ciel.ups.forceShutdown.enabled", "true"));
            UPS_RESTORE_ON_POWER = Boolean.parseBoolean(props.getProperty("ciel.ups.restoreOnPower", "true"));
            UPS_BATTERY_REFERENCE_DATE = props.getProperty("ciel.ups.battery.referenceDate", "").trim();
            UPS_BATTERY_REMINDER_YEARS = (int) parseLong(props.getProperty("ciel.ups.battery.reminderYears", "4"), 4L, 3L, 5L);
            UPS_BATTERY_REMINDER_ENABLED = Boolean.parseBoolean(props.getProperty("ciel.ups.battery.reminderEnabled", "true"));
            DEVICE_BATTERY_FORCE_SHUTDOWN_PERCENT = (int) parseLong(props.getProperty("ciel.deviceBattery.forceShutdown.percent", "3"), 3L, 1L, 10L);
            DEVICE_BATTERY_FORCE_SHUTDOWN_REMAINING_SECONDS = (int) parseLong(props.getProperty("ciel.deviceBattery.forceShutdown.remainingSeconds", "60"), 60L, 15L, 3600L);
            DEVICE_BATTERY_FORCE_SHUTDOWN_ENABLED = Boolean.parseBoolean(props.getProperty("ciel.deviceBattery.forceShutdown.enabled", "true"));

            PRODUCT_TIER = props.getProperty("ciel.product.tier", "owner").trim().toLowerCase(Locale.ROOT);
            PRODUCT_CAPABILITIES = props.getProperty("ciel.product.capabilities", "*").trim();
            PRODUCT_DENIED_CAPABILITIES = props.getProperty("ciel.product.deniedCapabilities", "").trim();
            PRODUCT_POLICY_VERSION = props.getProperty("ciel.product.policyVersion", "1").trim();

            System.out.println("Ciel Debug: Settings loaded successfully.");

            profileLastModified = lastModified(resolveProfilePath());
            secretsLastModified = lastModified(externalSecrets);

        } catch (Exception e) {
            System.err.println("Ciel FATAL ERROR: Failed to parse settings.");
            throw new RuntimeException(e);
        }
    }

    /** Reload external profile/secrets changes without restarting the JVM. */
    public static boolean reloadIfChanged() {
        long now = System.currentTimeMillis();
        if (now - lastReloadCheck < 1000) return false;
        lastReloadCheck = now;
        Path profile = resolveProfilePath();
        Path secrets = resolveSecretsPath();
        long profileStamp = lastModified(profile);
        long secretsStamp = lastModified(secrets);
        if (profileStamp == profileLastModified && secretsStamp == secretsLastModified) return false;
        initialize();
        BreezeSpeechService.reloadConfiguration();
        if (!LOCAL_TTS_KOBOLD_ENABLED || !"qwen-local".equalsIgnoreCase(TTS_PRIMARY_PROVIDER)) {
            KoboldLocalTtsManager.shutdown();
        }
        System.out.println("Ciel Debug: External settings changed; live configuration reloaded.");
        return true;
    }

    private static Path resolveSecretsPath() {
        String configured = System.getenv("CIEL_SECRETS_PATH");
        return configured != null && !configured.isBlank() ? Path.of(configured)
                : Path.of(System.getProperty("user.home"), ".cielcompanion", "secrets.properties");
    }

    private static Path resolveProfilePath() {
        String configured = System.getenv("CIEL_PROFILE_PATH");
        if (configured != null && !configured.isBlank()) return Path.of(configured);
        Path perUser = Path.of(System.getProperty("user.home"), ".cielcompanion", "profile.properties");
        if (Files.isRegularFile(perUser)) return perUser;
        return Path.of("config", "companion.profile.properties");
    }

    private static long lastModified(Path path) {
        try { return Files.isRegularFile(path) ? Files.getLastModifiedTime(path).toMillis() : 0L; }
        catch (Exception ignored) { return -1L; }
    }

    private static boolean isSensitiveProperty(String key) {
        String lower = key == null ? "" : key.toLowerCase(Locale.ROOT);
        return lower.contains("secret") || lower.contains("password") || lower.contains("pass")
                || lower.endsWith(".key") || lower.contains("apikey") || lower.contains("api_key")
                || lower.contains("token");
    }

    public static String getVoiceNameHint() { return VOICE_NAME_HINT; }
    public static String getCompanionName() { return COMPANION_NAME; }
    public static String getCompanionPersona() { return COMPANION_PERSONA; }
    public static String getTtsPrimaryProvider() { return TTS_PRIMARY_PROVIDER; }
    public static String getTtsFallbackProvider() { return TTS_FALLBACK_PROVIDER; }
    public static String getTtsInstructions() { return TTS_INSTRUCTIONS; }
    public static String getLocalTtsVoiceName() { return LOCAL_TTS_VOICE_NAME; }
    public static String getLocalTtsLanguageCode() { return LOCAL_TTS_LANGUAGE_CODE; }
    public static String getLocalTtsReferenceFileName() { return LOCAL_TTS_REFERENCE_FILE_NAME; }
    public static String getLocalTtsReferenceDirectory() { return LOCAL_TTS_REFERENCE_DIRECTORY; }
    public static String getLocalTtsKoboldEndpoint() { return LOCAL_TTS_KOBOLD_ENDPOINT; }
    public static boolean isLocalTtsKoboldEnabled() { return LOCAL_TTS_KOBOLD_ENABLED; }
    public static String getLocalTtsKoboldRunner() { return LOCAL_TTS_KOBOLD_RUNNER; }
    public static String getLocalTtsKoboldModel() { return LOCAL_TTS_KOBOLD_MODEL; }
    public static String getLocalTtsKoboldDirectory() { return LOCAL_TTS_KOBOLD_DIRECTORY; }
    public static String getLocalTtsKoboldRunnerSha256() { return LOCAL_TTS_KOBOLD_RUNNER_SHA256; }
    public static String getLocalTtsKoboldModelSha256() { return LOCAL_TTS_KOBOLD_MODEL_SHA256; }
    public static String getLocalTtsReferenceSha256() { return LOCAL_TTS_REFERENCE_SHA256; }
    public static String getFixedLineCacheVoiceId() { return FIXED_LINE_CACHE_VOICE_ID; }
    public static int getLocalTtsRate() { return LOCAL_TTS_RATE; }
    public static boolean isLocalTtsFallbackBeforeAzure() { return LOCAL_TTS_FALLBACK_BEFORE_AZURE; }
    public static boolean isFixedLineMaintenanceEnabled() { return FIXED_LINE_MAINTENANCE_ENABLED; }
    public static String getFixedLineCacheDirectory() { return FIXED_LINE_CACHE_DIRECTORY; }
    public static int getFixedLineMaintenanceMaxLines() { return FIXED_LINE_MAINTENANCE_MAX_LINES; }
    public static String getVoiceLanguageCode() { return VOICE_LANGUAGE_CODE; }
    public static int getTtsRate() { return TTS_RATE; }
    public static int getTtsRateAnnoyed() { return TTS_RATE_ANNOYED; }
    public static long getCheckIntervalMs() { return CHECK_INTERVAL_MS; }
    public static boolean isVerboseLoggingEnabled() { return LOGGING_SHOW_VERBOSE_STATUS; }
    public static long getFirstGreetingDelaySeconds() { return FIRST_GREETING_DELAY_SECONDS; }
    public static long getLoginGreetingDelaySeconds() { return LOGIN_GREETING_DELAY_SECONDS; }
    public static long getUpdateStatusDelaySeconds() { return UPDATE_STATUS_DELAY_SECONDS; }
    public static int getMinGlobalGapSec() { return MIN_GLOBAL_GAP_SEC; }
    public static int getPhase1ThresholdMin() { return PHASE1_THRESHOLD_MIN; }
    public static int getPhase2ThresholdMin() { return PHASE2_THRESHOLD_MIN; }
    public static int getPhase3ThresholdMin() { return PHASE3_THRESHOLD_MIN; }
    public static int getPhase4ThresholdMin() { return PHASE4_THRESHOLD_MIN; }
    public static boolean isIdleAutoLockEnabled() { return IDLE_AUTO_LOCK_ENABLED; }
    public static int getPhase1MinGapSec() { return PHASE1_MIN_GAP_SEC; }
    public static int getPhase1MaxGapSec() { return PHASE1_MAX_GAP_SEC; }
    public static int getPhase2MinGapSec() { return PHASE2_MIN_GAP_SEC; }
    public static int getPhase2MaxGapSec() { return PHASE2_MAX_GAP_SEC; }
    public static int getPhase3MinGapSec() { return PHASE3_MIN_GAP_SEC; }
    public static int getPhase3MaxGapSec() { return PHASE3_MAX_GAP_SEC; }
    public static int getPhase4MinGapSec() { return PHASE4_MIN_GAP_SEC; }
    public static int getPhase4MaxGapSec() { return PHASE4_MAX_GAP_SEC; }
    public static int getSpecialEventInterSpeechMinSec() { return SPECIAL_EVENT_INTER_SPEECH_MIN_SEC; }
    public static int getSpecialEventInterSpeechMaxSec() { return SPECIAL_EVENT_INTER_SPEECH_MAX_SEC; }
    public static int getRareChancePhase1() { return RARE_CHANCE_PHASE1; }
    public static int getRareChancePhase2() { return RARE_CHANCE_PHASE2; }
    public static int getRareChancePhase3() { return RARE_CHANCE_PHASE3; }
    public static int getPhase3GameRareChance() { return PHASE3_GAME_RARE_CHANCE; }
    public static String getBrowserProcessesRegex() { return BROWSER_PROCESSES_REGEX; }
    public static String getStreamingTitleRegex() { return STREAMING_TITLE_REGEX; }
    public static String getPlayerProcessesRegex() { return PLAYER_PROCESSES_REGEX; }
    public static List<String> getHardMuteProcs() { return HARD_MUTE_PROCS; }
    public static List<String> getAwarenessExclusions() { return AWARENESS_EXCLUSIONS; }
    public static int getMutePersistenceThresholdMs() { return MUTE_PERSISTENCE_THRESHOLD_MS; }
    public static boolean isHotkeyEnabled() { return HOTKEY_ENABLED; }
    public static String getHotkeyKey() { return HOTKEY_KEY; }
    public static boolean isHotkeyAltFallbackEnabled() { return HOTKEY_ALT_FALLBACK; }
    public static boolean isHotkeyCtrlAltFallbackEnabled() { return HOTKEY_CTRL_ALT_FALLBACK; }
    public static boolean isHotkeyVolumeMuteFallbackEnabled() { return HOTKEY_VOLUME_MUTE_FALLBACK; }
    public static long getHotkeyReleaseTimeoutMs() { return HOTKEY_RELEASE_TIMEOUT_MS; }
    public static String getDndCampaignPath() { return DND_CAMPAIGN_PATH; }
    public static String getDndKnowledgeMode() { return DND_KNOWLEDGE_MODE; }
    public static String getDndLiveStatePath() { return DND_LIVE_STATE_PATH; }
    public static String getAstronomyApiApplicationId() { return ASTRONOMY_API_APPLICATION_ID; }
    public static String getAstronomyApiApplicationSecret() { return ASTRONOMY_API_APPLICATION_SECRET; }
    public static String getIpGeolocationApiKey() { return IPGEOLOCATION_API_KEY; }
    public static String getWeatherApiKey() { return WEATHER_API_KEY; }
    public static String getLocationMode() { return LOCATION_MODE; }
    public static boolean isLocationSpeakAreaEnabled() { return LOCATION_SPEAK_AREA; }
    public static boolean isLocationCoordinateSharingEnabled() { return LOCATION_SHARE_COORDINATES; }
    public static boolean isLocationVpnEgressAllowed() { return LOCATION_ALLOW_VPN_EGRESS; }
    public static boolean areHolidayNotificationsEnabled() { return HOLIDAY_NOTIFICATIONS_ENABLED; }
    public static boolean isHolidayNotifyTodayEnabled() { return HOLIDAY_NOTIFY_TODAY; }
    public static boolean isHolidayNotifyTomorrowEnabled() { return HOLIDAY_NOTIFY_TOMORROW; }
    public static boolean isHolidayIncludedInIdleReport() { return HOLIDAY_INCLUDE_IDLE_REPORT; }
    public static String getHolidayCustomDates() { return HOLIDAY_CUSTOM_DATES; }
    public static String getAzureSpeechKey() { return AZURE_SPEECH_KEY; }
    public static String getAzureSpeechRegion() { return AZURE_SPEECH_REGION; }
    public static String getAzureVoiceName() { return AZURE_VOICE_NAME; }
    public static String getBreezeApiKey() { return BREEZE_API_KEY; }
    public static String getBreezeVoiceId() { return BREEZE_VOICE_ID; }
    public static String getBreezeModel() { return BREEZE_MODEL; }
    public static String getBreezeLanguageCode() { return BREEZE_LANGUAGE_CODE; }
    public static boolean isBreezeEnabled() { return BREEZE_ENABLED; }
    public static boolean isBreezePreferAll() { return BREEZE_PREFER_ALL; }
    public static boolean isBreezeCacheEnabled() { return BREEZE_CACHE_ENABLED; }
    public static boolean isBreezePrefetchEnabled() { return BREEZE_PREFETCH_ENABLED; }
    public static boolean isBreezeReportSynthesisEnabled() { return BREEZE_REPORT_SYNTHESIS_ENABLED; }
    public static boolean isBreezeDynamicPrimary() { return BREEZE_DYNAMIC_PRIMARY; }
    public static long getBreezeWarmupMinEntries() { return BREEZE_WARMUP_MIN_ENTRIES; }
    public static boolean isBreezePrimeOutput() { return BREEZE_PRIME_OUTPUT; }
    public static long getBreezeDailyCreditLimit() { return BREEZE_DAILY_CREDIT_LIMIT; }
    public static boolean isBreezeLocalFallbackWhenPeerOffline() {
        return BREEZE_LOCAL_FALLBACK_WHEN_PEER_OFFLINE;
    }

    public static String getLlmPersonalityUrl() { return LLM_PERSONALITY_URL; }
    public static String getLlmPersonalityModel() { return LLM_PERSONALITY_MODEL; }
    public static String getLlmEvaluatorUrl() { return LLM_EVALUATOR_URL; }
    public static String getLlmEvaluatorModel() { return LLM_EVALUATOR_MODEL; }
    public static String getLlmLogicUrl() { return LLM_LOGIC_URL; }
    public static String getLlmLogicModel() { return LLM_LOGIC_MODEL; }
    
    public static String getLlmLocalLogicFallbackUrl() { return LLM_LOCAL_LOGIC_FALLBACK_URL; }
    public static String getLlmLocalLogicFallbackModel() { return LLM_LOCAL_LOGIC_FALLBACK_MODEL; }
    
    public static String getLlmOnlineFallbackUrl() { return LLM_ONLINE_FALLBACK_URL; }
    public static String getLlmOnlineFallbackKey() { return LLM_ONLINE_FALLBACK_KEY; }
    public static boolean isAiObserverEnabled() { return AI_OBSERVER_ENABLED; }
    public static boolean isUpsEnabled() { return UPS_ENABLED; }
    public static String getUpsHost() { return UPS_HOST; }
    public static int getUpsPort() { return UPS_PORT; }
    public static String getUpsStatusUrl() { return UPS_STATUS_URL; }
    public static String getUpsLogPath() { return UPS_LOG_PATH; }
    public static String getUpsDataLogPath() { return UPS_DATA_LOG_PATH; }
    public static int getUpsPollIntervalSeconds() { return UPS_POLL_INTERVAL_SECONDS; }
    public static int getUpsConfirmationSamples() { return UPS_CONFIRMATION_SAMPLES; }
    public static int getUpsShutdownDelaySeconds() { return UPS_SHUTDOWN_DELAY_SECONDS; }
    public static int getUpsStatusFreshSeconds() { return UPS_STATUS_FRESH_SECONDS; }
    public static int getUpsForceShutdownBatteryPercent() { return UPS_FORCE_SHUTDOWN_BATTERY_PERCENT; }
    public static int getUpsForceShutdownRemainingSeconds() { return UPS_FORCE_SHUTDOWN_REMAINING_SECONDS; }
    public static boolean isUpsForceShutdownEnabled() { return UPS_FORCE_SHUTDOWN_ENABLED; }
    public static boolean isUpsRestoreOnPowerEnabled() { return UPS_RESTORE_ON_POWER; }
    public static String getUpsBatteryReferenceDate() { return UPS_BATTERY_REFERENCE_DATE; }
    public static int getUpsBatteryReminderYears() { return UPS_BATTERY_REMINDER_YEARS; }
    public static boolean isUpsBatteryReminderEnabled() { return UPS_BATTERY_REMINDER_ENABLED; }
    public static int getDeviceBatteryForceShutdownPercent() { return DEVICE_BATTERY_FORCE_SHUTDOWN_PERCENT; }
    public static int getDeviceBatteryForceShutdownRemainingSeconds() { return DEVICE_BATTERY_FORCE_SHUTDOWN_REMAINING_SECONDS; }
    public static boolean isDeviceBatteryForceShutdownEnabled() { return DEVICE_BATTERY_FORCE_SHUTDOWN_ENABLED; }
    public static String getProductTier() { return PRODUCT_TIER; }
    public static String getProductCapabilities() { return PRODUCT_CAPABILITIES; }
    public static String getProductDeniedCapabilities() { return PRODUCT_DENIED_CAPABILITIES; }
    public static String getProductPolicyVersion() { return PRODUCT_POLICY_VERSION; }

    private static String firstNonBlank(String preferred, String fallback) {
        return preferred != null && !preferred.isBlank() ? preferred : fallback;
    }
}
