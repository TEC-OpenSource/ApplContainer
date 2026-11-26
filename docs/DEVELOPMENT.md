# 개발 환경과 검증

## 실행

Rootless Podman과 Compose Provider가 설치된 환경에서 프로젝트 디렉터리로 이동합니다. macOS에서는 Podman Machine을 먼저 실행합니다. 최초 빌드에는 컨테이너 이미지, Maven 의존성, 프런트엔드 배포본을 받을 인터넷 연결이 필요합니다.

```sh
cp .env.example .env
```

최초 실행 전에 `.env`의 DB 계정별 비밀번호를 설정합니다. 기존 환경에서는 사용 중인 `.env`를 유지합니다.

```sh
podman compose up --build -d
podman compose ps
```

[로컬 애플리케이션](http://127.0.0.1:8080)에 접속합니다. 초기 사용자 이름과 비밀번호는 **admin / admin**입니다. `ADMIN_USERNAME`과 `ADMIN_PASSWORD`는 `prototype` 프로필에서 계정을 처음 만들 때 사용합니다. 기존 계정의 비밀번호와 이미 초기화한 볼륨의 DB 비밀번호는 환경변수 변경으로 갱신되지 않습니다.

```sh
podman compose down
```

PostgreSQL의 데이터 디렉터리는 명명된 볼륨 `database`에 저장합니다. 같은 Compose 프로젝트로 다시 실행하면 업무 테이블, 계정, 권한, 감사 이력을 이어서 사용합니다. PostgreSQL은 내부 네트워크로만 연결하며 애플리케이션 컨테이너는 UID 10001로 실행합니다.

| 환경변수 | 기본값 | 용도 |
| --- | --- | --- |
| `APP_BIND`, `APP_PORT` | `127.0.0.1`, `8080` | 웹 접속 주소 |
| `GRID_LIMIT` | 3000 | Explorer와 CRUD 화면의 최대 조회 행 수 |
| `QUERY_LIMIT` | 10000 | SQL 결과 최대 행 수 |
| `QUERY_TIMEOUT` | 10 | 조회 전용 DB 세션의 문장 제한 시간(초) |
| `QUERY_CONCURRENCY` | 3 | 단일 WAS에서 동시에 실행할 수 있는 조회 요청 수 |

`podman compose`는 설치된 Compose Provider를 사용합니다. `podman compose version`으로 실제 Provider를 확인할 수 있습니다. [Podman Compose 문서](https://docs.podman.io/en/stable/markdown/podman-compose.1.html)

## 개발용 Fixture

애플리케이션이 기동하고 Flyway가 완료된 뒤 필요할 때만 실행합니다.

```sh
podman compose exec -T postgres psql -X -U postgres -d applcontainer < fixtures/development.sql
```

| 테이블 | 데이터 | 검증 용도 |
| --- | --- | --- |
| `fixture_assets` | 합성 자산 3,000행 | 문자열 PK, 날짜·Boolean·Decimal, 대량 조회, 담당자 |
| `fixture_observations` | 관측값 8행 | 자동 증가 PK, Timestamp, 실수, Unique |

Fixture 계정은 **fixture / fixture**입니다. 이 계정은 `fixture_assets`의 모든 행을 조회하고 `LAB-0001`을 수정할 수 있습니다. SQL을 반복 실행해도 행과 권한 매핑은 중복되지 않습니다.

## 버전 선정

2026-11-26 기준입니다. JDK는 25 LTS의 패치와 빌드 번호를 고정했습니다. Spring 라이브러리와 드라이버는 Boot BOM의 호환 조합을 사용합니다. 프런트엔드는 정식 배포본의 버전과 SHA-512를 고정하고 빌드 시 라이선스와 함께 JAR에 넣습니다. 브라우저에서 외부 CDN에 접속할 필요가 없습니다.

| 소프트웨어 | 적용 버전 | 지원 및 선정 근거 |
| --- | --- | --- |
| Eclipse Temurin | 25.0.5.1+2 LTS | 빌드·실행 단계 모두 같은 JDK 25 이미지 사용. [Temurin 릴리스](https://github.com/adoptium/temurin25-binaries/releases/tag/jdk-25.0.5.1%2B2) · [지원 정책](https://adoptium.net/support/) |
| Spring Boot | 4.2.0 | 정식 릴리스. 공식 호환 범위 Java 17~27에 Java 25 포함. [시스템 요구사항](https://docs.spring.io/spring-boot/system-requirements.html) |
| Spring MVC·JDBC / Security | 7.1.0 / 7.2.0 | Boot BOM 관리. [관리 의존성](https://docs.spring.io/spring-boot/appendix/dependency-versions/coordinates.html) |
| Thymeleaf / HikariCP / Jackson / Tomcat | 3.1.7.RELEASE / 7.1.0 / 3.1.8 / 11.0.27 | 서버 렌더링, 풀, JSON, 내장 WAS의 Boot 관리 버전. [관리 의존성](https://docs.spring.io/spring-boot/appendix/dependency-versions/coordinates.html) |
| PostgreSQL | 18.7-trixie | PostgreSQL은 메이저 버전별 5년 지원. 최신 메이저는 19이며 Flyway가 검증한 18 계열의 최신 마이너를 선택. [버전 정책](https://www.postgresql.org/support/versioning/) · [Flyway 검증 범위](https://documentation.red-gate.com/flyway/reference/database-driver-reference/postgresql-database) |
| PostgreSQL JDBC / Flyway | 42.7.14 / 12.11.0 | Boot BOM과 PostgreSQL 전용 Flyway 모듈 사용. [관리 의존성](https://docs.spring.io/spring-boot/appendix/dependency-versions/coordinates.html) |
| AG Grid Community / Monaco Editor | 36.3.0 / 0.58.0 | Community 그리드와 SQL 언어 지원이 포함된 정식 브라우저 배포본. [AG Grid 릴리스](https://www.ag-grid.com/documentation-archive/) · [Monaco 릴리스](https://github.com/microsoft/monaco-editor/releases/tag/v0.58.0) |
| Maven / Maven Wrapper | 3.10.2 / 3.3.4 | 공식 정식 배포판과 Wrapper의 SHA-256 검증 사용. [Maven 다운로드](https://maven.apache.org/download.cgi) · [Wrapper](https://maven.apache.org/tools/wrapper/) |
| JUnit Jupiter / Testcontainers | 6.1.3 / 2.0.5 | Boot BOM이 관리하는 테스트 조합. [관리 의존성](https://docs.spring.io/spring-boot/appendix/dependency-versions/coordinates.html) |
| Podman / Compose Provider | 6.1.4 / Docker Compose 5.7.1 | 실제 검증에 사용한 호스트 도구. Provider가 Rootless Podman 소켓을 사용. [Podman 릴리스](https://github.com/containers/podman/releases) · [Compose 릴리스](https://github.com/docker/compose/releases) |

SQL 파서는 이 프로젝트의 두 제한 문법만 구현합니다. 검증하지 않은 SQL 문법이 DB로 전달되는 경로를 줄이고 No-Code 입력과 SQL 입력에서 동일한 테이블 정의 모델을 사용할 수 있게 했습니다.

## 검증

Temurin JDK 25와 컨테이너 소켓을 사용할 수 있는 환경에서 실행합니다.

```sh
./mvnw verify
```

macOS의 Rootless Podman Machine을 사용하는 경우의 설정입니다.

```sh
export DOCKER_HOST="unix://$(podman machine inspect --format '{{.ConnectionInfo.PodmanSocket.Path}}')"
export TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE=/var/run/docker.sock
export TESTCONTAINERS_RYUK_DISABLED=true
./mvnw verify
```

Linux Rootless Podman은 사용자 소켓을 활성화한 뒤 `DOCKER_HOST=unix://${XDG_RUNTIME_DIR}/podman/podman.sock`으로 설정할 수 있습니다. 검증용 PostgreSQL은 Testcontainers가 테스트 단위로 생성·종료합니다. [Testcontainers 런타임 문서](https://java.testcontainers.org/supported_docker_environment/)

| 검증 항목 | 결과 |
| --- | --- |
| Maven Wrapper 빌드 | 실행 가능한 Spring Boot JAR 생성. 단위 21개, PostgreSQL·HTTP 통합 4개 통과 |
| 인증·권한 | 실제 로그인·로그아웃, CSRF 누락 요청 거부, 담당 행 수정, 미담당 행 및 미허용 테이블 차단 |
| 데이터·메타데이터 | 서로 다른 구조, 외부 테이블 등록, 동적 CRUD, 정밀도·NULL·기본값, 생성 키, 충돌 409, 생성 컬럼·PK 수정 제한 |
| SQL·트랜잭션 | 허용 구문, 중복 컬럼·빈 결과, 최대 행 수, 잠금 대기 시 시간 제한, 동시 실행 429, 감사 기록 실패 시 데이터 및 DDL 롤백 |
| Rootless Compose | arm64에서 빌드·기동, DB 연결·Flyway, 애플리케이션과 DB 헬스체크, 컨테이너 재생성 후 볼륨 유지 |
| 브라우저 | Chromium 기반 Whale에서 관리자 테이블 생성, 폼 CRUD, 셀 편집, SQL 실행·초기화, 일반 사용자 3,000행 검색·정렬·컬럼 필터·CSV 확인 |
| Fixture | 반복 적용 후 자산 3,000행, 관측값 8행, 테이블 권한과 담당 행 매핑 각 1건 유지 |
