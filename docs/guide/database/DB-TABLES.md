# DBA용 시스템 테이블 정의서

ApplContainer의 기본 테이블명과 컬럼 정의입니다. DBA가 SQL로 설치하면 PostgreSQL에 14개, MySQL에 15개가 생성됩니다. Flyway가 설치를 관리하면 이력 테이블이 하나 더 생깁니다. 사용자가 생성한 업무 테이블은 집계에서 제외했습니다.

회사에서 지정한 이름을 사용할 때는 [명명 규칙](DB-NAMING.md)에 따라 아래 이름을 설정 파일의 실제 이름과 대조합니다. DBA가 SQL로 설치한 직후에는 `05-check.sql`로 시스템 테이블별 행 수를 확인합니다.

## 테이블 목록

PostgreSQL과 MySQL 모두 업무 테이블은 `table_data`에, 등록 정보와 권한은 `policy_data`에 저장합니다. `DB_SCHEMA`를 지정하면 모든 테이블이 해당 스키마에 생성됩니다.

| 논리 이름 | 기본 스키마 | 용도 |
|---|---|---|
| [`users`](#users) | `hr_data` | 로그인 계정과 관리자 권한 |
| [`user_attribute_columns`](#user_attribute_columns) | `hr_data` | 사용자 목록의 공통 표시 항목 |
| [`user_attributes`](#user_attributes) | `hr_data` | 사용자별 속성값 |
| [`eai_settings`](#eai_settings) | `hr_data` | EAI 로그인·로그아웃 설정 |
| [`im_settings`](#im_settings) | `hr_data` | IM 연결과 증분 동기화 상태 |
| [`table_registry`](#table_registry) | `policy_data` | 관리 대상 업무 테이블과 접근 정책 |
| [`table_permissions`](#table_permissions) | `policy_data` | 사용자별 조회 허용 목록 |
| [`attribute_mappings`](#attribute_mappings) | `policy_data` | 수정·삭제용 속성 매핑 |
| [`row_edit_grants`](#row_edit_grants) | `policy_data` | 특정 행의 수정·삭제 권한 |
| [`row_permissions`](#row_permissions) | `policy_data` | 이전 버전의 행 권한 기록 |
| [`import_requests`](#import_requests) | `policy_data` | Excel·CSV 등록 요청 중복 방지 |
| [`policy_lock`](#policy_lock) | `policy_data` | 권한 변경 동시성 제어 (MySQL 전용) |
| [`audit_log`](#audit_log) | `log_data` | 데이터·스키마·관리 작업 이력 |
| [`update_undo`](#update_undo) | `log_data` | 최근 수정·삭제 되돌리기 검증 |
| [`bulk_update_previews`](#bulk_update_previews) | `log_data` | 일괄 수정·삭제 미리보기 검증 |
| [`flyway_schema_history`](#flyway_schema_history) | `log_data` | Flyway를 사용할 때만 생성되는 마이그레이션 이력 |

## 읽는 방법

- 순서는 PostgreSQL / MySQL의 물리 컬럼 순서입니다. `—`는 해당 DB에 없는 컬럼 또는 명시한 기본값이 없음을 뜻합니다.
- NULL 열의 Y는 NULL 허용, N은 필수입니다. 한 DB에만 있는 컬럼은 그 DB의 조건을 표시합니다.
- PK는 기본 키, UK는 고유 키, FK는 외래 키입니다. 아래에 명시한 FK에는 모두 `ON DELETE CASCADE`가 적용됩니다. 감사 이력에는 FK가 없습니다.
- 자동 증가는 PostgreSQL의 `GENERATED ALWAYS AS IDENTITY`, MySQL의 `AUTO_INCREMENT`입니다. MySQL에서 `TINYINT(1)`은 참·거짓 값으로 사용합니다.
- 현재 시각은 PostgreSQL의 `CURRENT_TIMESTAMP`, MySQL의 `CURRENT_TIMESTAMP(6)`입니다. MySQL의 WAS 연결은 UTC를 사용합니다. 기본값은 행을 등록할 때 적용되며 변경 시각은 애플리케이션에서 갱신합니다.

## 계정과 연동 설정

### users

PK `id` · UK `username`, `external_id` 각각

사용자 역할은 ADMIN 또는 USER입니다. 메인 관리자는 활성 ADMIN이어야 합니다. PostgreSQL은 부분 고유 인덱스 `main_admin_unique`, MySQL은 `main_guard`의 고유 키로 메인 관리자를 최대 한 명만 허용합니다. 트리거를 사용하면 DB에서도 메인 관리자 삭제와 보호 해제를 차단합니다. 트리거가 없는 설치에서는 사용자 정보와 권한도 WAS에서만 변경합니다.

| 순서 | 컬럼 | PostgreSQL | MySQL | NULL | 기본값 | 설명 |
|---|---|---|---|---|---|---|
| 1 / 1 | `id` | `BIGINT` | `BIGINT` | N | 자동 증가 | 내부 사용자 ID |
| 2 / 2 | `username` | `VARCHAR(100)` | `VARCHAR(100)` | N | — | 로그인 ID |
| 3 / 3 | `password_hash` | `VARCHAR(100)` | `VARCHAR(100)` | N | — | 로컬 비밀번호의 BCrypt 해시. IM으로 만든 계정은 로컬 로그인을 막기 위해 `!` 저장 |
| 4 / 4 | `role` | `VARCHAR(10)` | `VARCHAR(10)` | N | — | 애플리케이션 권한 |
| 5 / 5 | `main_admin` | `BOOLEAN` | `TINYINT(1)` | N | false | 메인 관리자 여부 |
| 6 / 6 | `active` | `BOOLEAN` | `TINYINT(1)` | N | true | 계정 사용 여부 |
| — / 7 | `main_guard` | — | `TINYINT` | Y | 생성식 | 메인 관리자는 1, 나머지는 NULL. MySQL 저장 생성 컬럼 |
| 7 / 8 | `external_id` | `TEXT` | `VARCHAR(255)` | Y | — | 외부 시스템의 사용자 식별자 |
| 8 / 9 | `updated_at` | `TIMESTAMPTZ` | `DATETIME(6)` | N | 현재 시각 | 계정 정보 변경 시각 |
| 9 / 10 | `im_managed` | `BOOLEAN` | `TINYINT(1)` | N | false | IM 동기화 대상 여부 |
| 10 / 11 | `im_employed` | `BOOLEAN` | `TINYINT(1)` | N | false | IM에서 확인한 재직 여부 |
| 11 / 12 | `im_generation` | `BIGINT` | `BIGINT` | N | 0 | 재직 상태 변경 시 기존 세션의 유효성을 확인하는 번호 |
| 12 / 13 | `im_keys` | `TEXT` | `TEXT` | Y | — | IM이 관리하는 속성 키와 퇴직 여부를 담은 JSON |

IM 계정의 `im_keys`에는 속성 이름을 JSON 배열로 저장합니다. 퇴직을 확인하면 `{"keys":["사번","이름"],"retired":true}` 형식으로 저장합니다. `im_employed=false`만으로는 전체 조회 누락과 퇴직을 구별할 수 없습니다. 퇴직 여부는 사용자 속성에 포함하지 않습니다.

### user_attribute_columns

PK `position` · UK `attribute_key`

초기값은 1 사번, 2 이름, 3 팀입니다. 사번은 화면 설정에서 필수입니다. PostgreSQL은 속성 키의 길이를 1~128자로 제한합니다.

| 순서 | 컬럼 | PostgreSQL | MySQL | NULL | 기본값 | 설명 |
|---|---|---|---|---|---|---|
| 1 / 1 | `position` | `INTEGER` | `INT` | N | — | 화면 표시 순서 |
| 2 / 2 | `attribute_key` | `TEXT` | `VARCHAR(128)` | N | — | 표시할 사용자 속성 키 |

### user_attributes

PK `(user_id, attribute_key)` · FK `user_id → users.id`

표시 항목과는 속성 키로 연결합니다. `user_attribute_columns`에 대한 FK는 없습니다. PostgreSQL은 속성 키의 길이를 1~128자로 제한합니다.

| 순서 | 컬럼 | PostgreSQL | MySQL | NULL | 기본값 | 설명 |
|---|---|---|---|---|---|---|
| 1 / 1 | `user_id` | `BIGINT` | `BIGINT` | N | — | 내부 사용자 ID |
| 2 / 2 | `attribute_key` | `TEXT` | `VARCHAR(128)` | N | — | 사용자 속성 키 |
| 3 / 3 | `attribute_value` | `TEXT` | `TEXT` | Y | — | 속성값. 사번의 앞자리 0을 보존하는 문자열 |

### eai_settings

PK `id` · 초기 행 `id = 1`

설정을 저장할 때 `revision`이 일치하는지 확인합니다. 현재 WAS는 요청 IP를 사용하고 확인할 수 없으면 `0.0.0.0`을 사용합니다. 타임아웃은 60초입니다.

| 순서 | 컬럼 | PostgreSQL | MySQL | NULL | 기본값 | 설명 |
|---|---|---|---|---|---|---|
| 1 / 1 | `id` | `INTEGER` | `INT` | N | — | 설정 ID |
| 2 / 2 | `revision` | `BIGINT` | `BIGINT` | N | 0 | 설정 변경 버전 |
| 3 / 3 | `enabled` | `BOOLEAN` | `TINYINT(1)` | N | false | EAI 로그인 사용 여부 |
| 4 / 4 | `endpoint` | `VARCHAR(2048)` | `VARCHAR(2048)` | Y | — | EAI 서버 URL |
| 5 / 5 | `system_id` | `VARCHAR(128)` | `VARCHAR(128)` | Y | — | 시스템 ID |
| 6 / 6 | `login_id` | `VARCHAR(128)` | `VARCHAR(128)` | Y | — | 로그인 인터페이스 ID |
| 7 / 7 | `logout_id` | `VARCHAR(128)` | `VARCHAR(128)` | Y | — | 로그아웃 인터페이스 ID |
| 8 / 8 | `default_ip` | `VARCHAR(64)` | `VARCHAR(64)` | Y | — | 이전 버전의 기본 IP 설정. 현재 미사용 |
| 9 / 9 | `timeout_seconds` | `INTEGER` | `INT` | Y | — | 이전 버전의 타임아웃 설정. 현재 미사용 |

### im_settings

PK `id` · 초기 행 `id = 1`

증분 동기화 시각은 한국 시간 기준의 ISO 형식 문자열입니다. 연결 설정과 암호문은 조회 권한을 제한합니다.

| 순서 | 컬럼 | PostgreSQL | MySQL | NULL | 기본값 | 설명 |
|---|---|---|---|---|---|---|
| 1 / 1 | `id` | `INTEGER` | `INT` | N | — | 설정 ID |
| 2 / 2 | `revision` | `BIGINT` | `BIGINT` | N | 0 | 설정 변경 버전 |
| 3 / 3 | `configuration` | `TEXT` | `TEXT` | Y | — | IM 접속 설정, 조회 SQL, 속성 매핑 및 실행 일정 JSON |
| 4 / 4 | `sealed_password` | `TEXT` | `TEXT` | Y | — | IM 조회 계정 비밀번호 암호문 |
| 5 / 5 | `watermark` | `VARCHAR(32)` | `VARCHAR(32)` | Y | — | 다음 증분 조회 시작 기준 |
| 6 / 6 | `last_success` | `VARCHAR(32)` | `VARCHAR(32)` | Y | — | 최근 증분 동기화 성공 시각 |
| 7 / 7 | `last_failure` | `VARCHAR(32)` | `VARCHAR(32)` | Y | — | 최근 배치 실패 시각 |
| 8 / 8 | `last_attempt` | `VARCHAR(32)` | `VARCHAR(32)` | Y | — | 최근 배치 시도 또는 증분 성공 시각 |

## 업무 테이블 등록과 접근 권한

### table_registry

PK `id` · PostgreSQL UK `(schema_name, table_name)` · MySQL UK `table_name`

PostgreSQL의 schema_name은 설치한 업무 스키마명과 같아야 합니다. MySQL은 업무 카탈로그를 설정에서 가져옵니다. edit_mode에 따라 속성 매핑과 특정 행 지정 중 한 방식만 적용합니다.

| 순서 | 컬럼 | PostgreSQL | MySQL | NULL | 기본값 | 설명 |
|---|---|---|---|---|---|---|
| 1 / 1 | `id` | `BIGINT` | `BIGINT` | N | 자동 증가 | 관리 테이블 ID |
| 2 / — | `schema_name` | `TEXT` | — | N | — | 업무 테이블이 속한 스키마 |
| 3 / 2 | `table_name` | `TEXT` | `VARCHAR(64)` | N | — | 업무 테이블의 실제 이름 |
| 4 / 3 | `relation_id` | `BIGINT` | `BIGINT` | N | — | PostgreSQL OID 또는 MySQL 설치 방식별 식별값(물리 ID, 트리거 식별값, WAS 계산값) |
| 5 / 5 | `public_read` | `BOOLEAN` | `TINYINT(1)` | N | false | 모든 활성 사용자의 조회 허용 여부 |
| 6 / 4 | `metadata_version` | `BIGINT` | `BIGINT` | N | 1 | 구조 버전. MySQL은 구조 변경이 끝날 때까지 기존 버전의 음수로 표시 |
| 7 / 6 | `edit_mode` | `TEXT` | `VARCHAR(10)` | N | ATTRIBUTE | ATTRIBUTE는 속성 매핑, ROW는 특정 행 지정 |

### table_permissions

PK `(table_id, user_id)` · FK `table_id → table_registry.id`, `user_id → users.id`

전체 조회 허용을 켜도 개별 목록은 유지합니다.

| 순서 | 컬럼 | PostgreSQL | MySQL | NULL | 기본값 | 설명 |
|---|---|---|---|---|---|---|
| 1 / 1 | `table_id` | `BIGINT` | `BIGINT` | N | — | 관리 테이블 ID |
| 2 / 2 | `user_id` | `BIGINT` | `BIGINT` | N | — | 조회를 허용한 사용자 ID |

### attribute_mappings

PK `(table_id, attribute_key, column_name)` · FK `table_id → table_registry.id`

일반 사용자는 조회 권한이 있고 모든 조건이 일치할 때만 수정·삭제할 수 있습니다. 비활성 매핑이 있거나 값이 누락되면 차단합니다.

| 순서 | 컬럼 | PostgreSQL | MySQL | NULL | 기본값 | 설명 |
|---|---|---|---|---|---|---|
| 1 / 1 | `table_id` | `BIGINT` | `BIGINT` | N | — | 관리 테이블 ID |
| 2 / 2 | `attribute_key` | `TEXT` | `VARCHAR(128)` | N | — | 비교할 사용자 속성 키 |
| 3 / 3 | `column_name` | `TEXT` | `VARCHAR(64)` | N | — | 업무 테이블에서 비교할 컬럼 |
| 4 / 4 | `active` | `BOOLEAN` | `TINYINT(1)` | N | — | 매핑 활성화 여부 |
| 5 / 5 | `created_at` | `TIMESTAMPTZ` | `DATETIME(6)` | N | 현재 시각 | 매핑 등록 시각 |
| 6 / 6 | `updated_at` | `TIMESTAMPTZ` | `DATETIME(6)` | N | 현재 시각 | 매핑 변경 시각 |

### row_edit_grants

PK `(table_id, user_id, key_type, key_value)` · FK `table_id → table_registry.id`, `user_id → users.id`

사용자에게 테이블 조회 권한도 있어야 합니다. 기본 키를 변경하거나 행을 삭제하면 기존 지정을 해제합니다. 트리거를 끈 설치에서는 WAS가 처리합니다.

| 순서 | 컬럼 | PostgreSQL | MySQL | NULL | 기본값 | 설명 |
|---|---|---|---|---|---|---|
| 1 / 1 | `table_id` | `BIGINT` | `BIGINT` | N | — | 관리 테이블 ID |
| 2 / 2 | `user_id` | `BIGINT` | `BIGINT` | N | — | 수정·삭제를 허용한 사용자 ID |
| 3 / 3 | `key_type` | `TEXT` | `VARCHAR(128)` | N | — | 키 이름과 JDBC 타입 및 DB 타입을 조합한 식별값 |
| 4 / 4 | `key_name` | `TEXT` | `VARCHAR(64)` | N | — | 업무 테이블의 기본 키 컬럼명 |
| 5 / 5 | `key_value` | `TEXT` | `VARCHAR(512)` | N | — | 기본 키 값의 문자열 표현 |
| 6 / 6 | `db_key` | `JSONB` | `VARBINARY(2048)` | N | — | 트리거에서 대조할 원본 키의 JSON 또는 바이너리 표현 |

### row_permissions

PostgreSQL PK `(table_id, user_id, row_key)` · MySQL PK 없음 · 양쪽 모두 FK 없음

이전 데이터를 보존합니다. 현재 수정·삭제 권한 검증에 사용하지 않습니다.

| 순서 | 컬럼 | PostgreSQL | MySQL | NULL | 기본값 | 설명 |
|---|---|---|---|---|---|---|
| 1 / 1 | `table_id` | `BIGINT` | `BIGINT` | N | — | 기존 관리 테이블 ID |
| 2 / 2 | `user_id` | `BIGINT` | `BIGINT` | N | — | 기존 사용자 ID |
| 3 / 3 | `row_key` | `TEXT` | `TEXT` | N | — | 이전 버전의 행 식별값 |

### import_requests

PK `(table_id, request_id)` · FK `table_id → table_registry.id`

| 순서 | 컬럼 | PostgreSQL | MySQL | NULL | 기본값 | 설명 |
|---|---|---|---|---|---|---|
| 1 / 1 | `table_id` | `BIGINT` | `BIGINT` | N | — | 관리 테이블 ID |
| 2 / 2 | `request_id` | `UUID` | `CHAR(36)` | N | — | 업로드 요청 UUID |
| 3 / 3 | `fingerprint` | `TEXT` | `CHAR(64)` | N | — | 파일의 SHA-256 해시 |
| 4 / 4 | `row_count` | `INTEGER` | `INT` | N | — | 등록한 데이터 건수 |

### policy_lock

MySQL 전용 PK `id` · 초기 행 `id = 1`

계정과 속성 변경, 정책 검증에 사용하는 잠금 행입니다. PostgreSQL은 트랜잭션 단위의 advisory lock을 사용합니다.

| 순서 | 컬럼 | PostgreSQL | MySQL | NULL | 기본값 | 설명 |
|---|---|---|---|---|---|---|
| — / 1 | `id` | — | `INT` | N | — | 잠금 대상 ID |

## 감사 이력과 변경 검증

### audit_log

PK `id` · 인덱스 `audit_log_operation_id_idx (operation_id, table_id, id)`

PostgreSQL 인덱스에는 operation_id가 있는 행만 포함됩니다. 사용자나 테이블이 사라져도 이력을 유지할 수 있도록 FK가 없습니다.

| 순서 | 컬럼 | PostgreSQL | MySQL | NULL | 기본값 | 설명 |
|---|---|---|---|---|---|---|
| 1 / 1 | `id` | `BIGINT` | `BIGINT` | N | 자동 증가 | 감사 이벤트 ID |
| 2 / 2 | `actor_id` | `BIGINT` | `BIGINT` | N | — | 작업 사용자 ID. 자동 동기화는 0 |
| 3 / 3 | `table_id` | `BIGINT` | `BIGINT` | Y | — | 관리 테이블 ID. 등록 전 실패나 사용자 설정 변경 시 NULL 가능 |
| 10 / 4 | `target_name` | `TEXT` | `VARCHAR(64)` | Y | — | 테이블 ID가 없을 때에도 남길 수 있는 대상 이름 |
| 4 / 5 | `row_key` | `TEXT` | `TEXT` | Y | — | 대상 행 또는 관리 항목의 식별값 |
| 5 / 6 | `operation` | `TEXT` | `VARCHAR(64)` | N | — | 작업 유형 |
| 6 / 7 | `before_value` | `TEXT` | `LONGTEXT` | Y | — | 변경 전 값 또는 요약 |
| 7 / 8 | `after_value` | `TEXT` | `LONGTEXT` | Y | — | 성공 시 변경 후 값 또는 요약. 실패 시 원인·확인 방법과 DB 오류 코드 등을 담은 JSON |
| 8 / 10 | `occurred_at` | `TIMESTAMPTZ` | `DATETIME(6)` | N | 현재 시각 | 이력 기록 시각 |
| 9 / 9 | `result` | `TEXT` | `VARCHAR(16)` | N | SUCCESS | 실행 결과. MySQL 구조 변경에는 PENDING, RECOVERY_NEEDED(화면의 복구 필요), RECOVERED도 사용 |
| 11 / 11 | `request_id` | `UUID` | `CHAR(36)` | Y | — | 요청 UUID |
| 12 / 12 | `actor_role` | `TEXT` | `VARCHAR(10)` | Y | — | 실행 당시 사용자 Role |
| 13 / 13 | `operation_id` | `UUID` | `CHAR(36)` | Y | — | 같은 작업의 개별 이력과 되돌리기를 연결하는 UUID |

### update_undo

PK `(actor_id, table_id, row_slot)` · FK `actor_id → users.id`, `table_id → table_registry.id`

MySQL은 `(table_id, row_stamp)` 인덱스를 추가로 사용합니다. 복원할 원래 값은 편집 화면에서 보관하며 이 테이블에는 검증값을 저장합니다.

| 순서 | 컬럼 | PostgreSQL | MySQL | NULL | 기본값 | 설명 |
|---|---|---|---|---|---|---|
| 1 / 1 | `actor_id` | `BIGINT` | `BIGINT` | N | — | 변경한 사용자 ID |
| 2 / 2 | `table_id` | `BIGINT` | `BIGINT` | N | — | 관리 테이블 ID |
| 3 / 3 | `operation_id` | `UUID` | `CHAR(36)` | N | — | UPDATE 또는 DELETE 작업 UUID |
| 4 / 4 | `fingerprint` | `CHAR(64)` | `CHAR(64)` | N | — | 변경 전후 값과 작업 범위의 검증 해시 |
| 5 / 5 | `row_stamp` | `TEXT` | `CHAR(64)` | N | — | 수정 시 PostgreSQL xmin·ctid 조합 또는 MySQL 기본 키 해시. 삭제 시 기본 키 재사용을 확인하는 검증값 |
| 6 / 6 | `row_slot` | `INTEGER` | `INT` | N | 0 | 작업 내 행 순번. 단일 행은 0 |

### bulk_update_previews

PK `(actor_id, table_id)` · FK `actor_id → users.id`, `table_id → table_registry.id`

| 순서 | 컬럼 | PostgreSQL | MySQL | NULL | 기본값 | 설명 |
|---|---|---|---|---|---|---|
| 1 / 1 | `actor_id` | `BIGINT` | `BIGINT` | N | — | 미리보기를 요청한 사용자 ID |
| 2 / 2 | `table_id` | `BIGINT` | `BIGINT` | N | — | 관리 테이블 ID |
| 3 / 3 | `confirmation` | `UUID` | `CHAR(36)` | N | — | 미리보기 확인 UUID |
| 4 / 4 | `fingerprint` | `CHAR(64)` | `CHAR(64)` | N | — | 미리보기와 적용 대상의 일치 여부를 확인하는 해시 |

## Flyway 설치 이력

### flyway_schema_history

PK `installed_rank` · 인덱스 `flyway_schema_history_s_idx (success)`

네이티브 DBA 설치에서는 생성하지 않습니다. Flyway 설치에서는 설치 도구가 관리합니다.

| 순서 | 컬럼 | PostgreSQL | MySQL | NULL | 기본값 | 설명 |
|---|---|---|---|---|---|---|
| 1 / 1 | `installed_rank` | `INTEGER` | `INT` | N | — | 마이그레이션 적용 순번 |
| 2 / 2 | `version` | `VARCHAR(50)` | `VARCHAR(50)` | Y | — | 마이그레이션 버전 |
| 3 / 3 | `description` | `VARCHAR(200)` | `VARCHAR(200)` | N | — | 변경 내용 |
| 4 / 4 | `type` | `VARCHAR(20)` | `VARCHAR(20)` | N | — | 마이그레이션 유형 |
| 5 / 5 | `script` | `VARCHAR(1000)` | `VARCHAR(1000)` | N | — | 실행 스크립트 이름 |
| 6 / 6 | `checksum` | `INTEGER` | `INT` | Y | — | 적용한 내용의 체크섬 |
| 7 / 7 | `installed_by` | `VARCHAR(100)` | `VARCHAR(100)` | N | — | 실행 계정 |
| 8 / 8 | `installed_on` | `TIMESTAMP` | `TIMESTAMP` | N | 현재 시각 | 실행 시각 |
| 9 / 9 | `execution_time` | `INTEGER` | `INT` | N | — | 실행 시간(ms) |
| 10 / 10 | `success` | `BOOLEAN` | `TINYINT(1)` | N | — | 성공 여부 |
