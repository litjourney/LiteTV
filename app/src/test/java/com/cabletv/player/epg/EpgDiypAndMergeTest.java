package com.cabletv.player.epg;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.content.Context;

import com.cabletv.player.config.AppConfig;
import com.cabletv.player.model.Channel;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;

import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Verifies DIYP day-rollover detection, multi-day programme merging, and non-destructive EPG
 * transport refresh when only User-Agent changes.
 */
@RunWith(RobolectricTestRunner.class)
public class EpgDiypAndMergeTest {

    private Context mContext;

    private static long timeOnDay(int daysAgo, int hour) {
        Calendar cal = Calendar.getInstance();
        cal.add(Calendar.DAY_OF_YEAR, -daysAgo);
        cal.set(Calendar.HOUR_OF_DAY, hour);
        cal.set(Calendar.MINUTE, 0);
        cal.set(Calendar.SECOND, 0);
        cal.set(Calendar.MILLISECOND, 0);
        return cal.getTimeInMillis();
    }

    @Before
    public void setUp() {
        mContext = RuntimeEnvironment.getApplication();
        AppConfig.setEpgUrl("");
        AppConfig.setEpgPreference(AppConfig.EPG_PREFERENCE_AUTO);
        AppConfig.setM3uEpgUrls(Collections.emptyList());
        new EpgCache(mContext).clearCache();
    }

    @After
    public void tearDown() {
        AppConfig.setEpgUrl("");
        AppConfig.setEpgPreference(AppConfig.EPG_PREFERENCE_AUTO);
        AppConfig.setM3uEpgUrls(Collections.emptyList());
        new EpgCache(mContext).clearCache();
    }

    @Test
    public void mergeChannelPrograms_keepsHistoricalDaysAndReplacesCoveredDay() {
        List<EpgManager.Program> existing = new ArrayList<>();
        existing.add(new EpgManager.Program("昨日新闻", timeOnDay(1, 19), timeOnDay(1, 20)));
        existing.add(new EpgManager.Program("旧版今日", timeOnDay(0, 19), timeOnDay(0, 20)));

        List<EpgManager.Program> incoming = new ArrayList<>();
        incoming.add(new EpgManager.Program("新版今日", timeOnDay(0, 19), timeOnDay(0, 20)));

        Set<String> covered = Collections.singleton(EpgCache.dayKey(timeOnDay(0, 19)));
        List<EpgManager.Program> merged = EpgManager.mergeChannelPrograms(existing, incoming, covered);

        assertEquals("yesterday + updated today must both be kept", 2, merged.size());
        assertEquals("昨日新闻", merged.get(0).title);
        assertEquals("新版今日", merged.get(1).title);
    }

    @Test
    public void diypNeedsFetch_detectsMissingTodayEvenWhenYesterdayCached() throws Exception {
        // Seed disk cache with yesterday's programmes only.
        EpgCache cache = new EpgCache(mContext);
        List<EpgManager.Program> yesterday = Collections.singletonList(
                new EpgManager.Program("昨日节目", timeOnDay(1, 12), timeOnDay(1, 13)));
        Map<String, List<EpgManager.Program>> programs = new HashMap<>();
        programs.put("cctv1", yesterday);
        Map<String, Map<String, Long>> fetchedDays = new HashMap<>();
        fetchedDays.put(EpgCache.dayKey(timeOnDay(1, 12)), Collections.singletonMap("cctv1", 1000L));
        cache.savePrograms(programs, fetchedDays);

        AppConfig.setEpgUrl("http://epg.example.com/diyp?ch={name}&date={date}");
        EpgManager manager = new EpgManager(mContext);
        try {
            Channel ch = new Channel();
            ch.name = "CCTV-1";
            ch.addUrl("http://stream/1");
            manager.preloadEpgForAllChannels(Collections.singletonList(ch));

            // Wait briefly for the single background cache load to populate memory.
            long deadline = System.currentTimeMillis() + 3_000;
            while (System.currentTimeMillis() < deadline && manager.getAllPrograms(ch).isEmpty()) {
                Thread.sleep(20);
            }
            assertEquals("yesterday cache must load into memory", 1, manager.getAllPrograms(ch).size());

            String yesterdayKey = EpgCache.dayKey(timeOnDay(1, 12));
            String todayKey = EpgCache.dayKey(timeOnDay(0, 12));
            assertFalse("yesterday is already present", manager.needsDiypFetch("cctv1", yesterdayKey));
            assertTrue("today must still be fetched even though yesterday is cached",
                    manager.needsDiypFetch("cctv1", todayKey));
        } finally {
            manager.shutdown();
        }
    }

    @Test
    public void transportChange_doesNotDiscardLoadedGuideWhileSourceChangeDoes() throws Exception {
        assertTrue(AppConfig.affectsGuideSource(Collections.singleton("app_epg_url")));
        assertTrue(AppConfig.affectsGuideSource(Collections.singleton("app_epg_preference")));
        assertFalse("changing User-Agent must not be treated as switching the EPG source",
                AppConfig.affectsGuideSource(Collections.singleton("app_user_agent")));

        EpgCache cache = new EpgCache(mContext);
        List<EpgManager.Program> today = Collections.singletonList(
                new EpgManager.Program("今日节目", timeOnDay(0, 12), timeOnDay(0, 13)));
        Map<String, List<EpgManager.Program>> programs = new HashMap<>();
        programs.put("cctv1", today);
        Map<String, Map<String, Long>> fetchedDays = new HashMap<>();
        fetchedDays.put(EpgCache.dayKey(timeOnDay(0, 12)),
                Collections.singletonMap("cctv1", System.currentTimeMillis()));
        cache.savePrograms(programs, fetchedDays);

        AppConfig.setEpgUrl("http://epg.example.com/diyp?ch={name}&date={date}");
        EpgManager manager = new EpgManager(mContext);
        try {
            Channel ch = new Channel();
            ch.name = "CCTV-1";
            ch.addUrl("http://stream/1");
            manager.preloadEpgForAllChannels(Collections.singletonList(ch));
            long deadline = System.currentTimeMillis() + 3_000;
            while (System.currentTimeMillis() < deadline && manager.getAllPrograms(ch).isEmpty()) {
                Thread.sleep(20);
            }
            assertEquals(1, manager.getAllPrograms(ch).size());

            // Changing transport (User-Agent) must keep the loaded programmes intact.
            manager.onTransportChanged();
            assertEquals(1, manager.getAllPrograms(ch).size());

            // Switching EPG source must clear them.
            manager.onEpgSourceChanged();
            assertEquals(0, manager.getAllPrograms(ch).size());
        } finally {
            manager.shutdown();
        }
    }

    @Test
    public void binarySearchLookup_findsCurrentNextAndGapsAccurately() {
        List<EpgManager.Program> list = new ArrayList<>();
        list.add(new EpgManager.Program("早间新闻", 1000L, 2000L));
        list.add(new EpgManager.Program("午间剧场", 2000L, 3000L));
        // Gap between 3000 and 4000
        list.add(new EpgManager.Program("晚间新闻", 4000L, 5000L));

        assertEquals(null, EpgManager.findProgramAt(list, 999L));
        assertEquals("早间新闻", EpgManager.findProgramAt(list, 1000L).title);
        assertEquals("早间新闻", EpgManager.findProgramAt(list, 1999L).title);
        assertEquals("午间剧场", EpgManager.findProgramAt(list, 2000L).title);
        assertEquals(null, EpgManager.findProgramAt(list, 3500L));
        assertEquals("晚间新闻", EpgManager.findProgramAt(list, 4500L).title);
        assertEquals(null, EpgManager.findProgramAt(list, 5000L));

        assertEquals("午间剧场", EpgManager.findFirstProgramStartingAfter(list, 1500L, false).title);
        assertEquals("晚间新闻", EpgManager.findFirstProgramStartingAfter(list, 2000L, false).title);
        assertEquals("午间剧场", EpgManager.findFirstProgramStartingAfter(list, 2000L, true).title);
        assertEquals(null, EpgManager.findFirstProgramStartingAfter(list, 4500L, false));
    }
}
