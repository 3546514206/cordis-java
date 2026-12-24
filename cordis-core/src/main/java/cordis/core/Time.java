package cordis.core;

import java.util.Calendar;
import java.util.Date;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * cosmokit 的 {@code Time} 命名空间：时长单位、时长解析与格式化、时间模板。
 */
public final class Time {
    public static final long millisecond = 1;
    public static final long second = 1000;
    public static final long minute = second * 60;
    public static final long hour = minute * 60;
    public static final long day = hour * 24;
    public static final long week = day * 7;

    private static final Pattern NUMERIC = Pattern.compile("\\d+(?:\\.\\d+)?");
    private static final Pattern TIME = Pattern.compile(
            "^(" + NUMERIC + "w(?:eek(?:s)?)?)?(" + NUMERIC + "d(?:ay(?:s)?)?)?("
                    + NUMERIC + "h(?:our(?:s)?)?)?(" + NUMERIC + "m(?:in(?:ute)?(?:s)?)?)?("
                    + NUMERIC + "s(?:ec(?:ond)?(?:s)?)?)?$");

    private Time() {}

    /** 把 {@code "1d2h3m"} 这样的写法解析成毫秒；无法解析时为 {@code 0}。 */
    public static long parseTime(String source) {
        Matcher m = TIME.matcher(source);
        if (!m.matches()) return 0;
        long total = 0;
        long[] units = {week, day, hour, minute, second};
        for (int i = 0; i < units.length; i++) {
            String group = m.group(2 + i);
            if (group != null) {
                Matcher n = NUMERIC.matcher(group);
                if (n.find()) total += (long) (Double.parseDouble(n.group()) * units[i]);
            }
        }
        return total;
    }

    /** 把时长格式化成最大的适用单位（{@code "1d"}、{@code "3h"}、{@code "2m"}、{@code "5s"}、{@code "120ms"}）。 */
    public static String format(long ms) {
        long abs = Math.abs(ms);
        if (abs >= day - hour / 2) return Math.round((double) ms / day) + "d";
        if (abs >= hour - minute / 2) return Math.round((double) ms / hour) + "h";
        if (abs >= minute - second / 2) return Math.round((double) ms / minute) + "m";
        if (abs >= second) return Math.round((double) ms / second) + "s";
        return ms + "ms";
    }

    /** 把非负整数左侧补零到 {@code length} 位（默认 2 位）。 */
    public static String toDigits(long source, int length) {
        String digits = Long.toString(source);
        StringBuilder out = new StringBuilder();
        for (int i = digits.length(); i < length; i++) out.append('0');
        return out.append(digits).toString();
    }

    public static String toDigits(long source) {
        return toDigits(source, 2);
    }

    /**
     * 用 {@code time} 填充时间模板：{@code yyyy} {@code yy} {@code MM} {@code dd} {@code hh} {@code mm} {@code ss} {@code SSS}。
     *
     * @return {@code template} 中不含占位符时原样返回
     */
    public static String template(String template, Date time) {
        Calendar c = Calendar.getInstance();
        c.setTime(time);
        String year = Integer.toString(c.get(Calendar.YEAR));
        return template.replace("yyyy", year).replace("yy", year.substring(Math.max(0, year.length() - 2)))
                .replace("MM", toDigits(c.get(Calendar.MONTH) + 1, 2))
                .replace("dd", toDigits(c.get(Calendar.DAY_OF_MONTH), 2))
                .replace("hh", toDigits(c.get(Calendar.HOUR_OF_DAY), 2))
                .replace("mm", toDigits(c.get(Calendar.MINUTE), 2))
                .replace("ss", toDigits(c.get(Calendar.SECOND), 2))
                .replace("SSS", toDigits(c.get(Calendar.MILLISECOND), 3));
    }

    /** 用当前时间填充时间模板。 */
    public static String template(String template) {
        return template(template, new Date());
    }
}
