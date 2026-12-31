package dev.applcontainer.sql;

import static java.util.Locale.ROOT;

import dev.applcontainer.web.Problem;

import java.util.*;
import java.util.regex.*;

/** Shared lexer for queries, row changes and schema changes. */
public class Tokens {
    private static final String WORD = "[A-Za-z_][A-Za-z_0-9]*";
    private static final String QUERY_WORD = "[A-Za-z_\\p{IsHangul}][A-Za-z_0-9\\p{IsHangul}]*";
    private static final String TOKENS =
            "\"(?:\"\"|[^\"])*+\"|'(?:''|[^'])*+'|%s|[0-9]+(?:\\.[0-9]+)?|<>|!=|<=|>=|[(),.;*=<>+-]";
    private static final String MYSQL_TOKENS = "`(?:``|[^`])*+`|" + TOKENS;
    private static final Pattern TOKEN = Pattern.compile(TOKENS.formatted(WORD));
    private static final Pattern MYSQL_TOKEN = Pattern.compile(MYSQL_TOKENS.formatted(WORD));
    private static final Pattern QUERY_TOKEN = Pattern.compile(TOKENS.formatted(QUERY_WORD));
    private static final Pattern MYSQL_QUERY_TOKEN = Pattern.compile(MYSQL_TOKENS.formatted(QUERY_WORD));

    private record Token(String text, int offset) {}

    private final List<Token> tokens = new ArrayList<>();
    private final String input;
    private final boolean mysql;
    private int pos;

    public Tokens(String input) {
        this(input, false);
    }

    protected Tokens(String input, boolean mysql) {
        this(input, mysql, false);
    }

    protected Tokens(String input, boolean mysql, boolean select) {
        this.mysql = mysql;
        if (input == null || input.isBlank()) throw Problem.invalid("SQL을 입력하세요.");
        if (input.length() > 32000) throw Problem.invalid("SQL은 32,000자 이내로 입력하세요.");
        this.input = input;
        int nul = input.indexOf(0);
        if (nul >= 0) throw SqlLayout.errorAt(input, nul, "지원하지 않는 문자입니다.");
        var layout = mysql ? SqlLayout.MYSQL : SqlLayout.POSTGRES;
        var pattern = select ? (mysql ? MYSQL_QUERY_TOKEN : QUERY_TOKEN) : (mysql ? MYSQL_TOKEN : TOKEN);
        var matcher = pattern.matcher(input);
        int offset = layout.skip(input, 0);
        while (offset < input.length()) {
            matcher.region(offset, input.length());
            if (!matcher.lookingAt())
                throw SqlLayout.errorAt(input, offset, "지원하지 않는 문자입니다. 복사한 공백과 따옴표를 확인하세요.");
            if (tokens.size() >= 2048) throw SqlLayout.errorAt(input, offset, "SQL이 너무 복잡합니다.");
            tokens.add(new Token(matcher.group(), offset));
            offset = layout.skip(input, matcher.end());
        }
        if (tokens.isEmpty()) throw Problem.invalid("SQL을 입력하세요.");
    }

    public Problem error() {
        return error("허용된 SQL 문법과 식별자를 확인하세요.");
    }

    protected Problem error(String message) {
        return SqlLayout.errorAt(input, pos < tokens.size() ? tokens.get(pos).offset() : input.length(), message);
    }

    protected Problem previousError(String message) {
        return SqlLayout.errorAt(input, tokens.get(pos - 1).offset(), message);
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
        return name(false);
    }

    protected String columnReference() {
        return name(true);
    }

    private String name(boolean columnReference) {
        String value = next();
        if (value.startsWith("\""))
            value = value.substring(1, value.length() - 1).replace("\"\"", "\"");
        else if (mysql && value.startsWith("`"))
            value = value.substring(1, value.length() - 1).replace("``", "`");
        else if (!value.matches(columnReference ? QUERY_WORD : WORD)) throw error();
        else if (!mysql) value = value.toLowerCase(ROOT);
        // A column comment can exceed the identifier limit. Only its resolved name reaches SQL.
        if (value.isEmpty() || !columnReference && (mysql ? value.length() > 64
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
