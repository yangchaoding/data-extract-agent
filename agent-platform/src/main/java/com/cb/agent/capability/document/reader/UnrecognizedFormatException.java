package com.cb.agent.capability.document.reader;

/**
 * 文件的内容不是这个读取器认识的格式。
 *
 * <p>单独一种异常，是因为它的意思是"换一个读取器试试"：几个读取器认的都是 {@code .json}，光看扩展名分不出来，
 * 要读了内容才知道。{@link com.cb.agent.capability.document.DocumentLoader} 遇到它就去问下一个读取器。
 * 别的错误（文件读不了、JSON 写坏了）换谁来读都一样，直接报给调用方。
 */
public class UnrecognizedFormatException extends IllegalArgumentException {

    public UnrecognizedFormatException(String message) {
        super(message);
    }
}
