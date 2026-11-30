package com.cabletv.player;

import android.app.Application;
import android.util.Log;

import com.bumptech.glide.Glide;
import com.bumptech.glide.load.model.GlideUrl;
import com.cabletv.player.config.AppConfig;
import com.cabletv.player.util.TlsCompat;
import com.cabletv.player.util.TlsGlideUrlLoader;
import com.cabletv.player.update.UpdateManager;
import com.orhanobut.hawk.Hawk;

import java.io.InputStream;

import javax.net.ssl.SSLContext;
import javax.net.ssl.X509TrustManager;

import xyz.doikki.videoplayer.exo.ExoMediaSourceHelper;
import xyz.doikki.videoplayer.player.VideoViewConfig;
import xyz.doikki.videoplayer.player.VideoViewManager;
import xyz.doikki.videoplayer.render.SurfaceRenderViewFactory;
import xyz.doikki.videoplayer.render.TextureRenderViewFactory;

public class App extends Application {
    private static final String TAG = "CableTV";

    @Override
    public void onCreate() {
        super.onCreate();
        Hawk.init(this).build();
        AppConfig.clearCache();
        // Old Android releases cannot validate the chains GitHub and Let's Encrypt use now; this
        // registers the trust store lazily and warms it off the main thread so cold launch stays
        // fast instead of reading the full system CA store synchronously on the UI thread.
        TlsCompat.init(this);
        ExoMediaSourceHelper.getInstance(this).setTlsConfigProvider(() -> {
            SSLContext sslContext = TlsCompat.sslContext();
            X509TrustManager trustManager = TlsCompat.trustManager();
            return (sslContext != null && trustManager != null)
                    ? new ExoMediaSourceHelper.TlsConfig(sslContext.getSocketFactory(), trustManager)
                    : null;
        });
        warmUpTlsAndImageLoaderAsync();
        applyPlayerConfiguration();
        setupExceptionHandler();
        // Delayed and silent: it must not slow down the first channel nor pop anything on screen.
        UpdateManager.get().scheduleStartupCheck(this);
    }

    /**
     * Builds the extended TLS trust store and registers Glide's TLS image loader on a background
     * daemon thread so cold-start time-to-first-frame is not blocked by KeyStore/Glide setup.
     */
    private void warmUpTlsAndImageLoaderAsync() {
        final App appContext = this;
        Thread warmup = new Thread(() -> {
            SSLContext sslContext = TlsCompat.sslContext();
            X509TrustManager trustManager = TlsCompat.trustManager();
            if (sslContext == null || trustManager == null) {
                return;
            }
            try {
                Glide.get(appContext).getRegistry().replace(
                        GlideUrl.class, InputStream.class,
                        new TlsGlideUrlLoader.Factory(sslContext, trustManager));
            } catch (RuntimeException e) {
                Log.w(TAG, "Cannot register TLS image loader", e);
            }
        }, "tls-warmup");
        warmup.setDaemon(true);
        warmup.start();
    }

    /**
     * Hands the stored player settings to the player library. This has to run before any VideoView
     * exists — the library reads its global config once per process — which is why it lives in
     * Application.onCreate rather than in the settings screen. A changed setting therefore takes
     * effect on the next launch.
     */
    private void applyPlayerConfiguration() {
        VideoViewManager.setConfig(VideoViewConfig.newBuilder()
                .setRenderViewFactory(AppConfig.getVideoRenderMode() == AppConfig.RENDER_TEXTURE
                        ? TextureRenderViewFactory.create()
                        : SurfaceRenderViewFactory.create())
                .setVideoDecodeMode(AppConfig.getVideoDecodeMode())
                .setTunnelingEnabled(AppConfig.isTunnelingEnabled())
                .build());
    }

    private void setupExceptionHandler() {
        final Thread.UncaughtExceptionHandler defaultHandler = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, throwable) -> {
            Log.e(TAG, "Uncaught exception", throwable);
            if (defaultHandler != null) {
                defaultHandler.uncaughtException(thread, throwable);
            }
        });
    }
}
