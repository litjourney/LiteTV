package com.cabletv.player.config;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.content.Context;
import android.os.Looper;

import com.cabletv.player.model.ChannelGroup;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Verifies cold-start stale-while-revalidate behaviour in {@link ChannelRepository}:
 * cached playlists matching the URL publish immediately while the network fetch runs, unchanged
 * remote refreshes do not interrupt playback with a second publish, and updated remote playlists
 * publish once fetched.
 */
@RunWith(RobolectricTestRunner.class)
public class ChannelRepositoryCacheFirstTest {

    private static final String URL_A = "http://sub.example.com/a.m3u";
    private static final String URL_B = "http://sub.example.com/b.m3u";
    private static final String PLAYLIST_V1 =
            "#EXTM3U\n#EXTINF:-1 group-title=\"TV\",CCTV-1\nhttp://stream/1\n";
    private static final String PLAYLIST_V2 =
            "#EXTM3U\n#EXTINF:-1 group-title=\"TV\",CCTV-1\nhttp://stream/1\n"
            + "#EXTINF:-1 group-title=\"TV\",CCTV-2\nhttp://stream/2\n";

    private Context mContext;
    private File mCacheFile;
    private File mCacheUrlFile;

    @Before
    public void setUp() {
        mContext = RuntimeEnvironment.getApplication();
        File cacheDir = new File(mContext.getCacheDir(), "playlist_cache");
        //noinspection ResultOfMethodCallIgnored
        cacheDir.mkdirs();
        mCacheFile = new File(cacheDir, "playlist.m3u");
        mCacheUrlFile = new File(cacheDir, "playlist.url");
        deleteQuietly(mCacheFile);
        deleteQuietly(mCacheUrlFile);
        AppConfig.setM3uFilePath("");
        AppConfig.setM3uUrl("");
    }

    @After
    public void tearDown() {
        deleteQuietly(mCacheFile);
        deleteQuietly(mCacheUrlFile);
        AppConfig.setM3uUrl("");
    }

    @Test
    public void coldStart_publishesMatchingCacheImmediatelyAndSkipsRepublishWhenUnchanged() throws Exception {
        writeUtf8(mCacheFile, PLAYLIST_V1);
        writeUtf8(mCacheUrlFile, URL_A);
        AppConfig.setM3uUrl(URL_A);

        CountDownLatch fetchStarted = new CountDownLatch(1);
        CountDownLatch allowFetchFinish = new CountDownLatch(1);
        CountDownLatch fetchFinished = new CountDownLatch(1);

        ChannelRepository repo = new ChannelRepository(mContext) {
            @Override
            String fetchUrl(String downloadUrl) throws IOException {
                fetchStarted.countDown();
                try {
                    assertTrue(allowFetchFinish.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                fetchFinished.countDown();
                return PLAYLIST_V1;
            }
        };

        List<List<ChannelGroup>> publishes = new ArrayList<>();
        repo.addListener(publishes::add);

        repo.reload();
        assertTrue("background fetch must start", fetchStarted.await(5, TimeUnit.SECONDS));

        // Even while the remote fetch is blocked, cached channels must already be published!
        long deadline = System.currentTimeMillis() + 3_000;
        while (System.currentTimeMillis() < deadline && publishes.isEmpty()) {
            shadowOf(Looper.getMainLooper()).idle();
            Thread.sleep(20);
        }
        assertEquals("cached playlist must publish before network finishes", 1, publishes.size());
        assertEquals(1, repo.getChannelCount());

        // Let the remote fetch return the identical playlist: must NOT publish a second time.
        allowFetchFinish.countDown();
        assertTrue(fetchFinished.await(5, TimeUnit.SECONDS));
        Thread.sleep(150);
        shadowOf(Looper.getMainLooper()).idle();

        assertEquals("unchanged remote playlist must not trigger redundant republish",
                1, publishes.size());
    }

    @Test
    public void coldStart_republishesWhenBackgroundRefreshFindsUpdatedPlaylist() throws Exception {
        writeUtf8(mCacheFile, PLAYLIST_V1);
        writeUtf8(mCacheUrlFile, URL_A);
        AppConfig.setM3uUrl(URL_A);

        ChannelRepository repo = new ChannelRepository(mContext) {
            @Override
            String fetchUrl(String downloadUrl) {
                return PLAYLIST_V2;
            }
        };

        List<Integer> counts = new ArrayList<>();
        repo.addListener(groups -> counts.add(repo.getChannelCount()));

        repo.reload();
        long deadline = System.currentTimeMillis() + 5_000;
        while (System.currentTimeMillis() < deadline && counts.size() < 2) {
            shadowOf(Looper.getMainLooper()).idle();
            Thread.sleep(20);
        }

        assertEquals("cache publish + updated remote publish", 2, counts.size());
        assertEquals(2, repo.getChannelCount());
    }

    @Test
    public void urlChanged_doesNotEagerlyServeStaleCacheOfPreviousUrl() throws Exception {
        writeUtf8(mCacheFile, PLAYLIST_V1);
        writeUtf8(mCacheUrlFile, URL_A);
        AppConfig.setM3uUrl(URL_B);

        CountDownLatch fetchStarted = new CountDownLatch(1);
        CountDownLatch allowFinish = new CountDownLatch(1);
        AtomicReference<Integer> publishedBeforeNetwork = new AtomicReference<>(0);

        ChannelRepository repo = new ChannelRepository(mContext) {
            @Override
            String fetchUrl(String downloadUrl) {
                fetchStarted.countDown();
                try {
                    assertTrue(allowFinish.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return PLAYLIST_V2;
            }
        };

        List<Integer> counts = new ArrayList<>();
        repo.addListener(groups -> counts.add(repo.getChannelCount()));

        repo.reload();
        assertTrue(fetchStarted.await(5, TimeUnit.SECONDS));
        Thread.sleep(100);
        shadowOf(Looper.getMainLooper()).idle();
        publishedBeforeNetwork.set(counts.size());

        allowFinish.countDown();
        long deadline = System.currentTimeMillis() + 5_000;
        while (System.currentTimeMillis() < deadline && counts.isEmpty()) {
            shadowOf(Looper.getMainLooper()).idle();
            Thread.sleep(20);
        }

        assertEquals("must not eagerly serve old URL's cache", 0, publishedBeforeNetwork.get().intValue());
        assertEquals(1, counts.size());
        assertEquals(2, repo.getChannelCount());
    }

    private static void writeUtf8(File file, String content) throws IOException {
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write(content.getBytes(StandardCharsets.UTF_8));
        }
    }

    private static void deleteQuietly(File file) {
        if (file != null && file.exists()) {
            //noinspection ResultOfMethodCallIgnored
            file.delete();
        }
    }
}
