package dev.applcontainer.sql;

import dev.applcontainer.web.Problem;

/** Skip separators only at token boundaries. Quoted values belong to the caller's lexer. */
public enum SqlLayout {
    POSTGRES, MYSQL, ORACLE;

    public int skip(String input, int offset) {
        int i = offset;
        while (i < input.length()) {
            char ch = input.charAt(i);
            if (space(ch) || i == 0 && ch == '\ufeff') {
                i++;
            } else if (this == ORACLE && (input.startsWith("\\n", i) || input.startsWith("\\r", i))) {
                // IM settings copied from JSON can also contain literal line escapes.
                i += 2;
            } else if (lineComment(input, i)) {
                // MySQL terminates a line comment at LF. A bare CR is still in the comment.
                while (i < input.length() && input.charAt(i) != '\n'
                        && (this == MYSQL || input.charAt(i) != '\r')) i++;
            } else if (input.startsWith("/*", i)) {
                i = blockEnd(input, i);
            } else break;
        }
        return i;
    }

    private static boolean space(char ch) {
        return ch >= '\t' && ch <= '\r' || Character.isSpaceChar(ch);
    }

    private boolean lineComment(String input, int i) {
        if (this == MYSQL && input.charAt(i) == '#') return true;
        if (!input.startsWith("--", i)) return false;
        return this != MYSQL || i + 2 == input.length() || input.charAt(i + 2) <= ' ';
    }

    private int blockEnd(String input, int start) {
        if (this == MYSQL && (input.startsWith("/*!", start) || input.startsWith("/*M!", start)))
            throw errorAt(input, start, "실행 가능한 주석은 사용할 수 없습니다.");
        int depth = 1;
        for (int i = start + 2; i < input.length() - 1; i++) {
            if (input.startsWith("*/", i)) {
                if (--depth == 0) return i + 2;
                i++;
            } else if (this == POSTGRES && input.startsWith("/*", i)) {
                depth++;
                i++;
            }
        }
        throw errorAt(input, start, "닫히지 않은 주석입니다. */를 확인하세요.");
    }

    static Problem errorAt(String input, int offset, String message) {
        // Keep original positions without exposing SQL or values in diagnostics.
        int line = 1, start = 0;
        for (int i = 0; i < offset; i++) {
            char ch = input.charAt(i);
            if (ch == '\r' || ch == '\n') {
                if (ch == '\r' && i + 1 < offset && input.charAt(i + 1) == '\n') i++;
                line++;
                start = i + 1;
            }
        }
        return new Problem.SqlSyntax(line, offset - start + 1, message);
    }
}
