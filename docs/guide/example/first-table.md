# 테이블 생성과 한 행 조회

`test_basic`에 한 행을 등록하고 자동 생성된 기본 키와 입력값을 확인합니다.

| 순서 | 화면 | SQL | 확인할 내용 |
| --- | --- | --- | --- |
| 1 | Table Management → 테이블 생성 | [create.sql](../../../example/first-table/create.sql) | `test_basic`이 등록되고 `id`가 자동 생성 기본 키로 표시됩니다. |
| 2 | Data Editor → SQL 직접 입력 | [insert.sql](../../../example/first-table/insert.sql) | `test_basic`을 선택하고 **변경 내용 확인 → 행 등록**을 누릅니다. |
| 3 | SQL Query | [select.sql](../../../example/first-table/select.sql) | `ABC`와 `1.25`가 한 행에 표시됩니다. |

`id`는 직접 입력하지 않습니다. INSERT를 반복하면 다른 `id`로 행이 추가됩니다.

## WHERE 조건 오류 확인

[invalid-id.sql](../../../example/first-table/invalid-id.sql)은 정수 컬럼인 `id`를 문자열 `'ABC'`와 비교합니다. SQL Query에서 실행하면 정수 입력을 안내해야 합니다. 정상 조회는 [select.sql](../../../example/first-table/select.sql)처럼 문자열 컬럼 `text_value`에 조건을 지정합니다.

[전체 예제](README.md)
