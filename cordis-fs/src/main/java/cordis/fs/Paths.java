package cordis.fs;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 位置与路径的解析，移植自 path.ts。
 *
 * <p>{@code Path} 是 {@link String}、{@code String[]} 或 {@link Url}。带至少两个字符的 scheme
 * 的字符串（如 {@code memory:}）是绝对 URL；其他字符串是路径，数组是名字列表，二者都
 * 相对于一个指明目录的 base URL 解析。</p>
 */
public final class Paths {
    private Paths() {}

    private static final Pattern SCHEME = Pattern.compile("^[a-zA-Z][a-zA-Z\\d+.-]+:");
    private static final Pattern DRIVE = Pattern.compile("^[a-zA-Z]:[\\\\/]");
    private static final Pattern NETWORK = Pattern.compile("^[\\\\/]{2}([^\\\\/]+)");
    private static final Pattern ENCODE = Pattern.compile("[\\x00-\\x20%?#\\\\]");
    private static final Pattern DRIVE_NAME = Pattern.compile("^[a-zA-Z]\\|$");
    private static final Pattern ENCODED_SEPARATOR = Pattern.compile("%2f", Pattern.CASE_INSENSITIVE);

    /** 字符串是否为不需要 base URL 的绝对 URL。 */
    public static boolean isUrl(String path) {
        return SCHEME.matcher(path).find();
    }

    /** 把路径数组转为 Java 的 {@code String[]}：接受 {@code String[]} 与 {@code List<String>}。 */
    public static String[] names(Object path) {
        if (path instanceof String[]) return (String[]) path;
        List<?> list = (List<?>) path;
        String[] out = new String[list.size()];
        for (int i = 0; i < out.length; i++) out[i] = String.valueOf(list.get(i));
        return out;
    }

    /** 把路径转为 JSON 文本，用于错误信息。 */
    public static String json(Object path) {
        StringBuilder sb = new StringBuilder();
        jsonTo(sb, path);
        return sb.toString();
    }

    private static void jsonTo(StringBuilder sb, Object value) {
        if (value == null) {
            sb.append("null");
        } else if (value instanceof Url) {
            jsonTo(sb, ((Url) value).href());
        } else if (value instanceof String || value instanceof Character) {
            sb.append('"');
            for (char c : String.valueOf(value).toCharArray()) {
                if (c == '"') sb.append("\\\"");
                else if (c == '\\') sb.append("\\\\");
                else if (c == '\n') sb.append("\\n");
                else if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                else sb.append(c);
            }
            sb.append('"');
        } else if (value instanceof String[]) {
            sb.append('[');
            String[] items = (String[]) value;
            for (int i = 0; i < items.length; i++) {
                if (i > 0) sb.append(',');
                jsonTo(sb, items[i]);
            }
            sb.append(']');
        } else if (value instanceof List) {
            sb.append('[');
            List<?> items = (List<?>) value;
            for (int i = 0; i < items.size(); i++) {
                if (i > 0) sb.append(',');
                jsonTo(sb, items.get(i));
            }
            sb.append(']');
        } else if (value instanceof Double || value instanceof Float) {
            double d = ((Number) value).doubleValue();
            if (Double.isNaN(d) || Double.isInfinite(d)) sb.append("null");
            else if (d == Math.floor(d) && !Double.isInfinite(d)) sb.append((long) d);
            else sb.append(d);
        } else if (value instanceof Number) {
            sb.append(value);
        } else {
            sb.append('"').append(value).append('"');
        }
    }

    /** 名字作为 URL 路径的一段：URL 解析器会改变的字符被编码。 */
    static String encodeName(String name) {
        Matcher matcher = ENCODE.matcher(name);
        StringBuffer sb = new StringBuffer();
        while (matcher.find()) {
            matcher.appendReplacement(sb, "%" + String.format("%02X", (int) matcher.group().charAt(0)));
        }
        matcher.appendTail(sb);
        return sb.toString();
    }

    /** 一个 {@code InvalidPath} 错误。 */
    public static FsError invalid(Object path, String message) {
        return new FsError(FsError.Code.InvalidPath, null, message + ", got " + json(path));
    }

    static FsError invalid(Object path, String message, Throwable cause) {
        return new FsError(FsError.Code.InvalidPath, null, message + ", got " + json(path), cause);
    }

    /** {@code base} 指明的目录，不含查询串与片段；路径以 {@code /} 结尾。 */
    public static Url toBase(Url base) {
        String path = base.pathname();
        if (!path.endsWith("/")) path += "/";
        return base.withPathname(path).withoutQueryAndFragment();
    }

    // 文件 URL 把 {@code C|} 这样的首段读作盘符 {@code C:}。该段是否在首位——在 base 目录和
    // 任何前导 {@code ..} 之后——交给 URL 解析器判断。
    private static List<String> toSegments(String[] names, String prefix, Url base) {
        List<String> segments = new ArrayList<>();
        for (String name : names) {
            if (name.isEmpty() || name.equals(".")) continue;
            String encoded = encodeName(name);
            if (base.protocol.equals("file:") && DRIVE_NAME.matcher(name).matches()
                && (segments.isEmpty() || segments.get(segments.size() - 1).equals(".."))) {
                StringBuilder reference = new StringBuilder(prefix);
                for (String segment : segments) reference.append(segment).append('/');
                reference.append(name);
                Url url = Url.resolve(reference.toString(), base);
                if (url.pathname().equals("/" + name.charAt(0) + ":")) encoded = name.charAt(0) + "%7C";
            }
            segments.add(encoded);
        }
        return segments;
    }

    // 路径相对 {@code base}、它的根或某个主机的引用
    private static String toReference(String path, Url base) {
        String prefix = "./";
        Matcher network = NETWORK.matcher(path);
        if (network.find()) {
            // 主机作为 URL 的一部分被解析
            prefix = "//" + network.group(1) + "/";
            path = path.substring(network.end());
        } else if (DRIVE.matcher(path).find()) {
            // 盘符是本地的，也在带主机的 base URL 之下
            prefix = base.protocol.equals("file:") ? "///" : "/";
        } else if (path.startsWith("/") || path.startsWith("\\")) {
            prefix = "/";
        }
        String[] names = path.split("[\\\\/]", -1);
        List<String> segments = toSegments(names, prefix, base);
        // 结尾的分隔符、{@code .} 或 {@code ..} 指明一个目录
        String last = names[names.length - 1];
        boolean directory = !segments.isEmpty() && (last.isEmpty() || last.equals(".") || last.equals(".."));
        StringBuilder reference = new StringBuilder(prefix);
        for (int i = 0; i < segments.size(); i++) {
            if (i > 0) reference.append('/');
            reference.append(segments.get(i));
        }
        if (directory) reference.append('/');
        return reference.toString();
    }

    /** 把 {@code path} 解析为一个位置。 */
    public static Url resolvePath(Object path, Url base) {
        if (path instanceof Url) return (Url) path;
        if (path instanceof String && isUrl((String) path)) {
            try {
                return Url.parse((String) path);
            } catch (RuntimeException error) {
                throw invalid(path, "expected a valid URL", error);
            }
        }
        if (base == null) throw invalid(path, "expected an absolute URL without a base URL");
        if (!(path instanceof String)) {
            String[] names = names(path);
            try {
                for (String name : names) {
                    if (name.isEmpty() || name.equals(".") || name.equals("..") || name.contains("/")) {
                        throw invalid(path, "expected names of entries");
                    }
                }
            } catch (ClassCastException error) {
                throw invalid(path, "expected names of entries");
            }
        }
        try {
            Url directory = toBase(base);
            String reference = path instanceof String
                ? toReference((String) path, directory)
                : "./" + String.join("/", toSegments(names(path), "./", directory));
            return Url.resolve(reference, directory);
        } catch (RuntimeException error) {
            throw invalid(path, "expected a base URL with a hierarchical path", error);
        }
    }

    /**
     * 对不是位置的 URL 失败；带分层路径的 URL 则留给 provider 解码每一段。
     */
    public static void assertLocation(Url url) {
        String href = url.href();
        String pathname = url.pathname();
        if (!pathname.startsWith("/") && !href.startsWith(url.protocol + "//")) return;
        if (!url.search().isEmpty() || !url.hash().isEmpty() || href.endsWith("?") || href.endsWith("#")) {
            throw new FsError(FsError.Code.InvalidPath, url, "expected a location without a query or fragment, got " + href);
        }
        for (String segment : pathname.split("/", -1)) {
            if (ENCODED_SEPARATOR.matcher(segment).find()) {
                throw new FsError(FsError.Code.InvalidPath, url, "expected a location without an encoded separator, got " + href);
            }
            try {
                decodeSegment(segment);
            } catch (RuntimeException error) {
                throw new FsError(FsError.Code.InvalidPath, url, "invalid percent-encoding in " + href, error);
            }
        }
    }

    /** {@link Url} 是否有分层路径，其中结尾的分隔符指明一个目录。 */
    public static boolean isHierarchical(Url url) {
        return url.isHierarchical();
    }

    /** 相当于 {@code decodeURIComponent}：非法序列抛出异常。 */
    public static String decode(String value) {
        try {
            byte[] bytes = new byte[value.length()];
            int n = 0;
            for (int i = 0; i < value.length(); i++) {
                char c = value.charAt(i);
                if (c == '%') {
                    if (i + 2 >= value.length() || !isHex(value.charAt(i + 1)) || !isHex(value.charAt(i + 2))) {
                        throw new IllegalArgumentException("URI malformed");
                    }
                    bytes[n++] = (byte) Integer.parseInt(value.substring(i + 1, i + 3), 16);
                    i += 2;
                } else if (c < 0x80) {
                    bytes[n++] = (byte) c;
                } else {
                    byte[] encoded = String.valueOf(c).getBytes(java.nio.charset.StandardCharsets.UTF_8);
                    System.arraycopy(encoded, 0, bytes, n, encoded.length);
                    n += encoded.length;
                }
            }
            return new String(bytes, 0, n, java.nio.charset.StandardCharsets.UTF_8);
        } catch (IllegalArgumentException error) {
            throw error;
        }
    }

    private static String decodeSegment(String segment) {
        return decode(segment);
    }

    private static boolean isHex(char c) {
        return c >= '0' && c <= '9' || c >= 'a' && c <= 'f' || c >= 'A' && c <= 'F';
    }
    /** 工作目录的 URL；无法确定时为 {@code null}。 */
    public static Url cwd() {
        try {
            String dir = System.getProperty("user.dir");
            return dir == null ? null : Url.parse(new java.io.File(dir).toURI().toString());
        } catch (RuntimeException error) {
            return null;
        }
    }
}
