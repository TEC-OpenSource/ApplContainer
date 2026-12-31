# 데이터가 있는 테이블의 구조 변경

`test_alter`의 컬럼과 제약 조건을 변경합니다. 변경 전에 등록한 행이 유지되는지, 변경한 기본값이 새 행에 적용되는지 확인합니다. 빈 테스트 환경에서 순서대로 한 번씩 실행합니다.

## 1. 변경 전 데이터 등록

1. **Table Management → 테이블 생성**에서 [create.sql](../../../example/alter-table/create.sql)을 실행합니다.
2. **Data Editor → SQL 직접 입력**에서 `test_alter`를 선택하고 [insert.sql](../../../example/alter-table/insert.sql)로 `A001`을 등록합니다.

## 2. 구조 변경

**Table Management → 테이블 구조 변경**에서 `test_alter`를 선택합니다. 파일마다 **변경 전후 비교**를 눌러 대상과 기존 행 수가 1행인지 확인한 뒤 적용합니다.

| 순서 | SQL | 확인할 내용 |
| --- | --- | --- |
| 1 | [add.sql](../../../example/alter-table/add.sql) | `state_code` 컬럼을 추가합니다. 기존 행에는 `NEW`가 표시됩니다. |
| 2 | [rename.sql](../../../example/alter-table/rename.sql) | `note`의 이름을 `memo`로 바꿉니다. |
| 3 | [type.sql](../../../example/alter-table/type.sql) | `memo`의 길이를 20자에서 80자로 늘립니다. |
| 4 | [required.sql](../../../example/alter-table/required.sql) | `state_code`에 NULL을 허용하지 않습니다. |
| 5 | [default.sql](../../../example/alter-table/default.sql) | `state_code`의 기본값을 `READY`로 바꿉니다. |
| 6 | [unique.sql](../../../example/alter-table/unique.sql) | `memo`에 고유 제약 조건을 추가합니다. |

## 3. 변경 후 확인

**Data Editor → SQL 직접 입력**에서 [insert-after.sql](../../../example/alter-table/insert-after.sql)을 실행합니다. **SQL Query**에서 [select.sql](../../../example/alter-table/select.sql)을 실행하면 아래 두 행이 표시됩니다.

| code | memo | state_code |
| --- | --- | --- |
| A001 | 변경 전 | NEW |
| A002 | 변경 후 | READY |

중간에 멈췄다면 **테이블 목록**에서 현재 컬럼과 제약 조건을 확인합니다. MySQL에서 미완료 작업이 표시되면 같은 SQL을 재실행하기 전에 [복구 절차](../operations/TROUBLESHOOTING.txt)를 확인합니다.

[전체 예제](README.md)
