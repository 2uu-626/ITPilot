package com.itpilot.knowledge.service;

import com.itpilot.knowledge.entity.KnowledgeData.*;
import com.itpilot.knowledge.mapper.KnowledgeMapper;
import com.itpilot.knowledge.parser.DocumentParser;
import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

@Service
public class KnowledgeService {
    private final KnowledgeMapper store;
    public KnowledgeService(KnowledgeMapper store) { this.store = store; }

    public List<Base> list() { return store.bases(); }
    public Base get(long id) { return store.base(id).orElseThrow(() -> missing("知识库不存在")); }
    public Base create(Input input) { return get(store.create(input)); }
    public Base update(long id, Input input) {
        if (!store.update(id, input)) throw missing("知识库不存在");
        return get(id);
    }
    public void delete(long id) { if (!store.deleteBase(id)) throw missing("知识库不存在"); }
    public List<Document> documents(long id) { get(id); return store.documents(id); }
    public Document document(long id, long doc) {
        return store.document(id, doc).orElseThrow(() -> missing("文档不存在"));
    }
    public void deleteDocument(long id, long doc) {
        if (!store.deleteDocument(id, doc)) throw missing("文档不存在");
    }
    public Document enqueue(long id, long doc) {
        document(id, doc);
        store.enqueue(id, doc);
        return document(id, doc);
    }
    public List<Chunk> chunks(long id, long doc, int offset, int limit) {
        document(id, doc);
        if (offset < 0 || limit < 1 || limit > 100) throw bad("分块分页参数无效");
        return store.chunks(id, doc, offset, limit);
    }

    public Document upload(long id, MultipartFile file) {
        get(id);
        if (file.isEmpty() || file.getSize() > DocumentParser.MAX_FILE) throw bad("文件大小需在1字节至10MB之间");
        String raw = file.getOriginalFilename() == null ? "" : file.getOriginalFilename().replace('\\', '/');
        String name = raw.substring(raw.lastIndexOf('/') + 1).replaceAll("\\p{Cntrl}", "").strip();
        int dot = name.lastIndexOf('.');
        if (dot < 1 || name.length() > 255) throw bad("文件名格式无效");
        String format = name.substring(dot + 1).toLowerCase(Locale.ROOT);
        if (format.equals("markdown")) format = "md";
        if (!List.of("pdf", "docx", "txt", "md").contains(format)) throw bad("只支持PDF、DOCX、TXT和Markdown文件");
        try {
            byte[] data = file.getBytes();
            if (data.length == 0 || data.length > DocumentParser.MAX_FILE) throw bad("文件大小超限");
            checkSignature(format, data);
            String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
            long documentId = store.insertDocument(id, name, format, hash, data)
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT, "该知识库已有内容相同的文件"));
            return document(id, documentId);
        } catch (IOException e) {
            throw bad("无法读取上传文件");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void checkSignature(String format, byte[] data) {
        if (format.equals("pdf") && !(data.length > 5 && data[0] == '%' && data[1] == 'P'
                && data[2] == 'D' && data[3] == 'F' && data[4] == '-')) throw bad("文件内容与PDF类型不符");
        if (format.equals("docx") && !(data.length > 4 && data[0] == 'P' && data[1] == 'K'
                && data[2] == 3 && data[3] == 4)) throw bad("文件内容与DOCX类型不符");
        if (format.equals("txt") || format.equals("md")) {
            try {
                String text = java.nio.charset.StandardCharsets.UTF_8.newDecoder()
                        .decode(java.nio.ByteBuffer.wrap(data)).toString();
                if (text.indexOf('\0') >= 0) throw bad("文本文件包含二进制内容");
            } catch (java.nio.charset.CharacterCodingException e) { throw bad("TXT和Markdown需要UTF-8编码"); }
        }
    }

    private static ResponseStatusException bad(String reason) { return new ResponseStatusException(HttpStatus.BAD_REQUEST, reason); }
    private static ResponseStatusException missing(String reason) { return new ResponseStatusException(HttpStatus.NOT_FOUND, reason); }
}
