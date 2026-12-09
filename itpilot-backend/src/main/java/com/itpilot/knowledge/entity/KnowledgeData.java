package com.itpilot.knowledge.entity;

import com.fasterxml.jackson.annotation.JsonIgnore;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.time.OffsetDateTime;

public final class KnowledgeData {
    private KnowledgeData() {}

    public record Strategy(boolean vector, boolean keyword, boolean rrf, boolean rerank, boolean rewrite,
                           @Min(1) @Max(30) int candidates, @Min(1) @Max(10) int topK,
                           @Min(1) @Max(120) int rrfK, @DecimalMin("0") @DecimalMax("1") double minSimilarity) {
        public static Strategy defaults() { return new Strategy(true, true, true, false, false, 16, 5, 60, 0.32); }
        @AssertTrue(message = "请选择至少一种检索方式，最终片段数不能超过候选数")
        @JsonIgnore
        public boolean isValidStrategy() { return (vector || keyword) && topK <= candidates && Double.isFinite(minSimilarity); }
    }

    public record Input(@NotBlank @Size(max = 120) String name, @Size(max = 1000) String description,
                        @Min(100) @Max(2000) int chunkSize, @Min(0) @Max(1999) int chunkOverlap,
                        @Valid Strategy strategy) {
        @AssertTrue(message = "Chunk Overlap必须小于Chunk大小")
        @JsonIgnore
        public boolean isValidChunking() { return chunkOverlap < chunkSize; }
    }

    public record Base(long id, String name, String description, int chunkSize, int chunkOverlap,
                       Strategy strategy, int documentCount, OffsetDateTime createdAt) {}

    public record Document(long id, long knowledgeId, String name, String format, int fileSize,
                           String state, int progress, String stage, String error, String vectorState,
                           int chunkCount, OffsetDateTime createdAt, OffsetDateTime updatedAt) {}

    public record Chunk(long id, long documentId, int ordinal, Integer page, String heading,
                        int startOffset, int endOffset, String text, boolean vectorIndexed) {}
}
