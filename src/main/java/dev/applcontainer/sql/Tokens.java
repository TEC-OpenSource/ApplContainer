package dev.applcontainer.sql;

import static java.util.Locale.ROOT;

import dev.applcontainer.web.Problem;

import java.util.*;
import java.util.regex.*;

/** Lexer shared by the SELECT and CREATE grammars. Every input character must be consumed. */
public class Tokens {
    private static final Pattern TOKEN =
            Pattern.compile(
                    "\\s+|\"(?:\"\"|[^\"])*+\"|'(?:''|[^'])*+'|[A-Za-z_][A-Za-z_0-9]*|[0-9]+(?:\\.[0-9]+)?|<>|!=|<=|>=|[(),.;*=<>+-]");

    private static final Pattern MYSQL_TOKEN = Pattern.compile("`(?:``|[^`])*+`|" + TOKEN.pattern());

    private record Token(String text, int offset) {}

    private final List<Token> tokens = new ArrayList<>();
    private final String input;
    private final boolean mysql;
    private int pos;

    public Tokens(String input) {
        this(input, false);
    }

    protected Tokens(String input, boolean mysql) {
        this.mysql = mysql;
        if (input == null || input.isBlank()) throw Problem.invalid("SQL을 입력하세요.");
        if (input.length() > 32000) throw Problem.invalid("SQL은 32,000자 이내로 입력하세요.");
        this.input = input;
        int nul = input.indexOf(0);
        if (nul >= 0) throw errorAt(nul, "지원하지 않는 문자입니다.");
        var matcher = (mysql ? MYSQL_TOKEN : TOKEN).matcher(input);
        int offset = 0;
        while (offset < input.length()) {
            matcher.region(offset, input.length());
            if (!matcher.lookingAt())
                throw errorAt(offset, "지원하지 않는 문자입니다. 복사한 공백과 따옴표를 확인하세요.");
            if (tokens.size() >= 2048) throw errorAt(offset, "SQL이 너무 복잡합니다.");
            String token = matcher.group();
            if (!token.isBlank()) tokens.add(new Token(token, offset));
            offset = matcher.end();
        }
        if (offset != input.length()) throw error();
    }

    public Problem error() {
        return error("허용된 SQL 문법과 식별자를 확인하세요.");
    }

    protected Problem error(String message) {
        return errorAt(pos < tokens.size() ? tokens.get(pos).offset() : input.length(), message);
    }

    protected Problem previousError(String message) {
        return errorAt(tokens.get(pos - 1).offset(), message);
    }

    private Problem errorAt(int offset, String message) {
        // Report the position only. The SQL can contain credentials or personal information.
        int line = 1, start = 0;
        for (int i = 0; i < offset; i++) {
            if (input.charAt(i) == '\n') {
                line++;
                start = i + 1;
            }
        }
        return new Problem.SqlSyntax(line, offset - start + 1, message);
    }

    public String peek() {
        return pos < tokens.size() ? tokens.get(pos).text() : "";
    }

    public boolean at(String s) {
        return peek().equalsIgnoreCase(s);
    }

    public boolean take(String s) {
        if (!at(s)) return false;
        pos++;
        return true;
    }

    public void expect(String s) {
        if (!take(s)) throw error("이 위치에 \"" + s + "\" 입력이 필요합니다.");
    }

    public String next() {
        if (pos == tokens.size()) throw error();
        return tokens.get(pos++).text();
    }

    public String name() {
        String value = next();
        if (value.startsWith("\""))
            value = value.substring(1, value.length() - 1).replace("\"\"", "\"");
        else if (mysql && value.startsWith("`"))
            value = value.substring(1, value.length() - 1).replace("``", "`");
        else if (!value.matches("[A-Za-z_][A-Za-z_0-9]*")) throw error();
        else if (!mysql) value = value.toLowerCase(ROOT);
        if (value.isEmpty() || (mysql ? value.length() > 64
                : value.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 63))
            throw error();
        return value;
    }

    public String table(String schema) {
        String first = name();
        if (!take(".")) return first;
        if (!first.equals(schema)) throw previousError("업무 테이블 스키마만 사용할 수 있습니다. 스키마 이름을 확인하세요.");
        return name();
    }

    public int number(int max) {
        String token = next();
        if (!token.matches("[0-9]{1,9}")) throw error();
        int n = Integer.parseInt(token);
        if (n > max) throw error();
        return n;
    }

    public String literal() {
        if (take("NULL")) return null;
        if (take("TRUE")) return "true";
        if (take("FALSE")) return "false";
        boolean negative = take("-");
        String s = next();
        if (s.matches("[0-9]+(?:\\.[0-9]+)?")) return negative ? "-" + s : s;
        if (!negative && s.startsWith("'"))
            return s.substring(1, s.length() - 1).replace("''", "'");
        throw error();
    }

    public void end() {
        take(";");
        if (pos != tokens.size()) throw error();
    }
}
