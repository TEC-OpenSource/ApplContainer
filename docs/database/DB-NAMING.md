# DB 명명 규칙

설치 전에 회사 표준에 맞춰 스키마와 시스템 테이블의 실제 이름을 지정할 수 있습니다. [테이블 정의서](DB-TABLES.md)의 논리 이름은 그대로 사용합니다. 설정 파일을 변경해도 기존 DB의 객체 이름은 바뀌지 않습니다.

## 설정 파일

| 파일 | 작성자 | 적용 범위 |
|---|---|---|
| `db.properties` | WAS 담당자 | 네이티브 DB 접속 계정과 스키마·테이블 이름. DBA용 SQL 생성에도 사용 |
| `db-names.properties` | DBA | 계정명과 물리 이름만 지정. 비밀번호 없이 SQL을 생성하거나 Flyway 신규 설치에 사용 |

두 파일을 따로 관리한다면 아래처럼 같은 이름을 지정합니다. 네이티브 설치에서 한 파일로 SQL을 생성하고 WAS에 연결할 때는 `db.properties`만 준비합니다.

| 대상 | db.properties | db-names.properties |
|---|---|---|
| 사용자 관리 계정 | `META_USER=corp_meta` | `app_meta_user=corp_meta` |
| 업무 데이터 계정 | `CRUD_USER=corp_writer` | `app_crud=corp_writer` |
| SQL 조회 계정 | `QUERY_USER=corp_reader` | `app_query=corp_reader` |
| 테이블 구조 관리 계정 | `DDL_USER=corp_ddl` | `app_ddl=corp_ddl` |
| 사용자 스키마 | `hr_data=corp_hr` | `hr_data=corp_hr` |
| 사용자 테이블 | `users=app_meta` | `users=app_meta` |
| 감사 이력 | `audit_log=corp_events` | `audit_log=corp_events` |

위 예시는 DBA가 직접 설치할 때 사용합니다. Flyway로 설치하면 임시 스키마 이름인 `app_meta`를 테이블명으로 지정할 수 없습니다. 이때는 `users=corp_accounts`처럼 다른 이름을 사용합니다.

위 설정으로 사용자 테이블은 `corp_hr.app_meta`, 감사 이력은 `log_data.corp_events`가 됩니다. 왼쪽은 논리 이름, 오른쪽은 실제 이름입니다. 스키마와 테이블은 따로 지정합니다. 컬럼명, 함수명, 트리거명, 제약 조건명은 개별 매핑 대상에 포함되지 않습니다.

## 스키마를 하나만 사용하는 경우

DBA가 ApplContainer 전용 스키마로 `TEST`를 지정하고 사용자 테이블 이름을 `TABLE`로 정했다면 아래 항목을 수정합니다. 따옴표는 입력하지 않습니다.

```properties
DB_SCHEMA=TEST
users=TABLE
table_registry=App_Registry
audit_log=AUDIT_LOG
```

`table_data`, `hr_data`, `log_data`, `app_policy`는 기본값으로 둡니다. 시스템 테이블과 업무 테이블이 모두 `TEST`에 생성됩니다. 업무 테이블 목록에서는 시스템 테이블이 제외됩니다. 다른 서비스의 테이블이 있는 스키마는 사용하지 않습니다.

- PostgreSQL에서 `DB_NAME`은 접속할 데이터베이스입니다. `DB_SCHEMA`는 그 안의 스키마입니다. DBA가 `CREATE SCHEMA TEST`로 생성했다면 실제 이름은 `test`입니다. 대문자를 유지하려면 `CREATE SCHEMA "TEST"`로 생성합니다.
- MySQL에서 `DB_SCHEMA`는 데이터베이스 이름입니다. `DB_NAME`은 비워 두거나 같은 이름을 지정합니다. 대소문자를 구분하려면 설치 전에 `SELECT @@lower_case_table_names` 결과가 `0`인지 확인합니다.
- ApplContainer SQL 입력 화면에서 대문자를 유지할 업무 테이블명은 큰따옴표로 감쌉니다. 예를 들어 `SELECT * FROM "TEST"."ASSETS"`로 조회합니다.

스키마를 분리할 때는 `DB_SCHEMA=`를 비워 두고 각 스키마의 실제 이름을 지정합니다. 일부 스키마만 합치거나 대소문자로만 구분하는 설정은 사용할 수 없습니다.

## 설치 시 확인할 이름

| 구분 | 규칙 |
|---|---|
| 시스템 스키마·테이블 | 영문자로 시작하고 영문 대소문자, 숫자, 밑줄만 사용. 최대 63자 |
| 네이티브 설치 SQL의 계정명 | 영문자로 시작하고 영문자, 숫자, 밑줄, 마침표, 하이픈 사용. PostgreSQL 최대 63자, MySQL 최대 32자 |
| Flyway 설치용 이름 파일 | 계정명은 영문 소문자로 시작하고 소문자, 숫자, 밑줄만 사용. 계정 다섯 개를 구분 |
| 업무 테이블·컬럼 | 두 DB에서 함께 사용할 때는 영문 소문자와 숫자, 밑줄로 작성하고 63바이트 이내로 지정하는 것을 권장 |

- 시스템 테이블의 실제 이름은 대소문자를 무시하고 비교했을 때도 서로 달라야 합니다.
- DB 예약어와 시스템 스키마 이름을 피합니다. `pg_`, `appl_work_`, `appl_saved_`로 시작하는 이름은 설치에 사용하지 않습니다.
- PostgreSQL의 분리형 설치에서는 `app_meta`와 `managed_data`를 임시 스키마로 사용합니다. 두 이름은 최종 스키마에 지정할 수 없습니다. 네이티브 설치에서는 `app_meta`를 **테이블명**으로 사용할 수 있습니다.
- `table_data`는 업무 테이블을 저장하는 위치입니다. MySQL에서는 `app_policy`에 등록 정보와 권한을 보관합니다. 업무 테이블명은 등록·권한 관리에 쓰는 시스템 테이블명과 겹치지 않게 지정합니다.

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
2. `02-install.sql`의 테이블, 외래 키, 함수·트리거 내부 참조와 권한 부여 대상이 실제 이름과 일치하는지 확인합니다.
3. 설치 후 `03-check.sql`의 결과와 [테이블 정의서](DB-TABLES.md)를 대조합니다. 시스템 테이블의 이름만 달라진 경우에도 컬럼과 제약 조건은 유지합니다.
4. WAS에서 기존 설정을 사용한다면 계정별 권한, 사용자 로그인, 테이블 등록 및 감사 이력 조회까지 확인합니다.
