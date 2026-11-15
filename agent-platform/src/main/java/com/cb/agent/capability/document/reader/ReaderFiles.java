package com.cb.agent.capability.document.reader;

import java.io.IOException;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * 各个读取器读文件时共用的小工具：按扩展名找文件、按自然顺序排序、把字节解码成文字。
 */
public final class ReaderFiles {

    private static final Pattern NUMBER_RUN = Pattern.compile("(\\d+)");
    private static final Charset GB18030 = Charset.forName("GB18030");
    /** 字节顺序标记。Windows 上保存的文本文件开头常带着它，不是内容。 */
    private static final char BOM = '\uFEFF';

    private ReaderFiles() {
    }

    /**
     * 解码出来的文字。
     *
     * @param text    文字，开头的 BOM 已经去掉
     * @param charset 实际用的编码
     */
    public record Decoded(String text, Charset charset) {
    }

    /** 是不是一个扩展名为 {@code suffix}（例如 {@code .json}）的普通文件。不分大小写。 */
    public static boolean hasSuffix(Path path, String suffix) {
        return Files.isRegularFile(path) && path.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(suffix);
    }

    /** 目录里有没有扩展名为 {@code suffix} 的文件。读不了目录时算没有。 */
    public static boolean anyWithSuffix(Path dir, String suffix) {
        try (Stream<Path> files = Files.list(dir)) {
            return files.anyMatch(p -> hasSuffix(p, suffix));
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * 目录里扩展名为 {@code suffix} 的文件，按文件名的自然顺序。只看这一层，不进子目录。
     *
     * @throws IllegalArgumentException 目录读不了
     */
    public static List<Path> list(Path dir, String suffix) {
        try (Stream<Path> stream = Files.list(dir)) {
            return stream.filter(p -> hasSuffix(p, suffix))
                    .sorted(Comparator.comparing((Path p) -> p.getFileName().toString(), ReaderFiles::naturalCompare))
                    .toList();
        } catch (IOException e) {
            throw new IllegalArgumentException("读不了目录 " + dir + "：" + e.getMessage(), e);
        }
    }

    /** 文件名去掉最后一个扩展名。 */
    public static String stem(String fileName) {
        int dot = fileName.lastIndexOf('.');
        return dot > 0 ? fileName.substring(0, dot) : fileName;
    }

    /**
     * 文件名的自然排序：数字按大小比，不按字符比。这样 {@code page_10} 排在 {@code page_2} 后面。
     * 对应 Python 版的 {@code _natural_key}。
     */
    public static int naturalCompare(String a, String b) {
        List<String> ta = splitNumbers(a);
        List<String> tb = splitNumbers(b);
        for (int i = 0; i < Math.min(ta.size(), tb.size()); i++) {
            String x = ta.get(i);
            String y = tb.get(i);
            // 拆出来的片段是"文字、数字、文字、数字…"交替的，所以同一个位置上要么都是数字，要么都是文字
            int c = (i % 2 == 1)
                    ? new BigInteger(x).compareTo(new BigInteger(y))
                    : x.toLowerCase(Locale.ROOT).compareTo(y.toLowerCase(Locale.ROOT));
            if (c != 0) {
                return c;
            }
        }
        return Integer.compare(ta.size(), tb.size());
    }

    /** 按数字串把名字拆开：{@code "a12b"} → {@code ["a", "12", "b"]}。偶数位是文字，奇数位是数字。 */
    private static List<String> splitNumbers(String name) {
        List<String> out = new ArrayList<>();
        Matcher m = NUMBER_RUN.matcher(name);
        int last = 0;
        while (m.find()) {
            out.add(name.substring(last, m.start()));
            out.add(m.group(1));
            last = m.end();
        }
        out.add(name.substring(last));
        return out;
    }

    /**
     * 读一个 UTF-8 的文件，开头的 BOM 去掉。识别结果的 JSON 用它。
     *
     * @throws IllegalArgumentException 文件读不了
     */
    public static String readUtf8(Path path) {
        String text;
        try {
            text = Files.readString(path, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalArgumentException("读不了文件 " + path + "：" + e.getMessage(), e);
        }
        return !text.isEmpty() && text.charAt(0) == BOM ? text.substring(1) : text;
    }

    /**
     * 把一个文本文件的字节解码成文字，编码自己判断。txt 用它：中文的 txt 有不少是记事本按 GBK 存的。
     *
     * <p>判断的顺序：开头有 BOM 的按 BOM；否则先按 UTF-8 严格解码；解不出来再按 GB18030（GBK、GB2312 都是它的子集）。
     *
     * @return 文字和实际用的编码
     * @throws IllegalArgumentException 哪一种都解不出来，或者里面有 0 字节（这是个二进制文件）
     */
    public static Decoded decode(byte[] bytes) {
        Decoded decoded = decodeByBom(bytes);
        if (decoded == null) {
            String text = strict(bytes, StandardCharsets.UTF_8);
            Charset charset = StandardCharsets.UTF_8;
            if (text == null) {
                text = strict(bytes, GB18030);
                charset = GB18030;
            }
            if (text == null) {
                throw new IllegalArgumentException("不是文本文件：按 UTF-8 和 GB18030 都解不出来");
            }
            decoded = new Decoded(text, charset);
        }
        if (decoded.text().indexOf('\0') >= 0) {
            throw new IllegalArgumentException("不是文本文件：里面有 0 字节");
        }
        return decoded;
    }

    private static Decoded decodeByBom(byte[] b) {
        if (b.length >= 3 && (b[0] & 0xFF) == 0xEF && (b[1] & 0xFF) == 0xBB && (b[2] & 0xFF) == 0xBF) {
            String text = strict(b, StandardCharsets.UTF_8);
            return text == null ? null : new Decoded(text.substring(1), StandardCharsets.UTF_8);
        }
        if (b.length >= 2 && (b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xFE) {
            return new Decoded(new String(b, 2, b.length - 2, StandardCharsets.UTF_16LE), StandardCharsets.UTF_16LE);
        }
        if (b.length >= 2 && (b[0] & 0xFF) == 0xFE && (b[1] & 0xFF) == 0xFF) {
            return new Decoded(new String(b, 2, b.length - 2, StandardCharsets.UTF_16BE), StandardCharsets.UTF_16BE);
        }
        return null;
    }

    /** 严格解码：遇到这个编码里不存在的字节就返回 null，不用问号代替。 */
    private static String strict(byte[] bytes, Charset charset) {
        try {
            return charset.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException e) {
            return null;
        }
    }
}
