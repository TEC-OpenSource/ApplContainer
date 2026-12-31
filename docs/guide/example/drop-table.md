# 테이블 삭제

테스트 DB에서 새로 만든 `test_drop`만 사용합니다. 같은 이름의 테이블이 이미 있으면 중단합니다.

| 순서 | 화면 | 점검 방법 |
| --- | --- | --- |
| 1 | Table Management → 테이블 생성 | [create.sql](../../../example/drop-table/create.sql)로 테이블을 만듭니다. |
| 2 | Data Editor → SQL 직접 입력 | [insert.sql](../../../example/drop-table/insert.sql)로 1행을 등록합니다. |
| 3 | Table Management → 테이블 목록 | `test_drop`을 선택하고 **테이블 삭제**를 누릅니다. 1행이 표시되면 **취소**를 누릅니다. |
| 4 | SQL Query | [select.sql](../../../example/drop-table/select.sql)로 1행이 남아 있는지 확인합니다. |
| 5 | Table Management → 테이블 목록 | **테이블 삭제**에서 다른 이름을 입력하면 **영구 삭제**가 비활성 상태입니다. `test_drop`을 정확히 입력하고 **영구 삭제**를 누릅니다. |
| 6 | History Management | `test_drop`으로 검색해 테이블 생성, 행 등록과 테이블 삭제 이력을 확인합니다. |

[drop.sql](../../../example/drop-table/drop.sql)은 확인창의 SQL과 비교하는 예시입니다. 화면에서는 서버가 설정된 업무 스키마와 테이블 이름을 붙입니다. DB에서 파일을 직접 실행하면 등록 정보와 권한 정리, 감사 기록이 누락됩니다.
