# ApplContainer

사내 소프트웨어 관리에 필요한 업무 테이블을 SQL로 구성하고 브라우저에서 조회·수정하는 데이터 관리 플랫폼 프로토타입

![Java](https://img.shields.io/badge/Language-Java_25_LTS-ED8B00)
![Spring Boot](https://img.shields.io/badge/Framework-Spring_Boot_4.2-6DB33F?logo=springboot&logoColor=white)
![PostgreSQL](https://img.shields.io/badge/Database-PostgreSQL_18-4169E1?logo=postgresql&logoColor=white)
![MySQL](https://img.shields.io/badge/Database-MySQL_9.7-4479A1?logo=mysql&logoColor=white)
![Podman](https://img.shields.io/badge/Container-Podman-892CA0?logo=podman&logoColor=white)

## 프로젝트 소개

소프트웨어 목록, 라이선스, 서버 자산을 업무에 맞는 테이블로 관리하는 사내 웹 애플리케이션

관리자가 SQL로 테이블을 만들거나 기존 업무 테이블을 등록하면 컬럼과 기본 키에 맞춰 조회 화면과 입력 폼이 구성됨. 등록한 테이블은 바로 사용할 수 있음

메인 관리자는 관리자 권한을 부여하거나 해제함. 관리자는 업무 테이블과 사용자를 관리하고, 일반 사용자는 조회가 허용된 테이블에서 속성 조건에 맞거나 직접 배정받은 행을 수정·삭제함

## 주요 기능

- **테이블 탐색** · 등록한 테이블의 행을 검색·정렬·필터링하고 현재 조회 결과를 Excel(.xlsx) 또는 CSV로 다운로드
- **컬럼 표시** · Table Explorer와 Data Editor는 컬럼 설명(`COMMENT`)이 있으면 설명을, 없으면 실제 컬럼명을 표시함. 제목에 마우스를 올리면 실제 컬럼명과 자료형을 확인할 수 있음
- **단계별 조회** · Table Explorer와 Data Editor에서 기본 500행을 먼저 표시한 뒤 조회 한도까지 불러옴. 두 화면은 테이블 구조와 데이터를 WAS 메모리에 보관하며 사용자 권한은 요청마다 확인함
- **행 관리** · Data Editor에서 폼이나 SQL로 행을 등록·수정·삭제. 여러 사용자가 같은 행을 변경하면 충돌을 표시함
- **여러 행 수정·삭제** · Data Editor에서 `UPDATE` 또는 `DELETE` 조건에 맞는 행을 미리 확인한 뒤 일괄 적용
- **Excel·CSV 등록** · 관리자가 Excel(.xlsx) 또는 CSV 파일로 여러 행을 등록. 한 행이라도 저장에 실패하면 전체 등록을 취소함
- **SQL 조회** · 읽기 전용 트랜잭션에서 `SELECT`를 실행하고 JOIN에 포함된 모든 테이블의 조회 권한을 확인함. 결과와 다운로드 파일의 열 제목은 **`AS` 별칭 → 컬럼 설명(`COMMENT`) → 실제 컬럼명** 순으로 표시함
- **SQL 자동완성** · SQL Query, Data Editor, 테이블 생성·구조 변경 화면에서 빈 편집기에 표시된 예시를 `Tab`으로 입력
- **테이블 구조 변경** · `CREATE TABLE`로 테이블을 생성하고 `ALTER TABLE`로 컬럼과 키를 변경. 변경 전후 구조, 삭제될 값과 권한 영향을 확인한 뒤 기존 테이블에 직접 적용함
- **테이블 삭제** · 관리자가 등록된 업무 테이블의 데이터 건수와 권한을 확인하고 테이블 이름을 입력해 삭제함. 삭제 이력은 History Management에서 조회
- **사용자 관리** · 관리자는 계정 상태와 사용자 속성을 관리. 관리자 권한 변경은 메인 관리자만 가능하며 기존 로그인 세션에도 반영됨
- **EAI 로그인과 IM 동기화** · 메인 관리자가 로그인·로그아웃 연동을 설정하고 Oracle 인사정보로 계정과 속성을 동기화함. 전체·사번별·일일 증분 동기화를 지원함
- **계정 상태** · IM 전체 조회에서 누락된 계정은 로그인을 차단함. 기존 IM 계정의 재직 값이 `N`이면 퇴직으로 표시하고 이후 동기화에서도 퇴직 상태를 유지함
- **권한과 감사 이력** · 모든 활성 사용자에게 조회를 허용하거나 활성 일반 사용자를 개별 지정함. 테이블마다 사용자 속성 매핑과 특정 행 지정 중 하나를 선택해 수정·삭제를 허용함. 데이터와 권한 변경 이력을 기록함

## 화면 구성

| 메뉴 | 경로 | 용도 |
|---|---|---|
| Table Explorer | `/` | 테이블 조회 전용. 데이터 검색·필터·정렬, 셀 복사와 Excel·CSV 다운로드 |
| SQL Query | `/query` | SQL 입력 및 실행, 결과 조회와 Excel·CSV 다운로드 |
| Data Editor | `/crud` | 폼·SQL로 행 편집, 최근 수정·삭제 되돌리기, Excel·CSV 다운로드, 관리자 전용 행 등록과 파일 업로드 |
| Table Management | `/tables` | 업무 테이블 생성·등록·구조 변경·삭제, 조회 권한, 속성 매핑과 행 지정 |
| User Management | `/users` | 사용자 속성·권한 관리, EAI 로그인 설정, IM 동기화. 연결·조회·배치 설정은 각각 저장 |
| History Management | `/history` | 데이터·테이블·권한 변경 이력 조회, 변경 전후 값 확인, 요청 ID로 실패 원인 검색, MySQL 구조 변경 복구 |

`/login`에서 로그인한 뒤 사용함. Table Management, User Management, History Management는 관리자에게만 표시함

## 데이터베이스 구성

설치 시 PostgreSQL 18 또는 MySQL 9.7 LTS를 선택함. 두 DB 모두 용도에 따라 아래 네 영역으로 구분함. 외부 DB는 한 스키마에 모든 테이블을 구성할 수 있음. [DB 선택 및 MySQL 설치](docs/guide/database/MYSQL.md)

| 스키마 | 용도 |
|---|---|
| `table_data` | 사용자가 생성한 업무 테이블 |
| `policy_data` | 테이블 등록 정보, 조회 권한, 속성 매핑, 개별 행 권한과 파일 등록 요청 |
| `hr_data` | 로그인 계정, Role, 사용자 속성, EAI·IM 설정과 증분 기준 시각 |
| `log_data` | 감사 이력, 일괄 수정·삭제와 되돌리기 검증 정보. Flyway 사용 시 설치 이력도 저장 |

스키마는 `용도_data`, DB 접속 계정은 `용도_user`로 구분함. 외부 DB에 설치할 때는 [DB 명명 규칙](docs/guide/database/DB-NAMING.md)에 따라 회사에서 사용하는 이름을 지정할 수 있음

Application 설치에서는 로그인·권한 관리, 업무 데이터 편집, SQL 조회, 테이블 관리에 사용할 DB 계정을 각각 지정함. 여러 용도에 같은 계정을 사용할 수 있음. [MySQL 기존 스키마와 계정 사용](docs/guide/installation/MYSQL-DBA-OBJECTS.txt)

## 개발 환경

* **Java** · Eclipse Temurin JDK 25.0.5.1+2 LTS
* **Backend** · Spring Boot 4.2.0, Spring MVC, Spring Security, Spring JDBC
* **Frontend** · Thymeleaf, JavaScript, AG Grid Community 36.3.0, Monaco Editor 0.58.0
* **Database** · PostgreSQL 18.7 또는 MySQL 9.7.4.1, Flyway
* **Build / Test** · Maven Wrapper, JUnit, Testcontainers
* **Container** · Rootless Podman, Compose

## 배포 구성

Linux AMD64와 ARM64용 폐쇄망 배포 파일을 제공함. 서버 CPU에 맞는 파일을 받아 설치 방식과 DB를 선택함

| 설치 방식 | 실행할 컨테이너 | 사용 환경 |
|---|---|---|
| FULL | 애플리케이션과 PostgreSQL 또는 MySQL | 한 서버에 WAS와 DB를 함께 설치할 때 |
| Application | 애플리케이션 | 같은 서버 또는 다른 서버에서 운영하는 DB에 연결할 때 |

설치 방식을 선택하면 최상위에 `env.properties`와 `db.properties`가 생성됨. 기존 파일은 유지함. `env.properties`에서 웹 주소와 포트, 관리자 ID를 설정함

### 어떤 명령을 실행해야 하나요?

**처음 설치할 때는 사용할 버전의 tar로 바로 설치함.** 이전 버전 설치와 업그레이드는 생략함. `APP_HOME`은 압축을 풀면 나오는 `applcontainer/` 폴더로, 바로 아래에 `scripts/`가 있음

| 상황 | 실행 위치 | 실행 순서 |
|---|---|---|
| 처음 설치함 | 설치할 위치에 푼 배포본 | 설치 방식 선택 → 설정 → `./scripts/start.sh` |
| 기존 설치 폴더를 삭제함 | 설치에 사용한 계정으로 서버에 접속 | [Application 재설치 또는 FULL 복구](#기존-폴더를-이미-삭제한-경우) |
| 같은 버전을 다른 경로에서 사용함 | 같은 버전의 tar를 푼 **새 폴더** | `./scripts/relocate.sh` |
| v2.5.2 이하에서 버전을 올림 | 새 배포본을 푼 **별도 폴더** | 기존 WAS를 실행한 상태에서 `./scripts/upgrade.sh` |
| v2.6.0 이상에서 버전만 올림 | **기존 설치 폴더** | 새 tar와 체크섬을 넣고 `./scripts/upgrade.sh` |
| 경로와 버전을 모두 변경함 | 기존 설치를 유지하고 별도 폴더에 푼 새 배포본 | 업그레이드 → 기동 확인 → 같은 버전으로 이동 |

이동과 업그레이드는 기존 설치가 있어야 함. **기존 폴더를 먼저 삭제하거나 기존 파일 위에 새 tar를 풀지 않음.** 두 작업 모두 새 배포본에서 설치 방식 선택을 생략함

> 인자 없는 자동 탐색은 v2.1.2부터 지원함. v2.1.1 이하의 배포본을 사용 중이면 [기존 배포본의 이동 방법](docs/guide/operations/OPERATIONS.txt)과 [업그레이드 방법](docs/guide/operations/UPGRADE.txt)을 참고함. v2.1 이하에서 실행 권한이 없으면 `chmod u+x scripts/*.sh`를 한 번 실행함

### 기존 폴더를 이미 삭제한 경우

설치 폴더를 지워도 Podman 컨테이너와 DB는 남을 수 있음. 설치에 사용한 계정으로 확인함

```sh
podman ps -a --format '{{.Names}} {{.Image}} {{.Status}} {{.Ports}}'
podman volume ls
```

**Application을 다시 설치할 때**는 원하는 버전을 빈 폴더에 풀고 [Application 설치](#application-설치)를 진행함. 기존 외부 DB를 사용하면 설치 SQL은 생략하고 `db.properties`에 접속 정보와 스키마·테이블 이름을 다시 입력함. `relocate.sh`와 `upgrade.sh`는 실행하지 않음

- 이전과 같은 프로젝트 이름과 웹 포트를 사용해도 됨. 기본 프로젝트 이름은 `applcontainer`임
- `./scripts/start.sh`가 같은 프로젝트의 기존 Application WAS를 확인함. 같은 버전이거나 이전 버전이면 DB 접속 확인 후 WAS를 교체함. 교체 중에는 접속이 잠시 끊김
- 새 WAS의 상태와 로그인 화면 응답을 확인한 뒤 기존 WAS 컨테이너만 삭제함. 기존 폴더를 지웠다면 기동 실패 시 이전 설정은 복원할 수 없음

**FULL에서 DB 볼륨이 남아 있고 설정이나 키가 없으면 기동을 중단함.** 같은 프로젝트의 PostgreSQL과 MySQL 볼륨을 모두 확인함. 기존 DB와 컨테이너를 유지하고 원래 설치 폴더를 숨김 파일까지 복원함. [복구 방법은 오류 확인 15번](docs/guide/operations/TROUBLESHOOTING.txt)을 참고함

> Podman 4.4.1에서 v2.1.2의 기존 WAS 확인 단계가 실패했다면 **빈 폴더에 v2.7.0을 풀고** [Application 설치](#application-설치)를 진행함. 기존 WAS를 직접 삭제하거나 이전 패치를 적용할 필요가 없음

### FULL 설치

[반입 파일 확인](docs/guide/installation/README.txt)을 마친 뒤 설치 디렉터리에서 사용할 DB에 맞는 명령 **하나만** 실행함

| DB | 설치 명령 |
|---|---|
| PostgreSQL | `python3 scripts/select-install.py postgres full` |
| MySQL | `python3 scripts/select-install.py mysql full` |

```sh
./scripts/start.sh
```

첫 기동 시 웹 포트, 내부 DB 포트와 메인 관리자 비밀번호를 입력함. DB 계정과 시스템 테이블은 자동으로 생성됨. 다음 기동부터 기존 설정과 DB를 사용함

### Application 설치

[최초 기동](docs/guide/installation/README.txt) 1단계에 따라 압축을 풀고 체크섬을 확인한 뒤 사용할 DB에 맞는 명령 하나를 실행함

```sh
# PostgreSQL
python3 scripts/select-install.py postgres application

# MySQL
python3 scripts/select-install.py mysql application
```

**Application은 WAS만 설치함.** DB 서버가 이미 있어도 ApplContainer를 처음 설치할 때는 DBA가 시스템 테이블과 초기 데이터를 먼저 구성해야 함

MySQL 단일 스키마와 기존 계정을 사용하면 아래 1~3단계 대신 [MySQL 단일 스키마 설치](docs/guide/installation/MYSQL-DBA-OBJECTS.txt)를 따름. 데이터와 권한을 WAS에서만 변경하면 `DB_USE_TRIGGERS=false`로 트리거 없이 테이블을 생성하고 변경할 수 있음

1. `db.properties`에서 DB 계정명, 스키마·테이블 이름과 TLS 사용 여부를 확인함. 비밀번호는 비워 둠
2. 아래 명령으로 [DBA 전달용 파일](docs/guide/installation/NATIVE-DB.txt)을 생성함. 설치 방식만 선택하면 `db/dba/`는 생성되지 않음

   ```sh
   python3 scripts/configure-db.py
   ```

3. 대상 DB 이름과 `db/dba/` 폴더 전체를 DBA에게 전달함. DBA가 폴더 안의 `README.txt`에 따라 계정과 시스템 객체를 생성하고 권한 부여와 초기 적재를 마친 뒤 `05-check.sql`로 설치 결과를 확인함

[ApplContainer가 이미 설치된 DB에 연결](docs/guide/installation/EXTERNAL-DB.txt)할 때는 위 세 단계를 생략함. 기존 DB에 설치 SQL을 다시 실행하지 않음

DB 준비가 끝나면 `db.properties`에 DB 접속 정보와 비밀번호를 입력하고 실제 스키마·테이블 이름을 확인함. TLS를 사용할 때는 `db/tls/`에 [CA 인증서](docs/guide/database/DB-TLS.txt)를 등록함

```sh
./scripts/start.sh
```

기동 시 WAS가 DB 접속 정보를 암호화해 저장함. 사용자 테이블이 비어 있으면 메인 관리자 비밀번호를 두 번 입력함

## 기본 운영

배포 파일을 풀어 설치한 디렉터리에서 **설치에 사용한 계정**으로 실행함. `COMPOSE_PROJECT_NAME`을 별도로 지정했다면 새 터미널에서도 같은 이름을 사용함. 기본값은 `applcontainer`임

### 기동 및 상태 확인

```sh
./scripts/start.sh
./scripts/compose.sh -p "${COMPOSE_PROJECT_NAME:-applcontainer}" ps
```

`start.sh`는 설치 방식을 자동으로 확인하고 WAS가 요청을 받을 수 있을 때까지 기다림. 기존 설치에서는 `select-install.py`를 다시 실행할 필요가 없음

FULL과 Application은 첫 기동 시 `im-secrets/IM_SETTINGS_KEY`를 자동으로 생성해 WAS에 연결함. 기존 키는 재기동, 업그레이드와 경로 이동 후에도 유지함. 다른 설치에서 저장한 IM 비밀번호를 사용하려면 첫 기동 전에 [기존 키를 복원](docs/guide/operations/OPERATIONS.txt)해야 함

기본 접속 주소는 `http://서버주소:8080/login`임. 웹 포트는 `env.properties`의 `APP_PORT`를 확인함. 최초 관리자 ID는 기본값이 `admin`이며 비밀번호는 첫 기동 시 지정한 값을 사용함

### 종료 및 재기동

```sh
./scripts/stop.sh
```

| 설치 방식 | 종료 범위 |
|---|---|
| FULL | WAS와 함께 설치한 DB를 중지함 |
| Application | WAS만 중지함. 별도로 운영 중인 DB에는 영향이 없음 |

`stop.sh`는 컨테이너, DB 볼륨, 설정 파일과 암호화 키를 유지함. 다시 기동할 때는 같은 디렉터리에서 `./scripts/start.sh`를 실행함

**DB를 계속 실행하면서 WAS만 재시작**할 때는 설정을 변경하지 않은 경우에 한해 아래 명령을 사용함

```sh
./scripts/compose.sh -p "${COMPOSE_PROJECT_NAME:-applcontainer}" restart application
```

### 설정 변경 및 로그 확인

- **포트·조회 한도·캐시 변경** · `./scripts/stop.sh`로 중지하고 `env.properties`에서 `APP_PORT`, `GRID_LIMIT`, `GRID_INITIAL_ROWS`, `CACHE_ENABLED` 등을 수정한 뒤 `./scripts/start.sh`를 실행함. 단순 재시작으로는 변경한 환경변수가 반영되지 않음. [설정 항목과 기본값](docs/guide/operations/OPERATIONS.txt)
- **DB 접속 정보 변경** · [설치 방식별 변경 절차](docs/guide/operations/DB-ACCOUNTS.txt)에 따라 `db.properties`를 변경함
- **기동 오류 확인** · 아래 명령으로 WAS 로그를 확인함. FULL에서 DB 로그를 볼 때는 `application` 대신 `postgres` 또는 `mysql`을 사용함

```sh
./scripts/compose.sh -p "${COMPOSE_PROJECT_NAME:-applcontainer}" logs application
```

DBA가 직접 생성한 신규 테이블은 **Table Management → 테이블 목록 → 테이블 선택 → 관리 대상 등록**을 거쳐야 SQL Query와 Data Editor에 표시됨. MySQL 구조 변경 도중 오류가 발생하면 SQL을 다시 실행하기 전에 [History Management에서 복구 상태](docs/guide/database/MYSQL.md#테이블-구조-변경)를 확인함

FULL에서 [컨테이너만 초기화](docs/guide/operations/OPERATIONS.txt)할 때는 `./scripts/reset.sh`를 사용함. 컨테이너를 삭제하므로 평소 종료할 때는 `stop.sh`를 사용함

### 설치 폴더 이동

같은 서버에서 **현재 버전 그대로 경로만 바꿀 때** 사용함. 예를 들어 `/app/old/applcontainer`에서 `/app/new/applcontainer`로 이동하려면 기존 폴더와 컨테이너를 유지하고 같은 버전과 CPU의 tar를 새 위치에 풂

```sh
# 같은 버전의 tar와 .sha256 파일을 /app/new에 반입한 경우
cd /app/new
sha256sum -c applcontainer-*.tar.sha256
tar -xf applcontainer-*.tar
cd applcontainer
./scripts/relocate.sh
```

스크립트가 위치한 `scripts/`의 상위 폴더가 새 `APP_HOME`이 됨. 기존 WAS의 마운트에서 원래 설치 경로를 찾아 설정, 키, 암호문, 인증서와 설치 기록을 복사함. 컨테이너를 새 경로에서 다시 만들고 기동하므로 접속이 잠시 끊김. FULL은 기존 DB 볼륨을 다시 연결하고 Application은 외부 DB를 유지함

기존 폴더는 보존함. 완료 후에는 새 폴더에서만 운영함. 이미 숨김 파일까지 폴더 전체를 옮겼다면 옮긴 폴더에서 같은 명령을 실행함. [이동 절차와 오류 확인](docs/guide/operations/OPERATIONS.txt)

### WAS와 운영 스크립트 업그레이드

기존 WAS가 실행 중인 상태에서 작업함. 설치할 CPU용 tar와 같은 이름의 `.sha256`을 준비함. **기존 설치 폴더를 삭제하거나 그 위에 압축을 풀지 않음**

**v2.5.2 이하에서 처음 올릴 때**는 누락된 설정을 자동으로 추가할 수 있도록 새 배포본의 스크립트를 실행함. `/app/incoming`에 설치할 파일 한 쌍만 두고 진행함. 기존 경로를 자동으로 찾으며 새 폴더에서 설치 방식을 선택하지 않음

```sh
cd /app/incoming
sha256sum -c applcontainer-*.tar.sha256
tar -xf applcontainer-*.tar
cd applcontainer
sha256sum -c SHA256SUMS
./scripts/upgrade.sh --check
./scripts/upgrade.sh
```

`--check`는 `env.properties`와 `db.properties`에 추가할 항목을 보여줌. 필수값이 없으면 WAS 교체 전에 멈춤. 안내된 항목을 **기존 설치 폴더**의 설정 파일에 입력하고 다시 점검함. 업그레이드가 완료되면 기존 값은 유지하고 빠진 항목만 추가함

**설정 자동 추가를 지원하는 스크립트가 설치된 이후**에는 다음 배포 파일을 기존 설치 폴더에 넣고 실행함

```sh
cd /app/applcontainer
cp /app/incoming/applcontainer-*.tar* .
./scripts/upgrade.sh --check
./scripts/upgrade.sh
```

설치 폴더와 `upgrade/`에 여러 버전이 있으면 기존 WAS와 CPU가 같은 배포본 중 버전 번호가 가장 높은 것을 선택함. 예를 들어 `2.9.9`보다 `2.10.0`을 우선함. `./scripts/upgrade.sh --check`로 선택한 파일을 확인할 수 있음. **v2.4.0 이하의 기존 스크립트로 실행할 때는 설치할 파일 한 쌍만 둠**

스크립트가 체크섬을 확인하고 임시 폴더에 압축을 풀어 WAS와 운영 스크립트를 교체함. 기존 DB와 설정은 유지하고 기동 실패 시 이전 WAS로 복구함. 이미 별도 폴더에 풀었다면 그 폴더의 `./scripts/upgrade.sh`를 실행해도 기존 설치 경로에 반영됨

기존 설치 폴더의 문서와 예제는 교체하지 않음. v2.7부터 설치·운영 문서와 예제 설명은 새 배포본의 `docs/guide/`에서 확인함

설치 폴더나 그 아래 `upgrade/`에 넣은 tar와 `.sha256`은 업그레이드 성공 후 `APP_HOME/upgrade/completed/`로 자동 이동함. 새 배포본이 없을 때는 현재 설치된 버전·CPU와 일치하는 보관 파일로 누락된 설정만 보완함. WAS와 DB는 재기동하지 않음

**v2.5.2 이하의 스크립트로 v2.6을 설치했는데 캐시 설정이 없다면** 기존 설치 폴더에서 보관된 tar를 직접 지정함. [설정 복구 방법](docs/guide/operations/UPGRADE.txt) 참고

```sh
./scripts/upgrade.sh --check ./upgrade/completed/applcontainer-2.6.0-linux-*.tar
./scripts/upgrade.sh ./upgrade/completed/applcontainer-2.6.0-linux-*.tar
```

작업 후 아래 명령으로 버전과 기동 상태를 확인함

```sh
grep '^localhost/applcontainer:' IMAGES.txt
podman ps --format '{{.Names}} {{.Image}} {{.Status}} {{.Ports}}'
```

설치가 여러 개면 기존 `COMPOSE_PROJECT_NAME`을 지정함. 변경 없이 확인하려면 각 명령에 `--check`를 붙임. [업그레이드와 복구 절차](docs/guide/operations/UPGRADE.txt)

## 관련 문서

설치·운영·개발 문서는 [docs/guide](docs/guide/README.md), AI 작업 지침은 [docs/agent](docs/agent/AGENTS.md)에서 관리함. 예제 SQL과 등록 파일은 `example/`에 있음

- [화면 사용법](docs/guide/usage/USAGE.md) · [기능별 테스트 예제와 실행 순서](docs/guide/example/README.md)
- [테이블 생성](docs/guide/example/first-table.md) · [CSV와 SQL 등록·수정·삭제](docs/guide/example/data-editor.md) · [Excel 등록](docs/guide/example/excel.md)
- [JOIN 6종](docs/guide/example/join.md) · [3,000행 조회와 일괄 수정](docs/guide/example/bulk.md) · [테이블 구조 변경](docs/guide/example/alter-table.md)
- [테이블 삭제와 이력 확인](docs/guide/example/drop-table.md)
- [최초 기동](docs/guide/installation/README.txt) · [설치 점검표](docs/guide/installation/CHECKLIST.txt)
- [DBA용 테이블 정의서](docs/guide/database/DB-TABLES.md) · [DB 명명 규칙](docs/guide/database/DB-NAMING.md)
- [네이티브 DB 최초 설치](docs/guide/installation/NATIVE-DB.txt) · [기존 DB 연결](docs/guide/installation/EXTERNAL-DB.txt)
- [운영](docs/guide/operations/OPERATIONS.txt) · [WAS와 운영 스크립트 업그레이드](docs/guide/operations/UPGRADE.txt) · [DB 접속 정보 변경](docs/guide/operations/DB-ACCOUNTS.txt) · [오류 확인](docs/guide/operations/TROUBLESHOOTING.txt)
- [PostgreSQL 서버 이관](docs/guide/migration/SERVER-MIGRATION.txt) · [MySQL 서버 이관](docs/guide/migration/MYSQL-SERVER-MIGRATION.txt)
- [시스템 구성과 데이터베이스 설계](docs/guide/development/ARCHITECTURE.md) · [개발 환경 및 버전 선정](docs/guide/development/DEVELOPMENT.md)
- [빌드 및 반입 파일 생성](docs/guide/build/BUILD.md) · [테스트 방법과 결과](docs/guide/test/TEST.md)

## 라이선스 (License)

소스 코드는 [BSD 3-Clause](LICENSE)를 따름

## 개발

이 프로젝트는 OpenAI Codex를 활용하여 개발되었습니다.
