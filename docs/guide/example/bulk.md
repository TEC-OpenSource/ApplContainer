# 3,000행 등록과 일괄 수정

그룹 4개와 테스트 데이터 3,000행으로 조회, JOIN, 그룹별 집계와 일괄 수정을 점검합니다. 아래 결과는 각 테이블에 데이터를 한 번씩 등록한 경우입니다.

## 1. 테이블 생성

**Table Management → 테이블 생성**에서 아래 SQL을 하나씩 실행합니다.

| SQL | 테이블 | 키 |
| --- | --- | --- |
| [test_groups.sql](../../../example/bulk/test_groups.sql) | `test_groups` | `group_code`가 기본 키입니다. |
| [test_rows.sql](../../../example/bulk/test_rows.sql) | `test_rows` | `id`는 자동 생성됩니다. `row_code`는 중복될 수 없습니다. |

## 2. 데이터 등록

**Data Editor**에서 대상 테이블을 선택합니다. 각 테이블에 CSV 또는 SQL 중 한 가지 방식만 사용합니다.

| 테이블 | CSV 파일 | 같은 데이터를 등록하는 SQL | 등록 건수 |
| --- | --- | --- | ---: |
| `test_groups` | [test_groups.csv](../../../example/bulk/test_groups.csv) | [insert-groups.sql](../../../example/bulk/insert-groups.sql) | 4 |
| `test_rows` | [test_rows.csv](../../../example/bulk/test_rows.csv) | [insert-rows.sql](../../../example/bulk/insert-rows.sql) | 3,000 |

- **전체 등록** · **폼 입력 → 파일 등록 → Excel·CSV 파일 선택**에서 CSV를 엽니다. **등록 미리보기**에서 전체 건수와 처음 20행을 확인한 뒤 등록합니다.
- **SQL 직접 입력** · 파일에서 한 줄씩 붙여 넣고 **변경 내용 확인 → 행 등록**을 누릅니다. 3,000줄을 한 번에 붙여 넣으면 다중 문장으로 거절됩니다. 처음 세 줄로 쉼표, 큰따옴표와 윤일을 확인할 수 있습니다.
- 두 CSV는 한글을 포함한 UTF-8 BOM 파일입니다. CSV의 `#NULL`은 SQL의 `NULL`과 같습니다. [UTF-8 오류 점검](data-editor.md#csv를-utf-8로-읽을-수-없는-경우)을 참고하세요.

## 3. 조회와 집계

**SQL Query**에서 각 파일을 실행합니다. 전체 데이터를 등록한 뒤 확인합니다.

| SQL | 확인할 기능 | 정상 결과 |
| --- | --- | --- |
| [count.sql](../../../example/bulk/count.sql) | COUNT | 3,000행 |
| [where.sql](../../../example/bulk/where.sql) | WHERE | `R0001`의 그룹 `G01`, 숫자 값 `-0.25` |
| [where-conditions.sql](../../../example/bulk/where-conditions.sql) | 괄호, IN, NOT IN, BETWEEN, NOT LIKE | `R0001`, `R0003` 두 행 |
| [inner-join.sql](../../../example/bulk/inner-join.sql) | INNER JOIN, 정렬, LIMIT | 그룹이 있는 행 중 코드순으로 처음 10행 |
| [missing-group.sql](../../../example/bulk/missing-group.sql) | LEFT JOIN, IS NULL | 그룹이 없는 30행. 첫 코드는 `R0100` |
| [group-count.sql](../../../example/bulk/group-count.sql) | GROUP BY, COUNT | G01, G02, G03은 각각 990행, G04는 0행 |
| [self-join.sql](../../../example/bulk/self-join.sql) | Self Join | 그룹 A의 하위 그룹 B, C, D |

**Table Explorer**에서 `test_rows`를 선택하고 `R0003`을 검색하면 `테스트 "0003"`과 `2024-02-29`가 표시됩니다. 검색어를 지우고 `group_code`를 `G01`로 필터링하면 990행입니다. 화면 조회 한도는 기본 3,000행입니다.

## 4. 990행 수정과 되돌리기

1. **Data Editor → SQL 직접 입력**에서 `test_rows`를 선택하고 [update.sql](../../../example/bulk/update.sql)을 입력합니다.
2. **변경 내용 확인**을 누릅니다. `G01`에서 `G04`로 변경할 행이 990행인지 확인합니다. 미리보기만 확인하려면 **취소**를 누릅니다.
3. 실제로 수정한다면 **990행 수정**을 누릅니다. **일괄 수정 되돌리기**는 현재 화면에서만 사용할 수 있으므로 이 탭은 열어 둡니다.
4. 다른 탭의 **SQL Query**에서 [group-count.sql](../../../example/bulk/group-count.sql)을 실행합니다. G01은 0행, G04는 990행입니다.
5. 기존 탭에서 **일괄 수정 되돌리기**를 누른 뒤 다시 집계합니다. G01은 990행, G04는 0행으로 돌아옵니다.

[전체 예제](README.md)
