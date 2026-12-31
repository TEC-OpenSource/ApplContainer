# DB 명명 규칙

설치 전에 회사 표준에 맞춰 스키마와 시스템 테이블의 실제 이름을 지정할 수 있습니다. [테이블 정의서](DB-TABLES.md)의 논리 이름은 그대로 사용합니다. 설정 파일을 변경해도 기존 DB의 객체 이름은 바뀌지 않습니다.

## 기본 이름

PostgreSQL과 MySQL 모두 스키마는 `용도_data`, 계정은 `용도_user`로 지정합니다. MySQL에서는 각 스키마가 데이터베이스입니다.

| 스키마 | 저장하는 정보 |
|---|---|
| `table_data` | 사용자가 만든 업무 테이블 |
| `policy_data` | 테이블 등록 정보, 조회·수정 권한, 파일 등록 요청 |
| `hr_data` | 사용자 계정과 속성, EAI·IM 설정 |
| `log_data` | 감사 이력, 수정·삭제 되돌리기 정보, Flyway 설치 이력 |

| 설정 항목 | 기본 DB 계정 | 용도 |
|---|---|---|
| `APP_USER` | `app_user` | 로그인, 사용자·권한 관리, 감사 이력 조회 |
| `CRUD_USER` | `crud_user` | 업무 데이터 조회·등록·수정·삭제, Excel·CSV 등록 |
| `QUERY_USER` | `query_user` | SQL Query에서 허용된 업무 테이블 조회 |
| `DDL_USER` | `ddl_user` | 업무 테이블 생성·등록·구조 변경 |
| `MIGRATION_USER` | `migration_user` | FULL 설치 시 Flyway로 시스템 테이블 설치·변경 |

계정은 작업에 따라 선택합니다. 예를 들어 Table Management에서 테이블을 만들 때는 `ddl_user`, 사용자의 조회 권한을 변경할 때는 `app_user`를 사용합니다.

Application 설치에서는 WAS에 `app_user`, `crud_user`, `query_user`, `ddl_user`에 해당하는 네 항목에 로그인 계정을 지정합니다. 같은 계정을 여러 항목에 지정할 수 있습니다. PostgreSQL 설치 SQL은 객체 소유자로 `migration_user` 역할을 추가로 만듭니다. 이 역할은 로그인할 수 없습니다. MySQL 설치 SQL은 설치 전용 계정을 만들지 않습니다.

## 설정 파일

Application 설치 시 최상위 `db.properties`에서 이름을 지정합니다. SQL 생성과 WAS 기동에 같은 파일을 사용합니다. FULL은 기본 이름으로 자동 설치합니다.

| 항목 | 설정 예시 | 용도 |
|---|---|---|
| DB 연결 | `DB_NAME=work` | 서버 주소, 접속할 DB, TLS와 연결 풀 |
| DB 접속 계정 | `APP_USER=CORP_APP` | 로그인과 사용자·권한 관리에 사용할 계정 |
| 업무 테이블 | `table_data=BUSINESS` | 화면에서 생성하는 업무 테이블의 스키마 |
| 사용자 관리 | `hr_data=corp_hr`, `users=corp_users` | 사용자 관리 및 EAI·IM 설정 |
| 테이블 및 권한 관리 | `policy_data=ACL`, `table_registry=TAB_INFO` | 테이블 등록과 권한 관리 |
| 감사 이력 | `log_data=HISTORY`, `audit_log=corp_events` | 감사 이력과 수정·삭제 되돌리기 |
| 시스템 설치 이력 | `flyway_schema_history=INSTALL_LOG` | Flyway 사용 시 설치 이력. DBA 직접 설치에서는 생성하지 않음 |

각 테이블 설정의 제목에는 해당 스키마의 논리 이름을 표시합니다. 위 예시에서 실제 테이블은 `corp_hr.corp_users`, `ACL.TAB_INFO`, `HISTORY.corp_events`입니다. 설치 이력도 `log_data` 설정을 따릅니다.

등호 왼쪽은 논리 이름, 오른쪽은 실제 이름입니다. 컬럼명, 함수명, 트리거명, 제약 조건명은 개별 매핑 대상에 포함되지 않습니다.

## 스키마를 하나만 사용하는 경우

DBA가 ApplContainer 전용 스키마로 `TEST`를 지정하고 사용자 테이블 이름을 `TABLE`로 정했다면 아래 항목을 수정합니다. 따옴표는 입력하지 않습니다.

```properties
DB_SCHEMA=TEST
users=TABLE
table_registry=App_Registry
audit_log=AUDIT_LOG
```

`table_data`, `hr_data`, `log_data`, `policy_data`는 기본값으로 둡니다. 시스템 테이블과 업무 테이블이 모두 `TEST`에 생성됩니다. 업무 테이블 목록에서는 시스템 테이블이 제외됩니다. 다른 서비스의 테이블이 있는 스키마는 사용하지 않습니다.

- PostgreSQL에서 `DB_NAME`은 접속할 데이터베이스입니다. `DB_SCHEMA`는 그 안의 스키마입니다. DBA가 `CREATE SCHEMA TEST`로 생성했다면 실제 이름은 `test`입니다. 대문자를 유지하려면 `CREATE SCHEMA "TEST"`로 생성합니다.
- MySQL에서 `DB_SCHEMA`는 데이터베이스 이름입니다. `DB_NAME`은 비워 두거나 같은 이름을 지정합니다. 대소문자를 구분하려면 설치 전에 `SELECT @@lower_case_table_names` 결과가 `0`인지 확인합니다.
- SQL 입력 화면에서 PostgreSQL은 큰따옴표가 없는 이름을 소문자로 처리합니다. 대문자 이름은 `SELECT * FROM "TEST"."ASSETS"`처럼 입력합니다.
- MySQL은 입력한 이름의 대소문자를 유지합니다. 스키마·테이블·컬럼 이름을 실제 이름과 맞춥니다. `SELECT * FROM TEST.ASSETS` 또는 `` SELECT * FROM `TEST`.`ASSETS` ``처럼 입력합니다. 기존 큰따옴표 표기도 지원합니다.

스키마를 분리할 때는 `DB_SCHEMA=`를 비워 두고 각 스키마의 실제 이름을 지정합니다. 일부 스키마만 합치거나 대소문자로만 구분하는 설정은 사용할 수 없습니다.

## 설치 시 확인할 이름

| 구분 | 규칙 |
|---|---|
| 시스템 스키마·테이블 | 영문자로 시작하고 영문 대소문자, 숫자, 밑줄만 사용. 최대 63자 |
| 네이티브 설치 SQL의 계정명 | 영문자로 시작하고 영문자, 숫자, 밑줄, 마침표, 하이픈 사용. PostgreSQL 최대 63자, MySQL 최대 32자 |
| 업무 테이블·컬럼 | 두 DB에서 함께 사용할 때는 영문 소문자와 숫자, 밑줄로 작성하고 63바이트 이내로 지정하는 것을 권장 |

- 시스템 테이블의 실제 이름은 대소문자를 무시하고 비교했을 때도 서로 달라야 합니다.
- DB 예약어와 시스템 스키마 이름을 피합니다. `pg_`, `appl_work_`, `appl_saved_`로 시작하는 이름은 설치에 사용하지 않습니다.
- PostgreSQL의 분리형 설치에서는 `init_system_data`와 `init_table_data`를 임시 스키마로 사용합니다. 설치 과정에서 `init_table_data`의 이름을 업무 스키마 이름으로 바꾸고, 시스템 테이블을 옮긴 뒤 `init_system_data`를 삭제합니다. 두 이름은 최종 스키마에 지정할 수 없습니다.
- `table_data`는 업무 테이블을 저장하는 위치입니다. 두 DB 모두 `policy_data`에 등록 정보와 권한을 보관합니다. 업무 테이블명은 등록·권한 관리에 쓰는 시스템 테이블명과 겹치지 않게 지정합니다.

### PostgreSQL 제약 조건 이름

다음 세 테이블은 설치 SQL에서 자동 생성된 제약 조건을 이름으로 참조합니다. 접미사를 붙인 이름까지 63자 이내여야 합니다.

| 논리 이름 | 접미사 | 테이블명 최대 길이 |
|---|---|---|
| `row_permissions` | `_table_id_user_id_fkey` | 41자 |
| `table_registry` | `_schema_name_check` | 45자 |
| `update_undo` | `_pkey` | 58자 |

## 업무 테이블과 컬럼 이름 예시

기존 시스템 테이블에서 사용하는 표현입니다. 새 업무 테이블의 이름을 정할 때 참고합니다. 업무 데이터의 컬럼명이나 기본 키 이름은 사용자가 선택할 수 있습니다.

| 대상 | 표기 | 예 |
|---|---|---|
| 테이블 | 대상과 용도를 소문자로 쓰고 단어를 밑줄로 구분 | `user_attributes`, `table_registry`, `audit_log` |
| 내부 식별자 | 자체 식별자는 `id`, 참조 대상은 `대상_id` | `id`, `user_id`, `table_id` |
| 시각 | 발생한 사건에 `_at` 사용 | `created_at`, `updated_at`, `occurred_at` |
| 상태 | 참·거짓의 의미가 드러나는 이름 | `active`, `enabled`, `public_read` |
| 요청과 작업 | 요청 단위와 여러 행을 묶는 작업 단위를 구분 | `request_id`, `operation_id` |
| 인덱스 | 직접 이름을 정할 때 테이블과 대상 컬럼 뒤에 `_idx` 사용 | `audit_log_operation_id_idx` |

기본 키·고유 키·외래 키 이름은 DB가 자동으로 정하는 경우가 많습니다. PostgreSQL의 `users_pkey`와 MySQL의 `PRIMARY`처럼 실제 이름이 다를 수 있습니다. 테이블명을 매핑해도 SQL에 명시한 인덱스·트리거 이름은 원래 이름을 유지할 수 있습니다.

## DBA 직접 설치 시 확인할 사항

1. [최초 설치 절차](../installation/NATIVE-DB.txt)에 따라 SQL을 생성하고 `01-accounts.sql`의 계정 수와 소유자를 확인합니다.
2. `02-create.sql`의 테이블과 함수·트리거 내부 참조, `03-grant.sql`의 권한 부여 대상과 `04-insert.sql`의 적재 대상이 실제 이름과 일치하는지 확인합니다.
3. 설치 후 `05-check.sql`의 결과와 [테이블 정의서](DB-TABLES.md)를 대조합니다. 시스템 테이블의 이름만 달라진 경우에도 컬럼과 제약 조건은 유지합니다.
4. WAS에서 기존 설정을 사용한다면 계정별 권한, 사용자 로그인, 테이블 등록 및 감사 이력 조회까지 확인합니다.
