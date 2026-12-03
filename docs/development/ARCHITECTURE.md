# 애플리케이션 구성

## 구성

```text
Containerfile, compose.yaml         애플리케이션과 PostgreSQL 실행
.mvn/wrapper, mvnw, mvnw.cmd       Maven 배포판과 체크섬
db/init/                            최초 DB 계정 및 스키마 생성
fixtures/                           선택적으로 적용하는 합성 데이터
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
  db/migration/postgresql/          Flyway 시스템 스키마
  templates/, static/               Thymeleaf, 화면별 JS 모듈, 공통 CSS
src/test/java/                      JUnit 단위·HTTP 통합 테스트
```

Spring MVC 컨트롤러는 화면과 요청 DTO를 처리합니다. 셀 편집과 CRUD 폼은 같은 `DataService`를 호출합니다. 서비스가 서버에서 사용자·테이블·행 권한을 검사한 후 Repository가 JDBC 메타데이터로 확인한 식별자와 바인딩한 값으로 SQL을 실행합니다. 조회·권한·스키마 관리를 기능별 패키지로 구분하며, 업무 테이블마다 Entity나 마이그레이션 파일을 추가할 필요가 없습니다.

### 데이터베이스

| 영역 | 저장 정보 |
| --- | --- |
| `hr_data.users`, `user_attributes` | 내부 ID, 로그인·BCrypt 해시, Role, 보호·활성 상태, 외부 ID, 문자열 Key-Value 속성 |
| `table_data.table_registry`, `table_permissions` | 물리 테이블 OID와 구조 버전, 전체·개별 조회 권한 |
| `table_data.attribute_mappings`, `row_edit_grants`, `row_permissions` | 활성 속성 매핑, 사용자와 기본 키별 수정·삭제 권한, v0.1에서 보존한 읽기 전용 기록 |
| `table_data.import_requests` | Excel 요청 ID, 파일 SHA-256, 등록 행 수 |
| `log_data.audit_log` | 사건 ID, 요청 ID, 작업자·Role, 테이블·행, 변경 전후 값과 결과 |
| `log_data.table_backups`, `table_backup_rows` | 초기화 직전 메타데이터와 행 전체를 작업 ID로 연결한 백업 |
| `log_data.flyway_schema_history` | v0.1 이후 마이그레이션 이력 |

개별 행 권한은 사용자 ID, 테이블 ID, 기본 키의 이름·타입·값으로 식별합니다. 업무 테이블에 처음 행 권한을 부여하면 PostgreSQL 트리거를 설치합니다. 이후 행 삭제, 기본 키 값 변경, 테이블 초기화 시 같은 트랜잭션에서 해당 지정을 해제합니다. 애플리케이션에서 기본 키 정의를 바꿀 때도 기존 지정을 해제합니다.

요청은 DB에서 활성 계정과 현재 Role을 다시 조회합니다. 조회와 데이터 변경은 정책 트랜잭션의 공유 advisory lock을 획득합니다. 관리 설정 변경과 DDL은 같은 키에 배타 잠금을 획득합니다. 먼저 승인된 작업은 완료까지 진행하며 정책 변경이 커밋된 후 시작한 요청은 새 정책을 봅니다. 사용자 계정·속성의 직접 DB 변경에도 트리거로 같은 잠금을 적용합니다. 관리자 설정은 여러 테이블을 일괄 보호하기 위해 DB당 하나의 잠금을 사용합니다. 운영자가 업무 테이블을 직접 변경하는 동안에는 WAS 쓰기를 중지합니다.

CRUD는 별도의 CRUD 연결에서 행을 잠그고 현재 값 전체, 조회 당시 SHA-256, 요청의 구조 버전을 확인합니다. 수정·삭제와 감사 기록은 같은 트랜잭션입니다. PostgreSQL 잠금 대기는 5초로 제한하며 데드락과 오래된 행·구조는 HTTP 409로 응답합니다. SQL 조회는 실행이 끝날 때까지 정책 공유 잠금을 유지합니다. Excel 등록은 같은 DB에서 요청 ID를 선점하고 모든 행과 감사 기록을 함께 커밋합니다.

구조 변경은 같은 연결의 세이브포인트에서 빈 복제 테이블로 미리보기를 생성한 뒤 되돌립니다. 실제 적용 시 구조 버전과 건수, 매핑, 구조 정의를 다시 대조합니다. 초기화가 필요하면 대상 이름을 확인하고 배타 테이블 잠금 아래 행을 백업합니다. 백업 건수를 확인한 뒤 TRUNCATE RESTRICT, ALTER, 매핑 비활성화, 메타데이터 버전 증가와 감사 기록을 한 트랜잭션에서 수행합니다. 외래키 등 복제되지 않는 의존 관계는 실제 적용 단계에서 PostgreSQL이 검사합니다.

## SQL 실행과 보안

| DB 계정 | 사용 범위 |
| --- | --- |
| `app_meta_user` | 로그인과 시스템 레지스트리·권한 관리 |
| `app_crud` | 등록된 테이블의 데이터 조작, Excel 요청 중복 검사, 감사 기록 추가 |
| `app_query` | 등록 시 SELECT가 부여된 업무 테이블 조회. 사용자별 허용 목록은 매 요청에서 추가 검증 |
| `app_ddl` | 업무 스키마 생성 작업, 등록 함수 실행 및 감사 기록 추가 |
| `app_backup` | 백업 대상 스키마의 테이블과 시퀀스 읽기 |
| `app_migration` | Flyway 시스템 스키마 마이그레이션 |

각 용도에 독립된 연결을 사용합니다. 상위 네 용도는 별도 HikariCP 풀을 사용하고 Flyway는 마이그레이션 전용 계정으로 접속합니다. DB 초기화에 사용하는 PostgreSQL 슈퍼유저 비밀번호는 애플리케이션 컨테이너에 전달하지 않습니다.

- **SELECT**는 토큰화 후 제한 문법 파서가 전체 문장을 소비해야 실행됩니다. 컬럼·별칭·테이블을 검증한 뒤 서버가 SQL을 다시 작성하고 조건값을 바인딩합니다. `DISTINCT`, `AS`, 등가 INNER·LEFT·RIGHT·FULL JOIN, CROSS JOIN과 Self Join, 비교·`LIKE`·`IS NULL` 조건, `AND`·`OR`, `GROUP BY`, `ORDER BY`, `LIMIT`·`OFFSET`과 `COUNT`, `MIN`, `MAX`, `SUM`, `AVG`를 지원합니다. 서브쿼리, CTE, 임의 함수, 주석, 복수 문장과 그 밖의 미지원 구문은 거부합니다.
- **CREATE TABLE**은 공통 `TableDefinition`으로 변환합니다. 컬럼·타입 인자·키·Identity를 검증하고 PostgreSQL 방언으로 DDL을 생성합니다. 정수, 고정·가변 문자열, TEXT, DECIMAL/NUMERIC, REAL, DOUBLE PRECISION, BOOLEAN, DATE, TIMESTAMP와 리터럴 기본값, PK, UNIQUE를 지원합니다. CTAS, 임시 테이블, 함수 기본값, 트리거, DROP TABLE 등은 실행할 수 없습니다.
- **조회 결과**는 `ResultSetMetaData`에서 얻은 컬럼 순서와 값 배열로 전달합니다. 중복된 표시 이름, NULL, 데이터가 없는 결과도 열 구조를 유지합니다. 조회 전용 트랜잭션, SQL 및 DB 제한 시간, 행 수와 동시 실행 제한은 관리자에게도 적용됩니다.
- **웹 보안**은 Spring Security의 세션 로그인, CSRF 토큰, POST 로그아웃, HttpOnly·SameSite 쿠키를 사용합니다. 사용자 값은 텍스트로 렌더링하고 DB 오류는 사용자용 메시지로 변환합니다. 감사 기록은 인증정보를 나타내는 컬럼명을 제외합니다. SQL 입력 원문이나 로그인 비밀번호를 업무 변경 이력에 저장하지 않습니다.

## 이식성과 범위

DB 접근은 JDBC와 `DatabaseMetaData`를 사용합니다. PostgreSQL 전용 처리는 `database`의 방언과 값 변환, DB 계정 초기화, Flyway 스크립트에 모았습니다. 시스템 관리 데이터의 중복 방지 INSERT는 PostgreSQL의 `ON CONFLICT`를 사용합니다.

MySQL 적용 시에는 다음 항목을 변경하고 같은 통합 테스트로 검증해야 합니다.

- 스키마·카탈로그 선택, 식별자 인용·길이, 물리 테이블의 교체 감지 및 재등록 방식을 MySQL에 맞춥니다.
- Identity·시퀀스와 `RETURNING`을 AUTO_INCREMENT 및 JDBC 생성 키 조회로 교체합니다. 숫자·Boolean·날짜와 시간대·생성 컬럼·고유 키의 메타데이터를 다시 매핑합니다.
- 부분 조회, 행과 테이블 잠금, 격리 수준, 읽기 전용 세션·실행 시간 제한, 중복 방지 INSERT 및 역할별 권한을 검증합니다.
- MySQL용 마이그레이션과 초기화 스크립트를 분리합니다. DDL의 암시적 커밋을 고려해 생성 상태를 기록하고 실물 테이블·권한·레지스트리를 대조하는 복구 절차를 구현해야 합니다.

현재 단일 WAS에서 세션과 동시 SQL 실행 수를 관리합니다. SQL 하나에 테이블 별칭을 포함해 최대 8개 소스를 허용합니다. 업무 데이터, 정책 잠금, 구조 버전과 Excel 요청 ID는 DB에 저장합니다. 로그인·거절·충돌·SQL 결과·마이그레이션은 운영 로그에서 확인합니다. SQL 원문과 바인딩 값은 운영 이벤트에 기록하지 않습니다. 사용자 속성 변경 이력에는 속성 값 대신 변경된 키를 남깁니다.

외부 PostgreSQL 이관은 별도 절차를 따릅니다. [PostgreSQL 서버 이관](../deployment/SERVER-MIGRATION.txt)

HR 동기화, Redis, 사내 SSO, No-Code UI, 등록 승인, 다른 DBMS 실행과 감사 이력 조회 UI는 이번 범위에서 제외합니다.
