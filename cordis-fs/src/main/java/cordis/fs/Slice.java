package cordis.fs;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

/** 读取范围的合并与解析，以及对内容流应用范围，移植自 slice.ts。 */
public final class Slice {
    private Slice() {}

    /** 一个读取范围：{@code start} 与 {@code end} 为 {@code null} 时省略；负数从末尾算起。 */
    public static final class Range {
        public final Long start;
        public final Long end;

        public static final Range WHOLE = new Range(null, null);

        public Range(Long start, Long end) {
            this.start = start;
            this.end = end;
        }

        /** 只有真值的 {@code start} 与给定的 {@code end} 被设置。 */
        public static Range of(Long start, Long end) {
            return new Range(start != null && start != 0 ? start : null, end);
        }

        public boolean isWhole() {
            return start == null && end == null;
        }

        @Override
        public boolean equals(Object o) {
            if (!(o instanceof Range)) return false;
            Range r = (Range) o;
            return (start == null ? r.start == null : start.equals(r.start)) && (end == null ? r.end == null : end.equals(r.end));
        }

        @Override
        public int hashCode() {
            return (start == null ? 0 : start.hashCode()) * 31 + (end == null ? 0 : end.hashCode());
        }

        @Override
        public String toString() {
            return "{" + (start == null ? "" : "start: " + start) + (end == null ? "" : (start == null ? "" : ", ") + "end: " + end) + "}";
        }
    }

    public static final double MAX_SAFE = 9007199254740991.0;

    /** 范围最多交付的字节数。 */
    public static double maxLength(Range range) {
        long start = range.start == null ? 0 : range.start;
        Long end = range.end;
        if (end == null) return start < 0 ? -start : Double.POSITIVE_INFINITY;
        if (start >= 0) return end < 0 ? Double.POSITIVE_INFINITY : Math.max(0, end - start);
        return end < 0 ? Math.max(0, end - start) : Math.min(-start, end);
    }

    /** 把 {@code [start, end)} 并入 {@code first}；无法合并时返回 {@code null}。 */
    public static Range merge(Range first, long start, Long end) {
        long from = first.start == null ? 0 : first.start;
        Long to = first.end;
        if (from >= 0 && start >= 0) {
            if ((to == null ? 0 : to) >= 0 && (end == null ? 0 : end) >= 0) {
                long limit = to == null ? (long) MAX_SAFE : to;
                return Range.of(Math.min(from + start, limit), end == null ? to : Long.valueOf(Math.min(from + end, limit)));
            }
            if ((to == null ? 0 : to) <= 0 && (end == null ? 0 : end) <= 0) {
                long suffix = (to == null ? 0 : to) + (end == null ? 0 : end);
                return Range.of(Math.min(from + start, (long) MAX_SAFE), Math.max(suffix, -(long) MAX_SAFE));
            }
        } else if (from < 0 && start < 0 && to == null && end == null) {
            return Range.of(Math.max(from, start), null);
        }
        return null;
    }

    /** 把一个范围追加到链上，返回新的链。 */
    public static List<Range> appendSlice(List<Range> slices, Long start, Long end) {
        if (start == null && end == null) return slices;
        Range next = Range.of(start, end);
        Range last = slices.isEmpty() ? null : slices.get(slices.size() - 1);
        double available = last == null ? Double.POSITIVE_INFINITY : maxLength(last);
        if (maxLength(next) == 0 || available == 0 || (start != null && start >= available)) {
            List<Range> out = new ArrayList<>();
            out.add(new Range(null, 0L));
            return out;
        }
        Range merged = last != null && start != null ? merge(last, start, end) : null;
        List<Range> out = new ArrayList<>(slices);
        if (merged != null) {
            out.remove(out.size() - 1);
            out.add(merged);
        } else {
            out.add(next);
        }
        return out;
    }

    static long offset(long index, long size) {
        return index < 0 ? Math.max(0, size + index) : Math.min(index, size);
    }

    /** 把链解析为相对 {@code size} 的一个范围。 */
    public static Range resolveSlices(List<Range> slices, long size) {
        long start = 0;
        long length = size;
        for (Range slice : slices) {
            long from = offset(slice.start == null ? 0 : slice.start, length);
            long to = offset(slice.end == null ? length : slice.end, length);
            start += from;
            length = Math.max(0, to - from);
        }
        return new Range(start, start + length);
    }

    /** 对流应用范围链。 */
    public static InputStream apply(InputStream stream, List<Range> rest) throws IOException {
        for (Range range : rest) stream = sliceStream(stream, range.start == null ? 0 : range.start, range.end);
        return stream;
    }

    /**
     * 交付 {@code source} 在 {@code [start, end)} 中的字节；{@code end} 为 {@code null} 时到末尾，
     * 负数从末尾算起。
     */
    public static InputStream sliceStream(InputStream source, long start, Long end) throws IOException {
        if (start >= 0 && (end == null || end >= 0)) {
            // 已知的偏移：跳过前缀，再限制长度
            final long remaining0 = end == null ? -1 : Math.max(0, end - start);
            return new InputStream() {
                long skipped = start;
                long remaining = remaining0;

                @Override
                public int read() throws IOException {
                    byte[] one = new byte[1];
                    int n = read(one, 0, 1);
                    return n < 0 ? -1 : one[0] & 0xff;
                }

                @Override
                public int read(byte[] b, int off, int len) throws IOException {
                    if (remaining == 0) return -1;
                    while (skipped > 0) {
                        long n = source.skip(skipped);
                        if (n > 0) {
                            skipped -= n;
                            continue;
                        }
                        int m = source.read();
                        if (m < 0) return -1;
                        skipped--;
                    }
                    int limit = remaining < 0 || remaining > len ? len : (int) remaining;
                    int n = source.read(b, off, limit);
                    if (n > 0 && remaining > 0) remaining -= n;
                    return n;
                }

                @Override
                public void close() throws IOException {
                    source.close();
                }
            };
        }
        // 相对末尾的范围需要先知道长度：读完整个流再截取
        return new InputStream() {
            byte[] buffer;
            int position = 0;

            private void load() throws IOException {
                if (buffer != null) return;
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] chunk = new byte[8192];
                int n;
                while ((n = source.read(chunk)) >= 0) out.write(chunk, 0, n);
                byte[] all = out.toByteArray();
                long total = all.length;
                long from = start < 0 ? Math.max(0, total + start) : Math.min(start, total);
                long to = end == null ? total : end < 0 ? Math.max(0, total + end) : Math.min(end, total);
                if (to < from) to = from;
                buffer = java.util.Arrays.copyOfRange(all, (int) from, (int) to);
            }

            @Override
            public int read() throws IOException {
                load();
                return position >= buffer.length ? -1 : buffer[position++] & 0xff;
            }

            @Override
            public int read(byte[] b, int off, int len) throws IOException {
                load();
                if (position >= buffer.length) return -1;
                int n = Math.min(len, buffer.length - position);
                System.arraycopy(buffer, position, b, off, n);
                position += n;
                return n;
            }

            @Override
            public void close() throws IOException {
                source.close();
            }
        };
    }
}
