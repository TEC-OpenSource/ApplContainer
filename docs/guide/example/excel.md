# 폼 입력과 Excel 등록

`test_excel`에 폼으로 1행, Excel로 2행을 등록합니다. SQL만 사용하는 경우에도 같은 3행을 만들 수 있습니다.

1. **Table Management → 테이블 생성**에서 [create.sql](../../../example/excel/create.sql)을 실행합니다.
2. **Data Editor**에서 `test_excel`을 선택합니다. 아래 각 단계에서 화면 입력과 SQL 중 한 가지 방식을 사용합니다.

| 대상 | 화면 입력 | SQL 직접 입력 |
| --- | --- | --- |
| X001 | **폼 입력 → 행 등록**에서 `row_code`에 `X001`, `text_value`에 `테스트 A`를 입력하고 나머지는 기본값을 사용합니다. | [insert.sql](../../../example/excel/insert.sql) |
| X002, X003 | [rows.tsv](../../../example/excel/rows.tsv)의 첫 줄부터 모두 복사해 빈 Excel 시트의 A1에 붙여 넣습니다. `.xlsx`로 저장한 뒤 **폼 입력 → 파일 등록 → Excel·CSV 파일 선택**에서 파일을 엽니다. **등록 미리보기**에서 2행을 확인하고 등록합니다. | [insert-rows.sql](../../../example/excel/insert-rows.sql)을 한 줄씩 실행합니다. |

`.tsv`는 Excel에 붙여 넣을 탭 구분 데이터입니다. 날짜와 시각이 자동으로 바뀌면 해당 두 열을 텍스트 형식으로 설정한 뒤 다시 붙여 넣습니다. 자동 생성되는 `id`는 입력하지 않습니다.

**SQL Query**에서 [select.sql](../../../example/excel/select.sql)을 실행합니다. X001에는 기본값 TRUE가 적용됩니다. X002는 윤일인 `2024-02-29`와 `-1.25`, X003은 FALSE와 `0.00`을 확인합니다.

[전체 예제](README.md)
