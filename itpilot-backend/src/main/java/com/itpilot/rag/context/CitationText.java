package com.itpilot.rag.context;

import java.util.regex.Pattern;

// 正文中的来源编号统一移除，界面只接受后端检索返回的结构化来源。
public final class CitationText {
    private static final Pattern MARKER = Pattern.compile("(?i)\\[S[0-9]{1,18}\\]");
    private static final Pattern PARTIAL = Pattern.compile("(?i)\\[(?:S[0-9]{0,18})?");
    private String waiting = "";

    public String append(String text) {
        String combined = waiting + text;
        int bracket = combined.lastIndexOf('[');
        if (bracket >= 0 && combined.length() - bracket <= 20 && PARTIAL.matcher(combined.substring(bracket)).matches()) {
            waiting = combined.substring(bracket);
            combined = combined.substring(0, bracket);
        } else {
            waiting = "";
        }
        return MARKER.matcher(combined).replaceAll("");
    }

    public String finish() {
        String tail = waiting.equals("[") ? waiting : "";
        waiting = "";
        return tail;
    }
}
