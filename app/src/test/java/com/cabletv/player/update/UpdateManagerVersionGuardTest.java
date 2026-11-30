package com.cabletv.player.update;

import static org.junit.Assert.assertEquals;

import android.content.Context;

import com.cabletv.player.config.AppConfig;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.file.Files;

/**
 * Verifies {@link UpdateManager}'s state-version guard: a normal check publishes its result, while
 * a check whose fetch raced with a newer state publication does not roll back that newer state.
 */
@RunWith(RobolectricTestRunner.class)
public class UpdateManagerVersionGuardTest {

    private static final String SHA = "00112233445566778899aabbccddeeff"
            + "00112233445566778899aabbccddeeff";

    private Context mContext;

    @Before
    public void setUp() {
        mContext = RuntimeEnvironment.getApplication();
        AppConfig.setUpdatePendingVersion(0);
        AppConfig.setUpdatePendingName("");
        AppConfig.setUpdateLastError("");
    }

    @After
    public void tearDown() {
        AppConfig.setUpdatePendingVersion(0);
        AppConfig.setUpdatePendingName("");
        AppConfig.setUpdateLastError("");
    }

    private static String manifestJson(int versionCode, String versionName) {
        String abi = android.os.Build.SUPPORTED_ABIS.length > 0
                ? android.os.Build.SUPPORTED_ABIS[0] : "x86";
        return "{\"versionCode\":" + versionCode + ",\"versionName\":\"" + versionName + "\","
                + "\"variants\":{\"" + abi + "\":{\"url\":\"https://github.com/litjourney/LiteTV/"
                + "releases/download/v" + versionName + "/LiteTV.apk\","
                + "\"sha256\":\"" + SHA + "\",\"size\":1000}}}";
    }

    @Test
    public void checkNowAndWait_publishesNormallyWhenNoConcurrentTransitionOccurs() {
        int newerCode = AppVersion.code(mContext) + 10;
        UpdateManager manager = new UpdateManager(
                new UpdateChecker(url -> manifestJson(newerCode, "9.9.9")));

        manager.checkNowAndWait(mContext);

        assertEquals(UpdateState.UPDATE_AVAILABLE, manager.getStatus().state);
        assertEquals(newerCode, manager.getStatus().latestVersionCode);
    }

    @Test
    public void checkNowAndWait_discardsStaleResultWhenNewerStatePublishedMidFlight() throws Exception {
        int newerCode = AppVersion.code(mContext) + 10;
        int staleCode = newerCode - 1;
        File apk = Files.createTempFile("litetv-guard", ".apk").toFile();
        try (FileOutputStream out = new FileOutputStream(apk)) {
            out.write(new byte[]{1, 2, 3});
        }
        try {
            UpdateManifest manifest = UpdateManifest.parse(manifestJson(newerCode, "9.9.9"));
            UpdateStatus newerReady = UpdateStatus.available(
                    manifest, manifest.variantFor(android.os.Build.SUPPORTED_ABIS), 1L)
                    .withProgress(1000L, 1000L)
                    .toReady(apk);

            final UpdateManager[] holder = new UpdateManager[1];
            UpdateFetcher racingFetcher = url -> {
                // Simulate a download finishing while the check is still in flight.
                holder[0].publish(newerReady);
                return manifestJson(staleCode, "9.9.8");
            };
            UpdateManager manager = new UpdateManager(new UpdateChecker(racingFetcher));
            holder[0] = manager;

            manager.checkNowAndWait(mContext);

            assertEquals("a late check must not roll back a newer state published mid-flight",
                    UpdateState.READY, manager.getStatus().state);
            assertEquals(newerCode, manager.getStatus().latestVersionCode);
        } finally {
            //noinspection ResultOfMethodCallIgnored
            apk.delete();
        }
    }
}
