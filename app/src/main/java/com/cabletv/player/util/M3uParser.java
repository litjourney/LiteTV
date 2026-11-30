package com.cabletv.player.util;

import android.util.Log;

import com.cabletv.player.model.Channel;
import com.cabletv.player.model.ChannelGroup;

import java.net.MalformedURLException;
import java.net.URL;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class M3uParser {
    private static final String TAG = "M3uParser";
    private static final String DEFAULT_GROUP_NAME = "Live";
    private static final String PREFIX_EXTM3U = "#EXTM3U";
    private static final String PREFIX_EXTINF = "#EXTINF";
    private static final String PREFIX_EXTVLCOPT = "#EXTVLCOPT:";
    private static final String SUFFIX_GENRE = "#genre#";
    /**
     * EPG URL carried on the #EXTM3U header line. Not an official M3U attribute, but the de-facto
     * convention shared by Kodi ({@code url-tvg}), TiviMate / IPTVnator / iPlayTV / GSE
     * ({@code x-tvg-url}) and others ({@code tvg-url}). The value is a quoted string, so matching
     * it here is safe: no code ever runs on it, and only http(s) URLs pass the filter below.
     */
    private static final Pattern EPG_URL_ATTR_PATTERN = Pattern.compile(
            "(?i)(?:x-tvg-url|tvg-url|url-tvg)\\s*=\\s*[\"']([^\"']+)[\"']");
    /** Cap on how many embedded EPG fallbacks a playlist may ask us to try. */
    private static final int MAX_EPG_URLS = 5;

    public static final String HEADER_USER_AGENT = "User-Agent";
    public static final String HEADER_REFERER = "Referer";

    public static List<ChannelGroup> parse(String content) {
        return parse(content, true);
    }

    /**
     * @param mergeSameNameChannels whether entries that repeat a channel name inside one group are
     *        folded into a single channel whose sources are tried in order. Off means the playlist
     *        is taken literally, one channel per entry — which is what a playlist carrying no
     *        repeated names looks like either way.
     */
    public static List<ChannelGroup> parse(String content, boolean mergeSameNameChannels) {
        Map<String, ChannelGroup> groupMap = new LinkedHashMap<>();

        if (isAllWhitespace(content)) {
            return new ArrayList<>();
        }

        // Index of what has already been collected, keyed by group + name; null disables merging.
        Map<String, Channel> mergeIndex = mergeSameNameChannels ? new LinkedHashMap<String, Channel>() : null;

        if (content.startsWith(PREFIX_EXTM3U)) {
            parseM3u(content, groupMap, mergeIndex);
        } else {
            parseTxt(content, groupMap, mergeIndex);
        }

        return new ArrayList<>(groupMap.values());
    }

    /**
     * Adds a channel to its group, folding it into an earlier entry for the same channel when
     * merging is on.
     *
     * <p>Playlists from subscription links routinely repeat a channel once per source (five entries
     * named 央视一套, five URLs). Those are the same channel to a viewer, so they become one channel
     * with five sources — the player already fails over between sources and lets the viewer switch
     * them by hand, so nothing else has to change.
     *
     * <p>Only entries with the same group <em>and</em> the same name are merged: the name is what
     * the guide is matched on, so merging cannot disturb the programme list, and an entry with a
     * different name (央视一套高清) stays a channel of its own with its own sources.
     */
    private static void addOrMergeChannel(Map<String, ChannelGroup> groupMap,
                                          Map<String, Channel> mergeIndex,
                                          String groupName, Channel channel) {
        if (mergeIndex == null) {
            groupFor(groupMap, groupName).addChannel(channel);
            return;
        }
        String key = mergeKey(groupName, channel.name);
        Channel existing = mergeIndex.get(key);
        if (existing == null) {
            mergeIndex.put(key, channel);
            groupFor(groupMap, groupName).addChannel(channel);
            return;
        }
        mergeSources(existing, channel);
    }

    private static String mergeKey(String groupName, String channelName) {
        return (groupName == null ? "" : groupName) + "\n" + (channelName == null ? "" : channelName.trim());
    }

    /**
     * Folds a repeated entry into the channel already listed: its sources are appended (duplicates
     * are dropped by {@link Channel#addUrl}) and anything the first entry left blank — logo, id,
     * request headers, catchup — is filled in from this one, so a channel does not lose catchup
     * just because its first source did not carry the attribute.
     */
    private static void mergeSources(Channel target, Channel duplicate) {
        for (String url : duplicate.urls) {
            target.addUrl(url);
        }
        if (isBlank(target.logo)) target.logo = duplicate.logo;
        if (isBlank(target.tvgId)) target.tvgId = duplicate.tvgId;
        if (isBlank(target.catchupType)) target.catchupType = duplicate.catchupType;
        if (isBlank(target.catchupSource)) target.catchupSource = duplicate.catchupSource;
        if (isBlank(target.catchupReplace)) target.catchupReplace = duplicate.catchupReplace;
        if (target.headers == null || target.headers.isEmpty()) {
            target.headers = duplicate.headers;
        }
    }

    private static boolean isBlank(String value) {
        return value == null || value.isEmpty();
    }

    /**
     * Extracts the EPG feed URL(s) a playlist embeds on its {@code #EXTM3U} header line, e.g.
     * {@code #EXTM3U x-tvg-url="http://host/epg.xml.gz"}. Multiple values are tried in order, so
     * space- or pipe-separated lists keep their fallback meaning. Only http(s) URLs are accepted;
     * a value without a scheme is resolved against the playlist URL when that one is http(s), so
     * a relative path cannot point anywhere outside the playlist's own origin.
     */
    public static List<String> parseEpgUrls(String content, String playlistUrl) {
        if (content == null || !content.startsWith(PREFIX_EXTM3U)) {
            return Collections.emptyList();
        }
        String header = firstLine(content);

        List<String> urls = new ArrayList<>();
        Matcher matcher = EPG_URL_ATTR_PATTERN.matcher(header);
        while (matcher.find() && urls.size() < MAX_EPG_URLS) {
            // Playlists separate several guide addresses with spaces, "|" or commas; a comma
            // left on the end of an address makes it useless, so it counts as a separator too.
            for (String raw : matcher.group(1).split("[\\s|,;]+")) {
                String url = resolveEpgUrl(raw.trim(), playlistUrl);
                if (url != null && !urls.contains(url)) {
                    urls.add(url);
                    if (urls.size() >= MAX_EPG_URLS) {
                        break;
                    }
                }
            }
        }
        return urls;
    }

    /**
     * Turns a browser address into the address that actually serves the file.
     *
     * <p>People copy the address they see in the browser, which for a file hosted on a code host
     * is a page showing that file rather than the file itself. Downloading the page yields HTML,
     * the playlist parses to nothing, and the only thing the viewer sees is "could not be
     * parsed". The mapping is mechanical, so it happens here instead of asking the viewer to
     * know it.
     *
     * @return the address to download, or the input unchanged when it is not a page address
     */
    public static String normalizePlaylistUrl(String url) {
        if (url == null) {
            return null;
        }
        String trimmed = url.trim();
        java.util.regex.Matcher matcher = WEB_FILE_PAGE.matcher(trimmed);
        if (matcher.matches()) {
            return "https://raw.githubusercontent.com/" + matcher.group(1) + "/"
                    + matcher.group(2) + "/" + matcher.group(3);
        }
        return trimmed;
    }

    /** <code>host/&lt;owner&gt;/&lt;repo&gt;/blob/&lt;ref&gt;/&lt;path&gt;</code>: the page a browser shows for a file. */
    private static final java.util.regex.Pattern WEB_FILE_PAGE =
            java.util.regex.Pattern.compile(
                    "(?i)^https?://(?:www\\.)?github\\.com/([^/]+)/([^/]+)/blob/(.+)$");

    /**
     * True when the body looks like a web page rather than a playlist.
     *
     * <p>Lets the player say what actually went wrong instead of a generic parse failure.
     */
    public static boolean looksLikeWebPage(String content) {
        if (content == null) {
            return false;
        }
        String head = content.length() > 600 ? content.substring(0, 600) : content;
        String lower = head.toLowerCase(java.util.Locale.US).trim();
        return lower.startsWith("<!doctype html") || lower.startsWith("<html");
    }

    /** @return an http(s) EPG URL, or null when the value is unusable. */
    private static String resolveEpgUrl(String value, String playlistUrl) {
        // Trailing punctuation survives splitting in some generated playlists and would break the
        // download silently ("...xml.gz," is not a URL).
        value = value.replaceAll("^[\"'\\s]+|[\"'\\s]+$", "");
        if (value.isEmpty()) {
            return null;
        }
        String lower = value.toLowerCase(Locale.US);
        if (lower.startsWith("http://") || lower.startsWith("https://")) {
            return value;
        }
        // A relative path is only meaningful against an http(s) playlist; against a local file it
        // could name anything on the device, so it is dropped there.
        if (playlistUrl == null || playlistUrl.isEmpty()
                || !(playlistUrl.startsWith("http://") || playlistUrl.startsWith("https://"))) {
            return null;
        }
        try {
            URL resolved = new URL(new URL(playlistUrl), value);
            String scheme = resolved.getProtocol() == null ? "" : resolved.getProtocol().toLowerCase(Locale.US);
            return ("http".equals(scheme) || "https".equals(scheme)) ? resolved.toString() : null;
        } catch (MalformedURLException e) {
            return null;
        }
    }

    private static void parseM3u(String content, Map<String, ChannelGroup> groupMap,
                                 Map<String, Channel> mergeIndex) {
        int len = content.length();
        int pos = 0;
        String currentGroupName = DEFAULT_GROUP_NAME;
        Channel pendingChannel = null;
        // The #EXTM3U header may carry catchup defaults that per-channel attributes override.
        String defaultCatchupType = "";
        String defaultCatchupSource = "";
        String defaultCatchupReplace = "";
        // VLC options may sit above the #EXTINF line they belong to. They are collected here and
        // applied once the channel exists, instead of being dropped because there was no channel
        // to attach them to yet.
        List<String> leadingVlcOptions = new ArrayList<>();
        // Reused across every #EXTM3U / #EXTINF line to avoid per-channel Matcher / wrapper churn.
        ExtInfAttributes attrs = new ExtInfAttributes();

        try {
            while (pos < len) {
                int lineStart = pos;
                while (pos < len) {
                    char c = content.charAt(pos);
                    if (c == '\n' || c == '\r') {
                        break;
                    }
                    pos++;
                }
                int lineEnd = pos;
                if (pos < len) {
                    if (content.charAt(pos) == '\r' && pos + 1 < len && content.charAt(pos + 1) == '\n') {
                        pos += 2;
                    } else {
                        pos++;
                    }
                }
                while (lineStart < lineEnd && content.charAt(lineStart) <= ' ') {
                    lineStart++;
                }
                while (lineEnd > lineStart && content.charAt(lineEnd - 1) <= ' ') {
                    lineEnd--;
                }
                if (lineStart == lineEnd) {
                    continue;
                }

                if (content.charAt(lineStart) == '#') {
                    int lineLen = lineEnd - lineStart;
                    if (lineLen >= PREFIX_EXTM3U.length()
                            && content.regionMatches(lineStart, PREFIX_EXTM3U, 0, PREFIX_EXTM3U.length())) {
                        parseAttributes(content, lineStart + PREFIX_EXTM3U.length(), lineEnd, false, attrs);
                        defaultCatchupType = attrs.catchupType;
                        defaultCatchupSource = attrs.catchupSource;
                        defaultCatchupReplace = attrs.catchupReplace;
                        continue;
                    }

                    if (lineLen >= PREFIX_EXTINF.length()
                            && content.regionMatches(lineStart, PREFIX_EXTINF, 0, PREFIX_EXTINF.length())) {
                        // Whatever the previous entry collected is finished now: a playlist may put
                        // several URL lines under one #EXTINF, and every one of them is a source.
                        commitPendingChannel(groupMap, mergeIndex, pendingChannel);
                        parseAttributes(content, lineStart + PREFIX_EXTINF.length(), lineEnd, true, attrs);
                        pendingChannel = new Channel();
                        pendingChannel.name = attrs.name;
                        pendingChannel.group = attrs.group;
                        if (pendingChannel.group.isEmpty()) {
                            pendingChannel.group = currentGroupName;
                        } else {
                            currentGroupName = pendingChannel.group;
                        }
                        pendingChannel.logo = attrs.logo;
                        pendingChannel.tvgId = attrs.tvgId;
                        for (String option : leadingVlcOptions) {
                            applyVlcOption(pendingChannel, option);
                        }
                        leadingVlcOptions.clear();
                        putHeader(pendingChannel, HEADER_USER_AGENT, attrs.userAgent);
                        putHeader(pendingChannel, HEADER_REFERER, attrs.referer);
                        // A channel's own catchup wins; otherwise inherit the playlist default.
                        pendingChannel.catchupType = firstNonEmpty(attrs.catchupType, defaultCatchupType);
                        pendingChannel.catchupSource = firstNonEmpty(attrs.catchupSource, defaultCatchupSource);
                        pendingChannel.catchupReplace = firstNonEmpty(attrs.catchupReplace, defaultCatchupReplace);
                        continue;
                    }

                    // VLC carries the same information on its own option lines, which some
                    // generators emit instead of the #EXTINF attributes.
                    if (lineLen >= PREFIX_EXTVLCOPT.length()
                            && content.regionMatches(lineStart, PREFIX_EXTVLCOPT, 0, PREFIX_EXTVLCOPT.length())) {
                        String option = content.substring(lineStart + PREFIX_EXTVLCOPT.length(), lineEnd);
                        if (pendingChannel != null) {
                            applyVlcOption(pendingChannel, option);
                        } else {
                            leadingVlcOptions.add(option);
                        }
                        continue;
                    }

                    continue;
                }

                if (pendingChannel != null) {
                    String line = content.substring(lineStart, lineEnd);
                    String url = takeInlineHeaders(pendingChannel, line);
                    if (isValidUrl(url)) {
                        // Kept collecting until the next #EXTINF: additional URL lines below the
                        // same entry belong to the same channel as fallbacks.
                        pendingChannel.addUrl(url);
                    }
                }
            }
            commitPendingChannel(groupMap, mergeIndex, pendingChannel);
        } catch (Exception e) {
            // A truncated or malformed playlist still yields every channel read so far.
            Log.w(TAG, "Stopped parsing M3U early: " + e);
        }
    }

    /** Files the entry that just ended, if it collected at least one usable source. */
    private static void commitPendingChannel(Map<String, ChannelGroup> groupMap,
                                             Map<String, Channel> mergeIndex, Channel pendingChannel) {
        if (pendingChannel != null && pendingChannel.urlCount() > 0) {
            addOrMergeChannel(groupMap, mergeIndex, pendingChannel.group, pendingChannel);
        }
    }

    private static void parseTxt(String content, Map<String, ChannelGroup> groupMap,
                                 Map<String, Channel> mergeIndex) {
        int len = content.length();
        int pos = 0;
        String currentGroupName = DEFAULT_GROUP_NAME;

        try {
            while (pos < len) {
                int lineStart = pos;
                while (pos < len) {
                    char c = content.charAt(pos);
                    if (c == '\n' || c == '\r') {
                        break;
                    }
                    pos++;
                }
                int lineEnd = pos;
                if (pos < len) {
                    if (content.charAt(pos) == '\r' && pos + 1 < len && content.charAt(pos + 1) == '\n') {
                        pos += 2;
                    } else {
                        pos++;
                    }
                }
                while (lineStart < lineEnd && content.charAt(lineStart) <= ' ') {
                    lineStart++;
                }
                while (lineEnd > lineStart && content.charAt(lineEnd - 1) <= ' ') {
                    lineEnd--;
                }
                if (lineStart == lineEnd) {
                    continue;
                }

                int lineLen = lineEnd - lineStart;
                if (lineLen >= SUFFIX_GENRE.length()
                        && content.regionMatches(lineEnd - SUFFIX_GENRE.length(),
                                SUFFIX_GENRE, 0, SUFFIX_GENRE.length())) {
                    // Accept both the traditional "央视频道,#genre#" and the comma-less
                    // "央视频道#genre#" a local file may well carry; neither may leak the
                    // marker into the group name.
                    int nameEnd = lineEnd - SUFFIX_GENRE.length();
                    while (nameEnd > lineStart && content.charAt(nameEnd - 1) <= ' ') {
                        nameEnd--;
                    }
                    if (nameEnd > lineStart && content.charAt(nameEnd - 1) == ',') {
                        nameEnd--;
                    }
                    currentGroupName = trimSubstring(content, lineStart, nameEnd);
                    continue;
                }

                if (content.charAt(lineStart) == '#') {
                    continue;
                }

                int comma = content.indexOf(',', lineStart);
                if (comma < 0 || comma >= lineEnd) {
                    continue;
                }

                Channel channel = new Channel();
                channel.name = trimSubstring(content, lineStart, comma);
                channel.group = currentGroupName;
                // "name,url1#url2#url3": every URL is a source for the same channel, so keep
                // them all as fallbacks instead of dropping everything after the first.
                int segStart = comma + 1;
                while (segStart <= lineEnd) {
                    int hash = content.indexOf('#', segStart);
                    int segEnd = (hash < 0 || hash > lineEnd) ? lineEnd : hash;
                    String urlPart = trimSubstring(content, segStart, segEnd);
                    String url = takeInlineHeaders(channel, urlPart);
                    if (isValidUrl(url)) {
                        channel.addUrl(url);
                    }
                    if (hash < 0 || hash >= lineEnd) {
                        break;
                    }
                    segStart = hash + 1;
                }
                if (channel.urlCount() > 0) {
                    addOrMergeChannel(groupMap, mergeIndex, currentGroupName, channel);
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "Stopped parsing playlist early: " + e);
        }
    }

    private static ChannelGroup groupFor(Map<String, ChannelGroup> groupMap, String name) {
        ChannelGroup group = groupMap.get(name);
        if (group == null) {
            group = new ChannelGroup(name);
            groupMap.put(name, group);
        }
        return group;
    }

    private static void applyVlcOption(Channel channel, String option) {
        int eq = option.indexOf('=');
        if (eq <= 0) {
            return;
        }
        String key = option.substring(0, eq).trim();
        String value = option.substring(eq + 1).trim();
        if ("http-user-agent".equalsIgnoreCase(key)) {
            putHeader(channel, HEADER_USER_AGENT, value);
        } else if ("http-referrer".equalsIgnoreCase(key) || "http-referer".equalsIgnoreCase(key)) {
            putHeader(channel, HEADER_REFERER, value);
        }
    }

    /**
     * Splits the "url|User-Agent=x&Referer=y" form used by many playlists, moving the suffix
     * into the channel's headers. Returns the bare URL.
     */
    private static String takeInlineHeaders(Channel channel, String url) {
        int bar = url.indexOf('|');
        if (bar < 0) {
            return url;
        }
        for (String pair : url.substring(bar + 1).split("&")) {
            int eq = pair.indexOf('=');
            if (eq <= 0) {
                continue;
            }
            String key = pair.substring(0, eq).trim();
            String value = pair.substring(eq + 1).trim();
            if ("user-agent".equalsIgnoreCase(key)) {
                putHeader(channel, HEADER_USER_AGENT, value);
            } else if ("referer".equalsIgnoreCase(key) || "referrer".equalsIgnoreCase(key)) {
                putHeader(channel, HEADER_REFERER, value);
            } else if (!key.isEmpty()) {
                putHeader(channel, key, value);
            }
        }
        return url.substring(0, bar);
    }

    private static void putHeader(Channel channel, String name, String value) {
        if (value == null || value.isEmpty()) {
            return;
        }
        if (channel.headers == null) {
            channel.headers = new LinkedHashMap<>();
        }
        channel.headers.put(name, value);
    }

    /** Reusable holder for attributes extracted in one scan of an #EXTM3U or #EXTINF line. */
    private static final class ExtInfAttributes {
        String name = "";
        String group = "";
        String logo = "";
        String tvgId = "";
        String userAgent = "";
        String referer = "";
        String catchupType = "";
        String catchupSource = "";
        String catchupReplace = "";
        boolean hasGroup;
        boolean hasLogo;
        boolean hasTvgId;
        boolean hasUserAgent;
        boolean hasReferer;
        boolean hasCatchupType;
        boolean hasCatchupSource;
        boolean hasCatchupReplace;

        void reset() {
            name = "";
            group = "";
            logo = "";
            tvgId = "";
            userAgent = "";
            referer = "";
            catchupType = "";
            catchupSource = "";
            catchupReplace = "";
            hasGroup = false;
            hasLogo = false;
            hasTvgId = false;
            hasUserAgent = false;
            hasReferer = false;
            hasCatchupType = false;
            hasCatchupSource = false;
            hasCatchupReplace = false;
        }
    }

    /**
     * Single-pass scanner for {@code key="value"} attributes (and trailing {@code ,Channel Name}
     * on {@code #EXTINF} lines), avoiding 9 separate regex passes and key allocations per channel.
     */
    private static void parseAttributes(String source, int startIndex, int endIndex,
                                        boolean stopAtComma, ExtInfAttributes out) {
        out.reset();
        int i = startIndex;
        // Skip the duration token on #EXTINF lines (e.g. ":-1" or ":0") up to whitespace or ','.
        while (i < endIndex) {
            char c = source.charAt(i);
            if (c <= ' ' || (stopAtComma && c == ',')) {
                break;
            }
            i++;
        }

        while (i < endIndex) {
            while (i < endIndex && source.charAt(i) <= ' ') {
                i++;
            }
            if (i >= endIndex) {
                break;
            }
            if (stopAtComma && source.charAt(i) == ',') {
                out.name = trimSubstring(source, i + 1, endIndex);
                return;
            }

            int keyStart = i;
            while (i < endIndex) {
                char c = source.charAt(i);
                if (c == '=' || c <= ' ' || (stopAtComma && c == ',')) {
                    break;
                }
                i++;
            }
            int keyEnd = i;
            if (i >= endIndex || source.charAt(i) != '=') {
                continue;
            }
            i++; // skip '='
            if (i >= endIndex) {
                break;
            }
            if (source.charAt(i) == '"') {
                int valueStart = i + 1;
                int closeQuote = source.indexOf('"', valueStart);
                if (closeQuote < 0 || closeQuote >= endIndex) {
                    // Unclosed quote: stop attribute scan gracefully and still capture trailing name.
                    if (stopAtComma) {
                        int comma = lastIndexOfInRange(source, ',', valueStart, endIndex);
                        if (comma >= valueStart) {
                            out.name = trimSubstring(source, comma + 1, endIndex);
                        }
                    }
                    return;
                }
                applyAttribute(source, keyStart, keyEnd, valueStart, closeQuote, out);
                i = closeQuote + 1;
            } else {
                // Skip unquoted attribute value so subsequent quoted attributes still parse.
                while (i < endIndex) {
                    char c = source.charAt(i);
                    if (c <= ' ' || (stopAtComma && c == ',')) {
                        break;
                    }
                    i++;
                }
            }
        }
    }

    /** Matches known attribute keys by length + regionMatches without allocating unknown key strings. */
    private static void applyAttribute(String source, int keyStart, int keyEnd,
                                       int valueStart, int valueEnd, ExtInfAttributes out) {
        switch (keyEnd - keyStart) {
            case 6: // tvg-id
                if (!out.hasTvgId && source.regionMatches(keyStart, "tvg-id", 0, 6)) {
                    out.tvgId = trimSubstring(source, valueStart, valueEnd);
                    out.hasTvgId = true;
                }
                break;
            case 7: // catchup
                if (!out.hasCatchupType && source.regionMatches(keyStart, "catchup", 0, 7)) {
                    out.catchupType = trimSubstring(source, valueStart, valueEnd);
                    out.hasCatchupType = true;
                }
                break;
            case 8: // tvg-logo
                if (!out.hasLogo && source.regionMatches(keyStart, "tvg-logo", 0, 8)) {
                    out.logo = trimSubstring(source, valueStart, valueEnd);
                    out.hasLogo = true;
                }
                break;
            case 11: // group-title
                if (!out.hasGroup && source.regionMatches(keyStart, "group-title", 0, 11)) {
                    out.group = trimSubstring(source, valueStart, valueEnd);
                    out.hasGroup = true;
                }
                break;
            case 12: // http-referer
                if (!out.hasReferer && source.regionMatches(keyStart, "http-referer", 0, 12)) {
                    out.referer = trimSubstring(source, valueStart, valueEnd);
                    out.hasReferer = true;
                }
                break;
            case 13: // http-referrer
                if (!out.hasReferer && source.regionMatches(keyStart, "http-referrer", 0, 13)) {
                    out.referer = trimSubstring(source, valueStart, valueEnd);
                    out.hasReferer = true;
                }
                break;
            case 14: // catchup-source
                if (!out.hasCatchupSource && source.regionMatches(keyStart, "catchup-source", 0, 14)) {
                    out.catchupSource = trimSubstring(source, valueStart, valueEnd);
                    out.hasCatchupSource = true;
                }
                break;
            case 15: // http-user-agent | catchup-replace
                if (!out.hasUserAgent && source.regionMatches(keyStart, "http-user-agent", 0, 15)) {
                    out.userAgent = trimSubstring(source, valueStart, valueEnd);
                    out.hasUserAgent = true;
                } else if (!out.hasCatchupReplace && source.regionMatches(keyStart, "catchup-replace", 0, 15)) {
                    out.catchupReplace = trimSubstring(source, valueStart, valueEnd);
                    out.hasCatchupReplace = true;
                }
                break;
            default:
                break;
        }
    }

    private static boolean isAllWhitespace(String s) {
        if (s == null) {
            return true;
        }
        for (int i = 0, len = s.length(); i < len; i++) {
            if (s.charAt(i) > ' ') {
                return false;
            }
        }
        return true;
    }

    private static String firstLine(String content) {
        int len = content.length();
        for (int i = 0; i < len; i++) {
            char c = content.charAt(i);
            if (c == '\n' || c == '\r') {
                return content.substring(0, i);
            }
        }
        return content;
    }

    private static String trimSubstring(String source, int start, int end) {
        while (start < end && source.charAt(start) <= ' ') {
            start++;
        }
        while (end > start && source.charAt(end - 1) <= ' ') {
            end--;
        }
        return start == end ? "" : source.substring(start, end);
    }

    private static int lastIndexOfInRange(String source, char target, int start, int end) {
        for (int i = end - 1; i >= start; i--) {
            if (source.charAt(i) == target) {
                return i;
            }
        }
        return -1;
    }

    /** @return the first non-empty value, falling back to the default. */
    private static String firstNonEmpty(String value, String fallback) {
        return value != null && !value.isEmpty() ? value : fallback;
    }

    private static boolean isValidUrl(String url) {
        return url != null && (url.startsWith("http://") || url.startsWith("https://"));
    }
}
