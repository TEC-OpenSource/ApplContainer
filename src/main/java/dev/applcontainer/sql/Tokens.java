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
    private final List<String> tokens = new ArrayList<>();
    private int pos;

    public Tokens(String input) {
        if (input == null || input.isBlank() || input.length() > 32000 || input.indexOf(0) >= 0)
            throw error();
        var matcher = TOKEN.matcher(input);
        int offset = 0;
        while (offset < input.length()) {
            matcher.region(offset, input.length());
            if (!matcher.lookingAt() || tokens.size() >= 2048) throw error();
            String token = matcher.group();
            if (!token.isBlank()) tokens.add(token);
            offset = matcher.end();
        }
        if (offset != input.length()) throw error();
    }

    public Problem error() {
        return Problem.invalid("허용된 SQL 문법과 식별자를 확인하세요.");
    }

    public String peek() {
        return pos < tokens.size() ? tokens.get(pos) : "";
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
        if (!take(s)) throw error();
    }

    public String next() {
        if (pos == tokens.size()) throw error();
        return tokens.get(pos++);
    }

    public String name() {
        String value = next();
        if (value.startsWith("\""))
            value = value.substring(1, value.length() - 1).replace("\"\"", "\"");
        else if (value.matches("[A-Za-z_][A-Za-z_0-9]*")) value = value.toLowerCase(ROOT);
        else throw error();
        if (value.isEmpty() || value.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 63)
            throw error();
        return value;
    }

    public String table(String schema) {
        String first = name();
        if (!take(".")) return first;
        if (!first.equals(schema)) throw error();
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
