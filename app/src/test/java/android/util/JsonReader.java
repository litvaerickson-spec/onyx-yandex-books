package android.util;

import java.io.Closeable;
import java.io.IOException;
import java.io.Reader;
import java.util.ArrayDeque;
import java.util.Deque;

/**
 * Pure-JVM RFC-8259 streaming JsonReader shim for Gradle JUnit MockWebServer tests.
 */
public class JsonReader implements Closeable {

    private enum Scope {
        EMPTY_DOCUMENT,
        EMPTY_OBJECT,
        NONEMPTY_OBJECT,
        DANGLING_NAME,
        EMPTY_ARRAY,
        NONEMPTY_ARRAY,
        CLOSED
    }

    private final Reader in;
    private final Deque<Scope> stack = new ArrayDeque<>();
    private int pushed = -2;
    private boolean lenient = false;
    private JsonToken peeked = null;
    private String peekedValue = null;

    public JsonReader(Reader in) {
        if (in == null) throw new NullPointerException("in == null");
        this.in = in;
        stack.push(Scope.EMPTY_DOCUMENT);
    }

    public void setLenient(boolean lenient) {
        this.lenient = lenient;
    }

    public boolean isLenient() {
        return lenient;
    }

    private int readChar() throws IOException {
        if (pushed != -2) {
            int c = pushed;
            pushed = -2;
            return c;
        }
        return in.read();
    }

    private void unreadChar(int c) {
        this.pushed = c;
    }

    private int nextNonWhitespace() throws IOException {
        while (true) {
            int c = readChar();
            if (c == -1) return -1;
            if (c == ' ' || c == '\t' || c == '\n' || c == '\r') continue;
            return c;
        }
    }

    public JsonToken peek() throws IOException {
        if (peeked != null) return peeked;
        Scope top = stack.peek();
        if (top == Scope.CLOSED) throw new IllegalStateException("JsonReader is closed");

        if (top == Scope.EMPTY_ARRAY) {
            int c = nextNonWhitespace();
            if (c == ']') {
                peeked = JsonToken.END_ARRAY;
                return peeked;
            }
            unreadChar(c);
            stack.pop();
            stack.push(Scope.NONEMPTY_ARRAY);
            return peekValue();
        } else if (top == Scope.NONEMPTY_ARRAY) {
            int c = nextNonWhitespace();
            if (c == ']') {
                peeked = JsonToken.END_ARRAY;
                return peeked;
            }
            if (c == ',') {
                return peekValue();
            }
            throw new IOException("Expected ',' or ']' in array, got: " + (char) c);
        } else if (top == Scope.EMPTY_OBJECT || top == Scope.NONEMPTY_OBJECT) {
            int c = nextNonWhitespace();
            if (c == '}') {
                peeked = JsonToken.END_OBJECT;
                return peeked;
            }
            if (top == Scope.NONEMPTY_OBJECT) {
                if (c != ',') throw new IOException("Expected ',' or '}' in object, got: " + (char) c);
                c = nextNonWhitespace();
            }
            if (c != '"') throw new IOException("Expected '\"' key in object, got: " + (char) c);
            peekedValue = readQuotedString();
            int colon = nextNonWhitespace();
            if (colon != ':') throw new IOException("Expected ':' after key, got: " + (char) colon);
            stack.pop();
            stack.push(Scope.DANGLING_NAME);
            peeked = JsonToken.NAME;
            return peeked;
        } else if (top == Scope.DANGLING_NAME) {
            stack.pop();
            stack.push(Scope.NONEMPTY_OBJECT);
            return peekValue();
        } else {
            return peekValue();
        }
    }

    private JsonToken peekValue() throws IOException {
        int c = nextNonWhitespace();
        if (c == -1) {
            peeked = JsonToken.END_DOCUMENT;
            return peeked;
        }
        switch (c) {
            case '{':
                peeked = JsonToken.BEGIN_OBJECT;
                return peeked;
            case '}':
                peeked = JsonToken.END_OBJECT;
                return peeked;
            case '[':
                peeked = JsonToken.BEGIN_ARRAY;
                return peeked;
            case ']':
                peeked = JsonToken.END_ARRAY;
                return peeked;
            case '"':
                peekedValue = readQuotedString();
                peeked = JsonToken.STRING;
                return peeked;
            case 't':
            case 'f': {
                StringBuilder sb = new StringBuilder();
                sb.append((char) c);
                while (true) {
                    int ch = readChar();
                    if (ch >= 'a' && ch <= 'z') sb.append((char) ch);
                    else { unreadChar(ch); break; }
                }
                peekedValue = sb.toString();
                peeked = JsonToken.BOOLEAN;
                return peeked;
            }
            case 'n': {
                StringBuilder sb = new StringBuilder();
                sb.append((char) c);
                while (true) {
                    int ch = readChar();
                    if (ch >= 'a' && ch <= 'z') sb.append((char) ch);
                    else { unreadChar(ch); break; }
                }
                peekedValue = sb.toString();
                peeked = JsonToken.NULL;
                return peeked;
            }
            default: {
                StringBuilder sb = new StringBuilder();
                sb.append((char) c);
                while (true) {
                    int ch = readChar();
                    if ((ch >= '0' && ch <= '9') || ch == '.' || ch == '-' || ch == '+' || ch == 'e' || ch == 'E') {
                        sb.append((char) ch);
                    } else {
                        unreadChar(ch);
                        break;
                    }
                }
                peekedValue = sb.toString();
                peeked = JsonToken.NUMBER;
                return peeked;
            }
        }
    }

    private String readQuotedString() throws IOException {
        StringBuilder sb = new StringBuilder();
        while (true) {
            int c = readChar();
            if (c == -1) throw new IOException("Unterminated string");
            if (c == '"') return sb.toString();
            if (c == '\\') {
                int esc = readChar();
                switch (esc) {
                    case '"': case '\\': case '/': sb.append((char) esc); break;
                    case 'b': sb.append('\b'); break;
                    case 'f': sb.append('\f'); break;
                    case 'n': sb.append('\n'); break;
                    case 'r': sb.append('\r'); break;
                    case 't': sb.append('\t'); break;
                    case 'u': {
                        char[] hex = new char[4];
                        for (int i = 0; i < 4; i++) {
                            int h = readChar();
                            if (h == -1) throw new IOException("EOF in unicode escape");
                            hex[i] = (char) h;
                        }
                        sb.append((char) Integer.parseInt(new String(hex), 16));
                        break;
                    }
                    default: sb.append((char) esc); break;
                }
            } else {
                sb.append((char) c);
            }
        }
    }

    public boolean hasNext() throws IOException {
        JsonToken t = peek();
        return t != JsonToken.END_OBJECT && t != JsonToken.END_ARRAY && t != JsonToken.END_DOCUMENT;
    }

    public void beginObject() throws IOException {
        if (peek() != JsonToken.BEGIN_OBJECT) throw new IllegalStateException("Expected BEGIN_OBJECT");
        peeked = null;
        stack.push(Scope.EMPTY_OBJECT);
    }

    public void endObject() throws IOException {
        if (peek() != JsonToken.END_OBJECT) throw new IllegalStateException("Expected END_OBJECT");
        peeked = null;
        stack.pop();
    }

    public void beginArray() throws IOException {
        if (peek() != JsonToken.BEGIN_ARRAY) throw new IllegalStateException("Expected BEGIN_ARRAY");
        peeked = null;
        stack.push(Scope.EMPTY_ARRAY);
    }

    public void endArray() throws IOException {
        if (peek() != JsonToken.END_ARRAY) throw new IllegalStateException("Expected END_ARRAY");
        peeked = null;
        stack.pop();
    }

    public String nextName() throws IOException {
        if (peek() != JsonToken.NAME) throw new IllegalStateException("Expected NAME");
        peeked = null;
        return peekedValue;
    }

    public String nextString() throws IOException {
        JsonToken t = peek();
        if (t != JsonToken.STRING && t != JsonToken.NUMBER) throw new IllegalStateException("Expected STRING, got " + t);
        peeked = null;
        return peekedValue;
    }

    public boolean nextBoolean() throws IOException {
        if (peek() != JsonToken.BOOLEAN) throw new IllegalStateException("Expected BOOLEAN");
        peeked = null;
        return "true".equals(peekedValue);
    }

    public void nextNull() throws IOException {
        if (peek() != JsonToken.NULL) throw new IllegalStateException("Expected NULL");
        peeked = null;
    }

    public void skipValue() throws IOException {
        int nesting = 0;
        do {
            JsonToken t = peek();
            if (t == JsonToken.BEGIN_ARRAY) { beginArray(); nesting++; }
            else if (t == JsonToken.BEGIN_OBJECT) { beginObject(); nesting++; }
            else if (t == JsonToken.END_ARRAY) { endArray(); nesting--; }
            else if (t == JsonToken.END_OBJECT) { endObject(); nesting--; }
            else { peeked = null; }
        } while (nesting > 0);
    }

    @Override
    public void close() throws IOException {
        stack.clear();
        stack.push(Scope.CLOSED);
        in.close();
    }
}
