package cordis.fs;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** {@code FileRef.json()} 用的最小 JSON 解析器，结果为 Map / List / String / Double / Boolean / null。 */
public final class Json {
    private Json() {}

    /** 解析 JSON 文本。 */
    public static Object parse(String text) {
        Parser parser = new Parser(text);
        parser.ws();
        Object value = parser.value();
        parser.ws();
        if (parser.pos != text.length()) throw new Versions.TypeError("Unexpected token in JSON at position " + parser.pos);
        return value;
    }

    /** 序列化为 JSON 文本。 */
    public static String stringify(Object value) {
        return Paths.json(value);
    }

    private static final class Parser {
        final String text;
        int pos;

        Parser(String text) {
            this.text = text;
        }

        void ws() {
            while (pos < text.length() && Character.isWhitespace(text.charAt(pos))) pos++;
        }

        Object value() {
            char c = pos < text.length() ? text.charAt(pos) : '\0';
            switch (c) {
                case '{': return object();
                case '[': return array();
                case '"': return string();
                case 't': expect("true"); return Boolean.TRUE;
                case 'f': expect("false"); return Boolean.FALSE;
                case 'n': expect("null"); return null;
                default: return number();
            }
        }

        void expect(String word) {
            if (!text.startsWith(word, pos)) throw error();
            pos += word.length();
        }

        RuntimeException error() {
            return new Versions.TypeError("Unexpected token in JSON at position " + pos);
        }

        Map<String, Object> object() {
            Map<String, Object> out = new LinkedHashMap<>();
            pos++;
            ws();
            if (text.charAt(pos) == '}') {
                pos++;
                return out;
            }
            for (;;) {
                ws();
                String key = string();
                ws();
                if (text.charAt(pos) != ':') throw error();
                pos++;
                ws();
                out.put(key, value());
                ws();
                char c = text.charAt(pos++);
                if (c == '}') return out;
                if (c != ',') throw error();
            }
        }

        List<Object> array() {
            List<Object> out = new ArrayList<>();
            pos++;
            ws();
            if (text.charAt(pos) == ']') {
                pos++;
                return out;
            }
            for (;;) {
                ws();
                out.add(value());
                ws();
                char c = text.charAt(pos++);
                if (c == ']') return out;
                if (c != ',') throw error();
            }
        }

        String string() {
            StringBuilder sb = new StringBuilder();
            pos++;
            for (;;) {
                char c = text.charAt(pos++);
                if (c == '"') return sb.toString();
                if (c == '\\') {
                    char e = text.charAt(pos++);
                    switch (e) {
                        case '"': sb.append('"'); break;
                        case '\\': sb.append('\\'); break;
                        case '/': sb.append('/'); break;
                        case 'b': sb.append('\b'); break;
                        case 'f': sb.append('\f'); break;
                        case 'n': sb.append('\n'); break;
                        case 'r': sb.append('\r'); break;
                        case 't': sb.append('\t'); break;
                        case 'u': sb.append((char) Integer.parseInt(text.substring(pos, pos + 4), 16)); pos += 4; break;
                        default: throw error();
                    }
                } else {
                    sb.append(c);
                }
            }
        }

        Double number() {
            int start = pos;
            if (text.charAt(pos) == '-') pos++;
            while (pos < text.length() && "0123456789.eE+-".indexOf(text.charAt(pos)) >= 0) pos++;
            try {
                return Double.parseDouble(text.substring(start, pos));
            } catch (NumberFormatException e) {
                throw error();
            }
        }
    }
}
