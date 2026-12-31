# 개발 환경과 검증

## 실행

Rootless Podman과 Compose Provider가 설치된 환경에서 프로젝트 디렉터리로 이동합니다. macOS에서는 Podman Machine을 먼저 실행합니다. 최초 빌드에는 컨테이너 이미지, Maven 의존성, 프런트엔드 배포본을 받을 인터넷 연결이 필요합니다.

```sh
umask 077
cp env.properties.example env.properties
cp db.local.properties.example db.properties
```

웹 기동 설정은 `env.properties`에, PostgreSQL 초기 비밀번호와 다섯 계정의 비밀번호는 `db.properties`에 입력합니다. 로컬 통합 실행용 파일은 평문으로 유지되므로 외부 DB 접속에는 사용하지 않습니다.

```sh
sh scripts/local-compose.sh up --build -d
sh scripts/local-compose.sh ps
```

[로컬 애플리케이션](http://127.0.0.1:8080)에 접속합니다. 초기 사용자 이름과 비밀번호는 **admin / admin**입니다. `ADMIN_USERNAME`과 `ADMIN_PASSWORD`는 `prototype` 프로필에서 계정을 처음 만들 때 사용합니다. 기존 계정의 비밀번호와 이미 초기화한 볼륨의 DB 비밀번호는 환경변수 변경으로 갱신되지 않습니다.

```sh
sh scripts/local-compose.sh down
```

PostgreSQL의 데이터 디렉터리는 명명된 볼륨 `database`에 저장합니다. 같은 Compose 프로젝트로 다시 실행하면 업무 테이블, 계정, 권한, 감사 이력을 이어서 사용합니다. PostgreSQL은 내부 네트워크로만 연결하며 애플리케이션 컨테이너는 UID 10001로 실행합니다.

| 환경변수 | 기본값 | 용도 |
| --- | --- | --- |
| `APP_BIND`, `APP_PORT` | `127.0.0.1`, `8080` | 웹 접속 주소 |
| `EXCEL_FILE_LIMIT`, `EXCEL_REQUEST_LIMIT`, `EXCEL_ROW_LIMIT` | 4MB, 5MB, 10000 | 파일·요청·등록 행 수 한도 |
| `EXCEL_UNCOMPRESSED_LIMIT` | 16MB | Excel 미리보기와 등록 시 통합 문서 내부 파일의 압축 해제 크기 합계. 양수만 허용하며 CSV에는 적용하지 않음 |
| `IM_SETTINGS_KEY`, `IM_DB_PASSWORD` | 없음 | IM 비밀번호 저장용 Base64 키 또는 WAS에서 제공하는 Oracle 조회 비밀번호 |
| `GRID_LIMIT` | 3000 | Table Explorer와 Data Editor의 최대 조회 행 수, 일괄 수정·삭제 한도 |
| `GRID_INITIAL_ROWS` | 500 | 두 화면에서 먼저 표시할 행 수. 1 이상으로 지정하며 최대 `GRID_LIMIT`까지 적용 |
| `CACHE_ENABLED` | true | 두 화면에서 Caffeine 캐시 사용 여부 |
| `CACHE_METADATA_TTL`, `CACHE_DATA_TTL` | 600, 60 | 테이블 구조와 업무 데이터의 캐시 보관 시간(초) |
| `CACHE_MAX_SIZE_MB` | 256 | WAS 한 대의 캐시 용량 한도(추정치, MB) |
| `QUERY_LIMIT` | 10000 | SQL 결과 최대 행 수 |
| `QUERY_TIMEOUT` | 10 | 조회 전용 DB 세션의 문장 제한 시간(초) |
| `QUERY_CONCURRENCY` | 3 | 단일 WAS에서 동시에 실행할 수 있는 조회 요청 수 |

Table Explorer와 Data Editor는 처음에 `GRID_INITIAL_ROWS`만큼 표시한 뒤 `GRID_LIMIT`까지 순차적으로 불러옵니다. 기본 키가 없는 테이블은 조회 한도까지 한 번에 불러옵니다.

캐시 보관 시간과 용량은 1 이상의 정수로 지정합니다. 캐시는 WAS 한 대에서 사용하며 보관 시간은 캐시에 저장한 시점부터 계산합니다. 사용자 권한은 요청마다 확인합니다. DB에서 직접 변경한 내용은 캐시가 만료되거나 화면의 **새로고침**을 누르면 반영됩니다. SQL Query는 캐시를 사용하지 않습니다.

`podman compose`는 설치된 Compose Provider를 사용합니다. `podman compose version`으로 실제 Provider를 확인할 수 있습니다. [Podman Compose 문서](https://docs.podman.io/en/stable/markdown/podman-compose.1.html)

## 소스에서 외부 DB에 연결

폐쇄망 배포본을 사용할 때는 [배포 안내](../README.md)를 따릅니다. 아래 예시는 기존 설치와 분리한 소스 디렉터리에서 PostgreSQL에 연결합니다. MySQL은 `postgres`를 `mysql`로 바꿉니다.

1. `env.properties`가 없는 디렉터리에서 다음 명령을 실행합니다. TLS를 사용하면 `db/tls/`에 [DB 서버의 CA 인증서](../database/DB-TLS.txt)를 등록합니다.

```sh
podman build -f Containerfile -t localhost/applcontainer:2.7.0 .
cp deploy/application/env.properties.example env.properties
mkdir -p db/tls db-site
umask 077
cp db.properties.example db.properties
```

2. 사용할 구성의 명령만 실행합니다. 외부 DB용 `env.properties`의 `APP_BIND` 기본값은 `0.0.0.0`입니다. 로컬에서만 접근하려면 `127.0.0.1`로 변경합니다.

**기존 DB에 연결**하려면 [접속 정보와 실제 이름](../installation/EXTERNAL-DB.txt)을 `db.properties`에 입력한 뒤 실행합니다. 사용자 테이블이 비어 있으면 메인 관리자 비밀번호를 두 번 입력합니다.

```sh
./scripts/start.sh external postgres
```

**빈 DB에 처음 설치**할 때는 접속 계정명과 스키마·테이블 이름을 입력한 뒤 `python3 scripts/configure-db.py postgres`로 설치 SQL을 만듭니다. [DBA 설치 절차](../installation/NATIVE-DB.txt)에 따라 SQL을 실행하고 발급받은 비밀번호를 입력합니다. 위의 기동 명령을 실행합니다. 중지할 때는 `./scripts/stop.sh external postgres`를 사용합니다.

소스에서 Flyway와 DBA 직접 설치를 비교할 때는 `SharedSchemaTest`를 실행합니다. PostgreSQL과 MySQL 각각에 대해 단일 스키마와 네 개로 분리한 구성을 검증합니다. 배포본은 FULL에서 Flyway를 사용합니다.

소스에서 접속 정보를 별도로 암호화하거나 검사하려면 `credentials.py` 명령 뒤에 `--external --engine postgres` 또는 `--external --engine mysql`을 붙입니다. `start.sh`가 기동 준비 상태를 확인하고 최초 관리자 암호문을 정리합니다.

## Excel 업로드에 사내 DRM 연결

사내 빌드에서 승인된 DRM SDK를 Maven 의존성으로 추가하고 `dev.applcontainer` 하위에 [ExcelDrmAdapter](../../../src/main/java/dev/applcontainer/data/ExcelDrmAdapter.java)를 구현한 Spring 빈을 하나 등록합니다. 설치 폴더에 JAR만 복사하면 실행 중인 WAS에는 반영되지 않습니다.

기존에 SDK 호출을 감싼 서비스가 있다면 아래처럼 해당 메서드를 빈으로 연결할 수 있습니다. `CompanyDrmService`는 사내 구현 예시입니다.

```java
@Bean
ExcelDrmAdapter excelDrmAdapter(CompanyDrmService service) {
    return service::decryptIfProtected;
}
```

- `byte[] decryptIfProtected(byte[] upload, String username)`은 업로드 원본과 서버가 확인한 로그인 ID를 받습니다. 일반 문서로 확인되면 원본을 반환합니다. 보호 문서는 사용자 권한을 확인한 뒤 해제된 `.xlsx`를 요청 전용 바이트 배열로 반환합니다. WAS가 처리를 마치면 반환받은 새 배열을 지웁니다.
- 권한 거절, 판별 실패, 통신 오류는 예외로 처리합니다. 원본으로 재시도하지 않습니다. SDK 호출에는 타임아웃을 지정하고 인증정보와 파일 내용을 로그에 남기지 않습니다.
- 관리자와 테이블 버전을 확인한 후 미리보기와 실제 등록에서 각각 호출합니다. 변환 후에도 파일 크기, 압축 해제 크기, 매크로·외부 참조, 셀과 행 검사를 적용합니다. 중복 등록은 업로드 원본의 SHA-256과 요청 ID로 확인합니다.
- 기본 빌드에는 업체 SDK와 인증정보가 없습니다. 빈이 없으면 일반 Excel 등록 절차를 사용합니다. CSV와 다운로드에는 이 어댑터를 호출하지 않습니다.

## 개발용 Fixture

애플리케이션이 기동하고 Flyway가 완료된 뒤 필요할 때만 실행합니다.

```sh
sh scripts/local-compose.sh exec -T postgres psql -X -U postgres -d applcontainer < example/fixtures/development.sql
```

| 테이블 | 데이터 | 검증 용도 |
| --- | --- | --- |
| `fixture_rows` | 테스트 데이터 3,000행 | 문자열 PK, 날짜·Boolean·Decimal, 대량 조회, 담당자 |
| `fixture_numbers` | 실수 값 8행 | 자동 증가 PK, Timestamp, 실수, Unique |

개발용 SQL에는 `fixture` 계정의 테이블·행 권한 예시가 들어 있습니다. 이 로컬 일반 계정은 웹 로그인에 사용할 수 없습니다. 일반 사용자 로그인·권한 테스트는 격리한 HTTPS EAI 서버와 IM 계정으로 실행합니다. SQL을 반복 실행해도 행과 권한 매핑은 중복되지 않습니다.

## 버전 선정

2026-11-26 기준입니다. JDK는 25 LTS의 패치와 빌드 번호를 고정했습니다. Spring 라이브러리와 드라이버는 Boot BOM의 호환 조합을 사용합니다. 프런트엔드는 정식 배포본의 버전과 SHA-512를 고정하고 빌드 시 라이선스와 함께 JAR에 넣습니다. 브라우저에서 외부 CDN에 접속할 필요가 없습니다.

| 소프트웨어 | 적용 버전 | 지원 및 선정 근거 |
| --- | --- | --- |
| Eclipse Temurin | 25.0.5.1+2 LTS | 빌드·실행 단계 모두 같은 JDK 25 이미지 사용. [Temurin 릴리스](https://github.com/adoptium/temurin25-binaries/releases/tag/jdk-25.0.5.1%2B2) · [지원 정책](https://adoptium.net/support/) |
| Spring Boot | 4.2.0 | 정식 릴리스. 공식 호환 범위 Java 17~27에 Java 25 포함. [시스템 요구사항](https://docs.spring.io/spring-boot/system-requirements.html) |
| Spring MVC·JDBC / Security | 7.1.0 / 7.2.0 | Boot BOM 관리. [관리 의존성](https://docs.spring.io/spring-boot/appendix/dependency-versions/coordinates.html) |
| Caffeine | 3.3.1 | Spring Boot BOM 관리. WAS 메모리에서 테이블 구조와 조회 결과의 보관 시간과 용량을 제한합니다. [Caffeine](https://github.com/ben-manes/caffeine) |
| Thymeleaf / HikariCP / Jackson / Tomcat | 3.1.7.RELEASE / 7.1.0 / 3.1.8 / 11.0.27 | 서버 렌더링, 풀, JSON, 내장 WAS의 Boot 관리 버전. [관리 의존성](https://docs.spring.io/spring-boot/appendix/dependency-versions/coordinates.html) |
| PostgreSQL | 18.7-trixie | PostgreSQL은 메이저 버전별 5년 지원. 최신 메이저는 19이며 Flyway가 검증한 18 계열의 최신 마이너를 선택. [버전 정책](https://www.postgresql.org/support/versioning/) · [Flyway 검증 범위](https://documentation.red-gate.com/flyway/reference/database-driver-reference/postgresql-database) |
| MySQL / Connector/J | 9.7.4.1 LTS / 26.10.0 | 소스 설치에서 선택 가능. DB 이미지는 9.7 LTS 패치를 고정하고, 드라이버와 Flyway MySQL 모듈은 Spring Boot BOM을 사용. [설치와 호환성](../database/MYSQL.md) |
| PostgreSQL JDBC / Flyway | 42.7.14 / 12.11.0 | Boot BOM과 PostgreSQL 전용 Flyway 모듈 사용. [관리 의존성](https://docs.spring.io/spring-boot/appendix/dependency-versions/coordinates.html) |
| AG Grid Community / Monaco Editor | 36.3.0 / 0.58.0 | Community 그리드와 SQL 언어 지원이 포함된 정식 브라우저 배포본. [AG Grid 릴리스](https://www.ag-grid.com/documentation-archive/) · [Monaco 릴리스](https://github.com/microsoft/monaco-editor/releases/tag/v0.58.0) |
| Apache POI | 6.0.0 | xlsx 등록용 정식 버전. [공식 릴리스](https://poi.apache.org/download.html) |
| write-excel-file | 4.1.24 | [브라우저용 번들](https://www.npmjs.com/package/write-excel-file/v/4.1.24)을 빌드 시 SHA-512로 검증하고 WAS에서 제공합니다. 조회 데이터를 서버에 다시 보내지 않고 Excel 파일을 만듭니다. |
| Maven / Maven Wrapper | 3.10.2 / 3.3.4 | 공식 정식 배포판과 Wrapper의 SHA-256 검증 사용. [Maven 다운로드](https://maven.apache.org/download.cgi) · [Wrapper](https://maven.apache.org/tools/wrapper/) |
| JUnit Jupiter / Testcontainers | 6.1.3 / 2.0.5 | Boot BOM이 관리하는 테스트 조합. [관리 의존성](https://docs.spring.io/spring-boot/appendix/dependency-versions/coordinates.html) |
| Podman / Compose Provider | 6.1.4 / Docker Compose 5.7.1 | 실제 검증에 사용한 호스트 도구. Provider가 Rootless Podman 소켓을 사용. [Podman 릴리스](https://github.com/containers/podman/releases) · [Compose 릴리스](https://github.com/docker/compose/releases) |

SQL 파서는 SELECT, CREATE TABLE, ALTER TABLE의 제한 문법만 구현합니다. 검증하지 않은 SQL 문법이 DB로 전달되는 경로를 줄이고 No-Code 입력과 SQL 입력에서 동일한 테이블 정의 모델을 사용할 수 있게 했습니다.

테스트 실행과 검증 결과는 [테스트](../test/TEST.md)를 참고합니다.
