package com.cabletv.player.epg;

import android.content.Context;
import android.util.Log;

import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import com.google.gson.stream.JsonWriter;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.Closeable;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.Reader;
import java.io.Writer;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * On-disk EPG cache. All methods do blocking file IO and must be called off the main thread.
 *
 * <p>Uses Gson's streaming {@link JsonWriter} / {@link JsonReader} instead of building an in-memory
 * {@code JsonObject} DOM tree so multi-day guides do not spike heap memory on 512 MB TV devices.
 */
public class EpgCache {
    private static final String TAG = "EpgCache";
    private static final String CACHE_DIR = "epg_cache";
    private static final String CACHE_FILE = "epg_programs.json";
    private static final String META_FILE = "epg_meta.json";
    // 2: programmes are keyed by normalised channel name instead of the (non-unique) tvg-id.
    // 3: repeated programmes are dropped at parse time; caches written before that still hold them.
    // 4: keeps a rolling 7-day window (per-channel fetched-day manifest) so the guide can show
    //    yesterday etc.; older days are pruned on write, and v3 caches are ignored (refetched).
    private static final int CACHE_VERSION = 4;
    /** Rolling guide window: today plus up to this many days back (and one day ahead). */
    private static final int RETENTION_DAYS = 7;
    private static final int FUTURE_DAYS = 1;

    private final File mCacheDir;
    private final File mCacheFile;
    private final File mMetaFile;

    /** Save timestamp, kept in memory so freshness checks never re-read the cache. */
    private volatile long mCachedTimestamp = 0;

    public EpgCache(Context context) {
        mCacheDir = new File(context.getCacheDir(), CACHE_DIR);
        if (!mCacheDir.exists() && !mCacheDir.mkdirs()) {
            Log.w(TAG, "Cannot create EPG cache dir: " + mCacheDir);
        }
        mCacheFile = new File(mCacheDir, CACHE_FILE);
        mMetaFile = new File(mCacheDir, META_FILE);
    }

    /** Loaded cache contents: programmes plus which days have guide data per channel. */
    public static class CacheData {
        public final Map<String, List<EpgManager.Program>> programsByChannel = new HashMap<>();
        /** dayKey (yyyyMMdd) -> channelKey -> fetch timestamp. */
        public final Map<String, Map<String, Long>> fetchedDays = new HashMap<>();
    }

    public void savePrograms(Map<String, List<EpgManager.Program>> programsByChannel,
                             Map<String, Map<String, Long>> fetchedDays) {
        long timestamp = System.currentTimeMillis();
        File tmp = new File(mCacheDir, CACHE_FILE + ".tmp");
        try {
            // The system may wipe the cache directory while we are running, so re-create it here
            // rather than trusting the one made in the constructor.
            if (!mCacheDir.exists() && !mCacheDir.mkdirs()) {
                throw new IOException("Cannot create EPG cache dir: " + mCacheDir);
            }

            // Compute local midnight bounds once instead of allocating a Calendar per programme.
            Calendar cal = Calendar.getInstance();
            cal.setTimeInMillis(timestamp);
            cal.set(Calendar.HOUR_OF_DAY, 0);
            cal.set(Calendar.MINUTE, 0);
            cal.set(Calendar.SECOND, 0);
            cal.set(Calendar.MILLISECOND, 0);
            long todayDay = cal.get(Calendar.YEAR) * 372L + cal.get(Calendar.DAY_OF_YEAR);
            long minDay = todayDay - (RETENTION_DAYS - 1);
            long maxDay = todayDay + FUTURE_DAYS;

            cal.add(Calendar.DAY_OF_YEAR, -(RETENTION_DAYS - 1));
            long minStartMs = cal.getTimeInMillis();
            cal.add(Calendar.DAY_OF_YEAR, RETENTION_DAYS + FUTURE_DAYS);
            long maxEndMs = cal.getTimeInMillis();

            // Stream JSON directly to a temp file so a crash never leaves a truncated cache
            // and heap usage stays flat regardless of guide size.
            Writer rawWriter = new BufferedWriter(
                    new OutputStreamWriter(new FileOutputStream(tmp), "UTF-8"), 32 * 1024);
            JsonWriter writer = new JsonWriter(rawWriter);
            try {
                writer.beginObject();
                writer.name("version").value(CACHE_VERSION);
                writer.name("timestamp").value(timestamp);

                writer.name("channels").beginObject();
                for (Map.Entry<String, List<EpgManager.Program>> entry : programsByChannel.entrySet()) {
                    List<EpgManager.Program> list = entry.getValue();
                    if (list == null || list.isEmpty()) {
                        continue;
                    }
                    boolean openedChannel = false;
                    for (EpgManager.Program prog : list) {
                        if (prog.startTime < minStartMs || prog.startTime >= maxEndMs) {
                            continue; // stale day: drop rather than let the window grow forever
                        }
                        if (!openedChannel) {
                            writer.name(entry.getKey()).beginArray();
                            openedChannel = true;
                        }
                        writer.beginObject();
                        writer.name("title").value(prog.title);
                        writer.name("startTime").value(prog.startTime);
                        writer.name("endTime").value(prog.endTime);
                        writer.endObject();
                    }
                    if (openedChannel) {
                        writer.endArray();
                    }
                }
                writer.endObject();

                writer.name("days").beginObject();
                for (Map.Entry<String, Map<String, Long>> dayEntry : fetchedDays.entrySet()) {
                    long day = dayKeyToDayNumber(dayEntry.getKey());
                    if (day < minDay || day > maxDay) {
                        continue;
                    }
                    writer.name(dayEntry.getKey()).beginObject();
                    for (Map.Entry<String, Long> channelEntry : dayEntry.getValue().entrySet()) {
                        writer.name(channelEntry.getKey()).value(channelEntry.getValue());
                    }
                    writer.endObject();
                }
                writer.endObject();

                writer.endObject();
                writer.flush();
            } finally {
                closeQuietly(writer);
            }

            if (mCacheFile.exists() && !mCacheFile.delete()) {
                Log.w(TAG, "Cannot replace existing EPG cache");
            }
            if (!tmp.renameTo(mCacheFile)) {
                throw new IOException("Cannot move EPG cache into place");
            }
            writeMeta(timestamp);
            mCachedTimestamp = timestamp;
            Log.d(TAG, "✓ EPG cache saved to " + mCacheFile.getAbsolutePath());
        } catch (Exception e) {
            Log.e(TAG, "Error saving EPG cache: " + e.getMessage(), e);
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
        }
    }

    public CacheData loadPrograms() {
        if (!mCacheFile.exists()) {
            Log.d(TAG, "EPG cache file does not exist");
            return null;
        }

        JsonReader reader = null;
        try {
            reader = new JsonReader(openReader(mCacheFile));
            if (reader.peek() != JsonToken.BEGIN_OBJECT) {
                Log.d(TAG, "Failed to parse EPG cache");
                return null;
            }
            int version = -1;
            long timestamp = 0L;
            CacheData data = new CacheData();

            reader.beginObject();
            while (reader.hasNext()) {
                String name = reader.nextName();
                if ("version".equals(name)) {
                    version = reader.nextInt();
                    if (version != CACHE_VERSION) {
                        Log.d(TAG, "EPG cache version mismatch, ignoring");
                        return null;
                    }
                } else if ("timestamp".equals(name)) {
                    timestamp = reader.nextLong();
                } else if ("channels".equals(name)) {
                    readChannels(reader, data);
                } else if ("days".equals(name)) {
                    readDays(reader, data);
                } else {
                    reader.skipValue();
                }
            }
            reader.endObject();

            if (version != CACHE_VERSION) {
                Log.d(TAG, "EPG cache version missing or mismatch, ignoring");
                return null;
            }
            if (timestamp > 0) {
                mCachedTimestamp = timestamp;
            }
            Log.d(TAG, "✓ EPG cache loaded from " + mCacheFile.getAbsolutePath()
                    + " (" + data.programsByChannel.size() + " channels, "
                    + data.fetchedDays.size() + " days)");
            return data;
        } catch (Exception e) {
            Log.e(TAG, "Error loading EPG cache: " + e.getMessage(), e);
            return null;
        } finally {
            closeQuietly(reader);
        }
    }

    private static void readChannels(JsonReader reader, CacheData data) throws IOException {
        if (reader.peek() != JsonToken.BEGIN_OBJECT) {
            reader.skipValue();
            return;
        }
        reader.beginObject();
        while (reader.hasNext()) {
            String channelId = reader.nextName();
            if (reader.peek() != JsonToken.BEGIN_ARRAY) {
                reader.skipValue();
                continue;
            }
            List<EpgManager.Program> programs = new ArrayList<>();
            reader.beginArray();
            while (reader.hasNext()) {
                if (reader.peek() != JsonToken.BEGIN_OBJECT) {
                    reader.skipValue();
                    continue;
                }
                String title = "";
                long startTime = 0L;
                long endTime = 0L;
                reader.beginObject();
                while (reader.hasNext()) {
                    String field = reader.nextName();
                    if ("title".equals(field)) {
                        if (reader.peek() == JsonToken.NULL) {
                            reader.nextNull();
                            title = "";
                        } else {
                            title = reader.nextString();
                        }
                    } else if ("startTime".equals(field)) {
                        startTime = reader.nextLong();
                    } else if ("endTime".equals(field)) {
                        endTime = reader.nextLong();
                    } else {
                        reader.skipValue();
                    }
                }
                reader.endObject();
                programs.add(new EpgManager.Program(title, startTime, endTime));
            }
            reader.endArray();
            if (!programs.isEmpty()) {
                data.programsByChannel.put(channelId, programs);
            }
        }
        reader.endObject();
    }

    private static void readDays(JsonReader reader, CacheData data) throws IOException {
        if (reader.peek() != JsonToken.BEGIN_OBJECT) {
            reader.skipValue();
            return;
        }
        reader.beginObject();
        while (reader.hasNext()) {
            String dayKey = reader.nextName();
            if (reader.peek() != JsonToken.BEGIN_OBJECT) {
                reader.skipValue();
                continue;
            }
            Map<String, Long> channelTimes = new HashMap<>();
            reader.beginObject();
            while (reader.hasNext()) {
                String channelId = reader.nextName();
                channelTimes.put(channelId, reader.nextLong());
            }
            reader.endObject();
            data.fetchedDays.put(dayKey, channelTimes);
        }
        reader.endObject();
    }

    public void clearCache() {
        mCachedTimestamp = 0;
        if (mCacheFile.exists()) {
            if (mCacheFile.delete()) {
                Log.d(TAG, "✓ EPG cache cleared");
            } else {
                Log.w(TAG, "Failed to delete EPG cache file");
            }
        }
        if (mMetaFile.exists()) {
            //noinspection ResultOfMethodCallIgnored
            mMetaFile.delete();
        }
    }

    public long getCacheTimestamp() {
        long known = mCachedTimestamp;
        if (known > 0) {
            return known;
        }
        if (!mCacheFile.exists()) {
            return 0;
        }
        long timestamp = readMetaTimestamp();
        if (timestamp <= 0) {
            // Cache written before the sidecar existed: the file's mtime is close enough.
            timestamp = mCacheFile.lastModified();
        }
        mCachedTimestamp = timestamp;
        return timestamp;
    }

    /**
     * The single freshness rule for EPG data: young enough, and from today. Both conditions
     * matter — a feed downloaded at 23:50 yesterday is only minutes old but its programmes are
     * already the wrong day's.
     */
    public boolean isFresh(int validityHours) {
        long timestamp = getCacheTimestamp();
        if (timestamp == 0) {
            Log.d(TAG, "No EPG cache timestamp available");
            return false;
        }
        long ageHours = (System.currentTimeMillis() - timestamp) / (1000 * 60 * 60);
        boolean fresh = ageHours < validityHours && isSameLocalDay(timestamp, System.currentTimeMillis());
        Log.d(TAG, "EPG cache age " + ageHours + "h (limit " + validityHours + "h), fresh: " + fresh);
        return fresh;
    }

    private void writeMeta(long timestamp) {
        JsonWriter writer = null;
        try {
            writer = new JsonWriter(new BufferedWriter(
                    new OutputStreamWriter(new FileOutputStream(mMetaFile), "UTF-8")));
            writer.beginObject();
            writer.name("version").value(CACHE_VERSION);
            writer.name("timestamp").value(timestamp);
            writer.endObject();
            writer.flush();
        } catch (Exception e) {
            Log.w(TAG, "Cannot write EPG cache metadata: " + e.getMessage());
        } finally {
            closeQuietly(writer);
        }
    }

    private long readMetaTimestamp() {
        if (!mMetaFile.exists()) {
            return 0;
        }
        JsonReader reader = null;
        try {
            reader = new JsonReader(openReader(mMetaFile));
            int version = -1;
            long timestamp = 0L;
            reader.beginObject();
            while (reader.hasNext()) {
                String name = reader.nextName();
                if ("version".equals(name)) {
                    version = reader.nextInt();
                } else if ("timestamp".equals(name)) {
                    timestamp = reader.nextLong();
                } else {
                    reader.skipValue();
                }
            }
            reader.endObject();
            return version == CACHE_VERSION ? timestamp : 0;
        } catch (Exception e) {
            Log.w(TAG, "Cannot read EPG cache metadata: " + e.getMessage());
        } finally {
            closeQuietly(reader);
        }
        return 0;
    }

    private static Reader openReader(File file) throws IOException {
        return new BufferedReader(
                new InputStreamReader(new FileInputStream(file), "UTF-8"), 32 * 1024);
    }

    /** Day boundaries follow the device's timezone, not UTC. */
    private static boolean isSameLocalDay(long first, long second) {
        return localDayNumber(first) == localDayNumber(second);
    }

    /** Monotonic local calendar day (year*372 + day-of-year), stable across midnight. */
    public static long localDayNumber(long millis) {
        Calendar calendar = Calendar.getInstance();
        calendar.setTimeInMillis(millis);
        return calendar.get(Calendar.YEAR) * 372L + calendar.get(Calendar.DAY_OF_YEAR);
    }

    /** Key used in the fetched-day manifest and the UI's day selection. */
    public static String dayKey(long millis) {
        Calendar calendar = Calendar.getInstance();
        calendar.setTimeInMillis(millis);
        StringBuilder key = new StringBuilder(8);
        key.append(calendar.get(Calendar.YEAR));
        appendTwoDigits(key, calendar.get(Calendar.MONTH) + 1);
        appendTwoDigits(key, calendar.get(Calendar.DAY_OF_MONTH));
        return key.toString();
    }

    private static void appendTwoDigits(StringBuilder out, int value) {
        if (value < 10) {
            out.append('0');
        }
        out.append(value);
    }

    private static long dayKeyToDayNumber(String dayKey) {
        try {
            if (dayKey == null || dayKey.length() < 8) {
                return Long.MAX_VALUE; // unparsable: fall outside the retained window
            }
            int year = Integer.parseInt(dayKey.substring(0, 4));
            int month = Integer.parseInt(dayKey.substring(4, 6));
            int day = Integer.parseInt(dayKey.substring(6, 8));
            Calendar calendar = Calendar.getInstance();
            calendar.set(Calendar.YEAR, year);
            calendar.set(Calendar.MONTH, month - 1);
            calendar.set(Calendar.DAY_OF_MONTH, day);
            return localDayNumber(calendar.getTimeInMillis());
        } catch (NumberFormatException e) {
            return Long.MAX_VALUE;
        }
    }

    private static void closeQuietly(Closeable closeable) {
        if (closeable == null) {
            return;
        }
        try {
            closeable.close();
        } catch (IOException ignored) {
            // nothing useful to do
        }
    }
}
