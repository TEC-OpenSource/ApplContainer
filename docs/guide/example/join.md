# JOIN 결과 비교

두 테이블에 3행씩 등록하고 같은 데이터가 JOIN 방식에 따라 어떻게 조회되는지 확인합니다. CSV나 3,000행 예제는 필요하지 않습니다.

## 1. 테이블 생성과 데이터 등록

**Table Management → 테이블 생성**에서 CREATE 파일 두 개를 각각 실행합니다. **Data Editor → SQL 직접 입력**에서 대상 테이블을 선택하고 INSERT 파일을 한 줄씩 실행합니다.

| 테이블 | CREATE | INSERT | 데이터 |
| --- | --- | --- | --- |
| `fixture_join_groups` | [create-groups.sql](../../../example/join/create-groups.sql) | [insert-groups.sql](../../../example/join/insert-groups.sql) | 그룹 A, B, C |
| `fixture_join_rows` | [create-rows.sql](../../../example/join/create-rows.sql) | [insert-rows.sql](../../../example/join/insert-rows.sql) | R001은 A, R002는 B, R003은 소속 그룹이 없음 |

이미 개발용 [join.sql](../../../example/fixtures/join.sql)을 실행했다면 1단계를 건너뜁니다.

## 2. SQL Query에서 조회

| SQL | 결과 | 확인할 내용 |
| --- | ---: | --- |
| [INNER JOIN](../../../example/join/inner.sql) | 2행 | 양쪽에 일치하는 R001과 R002만 표시됩니다. |
| [LEFT JOIN](../../../example/join/left.sql) | 3행 | R003의 `group_label`이 NULL입니다. |
| [RIGHT JOIN](../../../example/join/right.sql) | 3행 | 그룹 C의 `row_code`가 NULL입니다. |
| [FULL OUTER JOIN](../../../example/join/full-outer.sql) | 4행 | R003과 그룹 C가 모두 포함됩니다. |
| [CROSS JOIN](../../../example/join/cross.sql) | 9행 | 3행과 그룹 3개의 모든 조합이 표시됩니다. |
| [Self Join](../../../example/join/self.sql) | 2행 | 그룹 A가 상위 그룹인 B와 C가 표시됩니다. |

`FULL OUTER JOIN`은 MySQL에서도 ApplContainer의 SQL Query에서 실행합니다. NULL이 정렬되는 순서는 DB에 따라 달라질 수 있습니다.

## 3. 일반 사용자 조회 권한 점검

**Table Management**에서 테스트 사용자에게 두 테이블 중 하나만 조회를 허용합니다. 일반 사용자로 [INNER JOIN](../../../example/join/inner.sql)을 실행하면 거절됩니다. 나머지 테이블에도 조회를 허용한 뒤 같은 SQL을 실행하면 2행이 조회됩니다. **모든 활성 사용자 조회 허용**이 켜져 있으면 개별 권한을 해제해도 조회할 수 있습니다.

[전체 예제](README.md)
