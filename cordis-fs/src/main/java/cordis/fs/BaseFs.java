package cordis.fs;

import cordis.core.Context;

import java.util.Arrays;
import java.util.List;

/**
 * 文件系统 provider 的基类。子类实现 {@link FsProvider} 的操作，构造时把自己挂载在 {@code config.mount}。
 *
 * <p>配置中的 {@code mount} 可以是一个 scheme（如 {@code memory:}）、一个 URL（如 {@code file:///tmp/}）或空串。</p>
 */
public abstract class BaseFs implements FsProvider {
    /** 所需服务。 */
    public static final List<String> inject = Arrays.asList("std:fs");

    /** 基类的配置：挂载位置。 */
    public static final class Config {
        /** 挂载的 scheme、URL 或空串。 */
        public String mount = "";

        public Config() {}

        public Config(String mount) {
            this.mount = mount;
        }
    }

    /** 挂载的位置，规范化之前。 */
    protected final String mount;

    protected BaseFs(Context ctx, Config config) {
        this.mount = config == null || config.mount == null ? "" : config.mount;
        ((Fs) ctx.get("std:fs")).mount(this.mount, this);
    }

    /** 规范化之后的挂载前缀。 */
    public final String prefix() {
        return Fs.normalizePrefix(mount);
    }
}
