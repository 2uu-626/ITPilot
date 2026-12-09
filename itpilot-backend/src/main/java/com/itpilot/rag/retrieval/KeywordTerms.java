package com.itpilot.rag.retrieval;

import java.util.ArrayList;
import java.util.Locale;
import java.util.regex.Pattern;

public final class KeywordTerms {
    private static final Pattern WORDS = Pattern.compile("\\p{IsHan}+|[a-z0-9]+");
    private KeywordTerms() {}

    public static String document(String text) {
        return String.join(" ", tokens(text));
    }

    public static String query(String text) {
        return String.join(" | ", tokens(text).stream().distinct().limit(40).toList());
    }

    private static ArrayList<String> tokens(String text) {
        var matcher = WORDS.matcher(text.toLowerCase(Locale.ROOT));
        var words = new ArrayList<String>();
        while (matcher.find()) {
            String word = matcher.group();
            if (Character.UnicodeScript.of(word.codePointAt(0)) == Character.UnicodeScript.HAN) {
                int[] chars = word.codePoints().toArray();
                if (chars.length == 1) words.add(word);
                for (int i = 0; i + 1 < chars.length; i++) words.add(new String(chars, i, 2));
            } else if (word.length() <= 100) {
                words.add(word);
            }
        }
        return words;
    }
}
