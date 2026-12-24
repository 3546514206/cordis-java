package cordis.fs;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/** watch 过滤器的 glob 匹配，picomatch 的一个子集（{@code *}、{@code **}/{@code ?}、{@code [...]}、{@code {a,b}}、反斜杠转义）。 */
public final class Glob {
    private Glob() {}

    private static final String GLOB_CHARS = "*?[]{}()!+@|";

    /** 模式中第一个 glob 段之前的目录；{@code "."} 表示没有。相当于 {@code picomatch.scan().base}。 */
    public static String scanBase(String pattern) {
        int index = -1;
        boolean escaped = false;
        for (int i = 0; i < pattern.length(); i++) {
            char c = pattern.charAt(i);
            if (escaped) {
                escaped = false;
                continue;
            }
            if (c == '\\') {
                escaped = true;
                continue;
            }
            if (GLOB_CHARS.indexOf(c) >= 0) {
                index = i;
                break;
            }
        }
        if (index < 0) {
            int slash = pattern.lastIndexOf('/');
            return slash < 0 ? "." : unescape(pattern.substring(0, slash));
        }
        int slash = pattern.lastIndexOf('/', index);
        if (slash < 0) return ".";
        // `**/` 开头的模式从被观察目录本身开始
        return slash == 0 ? "." : unescape(pattern.substring(0, slash));
    }

    // 去掉转义，得到与真实路径比较的名字
    static String unescape(String name) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c == '\\' && i + 1 < name.length()) c = name.charAt(++i);
            out.append(c);
        }
        return out.toString();
    }

    /** 把 glob 模式编译为对整个路径的断言（POSIX 模式，{@code [!...]} 取反）。 */
    public static Predicate<String> compile(String pattern) {
        java.util.regex.Pattern compiled = Pattern.compile(toRegex(pattern));
        return path -> compiled.matcher(path).matches();
    }

    static String toRegex(String pattern) {
        StringBuilder regex = new StringBuilder("^");
        List<String> segments = split(pattern);
        boolean slashNeeded = false;
        for (int i = 0; i < segments.size(); i++) {
            String segment = segments.get(i);
            if (segment.equals("**")) {
                if (i > 0 && slashNeeded) regex.append('/');
                // 最后一个 `**` 匹配它下面的全部条目；否则匹配零个或多个目录
                if (i == segments.size() - 1) {
                    regex.append(i == 0 ? "(?:[^/]+/)*[^/]+" : "(?:[^/]+/)*[^/]+");
                    slashNeeded = false;
                } else {
                    regex.append("(?:[^/]+/)*");
                    slashNeeded = false;
                }
            } else {
                if (i > 0 && slashNeeded) regex.append('/');
                segmentRegex(regex, segment);
                slashNeeded = true;
            }
        }
        return regex.append("$").toString();
    }

    private static List<String> split(String pattern) {
        List<String> out = new ArrayList<>();
        int depth = 0;
        StringBuilder current = new StringBuilder();
        for (int i = 0; i < pattern.length(); i++) {
            char c = pattern.charAt(i);
            if (c == '\\' && i + 1 < pattern.length()) {
                current.append(c).append(pattern.charAt(++i));
                continue;
            }
            if (c == '{') depth++;
            if (c == '}') depth--;
            if (c == '/' && depth == 0) {
                out.add(current.toString());
                current.setLength(0);
            } else {
                current.append(c);
            }
        }
        out.add(current.toString());
        return out;
    }

    private static void segmentRegex(StringBuilder regex, String segment) {
        boolean atStart = true;
        for (int i = 0; i < segment.length(); i++) {
            char c = segment.charAt(i);
            switch (c) {
                case '*': {
                    // 段内的 `**` 等同于 `*`；默认不匹配以点开头的名字
                    while (i + 1 < segment.length() && segment.charAt(i + 1) == '*') i++;
                    regex.append(atStart ? "(?!\\.)[^/]*" : "[^/]*");
                    atStart = false;
                    break;
                }
                case '?':
                    regex.append(atStart ? "(?!\\.)[^/]" : "[^/]");
                    atStart = false;
                    break;
                case '[': {
                    int j = segment.indexOf(']', i + 1);
                    if (j < 0) {
                        regex.append("\\[");
                        break;
                    }
                    String body = segment.substring(i + 1, j);
                    if (body.startsWith("!")) body = "^" + body.substring(1);
                    regex.append('[').append(body.replace("\\", "\\\\")).append(']');
                    i = j;
                    atStart = false;
                    break;
                }
                case '{': {
                    int j = matchingBrace(segment, i);
                    if (j < 0) {
                        regex.append("\\{");
                        break;
                    }
                    String[] alternatives = splitAlternatives(segment.substring(i + 1, j));
                    regex.append("(?:");
                    for (int k = 0; k < alternatives.length; k++) {
                        if (k > 0) regex.append('|');
                        StringBuilder inner = new StringBuilder();
                        segmentRegex(inner, alternatives[k]);
                        regex.append(inner);
                    }
                    regex.append(')');
                    i = j;
                    atStart = false;
                    break;
                }
                case '\\':
                    if (i + 1 < segment.length()) {
                        char next = segment.charAt(++i);
                        if (atStart && next == '.') {
                            // 显式的点开头允许匹配隐藏名字
                            regex.append("\\.");
                            atStart = false;
                        } else {
                            regex.append(Pattern.quote(String.valueOf(next)));
                        }
                    } else {
                        regex.append("\\\\");
                    }
                    break;
                default:
                    if (Character.isLetterOrDigit(c) || c == '_' || c == '-' || c == '.') {
                        regex.append(c == '.' ? "\\." : c);
                        if (!(c == '.' && atStart)) atStart = false;
                    } else {
                        regex.append(Pattern.quote(String.valueOf(c)));
                        atStart = false;
                    }
            }
        }
    }

    private static int matchingBrace(String s, int open) {
        int depth = 0;
        for (int i = open; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '{') depth++;
            if (c == '}' && --depth == 0) return i;
        }
        return -1;
    }

    private static String[] splitAlternatives(String body) {
        List<String> out = new ArrayList<>();
        int depth = 0;
        StringBuilder current = new StringBuilder();
        for (int i = 0; i < body.length(); i++) {
            char c = body.charAt(i);
            if (c == '\\' && i + 1 < body.length()) {
                current.append(c).append(body.charAt(++i));
                continue;
            }
            if (c == '{') depth++;
            if (c == '}') depth--;
            if (c == ',' && depth == 0) {
                out.add(current.toString());
                current.setLength(0);
            } else {
                current.append(c);
            }
        }
        out.add(current.toString());
        return out.toArray(new String[0]);
    }
}
