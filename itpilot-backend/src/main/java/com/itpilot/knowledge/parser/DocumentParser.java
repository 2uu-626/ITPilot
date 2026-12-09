package com.itpilot.knowledge.parser;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.zip.ZipInputStream;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class DocumentParser {
    public static final int MAX_FILE = 10 * 1024 * 1024;
    private static final int MAX_TEXT = 500_000;
    private static final int MAX_PDF_PAGES = 200;
    private static final String WORD = "http://schemas.openxmlformats.org/wordprocessingml/2006/main";
    private static final Pattern MARKDOWN_HEADING = Pattern.compile("^ {0,3}#{1,6}\\s+(.+)$");
    private static final Pattern CONTROLS = Pattern.compile("[\\p{Cc}&&[^\\n\\t]]");

    public record Section(Integer page, String heading, String text) {}

    private final String pdfCommand;

    public DocumentParser(@Value("${ITPILOT_PDFTOTEXT_BIN:pdftotext}") String pdfCommand) {
        this.pdfCommand = pdfCommand;
    }

    public List<Section> parse(String format, byte[] input) throws IOException, InterruptedException {
        List<Section> raw = switch (format) {
            case "txt" -> List.of(new Section(null, null, decode(input)));
            case "md" -> markdown(decode(input));
            case "docx" -> docx(input);
            case "pdf" -> pdf(input);
            default -> throw new IOException("不支持的文档类型");
        };
        var clean = raw.stream().map(x -> new Section(x.page(), clean(x.heading()), clean(x.text())))
                .filter(x -> !x.text().isBlank()).toList();
        if (clean.isEmpty()) throw new IOException("没有可索引的文本。扫描PDF请先进行OCR");
        if (clean.stream().mapToInt(x -> x.text().length()).sum() > MAX_TEXT) {
            throw new IOException("文档文本超过50万字符");
        }
        return clean;
    }

    private static String decode(byte[] input) throws IOException {
        return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(input)).toString().replaceFirst("^\\uFEFF", "");
    }

    private static String clean(String value) {
        if (value == null) return "";
        return CONTROLS.matcher(value.replace("\r\n", "\n").replace('\r', '\n')).replaceAll("")
                .replaceAll("[\\t ]+\\n", "\n").replaceAll("\\n{3,}", "\n\n").strip();
    }

    private static List<Section> markdown(String source) {
        var sections = new ArrayList<Section>();
        String heading = null;
        String fence = null;
        var body = new StringBuilder();
        for (String line : source.split("\\R", -1)) {
            String trimmed = line.stripLeading();
            // 围栏内的代码保持原样，避免把脚本中的 # 注释误判为章节。
            if (trimmed.startsWith("~~~") || trimmed.startsWith(String.valueOf((char)96).repeat(3))) {
                String marker = trimmed.substring(0, 3);
                if (fence == null) fence = marker;
                else if (fence.equals(marker)) fence = null;
                body.append(line).append('\n');
                continue;
            }
            var matcher = MARKDOWN_HEADING.matcher(line);
            if (fence == null && matcher.matches()) {
                sections.add(new Section(null, heading, body.toString()));
                heading = matcher.group(1).replaceFirst("\\s+#+\\s*$", "");
                body.setLength(0);
            }
            body.append(line).append('\n');
        }
        sections.add(new Section(null, heading, body.toString()));
        return sections;
    }

    private static List<Section> docx(byte[] input) throws IOException {
        byte[] xml = null;
        try (var zip = new ZipInputStream(new ByteArrayInputStream(input))) {
            int scanned = 0;
            int expanded = 0;
            byte[] buffer = new byte[8192];
            for (var entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
                if (++scanned > 1024) throw new IOException("DOCX包含过多压缩条目");
                var selected = entry.getName().equals("word/document.xml");
                var doc = selected ? new java.io.ByteArrayOutputStream() : null;
                for (int count; (count = zip.read(buffer)) != -1;) {
                    expanded += count;
                    if (expanded > 24 * 1024 * 1024) throw new IOException("DOCX解压数据过大");
                    if (selected) doc.write(buffer, 0, count);
                }
                if (selected) { xml = doc.toByteArray(); break; }
            }
        }
        if (xml == null) throw new IOException("文件缺少DOCX正文");
        var factory = XMLInputFactory.newFactory();
        factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
        factory.setXMLResolver((a, b, c, d) -> { throw new XMLStreamException("External XML is disabled"); });
        var sections = new ArrayList<Section>();
        String heading = null;
        String style = "";
        var text = new StringBuilder();
        var paragraph = new StringBuilder();
        boolean root = false;
        int captured = 0;
        try {
            var reader = factory.createXMLStreamReader(new ByteArrayInputStream(xml));
            try {
                while (reader.hasNext()) {
                    int event = reader.next();
                    if (event != XMLStreamConstants.START_ELEMENT && event != XMLStreamConstants.END_ELEMENT) continue;
                    if (!WORD.equals(reader.getNamespaceURI())) continue;
                    String tag = reader.getLocalName();
                    if (event == XMLStreamConstants.START_ELEMENT) {
                        switch (tag) {
                            case "document" -> root = true;
                            case "p" -> { paragraph.setLength(0); style = ""; }
                            case "pStyle" -> style = reader.getAttributeValue(WORD, "val");
                            case "t" -> {
                                String value = reader.getElementText();
                                captured += value.length();
                                if (captured > MAX_TEXT) throw new IOException("文档文本超过50万字符");
                                paragraph.append(value);
                            }
                            case "tab" -> paragraph.append('\t');
                            case "br" -> paragraph.append('\n');
                            default -> { }
                        }
                    } else if (tag.equals("p")) {
                        if (style != null && style.toLowerCase(Locale.ROOT).matches("heading[0-9]*|title|标题[0-9]*")) {
                            sections.add(new Section(null, heading, text.toString()));
                            heading = paragraph.toString().strip();
                            text.setLength(0);
                        }
                        text.append(paragraph).append('\n');
                    }
                }
            } finally { reader.close(); }
        } catch (XMLStreamException e) {
            throw new IOException("DOCX正文损坏或使用了不支持的XML格式");
        }
        if (!root) throw new IOException("DOCX正文格式无效");
        sections.add(new Section(null, heading, text.toString()));
        return sections;
    }

    private List<Section> pdf(byte[] input) throws IOException, InterruptedException {
        // 使用固定参数与临时文件，上传文件名不会进入命令行。
        Path document = Files.createTempFile("itpilot-pdf-", ".pdf");
        Process process = null;
        try {
            Files.write(document, input);
            try {
                process = new ProcessBuilder(pdfCommand, "-enc", "UTF-8", "-f", "1",
                        "-l", String.valueOf(MAX_PDF_PAGES + 1), document.toString(), "-")
                        .redirectError(ProcessBuilder.Redirect.DISCARD).start();
            } catch (IOException e) {
                throw new IOException("PDF解析器不可用，请检查pdftotext部署");
            }
            var stream = process.getInputStream();
            var reader = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();
            try {
                var result = reader.submit(() -> stream.readNBytes(2_000_001));
                byte[] text;
                try {
                    text = result.get(35, TimeUnit.SECONDS);
                } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException e) {
                    throw new IOException("PDF文本提取失败或超时");
                }
                if (text.length > 2_000_000) throw new IOException("PDF文本超过解析限制");
                if (!process.waitFor(2, TimeUnit.SECONDS) || process.exitValue() != 0) {
                    throw new IOException("无法提取PDF文本，请检查文件是否损坏或加密");
                }
                String[] pages = decode(text).split("\f", -1);
                int pageCount = pages.length - (pages[pages.length - 1].isEmpty() ? 1 : 0);
                if (pageCount > MAX_PDF_PAGES) throw new IOException("PDF页数超过200页");
                var resultPages = new ArrayList<Section>();
                for (int i = 0; i < pageCount; i++) resultPages.add(new Section(i + 1, null, pages[i]));
                return resultPages;
            } finally {
                process.destroyForcibly();
                stream.close();
                reader.shutdownNow();
            }
        } finally {
            if (process != null && process.isAlive()) process.destroyForcibly();
            Files.deleteIfExists(document);
        }
    }
}
