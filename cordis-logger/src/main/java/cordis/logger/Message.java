package cordis.logger;

import cordis.core.Fiber;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;

/** 一次日志调用的结构化记录（{@code packages/logger/src/index.ts} 的 {@code Message}）。 */
public final class Message {
    /** 派发时分配的单调递增序号。 */
    public int sn;
    /** 派发时间戳（Unix 纪元起的毫秒数）。 */
    public long ts;
    /** logger 名称。 */
    public String name;
    /** 严重级别方法名：{@code error} / {@code warn} / {@code info} / {@code debug}。 */
    public String type;
    /** 数值严重级别（{@link LoggerLevel}）。 */
    public int level;
    /** 日志调用的原始参数。 */
    public List<Object> args;
    /** 产生该消息的 fiber 的弱引用（由 {@link LoggerService} 创建时填充）。 */
    public WeakReference<Fiber<?>> fiber;

    public Message() {}

    public Message(int sn, long ts, String name, String type, int level, List<Object> args) {
        this.sn = sn;
        this.ts = ts;
        this.name = name;
        this.type = type;
        this.level = level;
        this.args = args;
    }

    /** 测试与格式化用的简化构造：只用参数列表。 */
    public static Message of(Object... args) {
        ArrayList<Object> list = new ArrayList<>();
        for (Object arg : args) list.add(arg);
        return new Message(0, 0, "", "info", LoggerLevel.INFO, list);
    }
}
