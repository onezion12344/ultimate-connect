package ai.onezion.phoneclip;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Pure-Java reader for the {@code verbose_json} transcription response.
 *
 * Anthropic-style providers answer with
 * {@code {"text":"…","segments":[{"start":0.0,"end":1.25,"text":"…"},…]}}
 * where start/end are seconds relative to the uploaded chunk. This class
 * parses that shape (no org.json, no android.*), keeping the sentence-level
 * pieces, and maps them onto absolute source timestamps for a chunk.
 *
 * When a provider omits {@code segments} (or returns none with text), the
 * caller falls back to the top-level {@code text} as one piece covering the
 * whole chunk. Malformed JSON is rejected with IllegalArgumentException; the
 * job treats that as a permanent segment failure.
 */
final class VerboseJson {
    private VerboseJson() {}

    /** One provider segment: seconds relative to the chunk. */
    static final class Sub {
        final double startSec;
        final double endSec;
        final String text;

        Sub(double startSec, double endSec, String text) {
            this.startSec = startSec;
            this.endSec = endSec;
            this.text = text;
        }
    }

    static final class Result {
        final String text;
        final List<Sub> segments;

        Result(String text, List<Sub> segments) {
            this.text = text == null ? "" : text;
            this.segments = segments == null
                    ? Collections.emptyList() : Collections.unmodifiableList(segments);
        }
    }

    static Result parse(String json) {
        final Object root;
        try {
            root = new Parser(json).parseDocument();
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("invalid verbose_json", e);
        }
        if (!(root instanceof Map)) {
            throw new IllegalArgumentException("verbose_json root is not an object");
        }
        Map<?, ?> obj = (Map<?, ?>) root;
        String text = obj.get("text") instanceof String ? (String) obj.get("text") : "";
        List<Sub> segments = new ArrayList<>();
        Object raw = obj.get("segments");
        if (raw instanceof List) {
            for (Object item : (List<?>) raw) {
                if (!(item instanceof Map)) continue;
                Map<?, ?> m = (Map<?, ?>) item;
                String t = m.get("text") instanceof String
                        ? ((String) m.get("text")).trim() : "";
                if (t.isEmpty()) continue;
                double start = number(m.get("start"), 0);
                double end = number(m.get("end"), start);
                segments.add(new Sub(start, end, t));
            }
        }
        return new Result(text, segments);
    }

    /**
     * Sentence-level pieces on the source timeline. Provider seconds are
     * offset by the chunk start and clamped to the chunk; a missing/empty
     * segment list becomes one piece spanning the chunk with the top-level text.
     */
    static List<TranscriptFormat.Sub> subSegments(Result result,
                                                  long chunkStartMs, long chunkEndMs) {
        List<TranscriptFormat.Sub> out = new ArrayList<>();
        if (result == null) return out;
        long lo = Math.min(chunkStartMs, chunkEndMs);
        long hi = Math.max(chunkStartMs, chunkEndMs);
        if (!result.segments.isEmpty()) {
            for (Sub s : result.segments) {
                long start = clamp(chunkStartMs + Math.round(s.startSec * 1000.0), lo, hi);
                long end = clamp(chunkStartMs + Math.round(s.endSec * 1000.0), lo, hi);
                if (end <= start) {
                    if (start >= hi) continue;
                    end = Math.min(hi, start + 1);
                }
                if (s.text == null || s.text.isEmpty()) continue;
                out.add(new TranscriptFormat.Sub(start, end, s.text));
            }
        }
        if (out.isEmpty() && result.text != null && !result.text.trim().isEmpty()) {
            out.add(new TranscriptFormat.Sub(lo, hi, result.text.trim()));
        }
        return out;
    }

    private static long clamp(long v, long lo, long hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    private static double number(Object o, double fallback) {
        return o instanceof Number ? ((Number) o).doubleValue() : fallback;
    }

    /**
     * Minimal recursive-descent JSON reader. Only used here, so it produces
     * plain Map/List/String/Double/Boolean/null and rejects anything the
     * object above does not need (no duplicate-key policy, no comments).
     */
    private static final class Parser {
        private static final int MAX_DEPTH = 64;
        private final String s;
        private int i;
        private int depth;

        Parser(String json) {
            this.s = json == null ? "" : json;
        }

        Object parseDocument() {
            skipWs();
            Object value = parseValue();
            skipWs();
            if (i != s.length()) throw err("trailing data");
            return value;
        }

        private Object parseValue() {
            if (++depth > MAX_DEPTH) throw err("nesting too deep");
            try {
                skipWs();
                if (i >= s.length()) throw err("unexpected end");
                char c = s.charAt(i);
                switch (c) {
                    case '{': return parseObject();
                    case '[': return parseArray();
                    case '"': return parseString();
                    case 't': expect("true"); return Boolean.TRUE;
                    case 'f': expect("false"); return Boolean.FALSE;
                    case 'n': expect("null"); return null;
                    default:
                        if (c == '-' || (c >= '0' && c <= '9')) return parseNumber();
                        throw err("unexpected character");
                }
            } finally {
                depth--;
            }
        }

        private Map<String, Object> parseObject() {
            i++; // {
            Map<String, Object> map = new LinkedHashMap<>();
            skipWs();
            if (peek() == '}') { i++; return map; }
            while (true) {
                skipWs();
                if (peek() != '"') throw err("expected object key");
                String key = parseString();
                skipWs();
                if (peek() != ':') throw err("expected colon");
                i++;
                map.put(key, parseValue());
                skipWs();
                char c = next();
                if (c == '}') return map;
                if (c != ',') throw err("expected comma or }");
            }
        }

        private List<Object> parseArray() {
            i++; // [
            List<Object> list = new ArrayList<>();
            skipWs();
            if (peek() == ']') { i++; return list; }
            while (true) {
                list.add(parseValue());
                skipWs();
                char c = next();
                if (c == ']') return list;
                if (c != ',') throw err("expected comma or ]");
            }
        }

        private String parseString() {
            if (next() != '"') throw err("expected string");
            StringBuilder b = new StringBuilder();
            while (true) {
                if (i >= s.length()) throw err("unterminated string");
                char c = s.charAt(i++);
                if (c == '"') return b.toString();
                if (c != '\\') {
                    if (c < 0x20) throw err("control character in string");
                    b.append(c);
                    continue;
                }
                if (i >= s.length()) throw err("unterminated escape");
                char e = s.charAt(i++);
                switch (e) {
                    case '"': b.append('"'); break;
                    case '\\': b.append('\\'); break;
                    case '/': b.append('/'); break;
                    case 'b': b.append('\b'); break;
                    case 'f': b.append('\f'); break;
                    case 'n': b.append('\n'); break;
                    case 'r': b.append('\r'); break;
                    case 't': b.append('\t'); break;
                    case 'u': b.append(parseUnicode()); break;
                    default: throw err("bad escape");
                }
            }
        }

        private char parseUnicode() {
            if (i + 4 > s.length()) throw err("bad unicode escape");
            int cp = 0;
            for (int k = 0; k < 4; k++) {
                int digit = Character.digit(s.charAt(i++), 16);
                if (digit < 0) throw err("bad unicode escape");
                cp = cp * 16 + digit;
            }
            return (char) cp;
        }

        private Double parseNumber() {
            int start = i;
            if (peek() == '-') i++;
            if (i >= s.length() || !isDigit(s.charAt(i))) throw err("bad number");
            while (i < s.length() && isDigit(s.charAt(i))) i++;
            if (i < s.length() && s.charAt(i) == '.') {
                i++;
                if (i >= s.length() || !isDigit(s.charAt(i))) throw err("bad number");
                while (i < s.length() && isDigit(s.charAt(i))) i++;
            }
            if (i < s.length() && (s.charAt(i) == 'e' || s.charAt(i) == 'E')) {
                i++;
                if (i < s.length() && (s.charAt(i) == '+' || s.charAt(i) == '-')) i++;
                if (i >= s.length() || !isDigit(s.charAt(i))) throw err("bad number");
                while (i < s.length() && isDigit(s.charAt(i))) i++;
            }
            return Double.valueOf(s.substring(start, i));
        }

        private static boolean isDigit(char c) {
            return c >= '0' && c <= '9';
        }

        private void expect(String word) {
            if (!s.startsWith(word, i)) throw err("expected " + word);
            i += word.length();
        }

        private void skipWs() {
            while (i < s.length()) {
                char c = s.charAt(i);
                if (c == ' ' || c == '\t' || c == '\n' || c == '\r') i++;
                else return;
            }
        }

        private char peek() {
            if (i >= s.length()) throw err("unexpected end");
            return s.charAt(i);
        }

        private char next() {
            if (i >= s.length()) throw err("unexpected end");
            return s.charAt(i++);
        }

        private IllegalArgumentException err(String message) {
            return new IllegalArgumentException(message + " at " + i);
        }
    }
}
