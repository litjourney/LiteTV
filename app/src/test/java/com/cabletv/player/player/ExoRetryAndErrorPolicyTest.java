package com.cabletv.player.player;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.net.Uri;

import androidx.media3.common.C;
import androidx.media3.common.ParserException;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.HttpDataSource;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.hls.HlsMediaSource;
import androidx.media3.exoplayer.source.LoadEventInfo;
import androidx.media3.exoplayer.source.MediaLoadData;
import androidx.media3.exoplayer.source.MediaSource;
import androidx.media3.exoplayer.source.ProgressiveMediaSource;
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import xyz.doikki.videoplayer.exo.ExoMediaPlayer;
import xyz.doikki.videoplayer.exo.ExoMediaSourceHelper;
import xyz.doikki.videoplayer.exo.HlsErrorHandlingPolicy;
import xyz.doikki.videoplayer.player.AbstractPlayer;

/**
 * Verifies playback fallback retries, HLS error handling policy, and switchDataSource state
 * transitions.
 */
@RunWith(RobolectricTestRunner.class)
public class ExoRetryAndErrorPolicyTest {

    private Context mContext;

    @Before
    public void setUp() {
        mContext = RuntimeEnvironment.getApplication();
    }

    @Test
    public void mediaSourceHelper_explicitProgressiveIgnoresM3u8Extension() {
        ExoMediaSourceHelper helper = ExoMediaSourceHelper.getInstance(mContext);

        MediaSource inferred = helper.getMediaSource("http://example.com/channel.m3u8", null);
        assertTrue("default inference must pick HLS for .m3u8", inferred instanceof HlsMediaSource);

        MediaSource forced = helper.getProgressiveMediaSource("http://example.com/channel.m3u8", null);
        assertTrue("explicit progressive retry must create ProgressiveMediaSource even for .m3u8",
                forced instanceof ProgressiveMediaSource);

        assertEquals(C.TYPE_HLS, helper.inferContentType("http://example.com/live.php?id=1", null));
        assertEquals(C.TYPE_HLS, helper.inferContentType("http://example.com/live/cctv1", null));
        assertEquals(C.TYPE_OTHER, helper.inferContentType("http://example.com/stream.ts", null));
    }

    @Test
    public void exoMediaPlayer_hlsParseErrorRetriesOnceAsProgressiveThenReportsError() {
        List<MediaSource> appliedSources = new ArrayList<>();
        AtomicInteger errorCount = new AtomicInteger();

        TestExoMediaPlayer player = new TestExoMediaPlayer(mContext, appliedSources);
        player.setPlayerEventListener(new AbstractPlayer.PlayerEventListener() {
            @Override public void onError() { errorCount.incrementAndGet(); }
            @Override public void onCompletion() {}
            @Override public void onInfo(int what, int extra) {}
            @Override public void onPrepared() {}
            @Override public void onVideoSizeChanged(int width, int height) {}
        });

        player.setDataSource("http://example.com/channel.m3u8", null);
        player.prepareAsync();
        assertEquals(1, appliedSources.size());
        assertTrue(appliedSources.get(0) instanceof HlsMediaSource);

        PlaybackException manifestErr = new PlaybackException(
                "not a manifest", null, PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED);
        player.onPlayerError(manifestErr);

        assertEquals("must retry as progressive", 2, appliedSources.size());
        assertTrue("retry source must actually be ProgressiveMediaSource",
                appliedSources.get(1) instanceof ProgressiveMediaSource);
        assertEquals("must not report fatal error while retrying", 0, errorCount.get());

        // If progressive also fails parsing, must NOT loop back to HLS a third time.
        PlaybackException containerErr = new PlaybackException(
                "still invalid", null, PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED);
        player.onPlayerError(containerErr);

        assertEquals("must not attempt a third retry back to HLS", 2, appliedSources.size());
        assertEquals("must report fatal error after fallback fails", 1, errorCount.get());
    }

    @Test
    public void exoMediaPlayer_plainStreamParseErrorRetriesOnceAsHlsThenReportsError() {
        List<MediaSource> appliedSources = new ArrayList<>();
        AtomicInteger errorCount = new AtomicInteger();

        TestExoMediaPlayer player = new TestExoMediaPlayer(mContext, appliedSources);
        player.setPlayerEventListener(new AbstractPlayer.PlayerEventListener() {
            @Override public void onError() { errorCount.incrementAndGet(); }
            @Override public void onCompletion() {}
            @Override public void onInfo(int what, int extra) {}
            @Override public void onPrepared() {}
            @Override public void onVideoSizeChanged(int width, int height) {}
        });

        player.setDataSource("http://example.com/stream", null);
        player.prepareAsync();
        assertEquals(1, appliedSources.size());
        assertTrue(appliedSources.get(0) instanceof ProgressiveMediaSource);

        PlaybackException parseErr = new PlaybackException(
                "looks like m3u8", null, PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED);
        player.onPlayerError(parseErr);

        assertEquals(2, appliedSources.size());
        assertTrue("retry source must be HlsMediaSource",
                appliedSources.get(1) instanceof HlsMediaSource);
        assertEquals(0, errorCount.get());

        player.onPlayerError(parseErr);
        assertEquals("must not retry a third time", 2, appliedSources.size());
        assertEquals(1, errorCount.get());
    }

    @Test
    public void exoMediaPlayer_switchDataSourceMarksPreparingAndFiresPreparedOnReady() {
        List<MediaSource> appliedSources = new ArrayList<>();
        AtomicInteger preparedCount = new AtomicInteger();
        AtomicBoolean renderingStarted = new AtomicBoolean();

        TestExoMediaPlayer player = new TestExoMediaPlayer(mContext, appliedSources);
        player.setPlayerEventListener(new AbstractPlayer.PlayerEventListener() {
            @Override public void onError() {}
            @Override public void onCompletion() {}
            @Override public void onInfo(int what, int extra) {
                if (what == AbstractPlayer.MEDIA_INFO_RENDERING_START) {
                    renderingStarted.set(true);
                }
            }
            @Override public void onPrepared() { preparedCount.incrementAndGet(); }
            @Override public void onVideoSizeChanged(int width, int height) {}
        });

        player.setDataSource("http://example.com/ch1.ts", null);
        player.prepareAsync();
        player.onPlaybackStateChanged(Player.STATE_READY);
        assertEquals(1, preparedCount.get());

        renderingStarted.set(false);
        player.switchDataSource("http://example.com/ch2.ts", null);
        player.onPlaybackStateChanged(Player.STATE_READY);
        assertEquals("switchDataSource must trigger onPrepared once ready", 2, preparedCount.get());
        assertTrue("switchDataSource must emit MEDIA_INFO_RENDERING_START", renderingStarted.get());
    }

    @Test
    public void hlsErrorHandlingPolicy_failsFastOnParserAndPermanentManifestErrors() {
        HlsErrorHandlingPolicy policy = new HlsErrorHandlingPolicy();

        LoadEventInfo event = new LoadEventInfo(
                1L, new DataSpec(Uri.parse("http://example.com/a.m3u8")), 0L);

        // Manifest parse error (e.g. redirected to FLV): must NOT retry.
        MediaLoadData manifestData = new MediaLoadData(C.DATA_TYPE_MANIFEST);
        IOException parserEx = ParserException.createForMalformedManifest("not m3u8", null);
        assertEquals(C.TIME_UNSET, policy.getRetryDelayMsFor(
                new LoadErrorHandlingPolicy.LoadErrorInfo(event, manifestData, parserEx, 1)));

        // Manifest 404: must NOT retry so failover happens immediately.
        IOException http404 = new HttpDataSource.InvalidResponseCodeException(
                404, "Not Found", null, Collections.emptyMap(),
                new DataSpec(Uri.parse("http://example.com/a.m3u8")), new byte[0]);
        assertEquals(C.TIME_UNSET, policy.getRetryDelayMsFor(
                new LoadErrorHandlingPolicy.LoadErrorInfo(event, manifestData, http404, 1)));

        // Transient IO error on media chunk: short 500ms retry, bounded to 3 attempts.
        MediaLoadData chunkData = new MediaLoadData(C.DATA_TYPE_MEDIA);
        IOException transientIo = new IOException("socket reset");
        assertEquals(500L, policy.getRetryDelayMsFor(
                new LoadErrorHandlingPolicy.LoadErrorInfo(event, chunkData, transientIo, 1)));
        assertEquals(3, policy.getMinimumLoadableRetryCount(C.DATA_TYPE_MEDIA));
        assertFalse(policy.getRetryDelayMsFor(
                new LoadErrorHandlingPolicy.LoadErrorInfo(event, chunkData, transientIo, 1))
                == C.TIME_UNSET);
    }

    @Test
    public void mediaSourceHelper_usesDistinctClientsForAdaptiveAndProgressiveStreams() {
        ExoMediaSourceHelper helper = ExoMediaSourceHelper.getInstance(mContext);
        helper.setOkClient(null);

        AtomicInteger providerCalls = new AtomicInteger();
        helper.setTlsConfigProvider(() -> {
            providerCalls.incrementAndGet();
            return null;
        });
        assertEquals("TLS provider must stay lazy until first client is created", 0, providerCalls.get());

        okhttp3.OkHttpClient hlsClient = helper.getClientFor(C.TYPE_HLS);
        okhttp3.OkHttpClient dashClient = helper.getClientFor(C.TYPE_DASH);
        okhttp3.OkHttpClient progressiveClient = helper.getClientFor(C.TYPE_OTHER);

        assertTrue("HLS and DASH share the pooled adaptive client", hlsClient == dashClient);
        assertTrue("Progressive uses its own zero-pool client separate from HLS",
                hlsClient != progressiveClient);
        assertTrue("lazy provider must be consulted on client creation", providerCalls.get() >= 1);
    }

    /** Subclass injecting a lightweight Proxy ExoPlayer that records setMediaSource calls. */
    private static final class TestExoMediaPlayer extends ExoMediaPlayer {
        TestExoMediaPlayer(Context context, List<MediaSource> appliedSources) {
            super(context);
            mInternalPlayer = (ExoPlayer) Proxy.newProxyInstance(
                    ExoPlayer.class.getClassLoader(),
                    new Class<?>[]{ExoPlayer.class},
                    (proxy, method, args) -> {
                        if ("setMediaSource".equals(method.getName()) && args != null && args.length > 0) {
                            appliedSources.add((MediaSource) args[0]);
                            return null;
                        }
                        Class<?> ret = method.getReturnType();
                        if (ret == boolean.class) return false;
                        if (ret == int.class) return 0;
                        if (ret == long.class) return 0L;
                        if (ret == float.class) return 0f;
                        return null;
                    });
        }
    }
}
