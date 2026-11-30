package com.cabletv.player.config;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.Log;

import com.cabletv.player.model.Channel;
import com.cabletv.player.model.ChannelGroup;
import com.cabletv.player.util.M3uParser;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

public class ChannelRepository {
    private static final String TAG = "ChannelRepository";
    private static final String CACHE_DIR = "playlist_cache";
    private static final String CACHE_FILE = "playlist.m3u";
    private static final String CACHE_URL_FILE = "playlist.url";
    private static final int CONNECT_TIMEOUT_MS = 8000;
    private static final int READ_TIMEOUT_MS = 8000;
    private static final int MAX_REDIRECTS = 5;
    private static final int MAX_PLAYLIST_BYTES = 8 * 1024 * 1024;

    private final Context mContext;
    private final Handler mMainHandler = new Handler(Looper.getMainLooper());
    private final List<OnChannelsChangedListener> mListeners = new CopyOnWriteArrayList<>();
    private final AtomicBoolean mLoading = new AtomicBoolean(false);
    /** Set whenever reload() is called while another load is already running so changes are never dropped. */
    private final AtomicBoolean mReloadPending = new AtomicBoolean(false);
    private final File mCacheFile;
    private final File mCacheUrlFile;

    private volatile List<ChannelGroup> mChannels = Collections.emptyList();
    private volatile List<Channel> mFlatChannels = Collections.emptyList();
    private volatile OnLoadFailedListener mLoadFailedListener;
    private volatile String mLastPublishedContent;
    private volatile boolean mLastPublishedMerge;

    public interface OnChannelsChangedListener {
        void onChannelsChanged(List<ChannelGroup> channels);
    }

    /**
     * Reports that the configured playlist could not be loaded, so the UI can say so
     * instead of showing an empty channel list with no explanation.
     */
    public interface OnLoadFailedListener {
        /**
         * @param reason           short human readable cause (HTTP status, IO message, ...)
         * @param servedFromCache  true when the last saved playlist was shown instead
         */
        void onLoadFailed(String reason, boolean servedFromCache);
    }

    public ChannelRepository(Context context) {
        mContext = context.getApplicationContext();
        File cacheDir = new File(mContext.getCacheDir(), CACHE_DIR);
        if (!cacheDir.exists() && !cacheDir.mkdirs()) {
            Log.w(TAG, "Cannot create playlist cache dir: " + cacheDir);
        }
        mCacheFile = new File(cacheDir, CACHE_FILE);
        mCacheUrlFile = new File(cacheDir, CACHE_URL_FILE);
    }

    public void addListener(OnChannelsChangedListener listener) {
        if (!mListeners.contains(listener)) {
            mListeners.add(listener);
        }
    }

    public void removeListener(OnChannelsChangedListener listener) {
        mListeners.remove(listener);
    }

    public void setOnLoadFailedListener(OnLoadFailedListener listener) {
        mLoadFailedListener = listener;
    }

    /** Drops every callback so a destroyed Activity is not kept alive by a running load. */
    public void clearListeners() {
        mListeners.clear();
        mLoadFailedListener = null;
    }

    public void reload() {
        mReloadPending.set(true);
        if (!mLoading.compareAndSet(false, true)) {
            Log.d(TAG, "reload() queued: a load is already in progress");
            return;
        }
        new Thread(() -> {
            try {
                while (mReloadPending.getAndSet(false)) {
                    loadBlocking();
                }
            } catch (Throwable t) {
                Log.e(TAG, "Unexpected error loading channels", t);
            } finally {
                mLoading.set(false);
                // If another reload() arrived between the loop exit and clearing mLoading,
                // schedule it now so the newest configuration is never silently lost.
                if (mReloadPending.get()) {
                    reload();
                }
            }
        }, "channel-reload").start();
    }

    private void loadBlocking() {
        String m3uUrl = AppConfig.getM3uUrl();
        String m3uFilePath = AppConfig.getM3uFilePath();
        boolean mergeEnabled = AppConfig.isMergeSameNameChannelsEnabled();

        String content = null;
        String failure = null;
        boolean fromNetwork = false;
        boolean servedCacheEagerly = false;
        String downloadUrl = null;

        if (!TextUtils.isEmpty(m3uFilePath) && new File(m3uFilePath).exists()) {
            content = readFileQuietly(new File(m3uFilePath));
            if (content == null) {
                failure = "Cannot read " + m3uFilePath;
            }
        } else if (!TextUtils.isEmpty(m3uUrl)) {
            // A copied browser address points at a page showing the file, not the file: download
            // it and the playlist parses to nothing. Correct it before fetching.
            downloadUrl = M3uParser.normalizePlaylistUrl(m3uUrl);
            if (!downloadUrl.equals(m3uUrl)) {
                Log.i(TAG, "Playlist address corrected for download: " + downloadUrl);
            }

            // Stale-while-revalidate on cold start: publish the cached playlist immediately so
            // playback starts in milliseconds instead of waiting for the network fetch, then
            // refresh in the background and republish only if the remote content actually changed.
            if (mChannels.isEmpty() && cacheMatchesUrl(downloadUrl)) {
                String cachedContent = readFileQuietly(mCacheFile);
                List<ChannelGroup> cached = parseQuietly(cachedContent, mergeEnabled);
                if (cached != null) {
                    Log.i(TAG, "Serving cached playlist on cold start; refreshing in background");
                    AppConfig.setM3uEpgUrls(M3uParser.parseEpgUrls(cachedContent, downloadUrl));
                    mLastPublishedContent = cachedContent;
                    mLastPublishedMerge = mergeEnabled;
                    publish(cached);
                    servedCacheEagerly = true;
                }
            }

            try {
                content = fetchUrl(downloadUrl);
                fromNetwork = true;
            } catch (Exception e) {
                Log.e(TAG, "Error loading URL: " + downloadUrl, e);
                failure = describe(e);
            }
        } else {
            // MainActivity already tells the user how to configure a source.
            Log.w(TAG, "No M3U source configured");
            AppConfig.setM3uEpgUrls(Collections.emptyList());
            return;
        }

        if (fromNetwork && servedCacheEagerly && content != null
                && content.equals(mLastPublishedContent)
                && mergeEnabled == mLastPublishedMerge) {
            // Remote playlist is identical to the cached copy already playing: refresh metadata
            // quietly without interrupting playback or flickering the channel list.
            saveToCache(content, downloadUrl);
            Log.d(TAG, "Background playlist refresh unchanged; skipping redundant republish");
            return;
        }

        List<ChannelGroup> parsed = parseQuietly(content, mergeEnabled);
        if (parsed != null) {
            // Whatever we are about to show, its header is the truth for "EPG embedded in the
            // playlist": keep it in sync so the EPG manager can fall back to it. The base URL
            // is only meaningful for a URL-loaded playlist, which is what relative paths imply.
            String baseForEpg = downloadUrl != null ? downloadUrl : M3uParser.normalizePlaylistUrl(m3uUrl);
            AppConfig.setM3uEpgUrls(M3uParser.parseEpgUrls(content, baseForEpg));
            if (fromNetwork) {
                saveToCache(content, downloadUrl);
            }
            mLastPublishedContent = content;
            mLastPublishedMerge = mergeEnabled;
            publish(parsed);
            return;
        }
        if (failure == null) {
            failure = M3uParser.looksLikeWebPage(content)
                    ? "The address returned a web page, not a playlist"
                    : "Playlist is empty or could not be parsed";
        }

        if (servedCacheEagerly) {
            // Cached playlist was already published and is currently playing: notify the failure
            // without restarting playback a second time.
            Log.w(TAG, "Background playlist refresh failed, keeping cached copy: " + failure);
            notifyLoadFailed(failure, true);
            return;
        }

        // Network or parsing failed: fall back to the last playlist that did work.
        String cachedContent = readFileQuietly(mCacheFile);
        List<ChannelGroup> cached = parseQuietly(cachedContent, mergeEnabled);
        if (cached != null) {
            Log.w(TAG, "Serving cached playlist after failure: " + failure);
            AppConfig.setM3uEpgUrls(M3uParser.parseEpgUrls(cachedContent, m3uUrl));
            mLastPublishedContent = cachedContent;
            mLastPublishedMerge = mergeEnabled;
            publish(cached);
            notifyLoadFailed(failure, true);
        } else {
            Log.e(TAG, "Playlist load failed and no cached copy is available: " + failure);
            notifyLoadFailed(failure, false);
        }
    }

    /** Hook for tests to stub remote fetches without touching real sockets. */
    String fetchUrl(String downloadUrl) throws IOException {
        return loadFromUrl(downloadUrl);
    }

    private boolean cacheMatchesUrl(String downloadUrl) {
        if (!mCacheFile.exists() || TextUtils.isEmpty(downloadUrl)) {
            return false;
        }
        if (!mCacheUrlFile.exists()) {
            // Upgrade from older builds that wrote playlist.m3u without a sidecar URL marker.
            return true;
        }
        String cachedUrl = readFileQuietly(mCacheUrlFile);
        return cachedUrl != null && downloadUrl.equals(cachedUrl.trim());
    }

    /** @return parsed groups, or null when the content is missing, empty or channel-less. */
    private List<ChannelGroup> parseQuietly(String content, boolean mergeEnabled) {
        if (content == null || content.isEmpty()) {
            return null;
        }
        try {
            List<ChannelGroup> groups = M3uParser.parse(content, mergeEnabled);
            if (groups == null || groups.isEmpty()) {
                return null;
            }
            for (ChannelGroup group : groups) {
                if (group.channels != null && !group.channels.isEmpty()) {
                    return groups;
                }
            }
            return null;
        } catch (Exception e) {
            Log.e(TAG, "Error parsing playlist", e);
            return null;
        }
    }

    private void publish(List<ChannelGroup> groups) {
        List<Channel> flat = new ArrayList<>();
        for (ChannelGroup group : groups) {
            if (group.channels != null) {
                flat.addAll(group.channels);
            }
        }
        mChannels = Collections.unmodifiableList(groups);
        mFlatChannels = Collections.unmodifiableList(flat);
        Log.i(TAG, "Channels loaded: " + groups.size() + " groups, " + flat.size() + " channels");
        notifyListeners();
    }

    /** Package-visible so unit tests can exercise redirect handling directly. */
    String loadFromUrl(String urlString) throws IOException {
        String current = urlString;
        for (int redirect = 0; redirect <= MAX_REDIRECTS; redirect++) {
            URL url = new URL(current);
            requireHttpScheme(url);
            HttpURLConnection connection = (HttpURLConnection) url.openConnection();
            try {
                connection.setRequestMethod("GET");
                connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
                connection.setReadTimeout(READ_TIMEOUT_MS);
                // Follow redirects manually: Java's built-in redirect handling silently refuses
                // http -> https (and https -> http) hops, which breaks many subscription short URLs.
                connection.setInstanceFollowRedirects(false);
                String userAgent = AppConfig.getUserAgent();
                if (!TextUtils.isEmpty(userAgent)) {
                    connection.setRequestProperty("User-Agent", userAgent);
                }
                if (connection instanceof javax.net.ssl.HttpsURLConnection) {
                    // The updater and the guide already extend the trust store for old Android
                    // releases; a playlist served from a modern host needs the same treatment, or
                    // the download fails on a certificate the device has never heard of.
                    com.cabletv.player.util.TlsCompat.applyTo(
                            (javax.net.ssl.HttpsURLConnection) connection);
                }
                int code = connection.getResponseCode();
                if (isRedirect(code)) {
                    String location = connection.getHeaderField("Location");
                    if (location == null || location.isEmpty()) {
                        throw new IOException("Redirect without Location header");
                    }
                    current = resolveRedirectUrl(url, location);
                    continue;
                }
                if (code != HttpURLConnection.HTTP_OK) {
                    throw new IOException("HTTP " + code);
                }
                return decode(readAll(connection.getInputStream()));
            } finally {
                connection.disconnect();
            }
        }
        throw new IOException("Too many redirects");
    }

    static boolean isRedirect(int code) {
        return code == 301 || code == 302 || code == 303 || code == 307 || code == 308;
    }

    static String resolveRedirectUrl(URL base, String location) throws IOException {
        URL next = new URL(base, location);
        requireHttpScheme(next);
        return next.toString();
    }

    private static void requireHttpScheme(URL url) throws IOException {
        String protocol = url.getProtocol();
        if (!"http".equalsIgnoreCase(protocol) && !"https".equalsIgnoreCase(protocol)) {
            throw new IOException("Unsupported URL scheme: " + protocol);
        }
    }

    private String readFileQuietly(File file) {
        if (file == null || !file.exists()) {
            return null;
        }
        try {
            InputStream in = new FileInputStream(file);
            try {
                return decode(readAll(in));
            } finally {
                closeQuietly(in);
            }
        } catch (Exception e) {
            Log.e(TAG, "Error reading playlist file: " + file, e);
            return null;
        }
    }

    private byte[] readAll(InputStream in) throws IOException {
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) != -1) {
                if (out.size() + read > MAX_PLAYLIST_BYTES) {
                    throw new IOException("Playlist exceeds " + MAX_PLAYLIST_BYTES + " bytes");
                }
                out.write(buffer, 0, read);
            }
            return out.toByteArray();
        } finally {
            closeQuietly(in);
        }
    }

    /** M3U playlists are UTF-8 in practice; decode explicitly and drop a leading BOM. */
    private String decode(byte[] bytes) throws IOException {
        String text = new String(bytes, "UTF-8");
        if (!text.isEmpty() && text.charAt(0) == '\uFEFF') {
            text = text.substring(1);
        }
        return text;
    }

    private void saveToCache(String content, String sourceUrl) {
        File tmp = new File(mCacheFile.getParentFile(), CACHE_FILE + ".tmp");
        try {
            OutputStream out = new FileOutputStream(tmp);
            try {
                out.write(content.getBytes("UTF-8"));
                out.flush();
            } finally {
                closeQuietly(out);
            }
            if (mCacheFile.exists() && !mCacheFile.delete()) {
                Log.w(TAG, "Cannot replace cached playlist");
            }
            if (!tmp.renameTo(mCacheFile)) {
                Log.w(TAG, "Cannot move cached playlist into place");
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
            } else {
                writeCacheUrl(sourceUrl);
                Log.d(TAG, "Playlist cached to " + mCacheFile.getAbsolutePath());
            }
        } catch (Exception e) {
            Log.e(TAG, "Error caching playlist", e);
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
        }
    }

    private void writeCacheUrl(String sourceUrl) {
        if (TextUtils.isEmpty(sourceUrl)) {
            return;
        }
        File tmp = new File(mCacheUrlFile.getParentFile(), CACHE_URL_FILE + ".tmp");
        try {
            OutputStream out = new FileOutputStream(tmp);
            try {
                out.write(sourceUrl.getBytes("UTF-8"));
                out.flush();
            } finally {
                closeQuietly(out);
            }
            if (mCacheUrlFile.exists() && !mCacheUrlFile.delete()) {
                Log.w(TAG, "Cannot replace cached playlist URL marker");
            }
            if (!tmp.renameTo(mCacheUrlFile)) {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
            }
        } catch (Exception e) {
            Log.w(TAG, "Error writing playlist URL marker", e);
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
        }
    }

    private static void closeQuietly(java.io.Closeable closeable) {
        if (closeable == null) {
            return;
        }
        try {
            closeable.close();
        } catch (IOException ignored) {
            // nothing useful to do
        }
    }

    private static String describe(Exception e) {
        String message = e.getMessage();
        return TextUtils.isEmpty(message) ? e.getClass().getSimpleName() : message;
    }

    /** Listeners touch views, so they always run on the main thread. */
    private void notifyListeners() {
        final List<ChannelGroup> snapshot = mChannels;
        mMainHandler.post(() -> {
            for (OnChannelsChangedListener listener : mListeners) {
                listener.onChannelsChanged(snapshot);
            }
        });
    }

    private void notifyLoadFailed(final String reason, final boolean servedFromCache) {
        mMainHandler.post(() -> {
            OnLoadFailedListener listener = mLoadFailedListener;
            if (listener != null) {
                listener.onLoadFailed(reason, servedFromCache);
            }
        });
    }

    public List<ChannelGroup> getChannels() {
        return mChannels;
    }

    public List<Channel> getAllChannels() {
        return mFlatChannels;
    }

    public Channel getChannel(int index) {
        List<Channel> all = mFlatChannels;
        if (index >= 0 && index < all.size()) {
            return all.get(index);
        }
        return null;
    }

    public int getChannelCount() {
        return mFlatChannels.size();
    }

    public int getCurrentChannelIndex(String currentUrl) {
        int index = findChannelIndex(currentUrl);
        return index >= 0 ? index : 0;
    }

    /**
     * Where the channel playing {@code url} sits in the flat list.
     *
     * <p>-1 means "not in this playlist", which {@link #getCurrentChannelIndex} cannot express:
     * it answers 0 both for the first channel and for a channel that is gone. Reloading a
     * playlist needs that distinction, or a channel that survived the reload would be confused
     * with a missing one.
     */
    public int findChannelIndex(String url) {
        if (TextUtils.isEmpty(url)) {
            return -1;
        }
        List<Channel> all = mFlatChannels;
        for (int i = 0; i < all.size(); i++) {
            if (all.get(i).hasUrl(url)) {
                return i;
            }
        }
        return -1;
    }
}
