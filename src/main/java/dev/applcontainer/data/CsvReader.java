package dev.applcontainer.data;

import dev.applcontainer.web.Problem;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** Reads one comma-separated record at a time. An unquoted empty field uses the DB default. */
final class CsvReader {
    private final String text;
    private int offset;
    private int record;

    CsvReader(byte[] bytes) {
        try {
            text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException e) {
            throw Problem.invalid("CSV 파일을 UTF-8로 저장하세요.");
        }
        if (text.indexOf('\0') >= 0) throw Problem.invalid("CSV 파일에 잘못된 문자가 있습니다.");
        if (text.startsWith("\uFEFF")) offset++;
    }

    List<String> next() {
        if (offset == text.length()) return null;
        record++;
        var fields = new ArrayList<String>();
        do {
            if (fields.size() == 256) throw Problem.invalid("CSV는 최대 256개 컬럼을 지원합니다.");
            fields.add(take('"') ? quotedField() : plainField());
        } while (take(','));
        if (take('\r')) take('\n');
        else if (!take('\n') && offset < text.length()) throw invalidQuotes();
        return fields;
    }

    private String quotedField() {
        var value = new StringBuilder();
        while (offset < text.length()) {
            char c = text.charAt(offset++);
            if (c == '"' && !take('"')) return value.toString();
            value.append(c);
        }
        throw invalidQuotes();
    }

    private String plainField() {
        int start = offset;
        while (offset < text.length()) {
            char c = text.charAt(offset);
            if (c == ',' || c == '\r' || c == '\n') break;
            if (c == '"') throw invalidQuotes();
            offset++;
        }
        return offset == start ? null : text.substring(start, offset);
    }

    private boolean take(char c) {
        if (offset == text.length() || text.charAt(offset) != c) return false;
        offset++;
        return true;
    }

    private Problem invalidQuotes() {
        return Problem.invalid("CSV " + record + "행의 큰따옴표와 구분 기호를 확인하세요.");
    }
}
