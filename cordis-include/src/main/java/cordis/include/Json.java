package cordis.include;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 严格的 JSON 解析与序列化，对应 {@code JSON.parse} 与 {@code JSON.stringify(data, null, 2)}。
 *
 * <p>解析结果为 {@link Map}（保持键序）、{@link List}、{@link String}、整数（{@link Integer} 或
 * {@link Long}）、{@link Double}、{@link Boolean} 与 {@code null}。失败抛出 {@link Error}，带上出错的位置；
 * 输入在中间截断时 {@link Error#position} 为 {@code -1}，位置取输入的末尾。
 */
public final class Json {
    private Json() {}

    /** JSON 语法错误。 */
    public static final class Error extends RuntimeException {
        /** 出错的字符偏移；输入提前结束时为 {@code -1}。 */
        public final int position;

        Error(String message, int position) {
            super(message);
            this.position = position;
        }
    }

    private static final int MAX_DEPTH = 512;

    /** 解析一段 JSON 文本。 */
    public static Object parse(String text) {
        Parser parser = new Parser(text);
        parser.ws();
        Object value = parser.value(0);
        parser.ws();
        if (parser.index < text.length()) parser.fail("Unexpected token " + parser.describe(text.charAt(parser.index)));
        return value;
    }

    /** 以两个空格缩进序列化，与 {@code JSON.stringify(data, null, 2)} 的输出一致。 */
    public static String stringify(Object data) {
        StringBuilder out = new StringBuilder();
        write(out, data, 0);
        return out.toString();
    }

    private static final class Parser {
        final String text;
        int index = 0;

        Parser(String text) {
            this.text = text;
        }

        RuntimeException fail(String message) {
            return new Error(message + " in JSON at position " + index, index);
        }

        String describe(char c) {
            if (c == '\'' || c == '"') return String.valueOf(c);
            if (c == '\n') return "\\n";
            if (c == '\r') return "\\r";
            if (c == '\t') return "\\t";
            return "'" + c + "'";
        }

        void ws() {
            while (index < text.length()) {
                char c = text.charAt(index);
                if (c == ' ' || c == '\t' || c == '\n' || c == '\r') {
                    index++;
                } else {
                    break;
                }
            }
        }

        char peek() {
            if (index >= text.length()) throw new Error("Unexpected end of JSON input", -1);
            return text.charAt(index);
        }

        void expect(char c) {
            if (peek() != c) throw fail("Unexpected token " + describe(text.charAt(index)));
            index++;
        }

        boolean literal(String word) {
            if (text.regionMatches(index, word, 0, word.length())) {
                if (index + word.length() < text.length() && isIdent(text.charAt(index + word.length()))) return false;
                index += word.length();
                return true;
            }
            return false;
        }

        static boolean isIdent(char c) {
            return Character.isLetterOrDigit(c) || c == '_' || c == '$';
        }

        Object value(int depth) {
            if (depth > MAX_DEPTH) throw fail("Maximum call stack size exceeded");
            char c = peek();
            switch (c) {
                case '{': return object(depth);
                case '[': return array(depth);
                case '"': return string();
                default:
                    break;
            }
            if (literal("true")) return Boolean.TRUE;
            if (literal("false")) return Boolean.FALSE;
            if (literal("null")) return null;
            if (c == '-' || (c >= '0' && c <= '9')) return number();
            throw fail("Unexpected token " + describe(c));
        }

        Map<String, Object> object(int depth) {
            expect('{');
            Map<String, Object> out = new LinkedHashMap<>();
            ws();
            if (index < text.length() && text.charAt(index) == '}') {
                index++;
                return out;
            }
            while (true) {
                ws();
                if (index >= text.length()) throw new Error("Unexpected end of JSON input", -1);
                if (text.charAt(index) != '"') throw fail("Unexpected token " + describe(text.charAt(index)));
                String key = string();
                ws();
                expect(':');
                ws();
                out.put(key, value(depth + 1));
                ws();
                char c = peek();
                if (c == ',') {
                    index++;
                    continue;
                }
                if (c == '}') {
                    index++;
                    return out;
                }
                throw fail("Unexpected token " + describe(c));
            }
        }

        List<Object> array(int depth) {
            expect('[');
            List<Object> out = new ArrayList<>();
            ws();
            if (index < text.length() && text.charAt(index) == ']') {
                index++;
                return out;
            }
            while (true) {
                ws();
                out.add(value(depth + 1));
                ws();
                char c = peek();
                if (c == ',') {
                    index++;
                    continue;
                }
                if (c == ']') {
                    index++;
                    return out;
                }
                throw fail("Unexpected token " + describe(c));
            }
        }

        String string() {
            expect('"');
            StringBuilder out = new StringBuilder();
            while (true) {
                char c = peek();
                index++;
                if (c == '"') return out.toString();
                if (c == '\\') {
                    char e = peek();
                    index++;
                    switch (e) {
                        case '"': out.append('"'); break;
                        case '\\': out.append('\\'); break;
                        case '/': out.append('/'); break;
                        case 'b': out.append('\b'); break;
                        case 'f': out.append('\f'); break;
                        case 'n': out.append('\n'); break;
                        case 'r': out.append('\r'); break;
                        case 't': out.append('\t'); break;
                        case 'u': {
                            if (index + 4 > text.length()) throw new Error("Unexpected end of JSON input", -1);
                            try {
                                out.append((char) Integer.parseInt(text.substring(index, index + 4), 16));
                            } catch (NumberFormatException error) {
                                throw fail("Bad Unicode escape in JSON");
                            }
                            index += 4;
                            break;
                        }
                        default: throw fail("Bad escaped character in JSON");
                    }
                } else if (c < 0x20) {
                    throw fail("Bad control character in string literal in JSON");
                } else {
                    out.append(c);
                }
            }
        }

        Object number() {
            int start = index;
            if (index < text.length() && text.charAt(index) == '-') index++;
            if (index >= text.length()) throw new Error("Unexpected end of JSON input", -1);
            char first = text.charAt(index);
            if (first == '0') {
                index++;
            } else if (first >= '1' && first <= '9') {
                while (index < text.length() && Character.isDigit(text.charAt(index))) index++;
            } else {
                throw fail("Unexpected token " + describe(first));
            }
            boolean decimal = false;
            if (index < text.length() && text.charAt(index) == '.') {
                decimal = true;
                index++;
                int digits = 0;
                while (index < text.length() && Character.isDigit(text.charAt(index))) {
                    index++;
                    digits++;
                }
                if (digits == 0) throw index < text.length() ? fail("Unexpected token " + describe(text.charAt(index))) : new Error("Unexpected end of JSON input", -1);
            }
            if (index < text.length() && (text.charAt(index) == 'e' || text.charAt(index) == 'E')) {
                decimal = true;
                index++;
                if (index < text.length() && (text.charAt(index) == '+' || text.charAt(index) == '-')) index++;
                int digits = 0;
                while (index < text.length() && Character.isDigit(text.charAt(index))) {
                    index++;
                    digits++;
                }
                if (digits == 0) throw index < text.length() ? fail("Unexpected token " + describe(text.charAt(index))) : new Error("Unexpected end of JSON input", -1);
            }
            String source = text.substring(start, index);
            if (index < text.length() && isIdent(text.charAt(index))) throw fail("Unexpected token " + describe(text.charAt(index)));
            if (!decimal) {
                try {
                    return Integer.valueOf(source);
                } catch (NumberFormatException ignored) {
                    // 落到下面的更宽类型
                }
                try {
                    return Long.valueOf(source);
                } catch (NumberFormatException ignored) {
                    return new BigInteger(source);
                }
            }
            return Double.valueOf(source);
        }
    }

    private static void write(StringBuilder out, Object value, int indent) {
        if (value == null) {
            out.append("null");
        } else if (value instanceof String) {
            quote(out, (String) value);
        } else if (value instanceof CharSequence) {
            quote(out, value.toString());
        } else if (value instanceof Boolean) {
            out.append(value);
        } else if (value instanceof Double) {
            double number = (Double) value;
            if (!isFinite(number)) {
                out.append("null");
            } else if (number == Math.rint(number) && Math.abs(number) < 1e15) {
                out.append((long) number);
            } else {
                out.append(value);
            }
        } else if (value instanceof Float) {
            write(out, ((Float) value).doubleValue(), indent);
        } else if (value instanceof Number) {
            out.append(value);
        } else if (value instanceof Map) {
            Map<?, ?> map = (Map<?, ?>) value;
            if (map.isEmpty()) {
                out.append("{}");
                return;
            }
            out.append("{\n");
            int i = 0;
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                pad(out, indent + 1);
                quote(out, String.valueOf(entry.getKey()));
                out.append(": ");
                write(out, entry.getValue(), indent + 1);
                if (++i < map.size()) out.append(',');
                out.append('\n');
            }
            pad(out, indent);
            out.append('}');
        } else if (value instanceof List) {
            List<?> list = (List<?>) value;
            if (list.isEmpty()) {
                out.append("[]");
                return;
            }
            out.append("[\n");
            for (int i = 0; i < list.size(); i++) {
                pad(out, indent + 1);
                write(out, list.get(i), indent + 1);
                if (i < list.size() - 1) out.append(',');
                out.append('\n');
            }
            pad(out, indent);
            out.append(']');
        } else if (value instanceof Iterable) {
            List<Object> list = new ArrayList<>();
            for (Object item : (Iterable<?>) value) list.add(item);
            write(out, list, indent);
        } else if (value.getClass().isArray()) {
            List<Object> list = new ArrayList<>();
            for (Object item : (Object[]) value) list.add(item);
            write(out, list, indent);
        } else {
            quote(out, value.toString());
        }
    }

    // `JSON.stringify` 对非有限的数写出 `null`
    private static boolean isFinite(double value) {
        return !Double.isNaN(value) && !Double.isInfinite(value);
    }

    private static void pad(StringBuilder out, int indent) {
        for (int i = 0; i < indent; i++) out.append("  ");
    }

    private static void quote(StringBuilder out, String text) {
        out.append('"');
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            switch (c) {
                case '"': out.append("\\\""); break;
                case '\\': out.append("\\\\"); break;
                case '\b': out.append("\\b"); break;
                case '\f': out.append("\\f"); break;
                case '\n': out.append("\\n"); break;
                case '\r': out.append("\\r"); break;
                case '\t': out.append("\\t"); break;
                default:
                    if (c < 0x20 || c == 0x2028 || c == 0x2029) {
                        out.append(String.format("\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
            }
        }
        out.append('"');
    }
}
