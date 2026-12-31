# 애플리케이션 구성

## 구성

```text
Containerfile, compose.yaml         애플리케이션과 PostgreSQL 실행
compose.mysql*.yaml                 MySQL과 함께 실행하거나 외부 MySQL에 연결
.mvn/wrapper, mvnw, mvnw.cmd       Maven 배포판과 체크섬
db/init/, db/mysql/                 PostgreSQL 및 MySQL 계정과 DB 초기화
docs/guide/                         설치·운영·개발 문서와 예제 실행 순서
docs/agent/                         AI 작업 지침
example/                            SQL과 파일 등록 예제
example/fixtures/                   개발 DB에 직접 적용하는 테스트 데이터
frontend/build.xml                  로컬 브라우저 라이브러리 패키징
src/main/java/dev/applcontainer/
  authentication, authorization     로그인, 초기 계정, 테이블·행 권한
  metadata, table                   JDBC 메타데이터와 관리 테이블 탐색
  schema                            CREATE·ALTER 파서, 공통 테이블 정의, 생성·등록·변경
  data                              행 조회, 동시성 검사, CRUD, xlsx 등록
  sql                               SELECT 파서, 조회 실행 및 결과 변환
  audit, database                   감사 기록, 연결 풀, JDBC 타입과 방언
  web                               페이지 및 JSON API, 오류 응답
src/main/resources/
  db/migration/postgresql/, mysql/  DB별 Flyway 마이그레이션
  templates/, static/               Thymeleaf, 화면별 JS 모듈, 공통 CSS
src/test/java/                      JUnit 단위·HTTP 통합 테스트
```

Spring MVC 컨트롤러는 화면과 요청 DTO를 처리합니다. Table Explorer는 조회 전용입니다. Data Editor의 폼 입력과 SQL 직접 입력은 같은 `DataService`를 호출합니다. 서비스가 서버에서 사용자·테이블·행 권한을 검사한 후 Repository가 JDBC 메타데이터로 확인한 식별자와 바인딩한 값으로 SQL을 실행합니다. 조회·권한·스키마 관리를 기능별 패키지로 구분하며, 업무 테이블마다 Entity나 마이그레이션 파일을 추가할 필요가 없습니다.

### 데이터베이스

PostgreSQL은 한 DB 안에서 스키마 네 개를 사용하고 MySQL은 같은 이름의 데이터베이스 네 개를 사용합니다. 업무 테이블은 `table_data`에 생성합니다. 외부 DB는 단일 스키마로도 구성할 수 있습니다. [테이블 정의서](../database/DB-TABLES.md)와 [MySQL 구성](../database/MYSQL.md)에서 두 DB의 차이를 확인할 수 있습니다.

| 영역 | 저장 정보 |
| --- | --- |
| `hr_data.users`, `user_attributes` | 내부 ID, 로그인·BCrypt 해시, Role, 보호·활성 상태, 외부 ID, 문자열 속성 |
| `hr_data.user_attribute_columns` | 사용자 목록에 표시할 속성과 순서 |
| `hr_data.eai_settings`, `im_settings` | EAI 설정, IM 연결 정보와 증분 동기화 상태 |
| `policy_data.table_registry`, `table_permissions` | 물리 테이블 식별자와 구조 버전, 전체·개별 조회 권한, 수정·삭제 권한 방식 |
| `policy_data.attribute_mappings`, `row_edit_grants`, `row_permissions` | 활성 속성 매핑, 사용자와 기본 키별 수정·삭제 권한, 읽기 전용 행 권한 기록 |
| `policy_data.import_requests` | Excel·CSV 요청 ID, 파일 SHA-256, 등록 행 수 |
| `log_data.audit_log` | 사건 ID, 요청 ID, 작업자·Role, 테이블·행, 변경 전후 값과 결과 |
| `log_data.update_undo` | 사용자·테이블별 최근 UPDATE 또는 DELETE의 작업 ID, 검증용 해시와 행 식별 정보 |
| `log_data.bulk_update_previews` | 사용자·테이블별 최근 일괄 UPDATE 또는 DELETE의 확인 ID와 검증용 해시 |
| `log_data.flyway_schema_history` | Flyway 설치에서만 사용하는 마이그레이션 이력 |

기존 DB에 V6을 적용하면 개별 행 지정만 있던 테이블은 특정 행 지정 방식을 유지합니다. 두 설정이 함께 있거나 설정이 없는 테이블은 사용자 속성 매핑을 적용합니다. 선택하지 않은 방식의 설정도 보관합니다.

개별 행 권한은 사용자 ID, 테이블 ID, 기본 키의 이름·타입·값으로 식별합니다. 업무 테이블에 처음 행 권한을 부여하면 PostgreSQL 트리거를 설치합니다. 이후 행 삭제, 기본 키 값 변경, 테이블 초기화 시 같은 트랜잭션에서 해당 지정을 해제합니다. 애플리케이션에서 기본 키 정의를 바꿀 때도 기존 지정을 해제합니다.

요청은 DB에서 활성 계정과 현재 Role을 다시 조회합니다. 조회와 데이터 변경은 정책 트랜잭션의 공유 advisory lock을 획득합니다. 관리 설정 변경과 DDL은 같은 키에 배타 잠금을 획득합니다. 먼저 승인된 작업은 완료까지 진행하며 정책 변경이 커밋된 후 시작한 요청은 새 정책을 봅니다. 트리거 방식에서는 사용자 계정·속성의 직접 DB 변경에도 트리거로 같은 잠금을 적용합니다. 관리자 설정은 여러 테이블을 일괄 보호하기 위해 DB당 하나의 잠금을 사용합니다. 운영자가 업무 테이블을 직접 변경하는 동안에는 WAS 쓰기를 중지합니다.

### 테이블 조회와 캐시

Table Explorer와 Data Editor는 `GET /api/tables/{id}/grid`로 테이블 구조와 첫 행 묶음을 함께 받습니다. 이후에는 `offset`과 첫 응답의 `snapshot`을 보내 `GRID_LIMIT`까지 불러옵니다. 서버는 한 행을 더 읽어 다음 데이터가 있는지 확인합니다. 기본 키가 없는 테이블은 일정한 순서를 보장할 수 없어 조회를 나누지 않습니다.

단일 WAS에서 Caffeine으로 테이블 구조와 행 데이터, 행 변경 감지용 해시를 공유합니다. 사용자 정보와 권한 판정 결과는 캐시에 넣지 않습니다. 요청마다 DB에서 계정, 조회 권한, 물리 테이블 식별자와 수정 권한 정책을 확인합니다. 조회 도중 구조나 데이터, 권한이 바뀌면 HTTP 409를 반환하고 화면에서 한 번 다시 읽습니다. 조회 권한이 없어지면 HTTP 403을 반환하고 표시 중인 데이터를 지웁니다.

업무 데이터 변경과 감사 이력이 커밋되면 해당 테이블의 이전 데이터 캐시를 사용하지 않습니다. 테이블 등록·구조 변경·삭제와 화면의 **새로고침**은 구조 캐시도 무효화합니다. 한 행 수정 시 화면은 저장 응답으로 해당 행만 갱신합니다. 일괄 작업은 변경 후 목록을 다시 불러옵니다.

SQL Query, 기존 범위 조회 API(`GET /api/tables/{id}/rows?offset=0&limit=100`), 변경 미리보기와 저장·복원은 DB를 직접 사용합니다. DB에서 직접 변경하거나 다른 WAS에서 쓴 내용은 캐시 만료 전까지 반영되지 않을 수 있습니다. 이 경우 [캐시 설정](DEVELOPMENT.md)을 확인합니다.

### 데이터와 구조 변경

데이터를 변경할 때는 CRUD 연결에서 행을 잠그고 현재 값 전체, 조회 당시 SHA-256, 요청의 구조 버전을 확인합니다. 수정·삭제와 감사 기록은 같은 트랜잭션입니다. PostgreSQL 잠금 대기는 5초로 제한하며 데드락과 오래된 행·구조는 HTTP 409로 응답합니다. SQL 조회는 실행이 끝날 때까지 정책 공유 잠금을 유지합니다. Excel·CSV 등록은 같은 DB에서 요청 ID를 선점하고 모든 행과 감사 기록을 함께 커밋합니다.

구조 변경은 `AlterParser`가 해석한 `TableDefinition.Change`를 기준으로 처리합니다. `SchemaPlan`은 실제 테이블을 만들지 않고 컬럼과 키, 예상 손실, NULL과 중복 여부를 확인합니다. 적용 직전에 권한, 버전, 구조, 행 수와 영향을 받는 매핑을 다시 대조합니다. 두 DB 모두 기존 테이블에 직접 ALTER를 실행합니다.

테이블 삭제는 `SchemaService`에서 등록 ID로 업무 테이블을 찾고 DB 방언에 맞춰 `DROP TABLE` 한 문장을 만듭니다. 관리자와 물리 테이블을 확인한 뒤 구조, 행 수, 권한, 마지막 변경 이력을 미리보기와 비교합니다. 정책 잠금은 실행이 끝날 때까지 유지합니다. 등록 정보를 삭제하면 외래 키로 연결된 권한과 되돌리기 정보도 삭제됩니다. 감사 이력은 삭제하지 않습니다. 과거 이력의 테이블명은 삭제 기록에 남긴 이름과 등록 ID로 찾습니다.

PostgreSQL은 원본 테이블을 잠근 뒤 변경, 권한 처리와 감사 기록을 같은 트랜잭션으로 확정합니다. MySQL은 별도 APP 연결에서 정책 잠금을 유지합니다. DDL을 실행하기 전에 기존 등록 버전과 작업 이력을 함께 저장합니다. 변경이 끝난 뒤 실제 구조를 대조하고 권한, 버전과 성공 이력을 함께 반영합니다. [MySQL 복구 절차](../database/MYSQL.md#테이블-구조-변경)에서 중단 시 처리 기준을 확인할 수 있습니다.

Data Editor의 일괄 UPDATE와 DELETE는 미리보기에서 대상 행을 기본 키 순으로 조회하고 모든 행의 권한을 확인합니다. 적용할 때는 행을 잠근 뒤 SQL, 구조 버전과 전체 행의 값이 미리보기와 일치하는지 다시 확인합니다.

되돌릴 때 필요한 값은 Data Editor 탭의 메모리에 보관합니다. UPDATE는 바뀐 컬럼의 이전 값, DELETE는 삭제 전 행 전체입니다. `update_undo`에는 사용자·테이블별로 작업 ID와 요청을 검증할 해시, 행을 대조할 값만 남깁니다. 일괄 작업은 행 수와 기본 키 순서까지 검증하므로 일부 행만 골라 복원할 수 없습니다.

- UPDATE를 되돌릴 때는 기본 키로 행을 잠그고 현재 권한과 값을 다시 확인합니다. PostgreSQL은 행의 `xmin`과 `ctid`를 비교합니다. MySQL은 UPDATE·DELETE 트리거로 되돌리기 정보를 지웁니다. 트리거를 끈 경우 WAS가 같은 CRUD 트랜잭션에서 처리합니다.
- DELETE를 되돌릴 때는 삭제 전 값과 복원 후 실제 값에 현재 권한을 적용합니다. 기본 키가 재사용됐거나 고유 키가 충돌하면 전체 복원을 취소합니다. 외부에서 같은 키를 다시 등록했다가 삭제하면 WAS가 키 재사용을 감지하지 못할 수 있습니다. 삭제 시 해제된 개별 행 권한은 복원하지 않습니다.

원래 작업과 복원 이력을 같은 `operation_id`로 연결합니다. 되돌리기 요청 사용 처리, 행 변경과 감사 기록은 같은 트랜잭션에서 커밋합니다.

## SQL 실행과 보안

| 기본 DB 계정 | 사용 범위 |
| --- | --- |
| `app_user` | 로그인, 사용자·테이블 등록 정보와 권한 관리, 감사 이력 조회 |
| `crud_user` | 등록된 테이블의 데이터 조작, Excel 요청 중복 검사, 감사 기록 추가 |
| `query_user` | 등록된 업무 테이블 조회. 사용자별 허용 목록은 매 요청에서 추가 검증 |
| `ddl_user` | 업무 테이블 생성·구조 변경·삭제, 등록 정보 관리 및 감사 기록 추가 |
| `migration_user` | Flyway 시스템 스키마 마이그레이션 |

각 용도에 독립된 연결을 사용합니다. 상위 네 용도는 별도 HikariCP 풀을 사용하고 Flyway는 마이그레이션 전용 계정으로 접속합니다. DB 초기화에 사용하는 PostgreSQL 슈퍼유저 비밀번호는 애플리케이션 컨테이너에 전달하지 않습니다.

네이티브 DB는 DBA가 설치 SQL을 실행하므로 WAS가 Flyway 계정으로 접속하지 않습니다. 여러 용도에 한 계정을 지정해도 연결 풀은 용도별로 유지합니다. SQL Query의 읽기 전용 트랜잭션과 사용자 권한 검사는 유지되지만, DB에 직접 접속하면 계정에 부여된 권한이 모두 적용됩니다.

- **SELECT**는 토큰화 후 제한 문법 파서가 전체 문장을 소비해야 실행됩니다. 컬럼·별칭·테이블을 검증한 뒤 서버가 SQL을 다시 작성하고 조건값을 바인딩합니다. `DISTINCT`, `AS`, 등가 INNER·LEFT·RIGHT·FULL JOIN, CROSS JOIN과 Self Join, 비교·`LIKE`·`IS NULL` 조건, `AND`·`OR`, `GROUP BY`, `ORDER BY`, `LIMIT`·`OFFSET`과 `COUNT`, `MIN`, `MAX`, `SUM`, `AVG`를 지원합니다. 서브쿼리, CTE, 임의 함수, 주석, 복수 문장과 그 밖의 미지원 구문은 거부합니다.
- **CREATE TABLE**은 공통 `TableDefinition`으로 변환합니다. 컬럼·타입 인자·키·Identity를 검증하고 선택한 DB에 맞는 DDL을 생성합니다. 정수, 고정·가변 문자열, TEXT, DECIMAL/NUMERIC, REAL, DOUBLE PRECISION, BOOLEAN, DATE, TIMESTAMP와 리터럴 기본값, PK, UNIQUE, 컬럼 설명(`COMMENT`)을 지원합니다. 생성 화면에서는 CTAS, 임시 테이블, 함수 기본값, 트리거, DROP TABLE 등을 실행할 수 없습니다.
- **조회 결과**는 `ResultSetMetaData`에서 얻은 컬럼 순서와 값 배열로 전달합니다. 중복된 표시 이름, NULL, 데이터가 없는 결과도 열 구조를 유지합니다. 조회 전용 트랜잭션, SQL 및 DB 제한 시간, 행 수와 동시 실행 제한은 관리자에게도 적용됩니다.
- **웹 보안**은 Spring Security의 세션 로그인, CSRF 토큰, POST 로그아웃, HttpOnly·SameSite 쿠키를 사용합니다. 사용자 값은 텍스트로 렌더링하고 DB 오류는 사용자용 메시지로 변환합니다. 감사 기록은 인증정보를 나타내는 컬럼명을 제외합니다. SQL 입력 원문이나 로그인 비밀번호를 업무 변경 이력에 저장하지 않습니다.

## 이식성과 범위

JDBC URL로 방언과 Flyway 스크립트를 선택합니다. 테이블 정의, SQL 검증, 사용자 권한 및 감사 서비스는 공통입니다. PostgreSQL은 물리 OID, 트랜잭션 DDL과 advisory lock을 사용합니다. MySQL은 설치 방식별 테이블 식별값, 정책 행 잠금, JDBC 생성 키와 InnoDB 원자적 DDL을 사용합니다. FULL은 DB 계정을 자동으로 준비하고 Application은 `db.properties`에서 접속 정보를 읽습니다. [MySQL 설치와 구조 변경](../database/MYSQL.md)

현재 단일 WAS에서 세션과 동시 SQL 실행 수를 관리합니다. SQL 하나에 테이블 별칭을 포함해 최대 8개 소스를 허용합니다. 업무 데이터, 정책 잠금, 구조 버전과 Excel 요청 ID는 DB에 저장합니다. 로그인·거절·충돌·SQL 결과·마이그레이션은 운영 로그에서 확인합니다. SQL 원문과 바인딩 값은 운영 이벤트에 기록하지 않습니다. 사용자 속성 변경 이력에는 속성 값 대신 변경된 키를 남깁니다.

같은 종류의 DB 서버로 이전할 때는 [PostgreSQL 서버 이관](../migration/SERVER-MIGRATION.txt) 또는 [MySQL 서버 이관](../migration/MYSQL-SERVER-MIGRATION.txt)을 따릅니다.

IM은 Oracle 연결, 조회 SQL과 속성 매핑, 일일 증분 배치를 각각 저장합니다. `im_settings` 행을 잠그고 설정 버전을 확인한 뒤 요청한 영역만 변경합니다. 연결과 속성 매핑이 준비되기 전에는 예약된 배치를 실행하지 않습니다.

IM 동기화는 외부 Oracle을 읽고 기존 정책 잠금 안에서 사용자와 속성, 감사 이력을 함께 반영합니다. IM 재직 여부와 관리자가 설정한 계정 활성 여부를 구분합니다. 전체 조회에서 누락된 계정은 이후 재직이 확인되면 복귀할 수 있습니다. 퇴직이 확인된 계정은 [users](../database/DB-TABLES.md#users)에 퇴직 여부를 남겨 이후 동기화에서도 차단합니다.

EAI 인증과 로컬 관리자 인증은 같은 웹 세션을 사용합니다. 일일 동기화의 감사 이력에는 시스템 작업자 ID 0을 사용합니다.

## 향후 개선

SQL Query에서 한국어 질문으로 SELECT 초안을 작성하는 폐쇄망 LLM 연동을 검토합니다.
