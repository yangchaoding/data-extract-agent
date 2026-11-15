package com.cb.agent.app.document;

import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 调用方交来的一组文件，读出来是一份文档（也可能是几份）。
 *
 * <p>一组文件相当于命令行里给的一个文件或一个目录：PaddleOCR-VL 每页存一个 JSON 时，同一份文档的几页放在一组里；
 * 一组里放了几份文档的文件时，按识别时的原始文件名分开，规则和读目录相同。
 * Xiaomi-OCR 的 JSON 和 txt 都是一个文件一份文档。
 *
 * @param name   文档名；null 表示按文件里的信息取。只有这一组读出来正好是一份文档时才能指定
 * @param files  这一组里的文件，至少一个，名字不能重复
 * @param format 调用方说这一组是什么格式（读取器的名字，例如 {@code xiaomi-ocr-json}）；null 表示自动判断。
 *               指定了的话，读出来不是这种格式就报错，不悄悄按别的格式读
 */
public record InputGroup(String name, List<InputFile> files, String format) {

    /** 能接收的文件扩展名：识别结果的 JSON，和纯文本。 */
    public static final List<String> SUFFIXES = List.of(".json", ".txt");

    /** 文件名里允许的样子：字母（含中文）、数字、点、横线、下划线，不以点开头。存储那一层用的是同一个规则。 */
    private static final Pattern SAFE = Pattern.compile("[\\p{L}\\p{N}_-][\\p{L}\\p{N}._-]{0,149}");
    private static final Pattern UNSAFE_CHAR = Pattern.compile("[^\\p{L}\\p{N}._-]");
    private static final Pattern WINDOWS_DEVICE = Pattern.compile("(?i)CON|PRN|AUX|NUL|COM[0-9]|LPT[0-9]");

    public InputGroup {
        files = List.copyOf(files);
        if (files.isEmpty()) {
            throw new IllegalArgumentException("一份文档至少要有一个文件");
        }
        Set<String> seen = new HashSet<>();
        for (InputFile file : files) {
            if (!seen.add(file.name().toLowerCase(Locale.ROOT))) {
                throw new IllegalArgumentException("同一份文档里有两个文件都叫 " + file.name());
            }
        }
    }

    /** 格式自动判断的一组文件。 */
    public InputGroup(String name, List<InputFile> files) {
        this(name, files, null);
    }

    /**
     * 一个文件。
     *
     * @param name    文件名，必须是 {@link #safeName} 整理过的。它会被用作磁盘上的文件名，所以不能带路径
     * @param content 文件的内容
     */
    public record InputFile(String name, byte[] content) {

        public InputFile {
            if (name == null || !SAFE.matcher(name).matches()) {
                throw new IllegalArgumentException("文件名不对：" + name);
            }
            String lower = name.toLowerCase(Locale.ROOT);
            if (SUFFIXES.stream().noneMatch(lower::endsWith)) {
                throw new IllegalArgumentException("文件 " + name + " 的扩展名不是 .json 或 .txt。"
                        + "现在能读的是 PaddleOCR-VL、Xiaomi-OCR 的识别结果（.json）和纯文本（.txt）");
            }
        }
    }

    /**
     * 把调用方给的文件名整理成可以放心用的：只留最后一段（去掉目录），不认识的字符换成下划线。
     * 浏览器上传时文件名可能带着完整的路径，也可能有人故意写成 {@code ../../x}。
     *
     * @param raw      调用方给的名字；可以为 null
     * @param fallback 没给名字时用的
     */
    public static String safeName(String raw, String fallback) {
        String name = raw == null ? "" : raw.strip();
        int cut = Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\'));
        name = UNSAFE_CHAR.matcher(name.substring(cut + 1)).replaceAll("_");
        if (name.startsWith(".")) {
            name = "_" + name.substring(1);
        }
        if (name.length() > 149) {
            name = name.substring(name.length() - 149); // 留后面的：页码和扩展名在后面
            if (name.startsWith(".")) {
                name = "_" + name.substring(1);
            }
        }
        // Windows 上 NUL、CON、COM1 这些名字（带不带扩展名都算）指的是设备，不是文件，往里写不会报错，内容却没了
        int dot = name.indexOf('.');
        if (WINDOWS_DEVICE.matcher(dot < 0 ? name : name.substring(0, dot)).matches()) {
            name = "_" + name;
        }
        return name.isEmpty() ? fallback : name;
    }

    /** 这一组文件一共多少字节。 */
    public long bytes() {
        long sum = 0;
        for (InputFile file : files) {
            sum += file.content().length;
        }
        return sum;
    }
}
