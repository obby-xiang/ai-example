package com.example.configmgr.ai.kb;

import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.ArrayUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;

import java.util.ArrayList;
import java.util.List;

/**
 * Markdown 切块器（定稿 §2：按 {@code ##} 切章节，300–800 字目标，标题/章节路径前缀）。
 *
 * <h2>三条不可破的形态</h2>
 * <ol>
 * <li><b>代码块 / mermaid 原样保留</b>：围栏块（``` / ~~~）整体作为一个不可分块进入 chunk，
 * 不按内部空行切分、不把 ``` 之后的行误判为标题 —— 知识文里的流程图/时序图被切碎等于丢失；</li>
 * <li><b>表格整块</b>：连续以 {@code |} 开头的行视作一个块（宽表也不按行切）；只有单块超过硬上限
 * 时才按字符硬切（宁可切表格也不产出超长 chunk）；</li>
 * <li><b>深层标题可追溯</b>：{@code ###} 及更深的标题会另起一个 chunk，并把完整路径
 * （{@code 文档标题 > 二级 > 三级 > …}）写进 {@code indexText} 前缀与 {@code sectionPath} 字段。</li>
 * </ol>
 *
 * <p>标题识别只在围栏外进行（``` 内的 {@code #} 是内容不是标题）；切块目标区间取配置
 * {@code app.ai.kb.chunk-min-chars|chunk-max-chars}（默认 300/800），硬上限是刚性约束，
 * 下限是"尽量合并"的目标（很短的独立小节允许短于下限，不跨章节拼凑）。
 */
public final class MarkdownChunker {

    private MarkdownChunker() {
    }

    /**
     * 与 manifest sha 共用去 BOM、统一 LF 的文本口径。
     */
    public static String normalize(String raw) {
        return KbHashing.normalizeText(raw);
    }

    /**
     * 解析章节（仅 2–6 级；1 级视为文档标题，不单独成节）。
     */
    public static List<KbSection> sections(String content, String docTitle) {
        List<Heading> headings = scanHeadings(content);
        List<KbSection> out = new ArrayList<>();
        for (int i = 0; i < CollectionUtils.size(headings); i++) {
            Heading h = headings.get(i);
            if (h.level < 2) {
                continue;
            }
            int end = StringUtils.length(content);
            for (int j = i + 1; j < CollectionUtils.size(headings); j++) {
                if (headings.get(j).level <= h.level) {
                    end = headings.get(j).lineStart;
                    break;
                }
            }
            out.add(new KbSection(h.level, h.title, pathOf(headings, i, docTitle),
                    h.lineStart, h.bodyStart, end));
        }
        return CollectionUtils.isEmpty(out) ? List.of() : out;
    }

    /**
     * 切块。
     */
    public static List<KbChunk> chunk(String docId, String docTitle, String content,
                                      int minChars, int maxChars) {
        return assembleChunks(new BlockScan().scan(content), docId, docTitle, maxChars);
    }

    private static final class BlockScan {

        private final List<Block> blocks = new ArrayList<>();
        private boolean inFence;
        private String fenceMarker;
        private int fenceStartLine;
        private final StringBuilder fence = new StringBuilder();
        private final StringBuilder paragraph = new StringBuilder();
        private int paragraphStart = -1;
        private StringBuilder table;
        private int tableStart = -1;

        private List<Block> scan(String content) {
            int pos = 0;
            while (pos <= StringUtils.length(content)) {
                int lineEnd = StringUtils.indexOf(content, '\n', pos);
                if (lineEnd < 0) {
                    lineEnd = StringUtils.length(content);
                }
                String line = content.substring(pos, lineEnd);
                String trimmed = StringUtils.stripStart(line, null);
                boolean fenceLine = Strings.CS.startsWith(trimmed, "```") || Strings.CS.startsWith(trimmed, "~~~");
                if (this.inFence) {
                    appendFenceLine(line, trimmed, fenceLine);
                } else if (fenceLine) {
                    startFence(line, trimmed, pos);
                } else if (StringUtils.isBlank(line)) {
                    flushParagraph(this.blocks, this.paragraph, this.paragraphStart);
                    flushTable(this.blocks, this.table, this.tableStart);
                    this.table = null;
                } else {
                    appendRegularLine(line, trimmed, pos, lineEnd);
                }
                pos = lineEnd + 1;
            }
            flushParagraph(this.blocks, this.paragraph, this.paragraphStart);
            flushTable(this.blocks, this.table, this.tableStart);
            if (this.inFence && this.fence.length() > 0) {
                this.blocks.add(new Block(this.fence.toString(), this.fenceStartLine));
            }
            return this.blocks;
        }

        private void appendFenceLine(String line, String trimmed, boolean fenceLine) {
            this.fence.append(line).append('\n');
            if (fenceLine && Strings.CS.startsWith(trimmed, this.fenceMarker)
                    && StringUtils.isBlank(Strings.CS.removeStart(trimmed, this.fenceMarker))) {
                this.blocks.add(new Block(this.fence.toString(), this.fenceStartLine));
                this.fence.setLength(0);
                this.inFence = false;
            }
        }

        private void startFence(String line, String trimmed, int pos) {
            flushParagraph(this.blocks, this.paragraph, this.paragraphStart);
            flushTable(this.blocks, this.table, this.tableStart);
            this.table = null;
            this.inFence = true;
            this.fenceMarker = Strings.CS.startsWith(trimmed, "```") ? "```" : "~~~";
            this.fenceStartLine = pos;
            this.fence.append(line).append('\n');
        }

        private void appendRegularLine(String line, String trimmed, int pos, int lineEnd) {
            if (Strings.CS.startsWith(trimmed, "|")) {
                flushParagraph(this.blocks, this.paragraph, this.paragraphStart);
                if (this.table == null) {
                    this.table = new StringBuilder();
                    this.tableStart = pos;
                }
                this.table.append(line).append('\n');
                return;
            }
            flushTable(this.blocks, this.table, this.tableStart);
            this.table = null;
            if (isHeading(line)) {
                flushParagraph(this.blocks, this.paragraph, this.paragraphStart);
                Heading heading = parseHeading(line, pos, lineEnd + 1);
                this.blocks.add(new Block(heading.rawLine + "\n", pos, heading));
            } else {
                if (this.paragraph.length() == 0) {
                    this.paragraphStart = pos;
                }
                this.paragraph.append(line).append('\n');
            }
        }
    }

    private static List<KbChunk> assembleChunks(List<Block> blocks, String docId, String docTitle, int maxChars) {
        List<KbChunk> out = new ArrayList<>();
        StringBuilder buffer = new StringBuilder();
        int[] bufferStart = {0};
        String[] path = {docTitle};
        List<Heading> stack = new ArrayList<>();
        for (Block block : blocks) {
            if (block.heading != null) {
                Heading h = block.heading;
                flush(out, docId, path[0], buffer, bufferStart);
                if (h.level < 2) {
                    stack.clear();
                    path[0] = docTitle;
                } else {
                    while (!CollectionUtils.isEmpty(stack) && stack.getLast().level >= h.level) {
                        stack.removeLast();
                    }
                    stack.add(h);
                    path[0] = docTitle + " > " + joinStack(stack);
                }
                addBlock(out, docId, path[0], buffer, bufferStart, block, maxChars);
                continue;
            }
            addBlock(out, docId, path[0], buffer, bufferStart, block, maxChars);
        }
        flush(out, docId, path[0], buffer, bufferStart);
        // 重新编号（硬切/合并后 ordinal 必须连续）
        List<KbChunk> renumbered = new ArrayList<>(CollectionUtils.size(out));
        for (int i = 0; i < CollectionUtils.size(out); i++) {
            KbChunk c = out.get(i);
            renumbered.add(new KbChunk(c.docId(), c.sectionPath(), i, c.body(),
                    c.startOffset(), c.endOffset(), c.indexText()));
        }
        return renumbered;
    }

    // ---------------------------------------------------------------- internals

    private static void addBlock(List<KbChunk> out, String docId, String path, StringBuilder buffer,
                                 int[] bufferStart, Block block, int maxChars) {
        if (StringUtils.length(block.text) > maxChars) {
            flush(out, docId, path, buffer, bufferStart);
            List<String> pieces = Strings.CS.startsWith(StringUtils.stripStart(block.text, null), "|")
                    ? splitTable(block.text, maxChars)
                    : splitLong(block.text, maxChars);
            for (String piece : pieces) {
                if (StringUtils.isBlank(piece)) {
                    continue;
                }
                out.add(new KbChunk(docId, path, CollectionUtils.size(out), StringUtils.strip(piece), block.start,
                        block.start + StringUtils.length(piece),
                        path + "\n" + StringUtils.strip(piece)));
            }
            return;
        }
        int extra = buffer.length() == 0 ? 0 : 1;
        if (buffer.length() + extra + StringUtils.length(block.text) > maxChars) {
            flush(out, docId, path, buffer, bufferStart);
        }
        if (buffer.length() == 0) {
            bufferStart[0] = block.start;
        } else {
            buffer.append('\n');
        }
        buffer.append(StringUtils.strip(block.text));
    }

    private static void flush(List<KbChunk> out, String docId, String path, StringBuilder buffer,
                              int[] bufferStart) {
        String body = StringUtils.strip(buffer.toString());
        buffer.setLength(0);
        if (StringUtils.isEmpty(body)) {
            return;
        }
        out.add(new KbChunk(docId, path, CollectionUtils.size(out), body, bufferStart[0],
                bufferStart[0] + StringUtils.length(body), path + "\n" + body));
    }

    private static List<String> splitLong(String text, int maxChars) {
        List<String> pieces = new ArrayList<>();
        String rest = text;
        while (StringUtils.length(rest) > maxChars) {
            int cut = maxChars;
            int windowStart = (int) (maxChars * 0.75);
            int nl = StringUtils.lastIndexOf(rest, '\n', cut - 1);
            if (nl >= windowStart) {
                cut = nl + 1;
            } else {
                int punctuation = lastIndexOfAny(rest, windowStart, cut - 1, "。！？；，、.!?;,");
                if (punctuation >= windowStart) {
                    cut = punctuation + 1;
                }
            }
            pieces.add(StringUtils.stripEnd(rest.substring(0, cut), null));
            rest = rest.substring(cut);
        }
        if (!StringUtils.isBlank(rest)) {
            pieces.add(rest);
        }
        return CollectionUtils.isEmpty(pieces) ? List.of() : pieces;
    }

    /**
     * 超宽表格的分块：按行装包，<b>每块都重复表头与分隔行</b>。
     *
     * <p>直接按字符硬切会把表格切成"没有表头的裸行"，模型读到第二块时无法判断列义 —— 那是
     * 比超长更糟的失真。这里以行（{@code | ... |}）为最小单位，单行 + 表头仍超上限时才退回硬切。
     */
    private static List<String> splitTable(String table, int maxChars) {
        String[] lines = table.split("\n", -1);
        if (ArrayUtils.getLength(lines) <= 2) {
            return splitLong(table, maxChars);
        }
        String header = lines[0] + "\n" + lines[1];
        if (StringUtils.length(header) + 1 + StringUtils.length(lines[2]) > maxChars) {
            return splitLong(table, maxChars);
        }
        List<String> pieces = new ArrayList<>();
        StringBuilder piece = new StringBuilder(header);
        for (int i = 2; i < ArrayUtils.getLength(lines); i++) {
            String row = lines[i];
            if (piece.length() > StringUtils.length(header)
                    && piece.length() + 1 + StringUtils.length(row) > maxChars) {
                pieces.add(piece.toString());
                piece = new StringBuilder(header);
            }
            piece.append('\n').append(row);
        }
        if (piece.length() > StringUtils.length(header)) {
            pieces.add(piece.toString());
        }
        return CollectionUtils.isEmpty(pieces) ? List.of() : pieces;
    }

    private static int lastIndexOfAny(String text, int from, int to, String chars) {
        for (int i = Math.min(to, StringUtils.length(text) - 1); i >= from; i--) {
            if (StringUtils.indexOf(chars, text.charAt(i)) >= 0) {
                return i;
            }
        }
        return -1;
    }

    private static void flushParagraph(List<Block> blocks, StringBuilder paragraph, int start) {
        if (paragraph.length() == 0) {
            return;
        }
        String text = StringUtils.stripEnd(paragraph.toString(), null);
        paragraph.setLength(0);
        if (!StringUtils.isBlank(text)) {
            blocks.add(new Block(text, start));
        }
    }

    private static void flushTable(List<Block> blocks, StringBuilder table, int start) {
        if (StringUtils.isEmpty(table)) {
            return;
        }
        String text = StringUtils.stripEnd(table.toString(), null);
        table.setLength(0);
        if (!StringUtils.isBlank(text)) {
            blocks.add(new Block(text, start));
        }
    }

    private static final class Block {

        private final String text;

        private final int start;

        private final Heading heading;

        private Block(String text, int start) {
            this(text, start, null);
        }

        private Block(String text, int start, Heading heading) {
            this.text = text;
            this.start = start;
            this.heading = heading;
        }
    }

    private static final class Heading {

        private final int level;

        private final String title;

        private final int lineStart;

        private final int bodyStart;

        private final String rawLine;

        private Heading(int level, String title, int lineStart, int bodyStart, String rawLine) {
            this.level = level;
            this.title = title;
            this.lineStart = lineStart;
            this.bodyStart = bodyStart;
            this.rawLine = rawLine;
        }
    }

    private static boolean isHeading(String line) {
        return parseHeadingOrNull(line) != null;
    }

    private static Heading parseHeading(String line, int lineStart, int bodyStart) {
        Heading heading = parseHeadingOrNull(line);
        return new Heading(heading.level, heading.title, lineStart, bodyStart, line);
    }

    private static Heading parseHeadingOrNull(String line) {
        String stripped = StringUtils.stripStart(line, null);
        if (!Strings.CS.startsWith(stripped, "#")) {
            return null;
        }
        int level = 0;
        while (level < StringUtils.length(stripped) && stripped.charAt(level) == '#') {
            level++;
        }
        if (level > 6 || level >= StringUtils.length(stripped)
                || !Character.isWhitespace(stripped.charAt(level))) {
            return null;
        }
        String title = StringUtils.strip(stripped.substring(level));
        while (Strings.CS.endsWith(title, "#")) {
            title = StringUtils.strip(title.substring(0, StringUtils.length(title) - 1));
        }
        if (StringUtils.isEmpty(title)) {
            return null;
        }
        return new Heading(level, title, -1, -1, line);
    }

    private static List<Heading> scanHeadings(String content) {
        List<Heading> out = new ArrayList<>();
        boolean inFence = false;
        String marker = null;
        int pos = 0;
        while (pos <= StringUtils.length(content)) {
            int lineEnd = StringUtils.indexOf(content, '\n', pos);
            if (lineEnd < 0) {
                lineEnd = StringUtils.length(content);
            }
            String line = content.substring(pos, lineEnd);
            String trimmed = StringUtils.stripStart(line, null);
            boolean fenceLine = Strings.CS.startsWith(trimmed, "```") || Strings.CS.startsWith(trimmed, "~~~");
            if (inFence) {
                if (fenceLine && Strings.CS.startsWith(trimmed, marker)
                        && StringUtils.isBlank(Strings.CS.removeStart(trimmed, marker))) {
                    inFence = false;
                }
            } else if (fenceLine) {
                inFence = true;
                marker = Strings.CS.startsWith(trimmed, "```") ? "```" : "~~~";
            } else {
                Heading heading = parseHeadingOrNull(line);
                if (heading != null) {
                    out.add(new Heading(heading.level, heading.title, pos, lineEnd + 1, line));
                }
            }
            pos = lineEnd + 1;
        }
        return CollectionUtils.isEmpty(out) ? List.of() : out;
    }

    private static String pathOf(List<Heading> headings, int index, String docTitle) {
        Heading target = headings.get(index);
        List<Heading> stack = new ArrayList<>();
        for (int i = 0; i <= index; i++) {
            Heading h = headings.get(i);
            if (h.level < 2 && i != index) {
                stack.clear();
                continue;
            }
            if (h.level < 2) {
                continue;
            }
            while (!CollectionUtils.isEmpty(stack) && stack.getLast().level >= h.level) {
                stack.removeLast();
            }
            stack.add(h);
        }
        String suffix = joinStack(stack);
        return StringUtils.isEmpty(suffix) ? docTitle : docTitle + " > " + suffix;
    }

    private static String joinStack(List<Heading> stack) {
        StringBuilder sb = new StringBuilder();
        for (Heading h : stack) {
            if (sb.length() > 0) {
                sb.append(" > ");
            }
            sb.append(h.title);
        }
        return sb.toString();
    }
}
