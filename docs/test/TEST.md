# 테스트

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

| 검증 항목 | 실행한 검증 |
| --- | --- |
| Maven Wrapper | Temurin JDK 25로 실행 가능한 Spring Boot JAR 생성. JUnit 40개 통과 |
| 권한 | 동일 로그인 세션에서 ADMIN 부여·해제와 비활성화, 메인 ADMIN 보호, 조회 토글·개별 권한, 문자열 앞자리 0, 복수 속성 매핑, 매핑 컬럼 수정 거부 |
| 관리자 권한 | 메인 관리자의 권한 부여·회수, 추가 관리자의 직접 API 요청 차단, 역할 변경 후 기존 로그인 세션 반영 |
| 개별 행 지정 | 조회 권한 확인, 속성 매핑과 개별 행 권한의 독립 적용, 지정 해제, 행 삭제 후 같은 키 재등록, 기본 키 변경과 초기화 시 지정 해제 |
| 데이터 | 단일·복합 PK, 3,000행 조회, NULL·기본값·정밀도, 다른 연결에서 동시에 보낸 수정·삭제와 409 응답 |
| 잠금 오류 | 두 DB 트랜잭션에서 행 잠금 시간 초과와 고유 키 경합에 의한 데드락 발생. API의 409 응답, 기존 값 보존 및 성공 감사 기록 미생성 확인 |
| Excel | 3,001행 실제 xlsx 검증·등록과 multipart 업로드, 같은 요청 ID 동시 전송, 유일키 충돌 시 전체 롤백, 파일 처리 중 구조 변경 대기 |
| SQL | INNER·LEFT·RIGHT·FULL·CROSS·Self JOIN, 일부 테이블 조회 권한 누락 시 전체 거절, 조회 시간·결과 행 수·동시 실행 제한 |
| WHERE | PostgreSQL 조회 API와 Whale에서 문자열 ID의 일치·불일치, 컬럼 길이보다 긴 LIKE 패턴, 정수 ID 조회 및 타입 오류 표시 확인. API에서 DECIMAL 컬럼의 소수 자릿수를 넘는 비교값도 검증 |
| 구조 변경 | 컬럼·키 변경, 미리보기, 이름 확인, 초기화 전 백업, 백업·감사 실패 시 데이터와 구조 유지, 변경된 속성 매핑 비활성화 |
| v0.1 이관 | V2까지 적용한 DB에 기존 행·사용자·조회 권한·행 권한·감사 이력을 넣고 V3 실행. 별도 스키마 이름에서도 권한과 행 보존 확인 |
| 백업·복구 | 전용 계정의 pg_dump 전체 덤프를 다른 PostgreSQL 18.7 컨테이너에 실제 복구. 등록 테이블 OID, 업무 행, 사용자 속성·개별 권한, 감사 및 Flyway 이력 확인. 실패 시 만료 파일 유지와 정상 백업 후 정리 검증 |
| 브라우저 | Chromium 기반 Whale에서 로그인·로그아웃, 폼 CRUD·셀 편집, SQL 실행, 관리자 화면과 권한 토글, 구조 변경, 일반 사용자 3,000행 검색·정렬·필터·CSV |

Whale의 화면 너비를 390px, 768px, 1360px로 바꿔 Excel 파일 선택 버튼과 파일명의 클릭 영역, 등록 미리보기, 권한·초기화 체크박스와 사용자 수정 창을 확인했습니다. SQL 편집기에서 참조 테이블을 바꿔도 입력문이 유지됐습니다. 일반 사용자에게는 조회 권한이 있는 테이블의 컬럼만 표시됐습니다. [JOIN 예제](../examples/example_join.txt) 여섯 문장을 SQL Query에서 실행해 결과값과 NULL 표시를 확인했습니다.

## v0.3.0 폐쇄망 배포본 검증

amd64와 arm64용 통합·DB·WAS tar 6개의 SHA-256과 내부 파일의 체크섬을 확인했습니다. OCI 이미지의 CPU 아키텍처와 앱 JAR의 버전(0.3.0)을 확인했습니다. 같은 아키텍처의 통합본과 분리본에는 각각 동일한 앱 이미지와 PostgreSQL 이미지가 들어 있습니다.

두 아키텍처 모두 tar를 빈 디렉터리에 풀고 동봉된 이미지를 로드했습니다. 통합본으로 세 서비스를 함께 실행해 메인 관리자 로그인, 사용자 목록 조회, DB 포트 미공개와 수동 백업을 확인했습니다. 컨테이너를 재생성한 뒤 같은 계정으로 로그인했고 기존 백업의 체크섬도 일치했습니다.

분리 배포는 로컬 Podman 머신의 서로 다른 프로젝트와 네트워크에서 검증했습니다. 각자의 설정과 키로 DB와 WAS를 기동한 뒤 WAS에서 메인 관리자로 로그인하고 DB 서버에서 수동 백업을 실행했습니다.

검증 환경은 ARM64 장비의 Podman 6.1.4입니다. ARM64는 기본 Compose 제공자, AMD64는 에뮬레이션과 podman-compose 1.0.6을 사용했습니다. 운영용 Linux Podman 4.4.1과 실제 서버 두 대 사이의 방화벽·TLS는 현장 검증 항목입니다.

## 이전 배포본 검증

linux/amd64 tar와 내부 파일의 SHA-256을 확인하고 두 OCI 이미지를 로드했습니다. Podman 6.1.4와 podman-compose 1.0.6에서 WAS를 끄고 PostgreSQL과 백업 서비스만 기동했습니다. 실행 중인 컨테이너의 호스트 측 백업 스크립트를 같은 내용의 새 파일로 교체한 뒤 예약·수동 백업을 실행했습니다. 새 덤프와 컨테이너 재생성 전 덤프의 체크섬이 모두 일치했습니다.

예약 백업은 검증용 저장 경로에서 예약 시각을 앞당겨 실행했습니다. 해당 덤프를 별도 PostgreSQL의 빈 DB에 복구한 뒤 테이블 레지스트리를 다시 연결했습니다. 원본과 복구본의 업무 테이블 3개(3,000행·8행·2행), 사용자 2명, 사용자 속성, 조회 권한, 권한 매핑, 감사 이력 12건과 Flyway 이력 3건의 행 수와 내용을 대조했습니다.

외부 DB 배포는 복구한 DB와 역할별 로그인 5개를 준비하고 `compose.external.yaml`로 WAS 하나를 기동했습니다. 일반 사용자로 3,000행 조회와 CSV 다운로드를 확인했고, 관리자로 테이블 생성·셀 수정·폼 CRUD·SQL 조회를 확인했습니다. 별도 DDL 로그인으로 생성한 테이블의 소유자는 `app_ddl`이었습니다.

v0.1 amd64 반입본을 빈 볼륨에 설치한 뒤 당시 Fixture와 감사 이력 1건을 넣었습니다. 배포 안내대로 사전 덤프 검증, 인증정보 암호화, 백업 계정 준비, 컨테이너 재생성 및 Flyway V3 적용을 실행했습니다. 업무 행 3,000건·8건, 계정 2개, 개별 조회 권한과 기존 행 권한, 감사 이력이 유지됐습니다. 기존 관리자는 보호 계정이 되었고 새 속성 매핑은 0건이었습니다.

amd64와 arm64 패키지의 외부·내부 SHA-256을 확인하고 각 OCI 아카이브를 로드했습니다. arm64는 빈 볼륨에 새로 설치해 Flyway V3, 보호된 관리자 1명, 등록된 업무 테이블 0개를 확인했습니다. WAS와 DB가 healthy 상태였고 백업 전용 계정으로 수동 백업을 마쳤습니다.

Podman 6.1.4에서 podman-compose 1.0.6의 `up`이 기존 컨테이너의 레이블을 읽지 못하는 경우를 확인했습니다. 같은 프로젝트에서 볼륨을 유지하고 `down` 후 배포용 시작 스크립트로 다시 기동해 WAS의 readiness를 확인했습니다. 운영 대상인 Linux의 Podman 4.4.1 실기, 사내망 접속과 30일 연속 운영은 검증하지 않았습니다.
