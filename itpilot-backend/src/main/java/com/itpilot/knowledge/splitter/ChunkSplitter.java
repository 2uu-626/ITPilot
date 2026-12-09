package com.itpilot.knowledge.splitter;

import com.itpilot.knowledge.parser.DocumentParser.Section;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import org.springframework.stereotype.Component;

@Component
public class ChunkSplitter {
    public record Draft(int ordinal, Integer page, String heading, int startOffset, int endOffset, String text) {}

    public List<Draft> split(List<Section> sections, int size, int overlap) throws IOException {
        var chunks = new ArrayList<Draft>();
        int offset = 0;
        for (Section section : sections) {
            int[] chars = section.text().codePoints().toArray();
            int start = 0;
            while (start < chars.length) {
                int end = Math.min(start + size, chars.length);
                if (end < chars.length) {
                    for (int candidate = end; candidate > start + Math.max(size * 3 / 4, overlap); candidate--) {
                        if (isBoundary(chars[candidate - 1])) { end = candidate; break; }
                    }
                }
                int left = start;
                int right = end;
                while (left < right && Character.isWhitespace(chars[left])) left++;
                while (right > left && Character.isWhitespace(chars[right - 1])) right--;
                if (right > left) {
                    chunks.add(new Draft(chunks.size() + 1, section.page(), section.heading(), offset + left, offset + right,
                            new String(chars, left, right - left)));
                }
                if (chunks.size() > 2000) throw new IOException("分块超过2000段，请增大Chunk大小或减小Overlap");
                if (end == chars.length) break;
                start = Math.max(start + 1, end - overlap);
            }
            offset += chars.length + 1;
        }
        return chunks;
    }

    private static boolean isBoundary(int character) {
        return Character.isWhitespace(character) || "。！？；.!?;".indexOf(character) >= 0;
    }
}
