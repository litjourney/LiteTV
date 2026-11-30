package com.cabletv.player.config;

import android.content.Context;

import com.orhanobut.hawk.Hawk;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import xyz.doikki.videoplayer.player.VideoViewConfig;

public class AppConfig {

    /** Where the values live; swapped for an in-memory store by tests. */
    private static volatile SettingsStore sStore = new HawkStore();

    /**
     * In-memory read-through cache so hot UI paths (RecyclerView onBindViewHolder, HUD ticks,
     * playback header resolution) never repeat Hawk decryption and Gson parsing on the main thread.
     */
    private static final java.util.concurrent.ConcurrentHashMap<String, Object> sCache =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final Object NULL_SENTINEL = new Object();

    /** Coalesces rapid channel-zapping writes of last_channel_url off the main thread. */
    private static final java.util.concurrent.atomic.AtomicReference<String> sPendingLastChannelUrl =
            new java.util.concurrent.atomic.AtomicReference<>();
    private static final java.util.concurrent.ExecutorService sAsyncWriteExecutor =
            java.util.concurrent.Executors.newSingleThreadExecutor(runnable -> {
                Thread t = new Thread(runnable, "config-io");
                t.setDaemon(true);
                return t;
            });

    /** Told which setting changed whenever one is written. */
    public interface OnSettingsChangedListener {
        void onSettingsChanged(java.util.Set<String> keys);
    }

    private static final java.util.List<OnSettingsChangedListener> sListeners =
            new java.util.concurrent.CopyOnWriteArrayList<>();

    public static void addSettingsListener(OnSettingsChangedListener listener) {
        if (listener != null && !sListeners.contains(listener)) {
            sListeners.add(listener);
        }
    }

    public static void removeSettingsListener(OnSettingsChangedListener listener) {
        sListeners.remove(listener);
    }

    /** Clears the read-through memory cache (called on Application startup and store swaps). */
    public static void clearCache() {
        sPendingLastChannelUrl.set(null);
        sCache.clear();
    }

    /** Swaps the storage. Tests inject {@link MemoryStore}; production never calls this. */
    public static void useStore(SettingsStore store) {
        if (store != null) {
            sStore = store;
            clearCache();
        }
    }

    /**
     * Whether a change to these keys affects the channel list.
     *
     * <p>Asked by the player so it does not have to know the storage keys: renaming one here used
     * to mean hunting the string down in another package.
     */
    public static boolean affectsPlaylist(java.util.Set<String> keys) {
        return keys.contains(M3U_URL_KEY) || keys.contains(M3U_FILE_PATH_KEY)
                || keys.contains(MERGE_SAME_NAME_CHANNELS_KEY)
                || keys.contains(USER_AGENT_KEY);
    }

    /** Whether a change to these keys affects the guide. */
    public static boolean affectsGuide(java.util.Set<String> keys) {
        return affectsGuideSource(keys) || keys.contains(USER_AGENT_KEY);
    }

    /**
     * Whether a change to these keys replaces which EPG feed is used (requiring cached programmes
     * from the previous feed to be discarded). Transport-only changes such as User-Agent do not
     * invalidate already-cached programmes from the same feed.
     */
    public static boolean affectsGuideSource(java.util.Set<String> keys) {
        return keys.contains(EPG_URL_KEY) || keys.contains(EPG_PREFERENCE_KEY);
    }

    /** Whether a change to these keys affects stream request headers (e.g. User-Agent). */
    public static boolean affectsPlaybackHeaders(java.util.Set<String> keys) {
        return keys.contains(USER_AGENT_KEY) || keys.contains(USER_AGENT_OVERRIDE_KEY);
    }

    /** Whether a change to these keys affects sidebar and HUD opacity. */
    public static boolean affectsOpacity(java.util.Set<String> keys) {
        return keys.contains(SIDEBAR_OPACITY_KEY);
    }

    @SuppressWarnings("unchecked")
    private static <T> T read(String key, T defaultValue) {
        Object cached = sCache.get(key);
        if (cached != null) {
            return cached == NULL_SENTINEL ? defaultValue : (T) cached;
        }
        T value = sStore.get(key, defaultValue);
        sCache.put(key, value != null ? value : NULL_SENTINEL);
        return value;
    }

    /**
     * Writes a value and tells the listeners.
     *
     * <p>Notification lives here rather than in each setter: a new setting then cannot be added
     * without also notifying, which is how the old "compare config signatures on resume" scheme
     * drifted out of step with the settings it was watching.
     */
    private static void write(String key, Object value) {
        sCache.put(key, value != null ? value : NULL_SENTINEL);
        sStore.put(key, value);
        notifyListeners(key);
    }

    private static void notifyListeners(String key) {
        if (sListeners.isEmpty()) {
            return;
        }
        java.util.Set<String> keys = new java.util.HashSet<>();
        keys.add(key);
        for (OnSettingsChangedListener listener : sListeners) {
            try {
                listener.onSettingsChanged(keys);
            } catch (RuntimeException e) {
                // A listener must never break the write it is being told about. java.util.logging
                // rather than android.util.Log: this layer is meant to run in plain JVM tests.
                java.util.logging.Logger.getLogger("AppConfig")
                        .log(java.util.logging.Level.WARNING,
                                "Settings listener threw for " + key, e);
            }
        }
    }

    private static final String M3U_URL_KEY = "app_m3u_url";
    private static final String EPG_URL_KEY = "app_epg_url";
    private static final String WEB_SERVER_ENABLED_KEY = "app_web_server_enabled";
    private static final String WEB_SERVER_PORT_KEY = "app_web_server_port";
    public static final String SIDEBAR_OPACITY_KEY = "app_sidebar_opacity";
    public static final String M3U_FILE_PATH_KEY = "app_m3u_file_path";
    public static final String EPG_DISPLAY_KEY = "app_epg_display_enabled";
    private static final String EPG_CACHE_VALIDITY_HOURS_KEY = "app_epg_cache_hours";
    private static final String LAST_CHANNEL_URL_KEY = "app_last_channel_url";
    private static final String FAVORITE_CHANNELS_KEY = "app_favorite_channels";
    private static final String EPG_PREFERENCE_KEY = "app_epg_preference";
    private static final String M3U_EPG_URLS_KEY = "app_m3u_epg_urls";
    private static final String VIDEO_RENDER_MODE_KEY = "app_video_render_mode";
    private static final String VIDEO_DECODE_MODE_KEY = "app_video_decode_mode";
    private static final String VIDEO_TUNNELING_KEY = "app_video_tunneling";
    private static final String UPDATE_AUTO_CHECK_KEY = "app_update_auto_check";
    private static final String UPDATE_LAST_CHECK_KEY = "app_update_last_check_ms";
    private static final String UPDATE_LAST_ERROR_KEY = "app_update_last_error";
    private static final String UPDATE_PENDING_VERSION_KEY = "app_update_pending_version";
    private static final String UPDATE_PENDING_NAME_KEY = "app_update_pending_name";
    private static final String MERGE_SAME_NAME_CHANNELS_KEY = "app_merge_same_name_channels";
    private static final String CATCHUP_BADGE_KEY = "app_catchup_badge";
    private static final String USER_AGENT_KEY = "app_user_agent";
    private static final String USER_AGENT_OVERRIDE_KEY = "app_user_agent_override";

    public static final int MAX_USER_AGENT_LENGTH = 512;

    private static final String DEFAULT_EPG_URL = "";
    /**
     * Which EPG source wins when both a user-configured URL and one embedded in the M3U exist.
     * auto: user URL first, fall back to the M3U's; m3u: M3U's first, fall back to the user's;
     * user: only ever the user's. The playlist-embedded feed is always a candidate, never a
     * requirement: a playlist without one simply leaves those slots empty.
     */
    public static final String EPG_PREFERENCE_AUTO = "auto";
    public static final String EPG_PREFERENCE_M3U = "m3u";
    public static final String EPG_PREFERENCE_USER = "user";
    private static final int DEFAULT_WEB_SERVER_PORT = 8899;
    private static final int DEFAULT_EPG_CACHE_HOURS = 24; // EPG 缓存 24 小时后刷新

    // M3U URL
    public static String getM3uUrl() {
        return read(M3U_URL_KEY, "");
    }

    public static void setM3uUrl(String url) {
        write(M3U_URL_KEY, url);
    }

    // EPG URL
    public static String getEpgUrl() {
        return read(EPG_URL_KEY, DEFAULT_EPG_URL);
    }

    public static void setEpgUrl(String url) {
        write(EPG_URL_KEY, url);
    }

    /** EPG source priority; see the constants for the three meanings. */
    public static String getEpgPreference() {
        String preference = read(EPG_PREFERENCE_KEY, EPG_PREFERENCE_AUTO);
        if (!EPG_PREFERENCE_AUTO.equals(preference)
                && !EPG_PREFERENCE_M3U.equals(preference)
                && !EPG_PREFERENCE_USER.equals(preference)) {
            return EPG_PREFERENCE_AUTO;
        }
        return preference;
    }

    public static void setEpgPreference(String preference) {
        write(EPG_PREFERENCE_KEY, preference);
    }

    /** EPG feed URLs the playlist itself declared, in playlist order (first is primary). */
    public static List<String> getM3uEpgUrls() {
        List<String> urls = read(M3U_EPG_URLS_KEY, null);
        return urls != null ? new ArrayList<>(urls) : new ArrayList<String>();
    }

    public static void setM3uEpgUrls(List<String> urls) {
        write(M3U_EPG_URLS_KEY, urls == null ? new ArrayList<String>() : new ArrayList<>(urls));
    }

    /**
     * The EPG sources to try, in order, given the configured preference. Empty when nothing is
     * available at all. Callers treat the first entry as primary (e.g. for DIYP mode).
     */
    public static List<String> resolveEpgUrls() {
        String userUrl = getEpgUrl();
        List<String> m3uUrls = getM3uEpgUrls();
        String preference = getEpgPreference();

        if (EPG_PREFERENCE_M3U.equals(preference)) {
            if (!m3uUrls.isEmpty()) {
                return m3uUrls;
            }
            return userUrl.isEmpty() ? Collections.<String>emptyList()
                    : Collections.singletonList(userUrl);
        }
        if (EPG_PREFERENCE_USER.equals(preference)) {
            return userUrl.isEmpty() ? Collections.<String>emptyList()
                    : Collections.singletonList(userUrl);
        }
        // auto: the user's own source wins when they bothered to set one.
        if (!userUrl.isEmpty()) {
            return Collections.singletonList(userUrl);
        }
        return m3uUrls;
    }

    /**
     * How video frames reach the screen. A SurfaceView (default) keeps the picture sharp and lets
     * the SoC deinterlace 1080i feeds; a TextureView is the fallback for devices whose SurfaceView
     * misbehaves. Changing it needs an app restart: the player config is read once per process.
     */
    public static final int RENDER_SURFACE = 0;
    public static final int RENDER_TEXTURE = 1;

    public static int getVideoRenderMode() {
        int mode = read(VIDEO_RENDER_MODE_KEY, RENDER_SURFACE);
        return mode == RENDER_TEXTURE ? RENDER_TEXTURE : RENDER_SURFACE;
    }

    public static void setVideoRenderMode(int mode) {
        write(VIDEO_RENDER_MODE_KEY, mode == RENDER_TEXTURE ? RENDER_TEXTURE : RENDER_SURFACE);
    }

    /**
     * Which decoder the player should use; see {@link VideoViewConfig} for the meanings. Software
     * decoding rescues channels whose hardware decoder is broken on a particular device, at the
     * cost of smoothness. Needs an app restart.
     */
    public static int getVideoDecodeMode() {
        int mode = read(VIDEO_DECODE_MODE_KEY, VideoViewConfig.DECODE_AUTO);
        if (mode != VideoViewConfig.DECODE_HARDWARE && mode != VideoViewConfig.DECODE_SOFTWARE) {
            return VideoViewConfig.DECODE_AUTO;
        }
        return mode;
    }

    public static void setVideoDecodeMode(int mode) {
        write(VIDEO_DECODE_MODE_KEY, mode);
    }

    /**
     * Whether decoded frames may bypass the compositor and go straight to the display
     * ("tunneling"). Off by default because it has device-specific quirks; on Amlogic-based TVs it
     * is the path that lets the hardware video pipeline handle scaling, deinterlacing and refresh
     * rate. Needs an app restart.
     */
    public static boolean isTunnelingEnabled() {
        return read(VIDEO_TUNNELING_KEY, false);
    }

    public static void setTunnelingEnabled(boolean enabled) {
        write(VIDEO_TUNNELING_KEY, enabled);
    }

    // Web Server
    public static boolean isWebServerEnabled() {
        return read(WEB_SERVER_ENABLED_KEY, true);  // Default: enabled for first launch
    }

    public static void setWebServerEnabled(boolean enabled) {
        write(WEB_SERVER_ENABLED_KEY, enabled);
    }

    public static int getWebServerPort() {
        return read(WEB_SERVER_PORT_KEY, DEFAULT_WEB_SERVER_PORT);
    }

    public static void setWebServerPort(int port) {
        write(WEB_SERVER_PORT_KEY, port);
    }

    /** How solid the channel-list panels are painted: 0 translucent, 1 semi-opaque, 2 opaque. */
    public static final int SIDEBAR_TRANSLUCENT = 0;
    public static final int SIDEBAR_SEMI_OPAQUE = 1;
    public static final int SIDEBAR_OPAQUE = 2;

    public static int getSidebarOpacity() {
        int level = read(SIDEBAR_OPACITY_KEY, SIDEBAR_TRANSLUCENT);
        return level >= SIDEBAR_TRANSLUCENT && level <= SIDEBAR_OPAQUE ? level : SIDEBAR_TRANSLUCENT;
    }

    public static void setSidebarOpacity(int level) {
        write(SIDEBAR_OPACITY_KEY, level);
    }

    // M3U File path (for uploaded files)
    public static String getM3uFilePath() {
        return read(M3U_FILE_PATH_KEY, "");
    }

    public static void setM3uFilePath(String path) {
        write(M3U_FILE_PATH_KEY, path);
    }

    // EPG Display toggle
    public static boolean isEpgDisplayEnabled() {
        return read(EPG_DISPLAY_KEY, true);  // Default: enabled
    }

    public static void setEpgDisplayEnabled(boolean enabled) {
        write(EPG_DISPLAY_KEY, enabled);
    }

    // EPG cache management. How old the data may get lives here; whether the data on disk is
    // still usable is answered by EpgCache alone, so the two cannot disagree.
    public static int getEpgCacheValidityHours() {
        return read(EPG_CACHE_VALIDITY_HOURS_KEY, DEFAULT_EPG_CACHE_HOURS);
    }

    public static void setEpgCacheValidityHours(int hours) {
        write(EPG_CACHE_VALIDITY_HOURS_KEY, hours);
    }

    // Last played channel URL (for resume playback on app startup)
    public static String getLastChannelUrl() {
        return read(LAST_CHANNEL_URL_KEY, "");
    }

    /**
     * Updates the remembered channel immediately in memory and persists it off the main thread
     * when backed by Hawk, so rapid channel zapping never stalls on synchronous encrypted disk IO.
     */
    public static void setLastChannelUrl(String url) {
        String safe = url == null ? "" : url;
        sCache.put(LAST_CHANNEL_URL_KEY, safe);
        SettingsStore store = sStore;
        if (store instanceof HawkStore) {
            if (sPendingLastChannelUrl.getAndSet(safe) == null) {
                sAsyncWriteExecutor.execute(() -> {
                    String latest = sPendingLastChannelUrl.getAndSet(null);
                    if (latest != null && sStore == store) {
                        store.put(LAST_CHANNEL_URL_KEY, latest);
                    }
                });
            }
        } else {
            store.put(LAST_CHANNEL_URL_KEY, safe);
        }
        notifyListeners(LAST_CHANNEL_URL_KEY);
    }

    /**
     * Names of the channels the user marked as favourites, oldest first. Names rather than URLs:
     * a playlist may hand out a different URL for the same channel on every refresh.
     */
    public static List<String> getFavoriteChannels() {
        List<String> names = read(FAVORITE_CHANNELS_KEY, null);
        return names != null ? new ArrayList<>(names) : new ArrayList<String>();
    }

    public static void setFavoriteChannels(List<String> names) {
        write(FAVORITE_CHANNELS_KEY, new ArrayList<>(names));
    }

    // Self-update. The install itself is user-initiated; these keys only remember the user's
    // preference and what the last automatic check found.
    public static boolean isUpdateAutoCheckEnabled() {
        return read(UPDATE_AUTO_CHECK_KEY, true);  // Default: on, at most once a day
    }

    public static void setUpdateAutoCheckEnabled(boolean enabled) {
        write(UPDATE_AUTO_CHECK_KEY, enabled);
    }

    /** When the last check (automatic or manual) completed; 0 when never. */
    public static long getUpdateLastCheckMs() {
        return read(UPDATE_LAST_CHECK_KEY, 0L);
    }

    public static void setUpdateLastCheckMs(long timeMs) {
        write(UPDATE_LAST_CHECK_KEY, timeMs);
    }

    /**
     * Name of the last {@code UpdateError} ("" when the last check was clean). Stored as text so a
     * later version can still read what an older one wrote, and so the web page can show a reason
     * without a translation table of its own.
     */
    public static String getUpdateLastError() {
        return read(UPDATE_LAST_ERROR_KEY, "");
    }

    public static void setUpdateLastError(String error) {
        write(UPDATE_LAST_ERROR_KEY, error == null ? "" : error);
    }

    /**
     * versionCode of an update that has been downloaded and verified, so a restart does not make
     * the screen ask for a download again. The file itself is the source of truth; this only says
     * which version it belongs to.
     */
    public static int getUpdatePendingVersion() {
        return read(UPDATE_PENDING_VERSION_KEY, 0);
    }

    public static void setUpdatePendingVersion(int versionCode) {
        write(UPDATE_PENDING_VERSION_KEY, versionCode);
    }

    /** versionName that goes with {@link #getUpdatePendingVersion()}, for display. */
    public static String getUpdatePendingName() {
        return read(UPDATE_PENDING_NAME_KEY, "");
    }

    public static void setUpdatePendingName(String versionName) {
        write(UPDATE_PENDING_NAME_KEY, versionName == null ? "" : versionName);
    }

    // Channel list
    /**
     * Whether a playlist that repeats a channel name inside one group becomes a single channel
     * whose sources are tried in order. Subscription links routinely list the same channel once per
     * source, and a viewer treats those as one channel. A playlist without repeated names is
     * unaffected either way.
     */
    public static boolean isMergeSameNameChannelsEnabled() {
        return read(MERGE_SAME_NAME_CHANNELS_KEY, true);  // Default: on
    }

    public static void setMergeSameNameChannelsEnabled(boolean enabled) {
        write(MERGE_SAME_NAME_CHANNELS_KEY, enabled);
    }

    /**
     * Whether a replay shows a badge in the corner of the picture.
     *
     * <p>On by default: a viewer who rewinds a programme and walks away comes back to something
     * that looks exactly like live TV, and the badge is what tells them it is not. It can be
     * switched off for people who find it distracting.
     */
    public static boolean isCatchupBadgeEnabled() {
        return read(CATCHUP_BADGE_KEY, true);
    }

    public static void setCatchupBadgeEnabled(boolean enabled) {
        write(CATCHUP_BADGE_KEY, enabled);
    }

    /**
     * Sanitizes a User-Agent header value: trims surrounding whitespace and rejects control
     * characters (CR/LF/NUL/etc.) that could break or inject HTTP headers.
     *
     * @return trimmed string, or null when the input contains disallowed characters or exceeds
     * {@link #MAX_USER_AGENT_LENGTH}.
     */
    public static String sanitizeUserAgent(String value) {
        if (value == null) {
            return "";
        }
        String trimmed = value.trim();
        if (trimmed.length() > MAX_USER_AGENT_LENGTH) {
            return null;
        }
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (c < 0x20 || c == 0x7F) {
                return null;
            }
        }
        return trimmed;
    }

    /** Global User-Agent for playback streams, M3U fetches and EPG fetches; empty uses defaults. */
    public static String getUserAgent() {
        String value = read(USER_AGENT_KEY, "");
        return value != null ? value : "";
    }

    public static void setUserAgent(String userAgent) {
        String sanitized = sanitizeUserAgent(userAgent);
        write(USER_AGENT_KEY, sanitized != null ? sanitized : "");
    }

    /**
     * When true and a global User-Agent is set, it replaces any per-channel User-Agent declared in
     * the playlist. When false (default), a channel's own User-Agent takes precedence and the
     * global User-Agent only fills in channels that specify none.
     */
    public static boolean isUserAgentOverrideEnabled() {
        return read(USER_AGENT_OVERRIDE_KEY, false);
    }

    public static void setUserAgentOverrideEnabled(boolean enabled) {
        write(USER_AGENT_OVERRIDE_KEY, enabled);
    }

    /**
     * Merges the global User-Agent setting with a channel's request headers.
     *
     * <p>Returns the original map unchanged when no global User-Agent is configured or when a
     * channel already carries its own User-Agent and override is off.
     */
    public static java.util.Map<String, String> resolvePlaybackHeaders(
            java.util.Map<String, String> channelHeaders) {
        String globalUa = getUserAgent();
        if (globalUa.isEmpty()) {
            return channelHeaders;
        }
        boolean override = isUserAgentOverrideEnabled();
        if (!override && hasUserAgentHeader(channelHeaders)) {
            return channelHeaders;
        }
        java.util.Map<String, String> merged = new java.util.HashMap<>();
        if (channelHeaders != null) {
            for (java.util.Map.Entry<String, String> entry : channelHeaders.entrySet()) {
                String key = entry.getKey();
                if (key != null && "User-Agent".equalsIgnoreCase(key)) {
                    continue;
                }
                merged.put(key, entry.getValue());
            }
        }
        merged.put("User-Agent", globalUa);
        return merged;
    }

    private static boolean hasUserAgentHeader(java.util.Map<String, String> headers) {
        if (headers == null || headers.isEmpty()) {
            return false;
        }
        for (java.util.Map.Entry<String, String> entry : headers.entrySet()) {
            String key = entry.getKey();
            String val = entry.getValue();
            if (key != null && "User-Agent".equalsIgnoreCase(key)
                    && val != null && !val.trim().isEmpty()) {
                return true;
            }
        }
        return false;
    }
}
