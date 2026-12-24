package cordis.fs;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * WHATWG URL 的一个子集，足以表达 {@code std:fs} 的位置：分层或不透明（opaque）的路径、
 * 查询串与片段，以及相对引用的解析。与 {@code java.net.URI} 不同，它按 WHATWG 的规则
 * 归一化 {@code .} 与 {@code ..}，并对路径做百分号编码。
 */
public final class Url {
    private static final Pattern SCHEME = Pattern.compile("^([a-zA-Z][a-zA-Z\\d+.-]*):(.*)$", Pattern.DOTALL);

    /** 需要主机、并且允许省略斜杠的 scheme。 */
    private static final List<String> SPECIAL = java.util.Arrays.asList("file:", "http:", "https:", "ws:", "wss:", "ftp:");

    /** 带冒号的小写 scheme，如 {@code "memory:"}。 */
    public final String protocol;
    /** {@code //} 之后、路径之前的部分，如 {@code "app"} 或 {@code ""}；不透明 URL 与无主机的 URL 为 {@code null}。 */
    public final String authority;
    private String pathname;
    private String search;
    private String hash;

    private Url(String protocol, String authority, String pathname, String search, String hash) {
        this.protocol = protocol;
        this.authority = authority;
        this.pathname = pathname;
        this.search = search;
        this.hash = hash;
    }

    /** 字符串是否以 scheme 开头，即是一个 URL 而不是一个路径。 */
    public static boolean hasScheme(String input) {
        return SCHEME.matcher(input).matches();
    }

    /** 相当于 {@code new URL(input)}；失败时抛出 {@link IllegalArgumentException}。 */
    public static Url parse(String input) {
        Matcher matcher = SCHEME.matcher(input);
        if (!matcher.matches()) throw new IllegalArgumentException("Invalid URL: " + input);
        String protocol = matcher.group(1).toLowerCase(Locale.ROOT) + ":";
        String rest = matcher.group(2);
        boolean special = SPECIAL.contains(protocol);
        String authority = null;
        if (rest.startsWith("//") || rest.startsWith("\\\\")) {
            rest = rest.substring(2);
            int end = firstOf(rest, 0, "/?#\\");
            authority = rest.substring(0, end).toLowerCase(Locale.ROOT);
            rest = rest.substring(end);
            if (special) rest = rest.replace('\\', '/');
        } else if (special) {
            // 特殊 scheme 对斜杠宽容：`http:example` 与 `http://example` 相同
            if (!rest.startsWith("/") && !rest.isEmpty()) {
                int end = firstOf(rest, 0, "/?#\\");
                authority = rest.substring(0, end).toLowerCase(Locale.ROOT);
                rest = rest.substring(end).replace('\\', '/');
            } else {
                authority = "";
                rest = rest.replace('\\', '/');
            }
        }
        int hashAt = rest.indexOf('#');
        String fragment = hashAt < 0 ? "" : "#" + rest.substring(hashAt + 1);
        rest = hashAt < 0 ? rest : rest.substring(0, hashAt);
        int queryAt = rest.indexOf('?');
        String query = queryAt < 0 ? "" : "?" + rest.substring(queryAt + 1);
        rest = queryAt < 0 ? rest : rest.substring(0, queryAt);
        if (special && authority != null && protocol.equals("file:")) {
            // Windows 的 `file:///C:/x` 与 `file://C:/x`：把盘符当作路径
            Matcher drive = Pattern.compile("^([a-zA-Z]):(/.*)?$", Pattern.DOTALL).matcher(authority);
            if (drive.matches()) {
                rest = "/" + drive.group(1) + ":" + (drive.group(2) == null ? "" : drive.group(2).substring(1)) + rest;
                authority = "";
            }
        }
        boolean opaque = authority == null && !rest.isEmpty() && !rest.startsWith("/");
        // 特殊 scheme（{@code file:} 除外）要求非空主机
        if (special && !protocol.equals("file:") && authority != null && authority.isEmpty()) {
            throw new IllegalArgumentException("Invalid URL: " + input);
        }
        String path;
        if (opaque) {
            path = encode(rest, true);
        } else {
            path = encode(rest.isEmpty() ? "/" : rest, false);
            if (special && authority != null && path.isEmpty()) path = "/";
        }
        if (authority != null && path.isEmpty()) path = "/";
        return new Url(protocol, authority, path, query.isEmpty() ? "" : encodeQuery(query), fragment.isEmpty() ? "" : encodeFragment(fragment));
    }

    /** 相当于 {@code new URL(reference, base)}。 */
    public static Url resolve(String reference, Url base) {
        if (hasScheme(reference)) return parse(reference);
        if (reference.startsWith("//") || reference.startsWith("\\\\")) {
            return parse(base.protocol + reference);
        }
        String ref = reference;
        String fragment = "";
        String query = "";
        int hashAt = ref.indexOf('#');
        if (hashAt >= 0) {
            fragment = encodeFragment(ref.substring(hashAt));
            ref = ref.substring(0, hashAt);
        }
        int queryAt = ref.indexOf('?');
        if (queryAt >= 0) {
            query = encodeQuery(ref.substring(queryAt));
            ref = ref.substring(0, queryAt);
        }
        if (base.authority == null && !base.pathname.startsWith("/")) {
            // 不透明路径只能作为绝对 URL 或空引用出现
            if (!ref.isEmpty()) throw new IllegalArgumentException("Invalid URL: " + reference);
        }
        String path;
        if (ref.startsWith("/")) {
            path = normalize(encode(ref, false));
        } else if (ref.isEmpty()) {
            path = base.pathname;
        } else {
            String directory = base.pathname.substring(0, base.pathname.lastIndexOf('/') + 1);
            path = normalize(encode(directory + ref, false));
        }
        Url url = new Url(base.protocol, base.authority, path, query, fragment);
        if (base.protocol.equals("file:") && (url.authority == null || url.authority.isEmpty())) url.shortenFile();
        return url;
    }

    private static int firstOf(String s, int from, String chars) {
        for (int i = from; i < s.length(); i++) {
            if (chars.indexOf(s.charAt(i)) >= 0) return i;
        }
        return s.length();
    }

    private static String encode(String path, boolean opaque) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < path.length(); i++) {
            char c = path.charAt(i);
            boolean encode = c <= 0x20 || c >= 0x7f || c == '"' || c == '#' || c == '<' || c == '>' || c == '`'
                || c == '{' || c == '}' || (opaque && c == '?');
            if (encode) {
                byte[] bytes = String.valueOf(c).getBytes(StandardCharsets.UTF_8);
                for (byte b : bytes) sb.append('%').append(String.format("%02X", b & 0xff));
            } else if (c == '%' && (i + 2 >= path.length() || !isHex(path.charAt(i + 1)) || !isHex(path.charAt(i + 2)))) {
                sb.append("%25");
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static boolean isHex(char c) {
        return c >= '0' && c <= '9' || c >= 'a' && c <= 'f' || c >= 'A' && c <= 'F';
    }

    private static String encodeQuery(String query) {
        StringBuilder sb = new StringBuilder();
        for (char c : query.toCharArray()) {
            if (c <= 0x20 || c >= 0x7f || c == '"' || c == '#' || c == '<' || c == '>') {
                for (byte b : String.valueOf(c).getBytes(StandardCharsets.UTF_8)) sb.append('%').append(String.format("%02X", b & 0xff));
            } else if (c == '\'') {
                sb.append("%27");
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static String encodeFragment(String fragment) {
        StringBuilder sb = new StringBuilder();
        for (char c : fragment.toCharArray()) {
            if (c < 0x20 || c >= 0x7f || c == '"' || c == '<' || c == '>' || c == '`') {
                for (byte b : String.valueOf(c).getBytes(StandardCharsets.UTF_8)) sb.append('%').append(String.format("%02X", b & 0xff));
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    /** 归一化 {@code .} 与 {@code ..} 段，保留结尾的斜杠。 */
    private static String normalize(String path) {
        boolean absolute = path.startsWith("/");
        String[] parts = path.split("/", -1);
        List<String> out = new ArrayList<>();
        for (int i = 0; i < parts.length; i++) {
            String part = parts[i];
            boolean last = i == parts.length - 1;
            if (part.equals("..")) {
                if (!out.isEmpty()) out.remove(out.size() - 1);
                if (last) out.add("");
                continue;
            }
            if (part.equals(".")) {
                if (last) out.add("");
                continue;
            }
            out.add(part);
        }
        String result = String.join("/", out);
        if (absolute && !result.startsWith("/")) result = "/" + result;
        return result;
    }

    /** 盘符根的缩短：`file:///C:/` 保持，`file:///C|/` 不出现。 */
    private void shortenFile() {
        // 此实现不产生 Windows 的 `C|` 形式，无需处理
    }

    /** 序列化，相当于 {@code URL.href}。 */
    public String href() {
        return protocol + (authority != null ? "//" + authority : "") + pathname + search + hash;
    }

    /** 路径，相当于 {@code URL.pathname}；以 {@code /} 开头，或是 opaque 路径。 */
    public String pathname() {
        return pathname;
    }

    /** 查询串，含 {@code ?}，或为空串。 */
    public String search() {
        return search;
    }

    /** 片段，含 {@code #}，或为空串。 */
    public String hash() {
        return hash;
    }

    /** 主机部分（不含端口），无主机时为空串。 */
    public String host() {
        if (authority == null) return "";
        int at = authority.lastIndexOf('@');
        String hostPort = at < 0 ? authority : authority.substring(at + 1);
        int colon = hostPort.lastIndexOf(':');
        return colon < 0 ? hostPort : hostPort.substring(0, colon);
    }

    /** 替换路径，相当于给 {@code URL.pathname} 赋值。 */
    public Url withPathname(String path) {
        Url url = new Url(protocol, authority, encode(path, !path.startsWith("/") && authority == null), search, hash);
        if (protocol.equals("file:") && (authority == null || authority.isEmpty())) url.shortenFile();
        return url;
    }

    /** 清空查询串与片段。 */
    public Url withoutQueryAndFragment() {
        return new Url(protocol, authority, pathname, "", "");
    }

    /** 位置是否有分层路径，相当于 {@code URL.canParse('.', url)}。 */
    public boolean isHierarchical() {
        return pathname.startsWith("/") || authority != null;
    }

    /** 不透明路径，如 {@code memory:a.txt}。 */
    public boolean isOpaque() {
        return authority == null && !pathname.startsWith("/");
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof Url && ((Url) o).href().equals(href());
    }

    @Override
    public int hashCode() {
        return href().hashCode();
    }

    @Override
    public String toString() {
        return href();
    }
}
