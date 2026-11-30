package xyz.doikki.videoplayer.exo;

import android.content.Context;
import android.net.Uri;
import android.text.TextUtils;

import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.database.ExoDatabaseProvider;
import androidx.media3.exoplayer.source.MediaSource;
import androidx.media3.exoplayer.source.ProgressiveMediaSource;
import androidx.media3.exoplayer.dash.DashMediaSource;
import androidx.media3.exoplayer.hls.HlsMediaSource;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.cache.Cache;
import androidx.media3.datasource.cache.CacheDataSource;
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor;
import androidx.media3.datasource.cache.SimpleCache;
import androidx.media3.datasource.okhttp.OkHttpDataSource;

import java.io.File;
import java.util.HashMap;
import java.util.Map;

import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.X509TrustManager;

import okhttp3.OkHttpClient;

public final class ExoMediaSourceHelper {
    public static final String HEADER_FORMAT = "TVBox-Format";

    private static ExoMediaSourceHelper sInstance;

    /** Supplies custom TLS socket factory + trust manager lazily so startup stays off main thread. */
    public interface TlsConfigProvider {
        TlsConfig provide();
    }

    public static final class TlsConfig {
        public final SSLSocketFactory socketFactory;
        public final X509TrustManager trustManager;

        public TlsConfig(SSLSocketFactory socketFactory, X509TrustManager trustManager) {
            this.socketFactory = socketFactory;
            this.trustManager = trustManager;
        }
    }

    private final Context mAppContext;
    private Cache mCache;
    private OkHttpClient mClient;
    private OkHttpClient mProgressiveClient;
    private OkHttpClient mAdaptiveClient;
    private SSLSocketFactory mSslSocketFactory;
    private X509TrustManager mTrustManager;
    private TlsConfigProvider mTlsConfigProvider;

    private ExoMediaSourceHelper(Context context) {
        mAppContext = context.getApplicationContext();
    }

    public static ExoMediaSourceHelper getInstance(Context context) {
        if (sInstance == null) {
            synchronized (ExoMediaSourceHelper.class) {
                if (sInstance == null) {
                    sInstance = new ExoMediaSourceHelper(context);
                }
            }
        }
        return sInstance;
    }

    public synchronized void setOkClient(OkHttpClient client) {
        mClient = client;
        mProgressiveClient = null;
        mAdaptiveClient = null;
    }

    /**
     * Installs an extended TLS trust store for the default streaming clients (used on Android 5–7
     * whose system CA list lacks modern roots such as Let's Encrypt ISRG Root X1).
     */
    public synchronized void setSslSocketFactory(SSLSocketFactory sslSocketFactory, X509TrustManager trustManager) {
        mSslSocketFactory = sslSocketFactory;
        mTrustManager = trustManager;
        mProgressiveClient = null;
        mAdaptiveClient = null;
    }

    /** Registers a lazy TLS provider invoked when streaming clients are first built. */
    public synchronized void setTlsConfigProvider(TlsConfigProvider provider) {
        mTlsConfigProvider = provider;
        mProgressiveClient = null;
        mAdaptiveClient = null;
    }

    public MediaSource getMediaSource(String uri) {
        return getMediaSource(uri, null, false);
    }

    public MediaSource getMediaSource(String uri, Map<String, String> headers) {
        return getMediaSource(uri, headers, false);
    }

    public MediaSource getMediaSource(String uri, boolean isCache) {
        return getMediaSource(uri, null, isCache);
    }

    public MediaSource getMediaSource(String uri, Map<String, String> headers, boolean isCache) {
        return getMediaSource(uri, headers, isCache, inferContentType(uri, headers));
    }

    public MediaSource getHlsMediaSource(String uri, Map<String, String> headers) {
        return getMediaSource(uri, headers, false, C.TYPE_HLS);
    }

    /** Forces a progressive media source regardless of URL hints (e.g. .m3u8 redirecting to FLV/TS). */
    public MediaSource getProgressiveMediaSource(String uri, Map<String, String> headers) {
        return getMediaSource(uri, headers, false, C.TYPE_OTHER);
    }

    private MediaSource getMediaSource(String uri, Map<String, String> headers, boolean isCache, int contentType) {
        Uri contentUri = Uri.parse(uri);
        OkHttpDataSource.Factory httpFactory = createHttpDataSourceFactory(contentType, headers);
        DataSource.Factory upstream = new androidx.media3.datasource.DefaultDataSource.Factory(mAppContext, httpFactory);
        DataSource.Factory factory = isCache ? wrapWithCache(upstream) : upstream;
        switch (contentType) {
            case C.TYPE_DASH:
                return new DashMediaSource.Factory(factory).createMediaSource(MediaItem.fromUri(contentUri));
            case C.TYPE_HLS:
                return new HlsMediaSource.Factory(factory)
                        .setLoadErrorHandlingPolicy(new HlsErrorHandlingPolicy())
                        .createMediaSource(MediaItem.fromUri(contentUri));
            default:
            case C.TYPE_OTHER:
                return new ProgressiveMediaSource.Factory(factory).createMediaSource(MediaItem.fromUri(contentUri));
        }
    }

    public int inferContentType(String fileName, Map<String, String> headers) {
        int formatType = inferFormatContentType(headers);
        if (formatType != C.TYPE_OTHER) {
            return formatType;
        }
        if (fileName == null) {
            return C.TYPE_OTHER;
        }
        fileName = fileName.toLowerCase(java.util.Locale.US);
        if (fileName.contains(".mpd") || fileName.contains("type=mpd") || fileName.contains("type=dash") || fileName.contains("format=mpd") || fileName.contains("format=dash")) {
            return C.TYPE_DASH;
        } else if (isHlsUri(fileName)) {
            return C.TYPE_HLS;
        } else {
            return C.TYPE_OTHER;
        }
    }

    private int inferFormatContentType(Map<String, String> headers) {
        if (headers == null || !headers.containsKey(HEADER_FORMAT)) {
            return C.TYPE_OTHER;
        }
        String format = headers.get(HEADER_FORMAT);
        if (format == null) {
            return C.TYPE_OTHER;
        }
        format = format.trim().toLowerCase();
        if (format.equals("hls") || format.contains("mpegurl") || format.contains("m3u8")) {
            return C.TYPE_HLS;
        }
        if (format.equals("dash") || format.equals("mpd") || format.contains("dash+xml")) {
            return C.TYPE_DASH;
        }
        return C.TYPE_OTHER;
    }

    private boolean isHlsUri(String uri) {
        if (uri.contains("m3u8") || uri.contains("type=hls") || uri.contains("format=hls")) {
            return true;
        }
        Uri parsedUri = Uri.parse(uri);
        String path = parsedUri.getPath();
        if (path == null) {
            return false;
        }
        path = path.toLowerCase();
        return path.endsWith("/live.php") || path.contains("/live/");
    }

    private DataSource.Factory wrapWithCache(DataSource.Factory upstream) {
        if (mCache == null) {
            mCache = newCache();
        }
        return new CacheDataSource.Factory()
                .setCache(mCache)
                .setUpstreamDataSourceFactory(upstream)
                .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR);
    }

    private Cache newCache() {
        return new SimpleCache(
                new File(externalCacheDir(), "exo-video-cache"),//缓存目录
                new LeastRecentlyUsedCacheEvictor(512 * 1024 * 1024),//缓存大小，默认512M，使用LRU算法实现
                new ExoDatabaseProvider(mAppContext));
    }

    private File externalCacheDir()
    {
        File externalCacheDir = mAppContext.getExternalCacheDir();
        if (externalCacheDir == null){
            externalCacheDir = mAppContext.getCacheDir();
        }
        return externalCacheDir;
    }

    /**
     * Builds a per-source {@link OkHttpDataSource.Factory} backed by the shared client for this
     * stream type, so per-channel headers never race across channel switches while connections
     * remain shared appropriately.
     */
    private OkHttpDataSource.Factory createHttpDataSourceFactory(int contentType, Map<String, String> headers) {
        OkHttpDataSource.Factory factory = new OkHttpDataSource.Factory(getClientFor(contentType));
        applyHeaders(factory, headers);
        return factory;
    }

    /**
     * Returns the streaming {@link OkHttpClient} for the given Media3 content type:
     * <ul>
     *   <li>Adaptive streams (HLS / DASH) fetch short manifests and segments every few seconds, so
     *       they reuse a small keep-alive pool to avoid repeated TCP + TLS handshakes.</li>
     *   <li>Progressive live streams (e.g. {@code rtp2httpd} multicast bridges) answer with
     *       {@code Connection: close} and hold one long-lived socket; a zero-connection pool
     *       prevents reusing stale sockets on Android 6.</li>
     * </ul>
     */
    public synchronized OkHttpClient getClientFor(int contentType) {
        if (mClient != null) {
            return mClient;
        }
        if (contentType == C.TYPE_HLS || contentType == C.TYPE_DASH) {
            if (mAdaptiveClient == null) {
                mAdaptiveClient = buildStreamingClient(4, 30);
            }
            return mAdaptiveClient;
        }
        if (mProgressiveClient == null) {
            mProgressiveClient = buildStreamingClient(0, 5);
        }
        return mProgressiveClient;
    }

    private OkHttpClient buildStreamingClient(int maxIdleConnections, long keepAliveSeconds) {
        if (mSslSocketFactory == null && mTlsConfigProvider != null) {
            TlsConfig config = mTlsConfigProvider.provide();
            if (config != null) {
                mSslSocketFactory = config.socketFactory;
                mTrustManager = config.trustManager;
            }
        }
        OkHttpClient.Builder builder = new OkHttpClient.Builder()
                // ConnectionPool requires a positive keep-alive; an explicit zero-duration pool
                // throws IllegalArgumentException on OkHttp 3.12 (seen on the MiTV). Setting
                // maxIdleConnections to 0 is the supported way to disable reuse for progressive streams.
                .connectionPool(new okhttp3.ConnectionPool(
                        maxIdleConnections, keepAliveSeconds, java.util.concurrent.TimeUnit.SECONDS))
                .retryOnConnectionFailure(true);
        if (mSslSocketFactory != null && mTrustManager != null) {
            builder.sslSocketFactory(mSslSocketFactory, mTrustManager);
        }
        return builder.build();
    }

    private static void applyHeaders(OkHttpDataSource.Factory httpFactory, Map<String, String> headers) {
        Map<String, String> requestHeaders = new HashMap<>();
        String userAgent = null;
        if (headers != null && headers.size() > 0) {
            for (Map.Entry<String, String> entry : headers.entrySet()) {
                String key = entry.getKey();
                String value = entry.getValue();
                if (TextUtils.isEmpty(key) || TextUtils.isEmpty(value)) {
                    continue;
                }
                if (HEADER_FORMAT.equalsIgnoreCase(key)) {
                    continue;
                }
                if ("User-Agent".equalsIgnoreCase(key)) {
                    userAgent = value.trim();
                } else {
                    requestHeaders.put(key, value.trim());
                }
            }
        }
        httpFactory.setUserAgent(userAgent);
        httpFactory.setDefaultRequestProperties(requestHeaders);
    }

    public void setCache(Cache cache) {
        this.mCache = cache;
    }
}
