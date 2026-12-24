package cordis.include;

import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.error.Mark;
import org.yaml.snakeyaml.error.MarkedYAMLException;
import org.yaml.snakeyaml.nodes.MappingNode;
import org.yaml.snakeyaml.nodes.Node;
import org.yaml.snakeyaml.nodes.NodeId;
import org.yaml.snakeyaml.nodes.NodeTuple;
import org.yaml.snakeyaml.representer.Representer;
import org.yaml.snakeyaml.nodes.ScalarNode;
import org.yaml.snakeyaml.nodes.SequenceNode;
import org.yaml.snakeyaml.nodes.Tag;
import org.yaml.snakeyaml.constructor.Constructor;
import org.yaml.snakeyaml.resolver.Resolver;
import cordis.spec.Expression;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.HashSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 配置文件的 YAML 语法层，移植自 yaml.ts：以 {@code !!js} 与 {@code !!raw} 两种自定义标签读写
 * {@link Expression.JsExpr} 与 {@link Expression.RawValue}，并按 YAML 1.2 核心模式解析标量，
 * 不论文件声明的版本。
 *
 * <p>语法树来自 snakeyaml 的 {@code compose}：每个节点带有起止的字符偏移，别名直接指向锚点处的节点。
 * 与 TS 版的差异：解析器在第一处语法错误处停止，而非收集全部错误。
 */
public final class Yaml {
    private Yaml() {}

    static final String PREFIX = "tag:yaml.org,2002:";
    static final Tag JS = new Tag(PREFIX + "js");
    static final Tag RAW = new Tag(PREFIX + "raw");
    /** 文件里未写出标签的普通标量，由 {@link #resolveScalar} 按核心模式解析。 */
    static final Tag IMPLICIT = new Tag(PREFIX + "implicit");

    /** 文本与其语法树。 */
    public static final class Syntax {
        public final String content;
        public final Node document;

        Syntax(String content, Node document) {
            this.content = content;
            this.document = document;
        }
    }

    /** 带位置的一条解析错误。 */
    public static final class Issue {
        public final String message;
        /** 出错处的字符偏移。 */
        public final int position;

        public Issue(String message, int position) {
            this.message = message;
            this.position = position;
        }
    }

    /** 文本无法解析。 */
    public static final class Error extends RuntimeException {
        public final List<Issue> issues;

        Error(List<Issue> issues) {
            super(issues.get(0).message);
            this.issues = issues;
        }
    }

    private static final class CoreResolver extends Resolver {
        @Override
        public Tag resolve(NodeId kind, String value, boolean implicit) {
            if (kind == NodeId.scalar && implicit) return IMPLICIT;
            return super.resolve(kind, value, implicit);
        }
    }

    private static LoaderOptions loaderOptions() {
        LoaderOptions options = new LoaderOptions();
        options.setTagInspector(tag -> true);
        options.setMaxAliasesForCollections(Integer.MAX_VALUE);
        return options;
    }

    private static org.yaml.snakeyaml.Yaml parser() {
        LoaderOptions loader = loaderOptions();
        return new org.yaml.snakeyaml.Yaml(new Constructor(loader), new Representer(new DumperOptions()), new DumperOptions(), loader, new CoreResolver());
    }

    /** 解析一段 YAML（JSON 亦可）为语法树；语法错误抛出 {@link Error}。 */
    public static Syntax parse(String content) {
        Node document;
        try {
            document = parser().compose(new java.io.StringReader(content));
        } catch (MarkedYAMLException error) {
            Mark mark = error.getProblemMark();
            throw new Error(list(new Issue(messageOf(error, content), mark == null ? 0 : mark.getIndex())));
        }
        return new Syntax(content, document);
    }

    // 别名出现在锚点之前时，给出与 TS 版相同的两条消息
    private static String messageOf(MarkedYAMLException error, String content) {
        String problem = error.getProblem();
        Matcher alias = Pattern.compile("found undefined alias (\\S+)").matcher(problem == null ? "" : problem);
        if (!alias.find()) return error.getMessage();
        String name = alias.group(1);
        boolean anchored = Pattern.compile("&" + Pattern.quote(name) + "(?=$|[\\s,\\[\\]{})])").matcher(content).find();
        return anchored ? "Alias *" + name + " must follow its anchor" : "Unresolved alias: *" + name;
    }

    private static <T> List<T> list(T item) {
        List<T> out = new ArrayList<>();
        out.add(item);
        return out;
    }

    /** 偏移量所在的行与列，均从 1 开始。 */
    public static int[] linePos(String content, int offset) {
        int line = 1;
        int lineStart = 0;
        for (int i = 0; i < offset && i < content.length(); i++) {
            if (content.charAt(i) == '\n') {
                line++;
                lineStart = i + 1;
            }
        }
        return new int[] {line, offset - lineStart + 1};
    }

    // ---- 标量的核心模式解析 ----

    private static final Pattern NULL = Pattern.compile("null|Null|NULL|~|");
    private static final Pattern BOOL = Pattern.compile("true|True|TRUE|false|False|FALSE");
    private static final Pattern INT = Pattern.compile("[-+]?[0-9]+|0o[0-7]+|0x[0-9a-fA-F]+");
    private static final Pattern FLOAT = Pattern.compile("[-+]?(\\.[0-9]+|[0-9]+(\\.[0-9]*)?)([eE][-+]?[0-9]+)?|[-+]?\\.(inf|Inf|INF)|\\.(nan|NaN|NAN)");

    private static boolean matches(Pattern pattern, String value) {
        return pattern.matcher(value).matches();
    }

    /** 按核心模式解析一个未写出类型的标量。 */
    static Object resolveScalar(String value) {
        if (matches(NULL, value)) return null;
        if (matches(BOOL, value)) return value.charAt(0) == 't';
        if (matches(INT, value)) return parseInteger(value);
        if (matches(FLOAT, value)) {
            String lower = value.toLowerCase();
            int sign = lower.startsWith("-") ? -1 : 1;
            if (lower.endsWith("inf")) return sign * Double.POSITIVE_INFINITY;
            if (lower.endsWith(".nan")) return Double.NaN;
            return Double.valueOf(value);
        }
        return value;
    }

    static Object parseInteger(String value) {
        boolean negative = value.startsWith("-");
        String digits = negative || value.startsWith("+") ? value.substring(1) : value;
        String text;
        int radix = 10;
        if (digits.startsWith("0x")) {
            text = digits.substring(2);
            radix = 16;
        } else if (digits.startsWith("0o")) {
            text = digits.substring(2);
            radix = 8;
        } else {
            text = digits;
        }
        BigInteger number = new BigInteger(text, radix);
        if (negative) number = number.negate();
        if (number.bitLength() < 32) return number.intValue();
        if (number.bitLength() < 64) return number.longValue();
        return number;
    }

    // ---- 语法树到数据 ----

    /** 把语法树转成数据：{@code !!js} 为 {@code __jsExpr} 对象，{@code !!raw} 为 {@code __rawValue} 对象。 */
    public static Object toJS(Node node) {
        if (node == null) return null;
        Tag tag = node.getTag();
        if (node instanceof ScalarNode) {
            String value = ((ScalarNode) node).getValue();
            if (JS.equals(tag)) return expr(value);
            if (RAW.equals(tag)) return raw(value);
            if (IMPLICIT.equals(tag) || Tag.STR.equals(tag)) return IMPLICIT.equals(tag) ? resolveScalar(value) : value;
            if (Tag.NULL.equals(tag)) return null;
            if (Tag.BOOL.equals(tag)) return "true".equals(value) || "True".equals(value) || "TRUE".equals(value);
            if (Tag.INT.equals(tag)) return parseInteger(value);
            if (Tag.FLOAT.equals(tag)) {
                String lower = value.toLowerCase();
                if (lower.endsWith("inf")) return value.startsWith("-") ? Double.NEGATIVE_INFINITY : Double.POSITIVE_INFINITY;
                if (lower.endsWith("nan")) return Double.NaN;
                return Double.valueOf(value);
            }
            throw unresolved(node);
        }
        Object result;
        if (node instanceof MappingNode) {
            Map<String, Object> map = new LinkedHashMap<>();
            for (NodeTuple tuple : ((MappingNode) node).getValue()) {
                map.put(keyOf(tuple.getKeyNode()), toJS(tuple.getValueNode()));
            }
            result = map;
        } else if (node instanceof SequenceNode) {
            List<Object> list = new ArrayList<>();
            for (Node item : ((SequenceNode) node).getValue()) list.add(toJS(item));
            result = list;
        } else {
            throw unresolved(node);
        }
        if (RAW.equals(tag)) return raw(result);
        if (!Tag.MAP.equals(tag) && !Tag.SEQ.equals(tag)) throw unresolved(node);
        return result;
    }

    private static Error unresolved(Node node) {
        String tag = node.getTag().getValue();
        String name = tag.startsWith(PREFIX) ? "!!" + tag.substring(PREFIX.length()) : "!" + tag;
        return new Error(list(new Issue("Unresolved tag: " + name, node.getStartMark().getIndex())));
    }

    private static String keyOf(Node key) {
        if (key instanceof ScalarNode) {
            Object value = toJS(key);
            return value == null ? "null" : value instanceof Double ? Double.toString((Double) value) : value instanceof Float ? Float.toString((Float) value) : String.valueOf(value);
        }
        return key.getClass().getSimpleName();
    }

    static Map<String, Object> expr(String source) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("__jsExpr", source);
        return out;
    }

    static Map<String, Object> raw(Object value) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("__rawValue", value);
        return out;
    }

    // ---- 定位 ----

    private static final class Walk {
        Node node;
        Integer anchor;
        boolean complete = true;
    }

    /**
     * 从根节点沿 {@code path} 走到一个值；只含 {@code __rawValue} 的映射（JSON 里写的 RawValue）被透明穿过。
     * {@code anchor} 为定位到的源码偏移：映射值定在键上，序列项与标量定在其本身。
     */
    private static Walk walk(Node document, List<Object> path) {
        Walk walk = new Walk();
        Node node = document;
        walk.node = node;
        walk.anchor = node == null ? null : node.getStartMark().getIndex();
        for (Object key : path) {
            node = walk.node;
            if (isRawWrapper(node) && !"__rawValue".equals(String.valueOf(key))) {
                node = ((MappingNode) node).getValue().get(0).getValueNode();
            }
            if (node instanceof MappingNode) {
                NodeTuple found = null;
                for (NodeTuple tuple : ((MappingNode) node).getValue()) {
                    if (keyOf(tuple.getKeyNode()).equals(String.valueOf(key))) {
                        found = tuple;
                        break;
                    }
                }
                if (found == null) {
                    walk.complete = false;
                    break;
                }
                walk.node = found.getValueNode();
                walk.anchor = found.getKeyNode().getStartMark().getIndex();
            } else if (node instanceof SequenceNode) {
                List<Node> items = ((SequenceNode) node).getValue();
                int index;
                try {
                    index = Integer.parseInt(String.valueOf(key));
                } catch (NumberFormatException error) {
                    walk.complete = false;
                    break;
                }
                if (index < 0 || index >= items.size()) {
                    walk.complete = false;
                    break;
                }
                walk.node = items.get(index);
                walk.anchor = walk.node.getStartMark().getIndex();
            } else {
                walk.complete = false;
                break;
            }
        }
        if (walk.node instanceof ScalarNode) walk.anchor = walk.node.getStartMark().getIndex();
        return walk;
    }

    // 只含 `__rawValue` 的映射，键不带标签的 JSON 写法
    private static boolean isRawWrapper(Node node) {
        if (!(node instanceof MappingNode)) return false;
        List<NodeTuple> items = ((MappingNode) node).getValue();
        if (items.size() != 1) return false;
        Node key = items.get(0).getKeyNode();
        return key instanceof ScalarNode && "__rawValue".equals(((ScalarNode) key).getValue());
    }

    /** {@code path} 处的值在源码中的起始偏移；路径不存在时为 {@code null}。 */
    public static Integer seek(Syntax syntax, List<Object> path) {
        Walk walk = walk(syntax.document, path);
        return walk.anchor;
    }

    private static boolean isBlank(char c) {
        return c == ' ' || c == '\t' || c == '\n' || c == '\r';
    }

    private static final String[][] ESCAPES = {
        {"0", "\0"}, {"a", "\u0007"}, {"b", "\b"}, {"t", "\t"}, {"\t", "\t"}, {"n", "\n"}, {"v", "\u000b"},
        {"f", "\f"}, {"r", "\r"}, {"e", "\u001b"}, {" ", " "}, {"\"", "\""}, {"/", "/"}, {"\\", "\\"},
        {"N", "\u0085"}, {"_", "\u00a0"}, {"L", "\u2028"}, {"P", "\u2029"},
    };

    private static int hexLength(char c) {
        return c == 'x' ? 2 : c == 'u' ? 4 : c == 'U' ? 8 : 0;
    }

    private static String decodeEscape(String content, int index, int length) {
        try {
            int code = Integer.parseInt(content.substring(index + 2, index + 2 + length), 16);
            return new String(Character.toChars(code));
        } catch (RuntimeException error) {
            return "";
        }
    }

    private static String escaped(char next) {
        for (String[] entry : ESCAPES) {
            if (entry[0].charAt(0) == next) return entry[1];
        }
        return "";
    }

    /** 标量源码中每个非空白字符的偏移。 */
    private static List<Integer> scanScalar(String content, ScalarNode node) {
        List<Integer> units = new ArrayList<>();
        int index = node.getStartMark().getIndex();
        int stop = node.getEndMark().getIndex();
        DumperOptions.ScalarStyle style = node.getScalarStyle();
        if (style == DumperOptions.ScalarStyle.LITERAL || style == DumperOptions.ScalarStyle.FOLDED) {
            index = content.indexOf('\n', index);
            if (index == -1) return units;
        } else if (style == DumperOptions.ScalarStyle.DOUBLE_QUOTED || style == DumperOptions.ScalarStyle.SINGLE_QUOTED) {
            index += 1;
            stop -= 1;
        }
        while (index < stop && index < content.length()) {
            char c = content.charAt(index);
            if (style == DumperOptions.ScalarStyle.DOUBLE_QUOTED && c == '\\') {
                char next = index + 1 < content.length() ? content.charAt(index + 1) : '\0';
                int length = hexLength(next);
                String decoded = length > 0 ? decodeEscape(content, index, length) : escaped(next);
                for (int i = 0; i < decoded.length(); i++) {
                    if (!isBlank(decoded.charAt(i))) units.add(index);
                }
                index += 2 + length;
            } else if (style == DumperOptions.ScalarStyle.SINGLE_QUOTED && c == '\'' && index + 1 < content.length() && content.charAt(index + 1) == '\'') {
                units.add(index);
                index += 2;
            } else {
                if (!isBlank(c)) units.add(index);
                index += 1;
            }
        }
        return units;
    }

    /**
     * 写在 {@code path} 处、值为 {@code expr} 的 JS 表达式的第 {@code offset} 个非空白字符在源码中的偏移。
     * 表达式不相符或偏移越界时返回标量的起始偏移。
     */
    public static Integer seekExpr(Syntax syntax, List<Object> path, String expr, int offset) {
        Walk walk = walk(syntax.document, path);
        if (!walk.complete) return null;
        Node node = walk.node;
        // JSON 没有标签，表达式是 `__jsExpr` 对象的值
        if (node instanceof MappingNode) {
            for (NodeTuple tuple : ((MappingNode) node).getValue()) {
                if (tuple.getKeyNode() instanceof ScalarNode && "__jsExpr".equals(((ScalarNode) tuple.getKeyNode()).getValue()) && tuple.getValueNode() instanceof ScalarNode) {
                    node = tuple.getValueNode();
                }
            }
        }
        if (!(node instanceof ScalarNode)) return null;
        ScalarNode scalar = (ScalarNode) node;
        String value;
        if (JS.equals(scalar.getTag())) {
            value = scalar.getValue();
        } else {
            Object resolved = toJS(scalar);
            if (!(resolved instanceof String)) return null;
            value = (String) resolved;
        }
        if (!value.equals(expr)) return null;
        int rank = 0;
        int total = 0;
        for (int i = 0; i < value.length(); i++) {
            if (isBlank(value.charAt(i))) continue;
            if (i < offset) rank += 1;
            total += 1;
        }
        List<Integer> units = scanScalar(syntax.content, scalar);
        if (units.size() != total || rank >= total) return scalar.getStartMark().getIndex();
        return units.get(rank);
    }

    // ---- 输出：移植自 yaml 库的 stringify（singleQuote: true，块风格）----

    static final int PLAIN = 0, QUOTE_SINGLE = 1, QUOTE_DOUBLE = 2, BLOCK_LITERAL = 3, BLOCK_FOLDED = 4;

    abstract static class OutNode {
        /** 非默认标签的输出形式，如 {@code !!js}；默认标签为 {@code null}。 */
        String tag;

        abstract boolean isCollection();
    }

    static final class OutScalar extends OutNode {
        String value;
        /** 数据生成的节点为 -1（未指定），由默认的 PLAIN 规则处理。 */
        int type = -1;
        /** 来自 JS 字符串而非语法树节点：输出前核对它不会被解析成其他类型。 */
        boolean actual;

        OutScalar(String value, boolean actual) {
            this.value = value;
            this.actual = actual;
        }

        boolean isCollection() {
            return false;
        }
    }

    static final class OutPair {
        OutNode key;
        OutNode value;
    }

    static final class OutCollection extends OutNode {
        final boolean seq;
        final List<OutPair> pairs = new ArrayList<>();
        final List<OutNode> items = new ArrayList<>();

        OutCollection(boolean seq) {
            this.seq = seq;
        }

        boolean isCollection() {
            return true;
        }

        int size() {
            return seq ? items.size() : pairs.size();
        }
    }

    static final class Ctx {
        static final String STEP = "  ";
        String indent = "";
        boolean implicitKey;
        boolean inFlow;
        boolean allNullValues;
        boolean forceBlockIndent;
        /** 未设置时为 -1。 */
        int indentAtStart = -1;
    }

    private static OutNode create(Object data) {
        if (data == null) return new OutScalar("null", false);
        if (data instanceof Boolean) return new OutScalar(data.toString(), false);
        if (data instanceof Double || data instanceof Float) return new OutScalar(jsNumber(((Number) data).doubleValue()), false);
        if (data instanceof Number) return new OutScalar(data.toString(), false);
        if (data instanceof String) return new OutScalar((String) data, true);
        if (Expression.isJsExpr(data)) {
            OutScalar scalar = new OutScalar(Expression.jsExpr(data), false);
            scalar.tag = "!!js";
            return scalar;
        }
        if (Expression.isRawValue(data)) {
            OutNode node = create(Expression.rawValue(data));
            node.tag = "!!raw";
            return node;
        }
        if (data instanceof Map) {
            OutCollection map = new OutCollection(false);
            for (Map.Entry<?, ?> entry : ((Map<?, ?>) data).entrySet()) {
                OutPair pair = new OutPair();
                pair.key = create(String.valueOf(entry.getKey()));
                pair.value = create(entry.getValue());
                map.pairs.add(pair);
            }
            return map;
        }
        if (data instanceof List) {
            OutCollection seq = new OutCollection(true);
            for (Object item : (List<?>) data) seq.items.add(create(item));
            return seq;
        }
        throw new IllegalArgumentException("cannot dump " + data.getClass().getName());
    }

    static String jsNumber(double number) {
        if (Double.isNaN(number)) return ".nan";
        if (Double.isInfinite(number)) return number < 0 ? "-.inf" : ".inf";
        if (number == Math.rint(number) && Math.abs(number) < 1e21) {
            java.math.BigDecimal decimal = new java.math.BigDecimal(number);
            return number == 0 && 1 / number < 0 ? "-0" : decimal.toPlainString();
        }
        String text = Double.toString(number);
        int e = text.indexOf('E');
        if (e < 0) return text;
        String mantissa = text.substring(0, e);
        if (mantissa.endsWith(".0")) mantissa = mantissa.substring(0, mantissa.length() - 2);
        int exponent = Integer.parseInt(text.substring(e + 1));
        if (exponent > -7 && exponent < 21) return new java.math.BigDecimal(text).toPlainString();
        return mantissa + "e" + (exponent < 0 ? "-" : "+") + Math.abs(exponent);
    }

    /** 输出一段数据，末尾带换行。 */
    public static String dump(Object data) {
        OutNode root = create(data);
        Ctx ctx = new Ctx();
        return stringify(root, ctx) + "\n";
    }

    private static String stringify(OutNode node, Ctx ctx) {
        String props = node.tag == null ? "" : node.tag;
        if (!props.isEmpty()) ctx.indentAtStart = (ctx.indentAtStart < 0 ? 0 : ctx.indentAtStart) + props.length() + 1;
        String str;
        if (node instanceof OutScalar) str = stringifyString((OutScalar) node, ctx);
        else str = stringifyCollection((OutCollection) node, ctx);
        if (props.isEmpty()) return str;
        boolean inline = node instanceof OutScalar || str.startsWith("{") || str.startsWith("[");
        return inline ? props + " " + str : props + "\n" + ctx.indent + str;
    }

    private static String stringifyCollection(OutCollection node, Ctx ctx) {
        String prefix = node.seq ? "- " : "";
        String empty = node.seq ? "[]" : "{}";
        String itemIndent = node.seq ? ctx.indent + Ctx.STEP : ctx.indent;
        Ctx itemCtx = copy(ctx);
        itemCtx.indent = itemIndent;
        List<String> lines = new ArrayList<>();
        for (int i = 0; i < node.size(); i++) {
            lines.add(prefix + (node.seq ? stringify(node.items.get(i), itemCtx) : stringifyPair(node.pairs.get(i), itemCtx)));
        }
        if (lines.isEmpty()) return empty;
        StringBuilder out = new StringBuilder(lines.get(0));
        for (int i = 1; i < lines.size(); i++) {
            out.append('\n');
            if (!lines.get(i).isEmpty()) out.append(ctx.indent).append(lines.get(i));
        }
        return out.toString();
    }

    private static Ctx copy(Ctx ctx) {
        Ctx out = new Ctx();
        out.indent = ctx.indent;
        out.implicitKey = ctx.implicitKey;
        out.inFlow = ctx.inFlow;
        out.allNullValues = ctx.allNullValues;
        out.forceBlockIndent = ctx.forceBlockIndent;
        out.indentAtStart = ctx.indentAtStart;
        return out;
    }

    private static String stringifyPair(OutPair pair, Ctx ctx) {
        boolean explicitKey = pair.key == null || pair.key.isCollection();
        Ctx keyCtx = copy(ctx);
        keyCtx.allNullValues = false;
        keyCtx.implicitKey = !explicitKey;
        keyCtx.indent = ctx.indent + Ctx.STEP;
        String str = stringify(pair.key, keyCtx);
        if (!explicitKey && !keyCtx.inFlow && str.length() > 1024) explicitKey = true;
        if (ctx.inFlow) {
            if (ctx.allNullValues || pair.value == null) return str;
        } else if (ctx.allNullValues || (pair.value == null && explicitKey)) {
            return "? " + str;
        }
        str = explicitKey ? "? " + str + "\n" + ctx.indent + ":" : str + ":";
        Ctx valueCtx = copy(ctx);
        valueCtx.indent = ctx.indent + Ctx.STEP;
        valueCtx.implicitKey = false;
        if (!explicitKey && pair.value instanceof OutScalar) valueCtx.indentAtStart = str.length() + 1;
        String value = stringify(pair.value, valueCtx);
        String ws = " ";
        if (!explicitKey && pair.value.isCollection()) {
            boolean hasNewline = value.indexOf('\n') >= 0;
            boolean flow = ctx.inFlow || ((OutCollection) pair.value).size() == 0;
            if (hasNewline || !flow) {
                // 锚点或标签独占一行时，键与它同行
                boolean hasPropsLine = false;
                char v0 = value.isEmpty() ? '\0' : value.charAt(0);
                int nl0 = value.indexOf('\n');
                if (hasNewline && (v0 == '&' || v0 == '!')) {
                    int sp0 = value.indexOf(' ');
                    if (v0 == '&' && sp0 != -1 && sp0 < nl0 && sp0 + 1 < value.length() && value.charAt(sp0 + 1) == '!') sp0 = value.indexOf(' ', sp0 + 1);
                    if (sp0 == -1 || nl0 < sp0) hasPropsLine = true;
                }
                if (!hasPropsLine) ws = "\n" + valueCtx.indent;
            }
        } else if (value.isEmpty() || value.charAt(0) == '\n') {
            ws = "";
        }
        return str + ws + value;
    }

    // ---- 标量 ----

    private static boolean matches(String regex, String text) {
        return Pattern.compile(regex).matcher(text).find();
    }

    private static String stringifyString(OutScalar item, Ctx ctx) {
        int type = item.type;
        if (type != QUOTE_DOUBLE && matches("[\\x00-\\x08\\x0b-\\x1f\\x7f-\\x9f]", item.value)) type = QUOTE_DOUBLE;
        switch (type) {
        case BLOCK_FOLDED:
        case BLOCK_LITERAL:
            return ctx.implicitKey || ctx.inFlow ? quotedString(item.value, ctx) : blockString(type, item.value, ctx);
        case QUOTE_DOUBLE:
            return doubleQuotedString(item.value, ctx);
        case QUOTE_SINGLE:
            return singleQuotedString(item.value, ctx);
        default:
            return plainString(item, ctx);
        }
    }

    private static boolean containsDocumentMarker(String str) {
        return matches("(?m)^(%|---|\\.\\.\\.)", str);
    }

    private static boolean lineLengthOverLimit(String str, int lineWidth, int indentLength) {
        if (lineWidth <= 0) return false;
        int limit = lineWidth - indentLength;
        if (str.length() <= limit) return false;
        int start = 0;
        for (int i = 0; i < str.length(); i++) {
            if (str.charAt(i) == '\n') {
                if (i - start > limit) return true;
                start = i + 1;
                if (str.length() - start <= limit) return false;
            }
        }
        return true;
    }

    private static final int LINE_WIDTH = 80, MIN_CONTENT_WIDTH = 20, DOUBLE_QUOTED_MIN_MULTI_LINE_LENGTH = 40;

    private static String indentOf(String indent, boolean block, Ctx ctx) {
        return block ? ctx.indent : "";
    }

    private static int indentAtStart(boolean block, Ctx ctx) {
        return block || ctx.indentAtStart < 0 ? 0 : ctx.indentAtStart;
    }

    private static boolean hasIndentAtStart(boolean block, Ctx ctx) {
        return !block && ctx.indentAtStart >= 0;
    }

    private static String doubleQuotedString(String value, Ctx ctx) {
        String json = Json.stringify(value);
        boolean implicitKey = ctx.implicitKey;
        String indent = ctx.indent.isEmpty() && containsDocumentMarker(value) ? "  " : ctx.indent;
        StringBuilder out = new StringBuilder();
        int start = 0;
        for (int i = 0; i < json.length(); i++) {
            char ch = json.charAt(i);
            if (ch == ' ' && i + 2 < json.length() && json.charAt(i + 1) == '\\' && json.charAt(i + 2) == 'n') {
                out.append(json, start, i).append("\\ ");
                i += 1;
                start = i;
                ch = '\\';
            }
            if (ch == '\\') {
                char next = i + 1 < json.length() ? json.charAt(i + 1) : '\0';
                if (next == 'u') {
                    out.append(json, start, i);
                    String code = json.substring(i + 2, i + 6);
                    switch (code) {
                    case "0000": out.append("\\0"); break;
                    case "0007": out.append("\\a"); break;
                    case "000b": out.append("\\v"); break;
                    case "001b": out.append("\\e"); break;
                    case "0085": out.append("\\N"); break;
                    case "00a0": out.append("\\_"); break;
                    case "2028": out.append("\\L"); break;
                    case "2029": out.append("\\P"); break;
                    default:
                        if (code.startsWith("00")) out.append("\\x").append(code.substring(2));
                        else out.append(json, i, i + 6);
                    }
                    i += 5;
                    start = i + 1;
                } else if (next == 'n') {
                    if (implicitKey || (i + 2 < json.length() && json.charAt(i + 2) == '"') || json.length() < DOUBLE_QUOTED_MIN_MULTI_LINE_LENGTH) {
                        i += 1;
                    } else {
                        out.append(json, start, i).append("\n\n");
                        while (i + 4 < json.length() && json.charAt(i + 2) == '\\' && json.charAt(i + 3) == 'n' && json.charAt(i + 4) != '"') {
                            out.append('\n');
                            i += 2;
                        }
                        out.append(indent);
                        if (i + 2 < json.length() && json.charAt(i + 2) == ' ') out.append('\\');
                        i += 1;
                        start = i + 1;
                    }
                } else {
                    i += 1;
                }
            }
        }
        if (start > 0) out.append(json, start, json.length());
        else out.append(json);
        return implicitKey ? out.toString() : foldFlowLines(out.toString(), indent, FOLD_QUOTED, 0, ctx);
    }

    private static String singleQuotedString(String value, Ctx ctx) {
        if ((ctx.implicitKey && value.indexOf('\n') >= 0) || matches("[ \\t]\\n|\\n[ \\t]", value)) return doubleQuotedString(value, ctx);
        String indent = ctx.indent.isEmpty() && containsDocumentMarker(value) ? "  " : ctx.indent;
        StringBuilder quoted = new StringBuilder("'");
        int index = 0;
        while (index < value.length()) {
            char c = value.charAt(index);
            if (c == '\'') {
                quoted.append("''");
                index += 1;
            } else if (c == '\n') {
                int end = index;
                while (end < value.length() && value.charAt(end) == '\n') end += 1;
                quoted.append(value, index, end).append('\n').append(indent);
                index = end;
            } else {
                quoted.append(c);
                index += 1;
            }
        }
        quoted.append('\'');
        return ctx.implicitKey ? quoted.toString() : foldFlowLines(quoted.toString(), indent, FOLD_FLOW, 0, ctx);
    }

    private static String quotedString(String value, Ctx ctx) {
        boolean hasDouble = value.indexOf('"') >= 0;
        boolean hasSingle = value.indexOf('\'') >= 0;
        boolean single = hasDouble && !hasSingle ? true : hasSingle && !hasDouble ? false : true;
        return single ? singleQuotedString(value, ctx) : doubleQuotedString(value, ctx);
    }

    private static String blockString(int type, String value, Ctx ctx) {
        // 行尾空白与仅含空白的字符串不能用块表示
        if (matches("\\n[\\t ]+$", value)) return quotedString(value, ctx);
        String indent = ctx.indent.isEmpty() && (ctx.forceBlockIndent || containsDocumentMarker(value)) ? "  " : ctx.indent;
        boolean literal = type == BLOCK_LITERAL ? true : type == BLOCK_FOLDED ? false : !lineLengthOverLimit(value, LINE_WIDTH, indent.length());
        if (value.isEmpty()) return literal ? "|\n" : ">\n";
        int endStart = value.length();
        while (endStart > 0) {
            char ch = value.charAt(endStart - 1);
            if (ch != '\n' && ch != '\t' && ch != ' ') break;
            endStart -= 1;
        }
        String end = value.substring(endStart);
        int endNl = end.indexOf('\n');
        String chomp;
        if (endNl < 0) chomp = "-";
        else if (value.equals(end) || endNl != end.length() - 1) chomp = "+";
        else chomp = "";
        if (!end.isEmpty()) {
            value = value.substring(0, value.length() - end.length());
            if (end.charAt(end.length() - 1) == '\n') end = end.substring(0, end.length() - 1);
            end = blockEndNewlines(end, indent);
        }
        boolean startWithSpace = false;
        int startEnd = 0;
        int startNl = -1;
        for (; startEnd < value.length(); startEnd++) {
            char ch = value.charAt(startEnd);
            if (ch == ' ') startWithSpace = true;
            else if (ch == '\n') startNl = startEnd;
            else break;
        }
        String start = value.substring(0, startNl < startEnd ? startNl + 1 : startEnd);
        if (!start.isEmpty()) {
            value = value.substring(start.length());
            start = newlineRuns(start, indent);
        }
        String header = (startWithSpace ? indent.isEmpty() ? "1" : "2" : "") + chomp;
        if (!literal) {
            String folded = foldBlock(value);
            folded = newlineRuns(folded, indent);
            String body = foldFlowLines(start + folded + end, indent, FOLD_BLOCK, indent.length(), ctx);
            return ">" + header + "\n" + indent + body;
        }
        value = newlineRuns(value, indent);
        return "|" + header + "\n" + indent + start + value + end;
    }

    // 每个连续换行后补一个缩进（对应 blockEndNewlines 的替换）
    // 对应 blockEndNewlines 正则：后面还有内容的换行段才补缩进
    private static String blockEndNewlines(String end, String indent) {
        StringBuilder out = new StringBuilder();
        int index = 0;
        while (index < end.length()) {
            if (end.charAt(index) == '\n') {
                int stop = index;
                while (stop < end.length() && end.charAt(stop) == '\n') stop += 1;
                out.append(end, index, stop);
                if (stop < end.length()) out.append(indent);
                index = stop;
            } else {
                out.append(end.charAt(index));
                index += 1;
            }
        }
        return out.toString();
    }

    /** 每段连续的换行之后插入 {@code insert}（对应 {@code value.replace(/\n+/g, "$&" + insert)}）。 */
    private static String newlineRuns(String value, String insert) {
        StringBuilder out = new StringBuilder();
        int index = 0;
        while (index < value.length()) {
            if (value.charAt(index) == '\n') {
                int end = index;
                while (end < value.length() && value.charAt(end) == '\n') end += 1;
                out.append(value, index, end).append(insert);
                index = end;
            } else {
                out.append(value.charAt(index));
                index += 1;
            }
        }
        return out.toString();
    }

    // 文档字符串里 \n+ 之间插入换行并保留更缩进的行不折叠
    private static String foldBlock(String value) {
        String text = value.replace("\n+", "$0\n").replace("(?m)(^|\\n)([\\t ].*)", "$1$2");
        return text;
    }

    private static String plainString(OutScalar item, Ctx ctx) {
        String value = item.value;
        if ((ctx.implicitKey && value.indexOf('\n') >= 0) || (ctx.inFlow && matches("[[\\]{},]", value))) return quotedString(value, ctx);
        if (matches("^[\\n\\t ,\\[\\]{}#&*!|>'\"%@`]|^[?-]$|^[?-][ \\t]|[\\n:][ \\t]|[ \\t]\\n|[\\n\\t ]#|[\\n\\t :]$", value)) {
            return ctx.implicitKey || ctx.inFlow || value.indexOf('\n') < 0 ? quotedString(value, ctx) : blockString(item.type, value, ctx);
        }
        if (!ctx.implicitKey && !ctx.inFlow && item.type != PLAIN && value.indexOf('\n') >= 0) return blockString(item.type, value, ctx);
        if (containsDocumentMarker(value)) {
            if (ctx.indent.isEmpty()) {
                ctx.forceBlockIndent = true;
                return blockString(item.type, value, ctx);
            } else if (ctx.implicitKey && ctx.indent.equals(Ctx.STEP)) {
                return quotedString(value, ctx);
            }
        }
        String str = value.replace("\n", "\n" + ctx.indent);
        if (item.actual) {
            Object resolved = resolveScalar(str);
            if (!(resolved instanceof String) || !resolved.equals(str)) return quotedString(value, ctx);
        }
        return ctx.implicitKey ? str : foldFlowLines(str, ctx.indent, FOLD_FLOW, 0, ctx);
    }

    // ---- 折行 ----

    static final String FOLD_FLOW = "flow", FOLD_BLOCK = "block", FOLD_QUOTED = "quoted";

    private static int consumeMoreIndentedLines(String text, int i, int indent) {
        int end = i;
        int start = i + 1;
        char ch = start < text.length() ? text.charAt(start) : '\0';
        while (ch == ' ' || ch == '\t') {
            if (i < start + indent) {
                ch = ++i < text.length() ? text.charAt(i) : '\0';
            } else {
                do {
                    ch = ++i < text.length() ? text.charAt(i) : '\0';
                } while (ch != '\0' && ch != '\n');
                end = i;
                start = i + 1;
                ch = start < text.length() ? text.charAt(start) : '\0';
            }
        }
        return end;
    }

    private static String foldFlowLines(String text, String indent, String mode, int blockIndentAtStart, Ctx ctx) {
        int minContentWidth = MIN_CONTENT_WIDTH;
        int endStep = Math.max(1 + minContentWidth, 1 + LINE_WIDTH - indent.length());
        if (text.length() <= endStep) return text;
        List<Integer> folds = new ArrayList<>();
        java.util.Set<Integer> escapedFolds = new java.util.HashSet<>();
        int end = LINE_WIDTH - indent.length();
        if (hasIndentAtStart(!mode.equals(FOLD_BLOCK), ctx)) {
            int indentAtStart = indentAtStart(!mode.equals(FOLD_BLOCK), ctx);
            if (indentAtStart > LINE_WIDTH - Math.max(2, minContentWidth)) folds.add(0);
            else end = LINE_WIDTH - indentAtStart;
        }
        Integer split = null;
        char prev = '\0';
        boolean overflow = false;
        int i = -1;
        int escStart = -1;
        int escEnd = -1;
        if (mode.equals(FOLD_BLOCK)) {
            i = consumeMoreIndentedLines(text, i, indent.length());
            if (i != -1) end = i + endStep;
        }
        while (++i < text.length()) {
            char ch = text.charAt(i);
            if (mode.equals(FOLD_QUOTED) && ch == '\\') {
                escStart = i;
                char next = i + 1 < text.length() ? text.charAt(i + 1) : '\0';
                if (next == 'x') i += 3;
                else if (next == 'u') i += 5;
                else if (next == 'U') i += 9;
                else i += 1;
                escEnd = i;
            }
            if (ch == '\n') {
                if (mode.equals(FOLD_BLOCK)) i = consumeMoreIndentedLines(text, i, indent.length());
                end = i + indent.length() + endStep;
                split = null;
            } else {
                if (ch == ' ' && prev != '\0' && prev != ' ' && prev != '\n' && prev != '\t') {
                    char next = i + 1 < text.length() ? text.charAt(i + 1) : '\0';
                    if (next != '\0' && next != ' ' && next != '\n' && next != '\t') split = i;
                }
                if (i >= end) {
                    if (split != null) {
                        folds.add(split);
                        end = split + endStep;
                        split = null;
                    } else if (mode.equals(FOLD_QUOTED)) {
                        while (prev == ' ' || prev == '\t') {
                            prev = ch;
                            i += 1;
                            ch = i < text.length() ? text.charAt(i) : '\0';
                            overflow = true;
                            if (i >= text.length()) break;
                        }
                        int j = i > escEnd + 1 ? i - 2 : escStart - 1;
                        if (escapedFolds.contains(j)) return text;
                        folds.add(j);
                        escapedFolds.add(j);
                        end = j + endStep;
                        split = null;
                    } else {
                        overflow = true;
                    }
                }
            }
            prev = ch;
        }
        if (folds.isEmpty()) return text;
        StringBuilder res = new StringBuilder(text.substring(0, folds.get(0)));
        for (int k = 0; k < folds.size(); k++) {
            int fold = folds.get(k);
            int stop = k + 1 < folds.size() ? folds.get(k + 1) : text.length();
            if (fold == 0) {
                res = new StringBuilder("\n").append(indent).append(text, 0, stop);
            } else {
                if (mode.equals(FOLD_QUOTED) && escapedFolds.contains(fold)) res.append(text.charAt(fold)).append('\\');
                res.append('\n').append(indent).append(text, fold + 1, stop);
            }
        }
        return res.toString();
    }
}
