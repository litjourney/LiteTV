package com.cabletv.player.ui;

import static org.junit.Assert.assertEquals;

import android.content.Context;
import android.view.View;
import android.widget.LinearLayout;

import com.cabletv.player.config.AppConfig;
import com.cabletv.player.config.ChannelNavigator;
import com.cabletv.player.epg.EpgCache;
import com.cabletv.player.epg.EpgManager;
import com.cabletv.player.model.Channel;
import com.cabletv.player.model.ChannelGroup;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;

import java.util.Calendar;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Verifies that turning off "show EPG in channel list" actually collapses the right-hand programme
 * panel in {@link ChannelListComponent}, matching the setting description in both TV and Web UI.
 */
@RunWith(RobolectricTestRunner.class)
public class ChannelListEpgDisplayTest {

    private Context mContext;
    private EpgManager mEpgManager;

    @Before
    public void setUp() {
        mContext = RuntimeEnvironment.getApplication();
        AppConfig.setEpgDisplayEnabled(true);
        new EpgCache(mContext).clearCache();
    }

    @After
    public void tearDown() {
        AppConfig.setEpgDisplayEnabled(true);
        if (mEpgManager != null) {
            mEpgManager.shutdown();
        }
    }

    @Test
    public void epgDisplayToggle_hidesAndRestoresProgramColumn() throws Exception {
        Calendar cal = Calendar.getInstance();
        cal.set(Calendar.HOUR_OF_DAY, 12);
        cal.set(Calendar.MINUTE, 0);
        cal.set(Calendar.SECOND, 0);
        cal.set(Calendar.MILLISECOND, 0);
        long start = cal.getTimeInMillis();
        long end = start + 3600_000L;

        EpgCache cache = new EpgCache(mContext);
        Map<String, List<EpgManager.Program>> programs = new HashMap<>();
        programs.put("cctv1", Collections.singletonList(new EpgManager.Program("午间新闻", start, end)));
        Map<String, Map<String, Long>> days = new HashMap<>();
        days.put(EpgCache.dayKey(start), Collections.singletonMap("cctv1", System.currentTimeMillis()));
        cache.savePrograms(programs, days);

        Channel ch = new Channel();
        ch.name = "CCTV-1";
        ch.addUrl("http://stream/1");
        ChannelGroup group = new ChannelGroup("央视");
        group.addChannel(ch);

        ChannelNavigator navigator = new ChannelNavigator();
        navigator.setChannels(Collections.singletonList(group), Collections.singletonList(ch));

        AppConfig.setEpgUrl("http://epg.example.com/diyp?ch={name}&date={date}");
        mEpgManager = new EpgManager(mContext);
        mEpgManager.preloadEpgForAllChannels(Collections.singletonList(ch));
        long deadline = System.currentTimeMillis() + 3_000;
        while (System.currentTimeMillis() < deadline && mEpgManager.getAllPrograms(ch).isEmpty()) {
            Thread.sleep(20);
        }

        ChannelListComponent component = new ChannelListComponent(mContext, navigator);
        component.setEpgManager(mEpgManager);
        component.showGroup(ChannelNavigator.ALL_GROUP, 0);

        // Program column is the 3rd child of mainContainer (group, channel, program).
        LinearLayout mainContainer = (LinearLayout) component.getChildAt(0);
        View programColumn = mainContainer.getChildAt(2);
        assertEquals("program column must be visible when EPG display is enabled",
                View.VISIBLE, programColumn.getVisibility());

        AppConfig.setEpgDisplayEnabled(false);
        component.applyEpgDisplayPreference();
        assertEquals("program column must hide when EPG display is disabled",
                View.GONE, programColumn.getVisibility());

        AppConfig.setEpgDisplayEnabled(true);
        component.applyEpgDisplayPreference();
        assertEquals("program column must reappear when EPG display is re-enabled",
                View.VISIBLE, programColumn.getVisibility());

        // Stepping across channels / re-refreshing must reuse the exact same ProgramListAdapter
        // rather than calling setAdapter(new ProgramListAdapter(...)) each time.
        androidx.recyclerview.widget.RecyclerView programList =
                (androidx.recyclerview.widget.RecyclerView) ((LinearLayout) programColumn).getChildAt(1);
        androidx.recyclerview.widget.RecyclerView.Adapter<?> initialAdapter = programList.getAdapter();
        component.applyEpgDisplayPreference();
        org.junit.Assert.assertSame("ProgramListAdapter must be reused across refreshes",
                initialAdapter, programList.getAdapter());
    }

    @Test
    public void channelListAdapter_collapsesLogoSlotWhenGroupHasNoLogosAndHidesMissingOnesInMixedGroup() {
        Channel noLogo = new Channel();
        noLogo.name = "CCTV-1";
        noLogo.addUrl("http://stream/1");

        Channel withLogo = new Channel();
        withLogo.name = "CCTV-2";
        withLogo.logo = "http://logo.example.com/cctv2.png";
        withLogo.addUrl("http://stream/2");

        ChannelNavigator navigator = new ChannelNavigator();
        ChannelListAdapter adapter = new ChannelListAdapter(mContext, navigator, new RowLabelScroller());
        android.widget.FrameLayout parent = new android.widget.FrameLayout(mContext);

        // Logo-less playlist: logo view must be GONE so names get full width without empty boxes.
        adapter.updateData(Collections.singletonList(noLogo), Collections.singletonList(0), 0, 0);
        ChannelListAdapter.ChannelViewHolder holder = adapter.onCreateViewHolder(parent, 0);
        adapter.onBindViewHolder(holder, 0);
        View logoView = ((LinearLayout) holder.itemView).getChildAt(1);
        assertEquals(View.GONE, logoView.getVisibility());

        // Mixed playlist: row with logo is VISIBLE, row without logo is INVISIBLE (aligned, no box).
        adapter.updateData(java.util.Arrays.asList(noLogo, withLogo), java.util.Arrays.asList(0, 1), 0, 0);
        adapter.onBindViewHolder(holder, 0);
        assertEquals(View.INVISIBLE, logoView.getVisibility());
        adapter.onBindViewHolder(holder, 1);
        assertEquals(View.VISIBLE, logoView.getVisibility());
    }
}
