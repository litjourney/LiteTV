package com.cabletv.player.config;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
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
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Verifies cross-protocol redirect resolution and queued reload execution in ChannelRepository.
 */
@RunWith(RobolectricTestRunner.class)
public class ChannelRepositoryRedirectAndQueueTest {

    private Context mContext;
    private File mFileA;
    private File mFileB;

    @Before
    public void setUp() throws Exception {
        mContext = RuntimeEnvironment.getApplication();
        mFileA = new File(mContext.getCacheDir(), "queue-a.m3u");
        mFileB = new File(mContext.getCacheDir(), "queue-b.m3u");
        writeUtf8(mFileA, "#EXTM3U\n#EXTINF:-1,FirstChannel\nhttp://stream/a\n");
        writeUtf8(mFileB, "#EXTM3U\n#EXTINF:-1,SecondChannel\nhttp://stream/b\n");
        AppConfig.setM3uUrl("");
        AppConfig.setM3uFilePath("");
    }

    @After
    public void tearDown() {
        //noinspection ResultOfMethodCallIgnored
        mFileA.delete();
        //noinspection ResultOfMethodCallIgnored
        mFileB.delete();
    }

    @Test
    public void redirectResolution_allowsCrossProtocolHttpHttpsAndRejectsUnsafeSchemes() throws Exception {
        assertTrue(ChannelRepository.isRedirect(301));
        assertTrue(ChannelRepository.isRedirect(302));
        assertTrue(ChannelRepository.isRedirect(307));
        assertTrue(ChannelRepository.isRedirect(308));
        assertFalse(ChannelRepository.isRedirect(200));

        assertEquals("https://cdn.example.com/list.m3u",
                ChannelRepository.resolveRedirectUrl(
                        new URL("http://short.example.com/tv"),
                        "https://cdn.example.com/list.m3u"));

        assertEquals("http://lan.example.com/list.m3u",
                ChannelRepository.resolveRedirectUrl(
                        new URL("https://short.example.com/tv"),
                        "http://lan.example.com/list.m3u"));

        assertEquals("https://short.example.com/sub/list.m3u",
                ChannelRepository.resolveRedirectUrl(
                        new URL("https://short.example.com/sub/index"),
                        "list.m3u"));

        try {
            ChannelRepository.resolveRedirectUrl(
                    new URL("http://short.example.com/tv"),
                    "file:///etc/hosts");
            fail("Non-http(s) redirect targets must be rejected");
        } catch (IOException expected) {
            // expected
        }
    }

    @Test
    public void reload_queuesBackToBackUpdatesInsteadOfDroppingTheLatestConfig() throws Exception {
        ChannelRepository repo = new ChannelRepository(mContext);
        AtomicReference<String> lastPublishedName = new AtomicReference<>();
        AtomicInteger publishCount = new AtomicInteger();
        repo.addListener(groups -> {
            publishCount.incrementAndGet();
            if (!groups.isEmpty() && !groups.get(0).channels.isEmpty()) {
                lastPublishedName.set(groups.get(0).channels.get(0).name);
            }
        });

        // Fire two reloads back to back with different files: even if the second arrives while
        // the first is still running, the repository must end up on SecondChannel.
        AppConfig.setM3uFilePath(mFileA.getAbsolutePath());
        repo.reload();
        AppConfig.setM3uFilePath(mFileB.getAbsolutePath());
        repo.reload();

        long deadline = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle();
            if ("SecondChannel".equals(lastPublishedName.get())) {
                break;
            }
            Thread.sleep(30);
        }

        assertNotNull(lastPublishedName.get());
        assertEquals("queued reload must apply the latest playlist",
                "SecondChannel", lastPublishedName.get());
        assertTrue(publishCount.get() >= 1);
    }

    private static void writeUtf8(File file, String content) throws IOException {
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write(content.getBytes(StandardCharsets.UTF_8));
        }
    }
}
