package cordis.logger;

/**
 * 使用方经 {@code ctx.get("std:logger")} 得到的 traced 视图所暴露的方法
 * （Java 以接口表达 TS 里的可调用服务）。
 */
public interface LoggerApi {
    /** TS 里服务本身可调用：{@code ctx['std:logger']('name')} 等价于 {@code get('name')}，参数可带 {@code name} / {@code level} 的 {@link java.util.Map}。 */
    Logger call(Object... args) throws Throwable;

    /** 注册一个导出端，返回撤销注册的句柄。 */
    cordis.core.AsyncDisposable exporter(Exporter exporter);

    /** 以给定名称创建 {@link Logger}（{@code null} 表示沿用默认名）。 */
    Logger get(String name) throws Throwable;

    void error(Object... args) throws Throwable;

    void warn(Object... args) throws Throwable;

    void info(Object... args) throws Throwable;

    void debug(Object... args) throws Throwable;
}
