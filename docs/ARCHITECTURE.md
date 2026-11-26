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
  schema                            CREATE 파서, 공통 테이블 정의, 생성·등록
  data                              행 조회, 동시성 검사, CRUD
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
| `app_meta.users` | 내부 사용자 ID, 사용자 이름, BCrypt 해시, 역할 |
| `app_meta.table_registry` | 관리 ID, 스키마, 테이블 이름, 물리 테이블 식별자 |
| `app_meta.table_permissions` | 테이블 ID와 사용자 ID 기준 조회 권한 |
| `app_meta.row_permissions` | 테이블 권한에 속한 담당 행. PK 이름·JDBC 타입·DB 타입·정규화된 실제 값으로 식별 |
| `app_meta.audit_log` | 작업자, 테이블·행, 작업 종류, 전후 값, 실행 시각과 결과 |
| `managed_data` | 관리자가 직접 생성하거나 등록한 업무 테이블 |

직접 편집 시 DB에서 대상 행을 잠근 후, 조회 당시의 SHA-256 값과 현재 행 전체의 값을 비교합니다. 충돌은 HTTP 409로 응답하며 화면은 서버에 저장된 행을 다시 조회할 수 있습니다. 업무 행 변경과 감사 기록은 같은 CRUD 트랜잭션에 포함합니다. 테이블 생성·권한 부여·등록·감사 기록도 PostgreSQL의 단일 DDL 트랜잭션으로 처리합니다.

## SQL 실행과 보안

| DB 계정 | 사용 범위 |
| --- | --- |
| `app_meta_user` | 로그인과 시스템 레지스트리·권한 관리 |
| `app_crud` | 등록된 테이블의 데이터 조작, 담당 행 매핑 정리, 감사 기록 추가 |
| `app_query` | 등록 시 SELECT가 부여된 업무 테이블 조회. 사용자별 허용 목록은 매 요청에서 추가 검증 |
| `app_ddl` | 업무 스키마 생성 작업, 등록 함수 실행 및 감사 기록 추가 |
| `app_migration` | Flyway 시스템 스키마 마이그레이션 |

각 용도에 독립된 연결을 사용합니다. 상위 네 용도는 별도 HikariCP 풀을 사용하고 Flyway는 마이그레이션 전용 계정으로 접속합니다. DB 초기화에 사용하는 PostgreSQL 슈퍼유저 비밀번호는 애플리케이션 컨테이너에 전달하지 않습니다.

- **SELECT**는 토큰화 후 제한 문법 파서가 전체 문장을 소비해야 실행됩니다. 컬럼·별칭·테이블을 검증한 뒤 서버가 SQL을 다시 작성하고 조건값을 바인딩합니다. `DISTINCT`, `AS`, 등가 `INNER JOIN`·`LEFT JOIN`, 비교·`LIKE`·`IS NULL` 조건, `AND`·`OR`, `GROUP BY`, `ORDER BY`, `LIMIT`·`OFFSET`과 `COUNT`, `MIN`, `MAX`, `SUM`, `AVG`를 지원합니다. 서브쿼리, CTE, 임의 함수, 주석, 복수 문장과 그 밖의 미지원 구문은 거부합니다.
- **CREATE TABLE**은 공통 `TableDefinition`으로 변환합니다. 컬럼·타입 인자·키·Identity를 검증하고 PostgreSQL 방언으로 DDL을 생성합니다. 정수, 고정·가변 문자열, TEXT, DECIMAL/NUMERIC, REAL, DOUBLE PRECISION, BOOLEAN, DATE, TIMESTAMP와 리터럴 기본값, PK, UNIQUE를 지원합니다. CTAS, 임시 테이블, 함수 기본값, 트리거, ALTER·DROP 등은 실행할 수 없습니다.
- **조회 결과**는 `ResultSetMetaData`에서 얻은 컬럼 순서와 값 배열로 전달합니다. 중복된 표시 이름, NULL, 데이터가 없는 결과도 열 구조를 유지합니다. 조회 전용 트랜잭션, SQL 및 DB 제한 시간, 행 수와 동시 실행 제한은 관리자에게도 적용됩니다.
- **웹 보안**은 Spring Security의 세션 로그인, CSRF 토큰, POST 로그아웃, HttpOnly·SameSite 쿠키를 사용합니다. 사용자 값은 텍스트로 렌더링하고 DB 오류는 사용자용 메시지로 변환합니다. 감사 기록은 인증정보를 나타내는 컬럼명을 제외합니다. SQL 입력 원문이나 로그인 비밀번호를 업무 변경 이력에 저장하지 않습니다.

## 이식성과 범위

DB 접근은 JDBC와 `DatabaseMetaData`를 사용합니다. PostgreSQL 전용 처리는 `database`의 방언과 값 변환, DB 계정 초기화, Flyway 스크립트에 모았습니다. 시스템 관리 데이터의 중복 방지 INSERT는 PostgreSQL의 `ON CONFLICT`를 사용합니다.

MySQL 적용 시에는 다음 항목을 변경하고 같은 통합 테스트로 검증해야 합니다.

- 스키마·카탈로그 선택, 식별자 인용·길이, 물리 테이블의 교체 감지 및 재등록 방식을 MySQL에 맞춥니다.
- Identity·시퀀스와 `RETURNING`을 AUTO_INCREMENT 및 JDBC 생성 키 조회로 교체합니다. 숫자·Boolean·날짜와 시간대·생성 컬럼·고유 키의 메타데이터를 다시 매핑합니다.
- 부분 조회, 행과 테이블 잠금, 격리 수준, 읽기 전용 세션·실행 시간 제한, 중복 방지 INSERT 및 역할별 권한을 검증합니다.
- MySQL용 마이그레이션과 초기화 스크립트를 분리합니다. DDL의 암시적 커밋을 고려해 생성 상태를 기록하고 실물 테이블·권한·레지스트리를 대조하는 복구 절차를 구현해야 합니다.

현재 단일 WAS의 세션과 동시 실행 제한을 사용합니다. 업무 데이터·메타데이터·권한은 PostgreSQL에서 읽습니다. 관리 대상은 일반 업무 테이블이며, 파티션 부모·뷰·외부 테이블과 임의의 DB 전용 DDL은 지원 범위 밖입니다. 변경에 실패하면 업무 트랜잭션을 롤백하고 별도로 작업자·대상·실패 결과를 기록합니다. 파싱 또는 로그인 단계에서 거절된 요청은 업무 변경 이력 범위 밖입니다. DB 자체에 연결할 수 없는 동안의 실패 이력은 남길 수 없습니다. 개발용 Compose와 Testcontainers 검증은 arm64에서 수행했습니다. 폐쇄망 반입 패키지는 서버의 CPU에 맞춰 생성합니다.

No-Code UI, Redis, HR 연동 및 동기화, 사내 SSO, 사용자 관리 UI, 관리자 승인, ALTER·DROP, MySQL 연결·마이그레이션, 다중 WAS, Kubernetes, CI/CD, 감사 이력 조회 UI는 이번 범위에서 제외합니다.
