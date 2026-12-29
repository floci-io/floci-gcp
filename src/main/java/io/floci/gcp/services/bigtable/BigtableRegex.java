package io.floci.gcp.services.bigtable;

import com.google.protobuf.ByteString;
import com.google.re2j.Pattern;
import com.google.re2j.PatternSyntaxException;
import io.floci.gcp.core.common.GcpException;

import java.nio.charset.StandardCharsets;

/**
 * An RE2 pattern over raw bytes, as Bigtable filters use them. Pattern and input are decoded as ISO-8859-1, so
 * every byte is one character: literals, including bytes from 0x80 up, match byte for byte, and {@code .} matches one
 * byte other than {@code \n}. RE2J lacks {@code \C} (any byte), so it becomes {@code (?s:.)}. Matching is anchored
 * at both ends.
 *
 * <p>RE2J compiles and matches some patterns recursively, so a deeply nested pattern, or a long run of repetitions
 * matched against a long input, overflows the stack where RE2 answers an error. Both fail as an invalid argument.
 */
final class BigtableRegex {

    private final Pattern pattern;

    private BigtableRegex(Pattern pattern) {
        this.pattern = pattern;
    }

    static BigtableRegex compile(ByteString regex, String field) {
        return compile(regex.toString(StandardCharsets.ISO_8859_1), field);
    }

    static BigtableRegex compile(String regex, String field) {
        try {
            return new BigtableRegex(Pattern.compile(translateAnyByte(regex)));
        } catch (PatternSyntaxException e) {
            throw BigtableErrors.invalidArgument("Invalid " + field + " \"" + regex + "\": " + e.getMessage());
        } catch (StackOverflowError e) {
            throw BigtableErrors.invalidArgument("Invalid " + field + ": expression nests too deeply");
        }
    }

    boolean matches(ByteString input) {
        try {
            return pattern.matcher(new Latin1(input)).matches();
        } catch (StackOverflowError e) {
            throw tooComplex();
        }
    }

    boolean matches(String input) {
        try {
            return pattern.matches(input);
        } catch (StackOverflowError e) {
            throw tooComplex();
        }
    }

    private GcpException tooComplex() {
        return BigtableErrors.invalidArgument("Regular expression " + pattern.pattern() + " is too complex to match");
    }

    /**
     * Replaces each {@code \C} outside a character class with {@code (?s:.)}. Quoted text ({@code \Q...\E}) is
     * copied as it is, and so is a POSIX class such as {@code [:alpha:]} inside a character class, whose
     * {@code ]} does not end the enclosing class.
     */
    static String translateAnyByte(String regex) {
        StringBuilder out = new StringBuilder(regex.length());
        boolean inClass = false;
        for (int i = 0; i < regex.length(); i++) {
            char c = regex.charAt(i);
            if (c == '\\' && i + 1 < regex.length() && regex.charAt(i + 1) == 'Q') {
                int end = regex.indexOf("\\E", i + 2);
                int stop = end < 0 ? regex.length() : end + 2;
                out.append(regex, i, stop);
                i = stop - 1;
                continue;
            }
            if (inClass && c == '[' && i + 1 < regex.length() && regex.charAt(i + 1) == ':') {
                int end = regex.indexOf(":]", i + 2);
                if (end >= 0) {
                    out.append(regex, i, end + 2);
                    i = end + 1;
                    continue;
                }
            }
            if (c == '\\' && i + 1 < regex.length()) {
                char next = regex.charAt(i + 1);
                if (next == 'C' && !inClass) {
                    out.append("(?s:.)");
                } else {
                    out.append(c).append(next);
                }
                i++;
                continue;
            }
            if (inClass) {
                if (c == ']') {
                    inClass = false;
                }
            } else if (c == '[') {
                inClass = true;
                out.append(c);
                // A ']' right after '[' or '[^' is a literal, not the end of the class.
                if (i + 1 < regex.length() && regex.charAt(i + 1) == '^') {
                    out.append('^');
                    i++;
                }
                if (i + 1 < regex.length() && regex.charAt(i + 1) == ']') {
                    out.append(']');
                    i++;
                }
                continue;
            }
            out.append(c);
        }
        return out.toString();
    }

    /** The bytes as ISO-8859-1 characters, one per byte, without copying them into a {@link String}. */
    private record Latin1(ByteString bytes) implements CharSequence {

        @Override
        public int length() {
            return bytes.size();
        }

        @Override
        public char charAt(int index) {
            return (char) (bytes.byteAt(index) & 0xff);
        }

        @Override
        public CharSequence subSequence(int start, int end) {
            return new Latin1(bytes.substring(start, end));
        }

        @Override
        public String toString() {
            return bytes.toString(StandardCharsets.ISO_8859_1);
        }
    }
}
