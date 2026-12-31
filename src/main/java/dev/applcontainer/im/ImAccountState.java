package dev.applcontainer.im;

import tools.jackson.databind.ObjectMapper;

import java.util.Set;

public record ImAccountState(Set<String> keys, boolean retired) {
    // 기존 im_keys는 속성 이름 배열이며 퇴직이 확인된 계정만 같은 JSON에 퇴직 여부를 함께 저장
    public static ImAccountState read(ObjectMapper json, String value) {
        if (value == null) return new ImAccountState(Set.of(),false);
        if (value.stripLeading().startsWith("["))
            return new ImAccountState(Set.of(json.readValue(value,String[].class)),false);
        return json.readValue(value,ImAccountState.class);
    }
}
