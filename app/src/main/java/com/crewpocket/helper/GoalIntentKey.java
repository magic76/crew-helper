package com.crewpocket.helper;

import java.util.Locale;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

/**
 * Privacy-bounded terminal intent for the current finalized user goal.
 *
 * This is model guidance only. It never grants execution authority and never
 * contains the user's query, recipient, message text, or other free-form data.
 */
final class GoalIntentKey {
    private static final Set<String> ALLOWED = Collections.unmodifiableSet(
            new HashSet<String>(Arrays.asList(
                    "MEDIA:PAUSE",
                    "MEDIA:NEXT",
                    "MEDIA:PREVIOUS",
                    "NAVIGATION:START",
                    "MEDIA:PLAY",
                    "MESSAGE:SEND",
                    "TEXT:TYPE_ONLY",
                    "SEARCH:RESULT",
                    "APP:OPEN")));

    private GoalIntentKey() {}

    static boolean isAllowed(String value) {
        return value != null && ALLOWED.contains(value.trim().toUpperCase(Locale.ROOT));
    }

    static String closedValue(String value) {
        String normalized = value == null ? "" : value.trim().toUpperCase(Locale.ROOT);
        return isAllowed(normalized) ? normalized : "";
    }

    static String derive(String text) {
        String value = normalize(text);
        if (value.trim().isEmpty() || isNonExecutionUtterance(value)) return "";

        // Explicit draft-only instructions must not be mislabeled as SEND
        // just because the dictated content or a negation mentions sending.
        if (containsAny(value, "只輸入", "只输入", "只打字",
                "type only", "just type")) {
            return "TEXT:TYPE_ONLY";
        }

        if (containsAny(value,
                "暫停", "暂停", "pause", "stopplayback", "pausemusic")) {
            return "MEDIA:PAUSE";
        }
        if (containsAny(value,
                "下一首", "下一曲", "nexttrack", "skiptrack", "skip song")) {
            return "MEDIA:NEXT";
        }
        if (containsAny(value,
                "上一首", "上一曲", "previoustrack", "previous song", "prevtrack")) {
            return "MEDIA:PREVIOUS";
        }
        if (containsAny(value,
                "導航", "导航", "開始導航", "开始导航",
                "帶我去", "带我去", "路線", "路线",
                "navigate", "navigation", "directions", "route me")) {
            return "NAVIGATION:START";
        }
        if (containsAny(value,
                "播放", "播歌", "放音樂", "放音乐",
                "play music", "play song", "playback", " play ")) {
            return "MEDIA:PLAY";
        }
        if (containsAny(value,
                "送出", "發送", "发送", "傳訊息", "传消息",
                "send message", "send it", "send this")) {
            return "MESSAGE:SEND";
        }
        if (containsAny(value,
                "只輸入", "只输入", "只打字", "填入", "輸入",
                "type only", "just type", "fill in")) {
            return "TEXT:TYPE_ONLY";
        }
        if (containsAny(value,
                "搜尋", "搜索", "查找", "找一下", "search", "find ")) {
            return "SEARCH:RESULT";
        }
        if (containsAny(value,
                "打開", "打开", "開啟", "开启", "啟動", "启动", "開起來", "开起来", "open app", "open ")) {
            return "APP:OPEN";
        }
        if (containsAny(value, "幫我開", "帮我开", "請開", "请开",
                "開一下", "开一下", "開地圖", "开地图",
                "開 google", "开 google", "開google", "开google")
                && containsAny(value, "google maps", "google map",
                        "地圖", "地图", "apple music", "chrome",
                        "youtube", "應用程式", "应用程序", " app ")) {
            return "APP:OPEN";
        }
        return "";
    }

    /** Conservative terminal shortcut: reject compound requests even if
     * the first clause itself is an app-open action. */
    static boolean isStandaloneAppOpen(String text) {
        if (!"APP:OPEN".equals(derive(text))) return false;
        String normalized = normalize(text);
        return !containsAny(normalized,
                "然後", "然后", "接著", "接着",
                "順便", "顺便", "再幫", "再帮",
                "再找", "幫我找", "帮我找", "再查",
                "and then", "after that");
    }

    /** Abstain on clear non-operational phrasing. This is a routing hint,
     * not an authorization decision; Live interprets the full user turn. */
    private static boolean isNonExecutionUtterance(String normalized) {
        String text = normalized.trim();
        String[] prefixes = {
                "不要", "別", "别", "不用", "先不要", "暫時不要", "暂时不要",
                "請不要", "请不要", "幫我不要", "帮我不要", "不必", "請勿", "请勿",
                "取消", "怎麼", "怎么", "如何", "為什麼", "为什么", "如果", "假如",
                "你知道怎麼", "你知道怎么", "你知道如何", "請問怎麼", "请问怎么",
                "請問如何", "请问如何", "do not ", "don t ", "don’t ", "never ",
                "how ", "why ", "what ", "if ", "suppose ",
                "could you explain ", "can you explain "
        };
        for (String prefix : prefixes) {
            if (text.startsWith(prefix)) return true;
        }
        return false;
    }

    private static String normalize(String text) {
        if (text == null) return "";
        return (" " + text.toLowerCase(Locale.ROOT)
                .replaceAll("[\\s，,。！？!「」『』\\\"'：:；;（）()_-]+", " ")
                .trim() + " ");
    }

    private static boolean containsAny(String value, String... needles) {
        for (String needle : needles) {
            if (needle != null && !needle.isEmpty()
                    && value.contains(needle.toLowerCase(Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }
}
