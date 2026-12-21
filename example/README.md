# 기능별 테스트 예제

처음 설치했다면 [테이블 생성과 한 행 조회](first-table/README.md)부터 실행합니다. 각 폴더는 별도 테이블을 사용합니다. 점검할 기능에 맞는 폴더 하나만 선택해도 됩니다.

## 화면에서 실행하는 예제

| 폴더 | 점검할 기능 | 정상 결과 |
| --- | --- | --- |
| [first-table](first-table/README.md) | CREATE TABLE, INSERT, SELECT, WHERE | 자동 생성된 기본 키와 `ABC` 1행 확인 |
| [data-editor](data-editor/README.md) | CSV 업로드, INSERT, UPDATE, 되돌리기, DELETE | 영문·한글 5행 등록 후 `S001`만 수정·삭제 |
| [excel](excel/README.md) | 폼 입력, Excel 등록, 기본값, 날짜와 숫자 | `X001`부터 `X003`까지 3행 |
| [join](join/README.md) | INNER, LEFT, RIGHT, FULL OUTER, CROSS, Self Join | 테이블 두 개에 3행씩 등록 후 JOIN별 결과 비교 |
| [bulk](bulk/README.md) | 3,000행 등록, 검색, 정렬, JOIN, GROUP BY, 일괄 수정 | 그룹이 없는 30행 조회, 990행 수정과 되돌리기 |
| [alter-table](alter-table/README.md) | ALTER TABLE, 컬럼 추가·이름 변경·길이 변경, 제약 조건 | 기존 행 유지, 새 행에 변경한 기본값 적용 |
| [drop-table](drop-table/README.md) | DROP TABLE, 취소, 이름 확인, 감사 이력 | 취소하면 1행 유지, 삭제하면 목록에서 사라지고 이력은 남음 |

## SQL 실행 방법

PostgreSQL과 MySQL에서 같은 화면용 SQL을 사용합니다. 관리자 계정으로 테스트용 DB에 접속합니다. 기존 업무 테이블과 이름이 겹치면 실행하지 않습니다.

| SQL | 실행 화면 | 실행 방법 |
| --- | --- | --- |
| `CREATE TABLE` | Table Management → 테이블 생성 | SQL을 입력하고 **테이블 생성**을 누릅니다. |
| `INSERT`, `UPDATE`, `DELETE` | Data Editor → SQL 직접 입력 | 대상 테이블을 선택하고 **변경 내용 확인** 후 적용합니다. |
| `SELECT`, `JOIN` | SQL Query | **SQL 실행**을 누르고 결과를 확인합니다. |
| `ALTER TABLE` | Table Management → 테이블 구조 변경 | 대상 테이블을 선택하고 **변경 전후 비교** 후 적용합니다. |
| `DROP TABLE` | Table Management → 테이블 목록 | **테이블 삭제**에서 자동으로 만든 SQL을 확인하고 테이블 이름을 입력합니다. |

- 화면에서는 SQL을 한 번에 **한 문장씩** 실행합니다. 여러 행을 담은 `insert-*.sql`은 한 줄이 한 문장입니다.
- 파일과 SQL은 같은 데이터를 등록합니다. 같은 행에 두 방식을 모두 적용하면 기본 키 또는 고유 키가 중복됩니다.
- 이미 만든 테이블은 다시 생성하지 않습니다. 다시 실행하기 전 각 폴더의 조회 SQL로 기존 데이터를 확인합니다.
- 테이블 생성과 구조 변경을 DBA가 담당하는 환경에서는 DBA가 만든 업무 테이블을 **Table Management → 테이블 목록 → 관리 대상 등록**에서 등록합니다.

## 개발자와 DBA용 예제

| 폴더 | 대상 | 용도 |
| --- | --- | --- |
| [fixtures](fixtures/README.md) | PostgreSQL 개발 DB | 개발용 데이터와 권한을 psql로 일괄 등록 |
| [mysql-dba](mysql-dba/README.md) | MySQL Application 설치 | 기존 계정, 스키마, 활성 ROLE과 설치 SQL 확인 |

두 폴더의 SQL은 DB 클라이언트에서 실행합니다. 화면의 기능만 점검할 때는 실행할 필요가 없습니다.
