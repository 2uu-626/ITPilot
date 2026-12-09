package com.itpilot.knowledge.controller;

import com.itpilot.common.ApiResponse;
import com.itpilot.knowledge.entity.KnowledgeData.*;
import com.itpilot.knowledge.service.KnowledgeService;
import com.itpilot.rag.context.RagContext.Trace;
import com.itpilot.rag.pipeline.RagPipeline;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

@RestController
@RequestMapping("/api/knowledge")
public class KnowledgeController {
    public record Search(@NotBlank @Size(max = 2000) String query, @Valid Strategy strategy) {}
    private final KnowledgeService knowledge;
    private final RagPipeline rag;

    public KnowledgeController(KnowledgeService knowledge, RagPipeline rag) {
        this.knowledge = knowledge;
        this.rag = rag;
    }

    @GetMapping public ApiResponse<List<Base>> list() { return ApiResponse.ok(knowledge.list()); }
    @GetMapping("/{id}") public ApiResponse<Base> get(@PathVariable long id) { return ApiResponse.ok(knowledge.get(id)); }

    @PostMapping @ResponseStatus(HttpStatus.CREATED)
    public ApiResponse<Base> create(@Valid @RequestBody Input input) { return ApiResponse.ok(knowledge.create(input)); }

    @PutMapping("/{id}")
    public ApiResponse<Base> update(@PathVariable long id, @Valid @RequestBody Input input) {
        return ApiResponse.ok(knowledge.update(id, input));
    }

    @DeleteMapping("/{id}") @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@PathVariable long id) { knowledge.delete(id); }

    @GetMapping("/{id}/documents")
    public ApiResponse<List<Document>> documents(@PathVariable long id) { return ApiResponse.ok(knowledge.documents(id)); }

    @PostMapping(value = "/{id}/documents", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    public ApiResponse<Document> upload(@PathVariable long id, @RequestParam("file") MultipartFile file) {
        return ApiResponse.ok(knowledge.upload(id, file));
    }

    @GetMapping("/{id}/documents/{doc}")
    public ApiResponse<Document> document(@PathVariable long id, @PathVariable long doc) {
        return ApiResponse.ok(knowledge.document(id, doc));
    }

    @DeleteMapping("/{id}/documents/{doc}") @ResponseStatus(HttpStatus.NO_CONTENT)
    public void deleteDoc(@PathVariable long id, @PathVariable long doc) { knowledge.deleteDocument(id, doc); }

    @PostMapping("/{id}/documents/{doc}/reindex")
    public ApiResponse<Document> reindex(@PathVariable long id, @PathVariable long doc) {
        return ApiResponse.ok(knowledge.enqueue(id, doc));
    }

    @GetMapping("/{id}/documents/{doc}/chunks")
    public ApiResponse<List<Chunk>> chunks(@PathVariable long id, @PathVariable long doc,
            @RequestParam(defaultValue = "0") int offset, @RequestParam(defaultValue = "40") int limit) {
        return ApiResponse.ok(knowledge.chunks(id, doc, offset, limit));
    }

    @PostMapping("/{id}/search")
    public ApiResponse<Trace> search(@PathVariable long id, @Valid @RequestBody Search input) {
        return ApiResponse.ok(rag.search(id, input.query(), List.of(), input.strategy()));
    }
}
