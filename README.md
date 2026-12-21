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

- **테이블 탐색** · 등록한 테이블의 행을 검색·정렬·필터링하고 현재 조회 결과를 CSV로 다운로드
- **셀 편집과 행 관리** · 셀에서 값을 직접 수정하거나 폼이나 SQL로 행을 등록·수정·삭제. 여러 사용자가 같은 행을 변경하면 충돌을 표시함
- **여러 행 수정** · Data Editor에서 UPDATE 조건에 맞는 행의 변경 전후 값을 확인한 뒤 일괄 적용
- **Excel·CSV 등록** · 관리자가 Excel(.xlsx) 또는 CSV 파일로 여러 행을 등록. 한 행이라도 저장에 실패하면 전체 등록을 취소함
- **SQL 조회** · 읽기 전용 트랜잭션에서 `SELECT`를 실행하고 결과·실행 시간을 표시. JOIN에 포함된 모든 테이블의 조회 권한을 확인함
- **SQL 자동완성** · SQL Query, Data Editor, 테이블 생성·구조 변경 화면에서 빈 편집기에 표시된 예시를 `Tab`으로 입력
- **테이블 구조 변경** · `CREATE TABLE`로 테이블을 생성하고 `ALTER TABLE`로 컬럼과 키를 변경. 변경 전후 구조, 삭제될 값과 권한 영향을 확인한 뒤 기존 테이블에 직접 적용함
- **테이블 삭제** · 관리자가 등록된 업무 테이블의 데이터 건수와 권한을 확인하고 테이블 이름을 입력해 삭제함. 삭제 이력은 History Management에서 조회
- **사용자 관리** · 관리자는 계정 상태와 사용자 속성을 관리. 관리자 권한 변경은 메인 관리자만 가능하며 기존 로그인 세션에도 반영됨
- **EAI 로그인과 IM 동기화** · 메인 관리자가 로그인·로그아웃 연동을 설정하고 Oracle 인사정보로 계정과 속성을 동기화함. 전체·사번별·일일 증분 동기화를 지원함
- **권한과 감사 이력** · 전체 사용자 또는 지정한 사용자에게 조회를 허용. 테이블마다 사용자 속성 매핑과 특정 행 지정 중 하나를 선택해 수정·삭제를 허용함. 데이터와 권한 변경 이력을 기록함

## 화면 구성

| 메뉴 | 경로 | 용도 |
|---|---|---|
| Table Explorer | `/` | 테이블 선택, 데이터 검색·필터·정렬, 셀 수정과 CSV 다운로드 |
| SQL Query | `/query` | SQL 입력 및 실행, 결과 조회와 CSV 다운로드 |
| Data Editor | `/crud` | 폼·SQL로 행 편집, 한 행·일괄 수정 되돌리기, 관리자 전용 행 등록과 Excel·CSV 업로드 |
| Table Management | `/tables` | 업무 테이블 생성·등록·구조 변경·삭제, 조회 권한, 속성 매핑과 행 지정 |
| User Management | `/users` | 사용자 속성·권한 관리, EAI 로그인 설정과 IM 동기화 |
| History Management | `/history` | 데이터·테이블·권한 변경 이력 조회, 변경 전후 값 확인, 요청 ID로 실패 원인 검색, MySQL 구조 변경 복구 |

`/login`에서 로그인한 뒤 사용함. Table Management, User Management, History Management는 관리자에게만 표시함

## 데이터베이스 구성

설치 시 PostgreSQL 18 또는 MySQL 9.7 LTS를 선택함. 두 DB 모두 용도에 따라 아래 네 영역으로 구분함. 외부 DB는 한 스키마에 모든 테이블을 구성할 수 있음. [DB 선택 및 MySQL 설치](docs/database/MYSQL.md)

| 스키마 | 용도 |
|---|---|
| `table_data` | 사용자가 생성한 업무 테이블 |
| `policy_data` | 테이블 등록 정보, 조회 권한, 속성 매핑, 개별 행 권한과 파일 등록 요청 |
| `hr_data` | 로그인 계정, Role, 사용자 속성, EAI·IM 설정과 증분 기준 시각 |
| `log_data` | 감사 이력, 수정 되돌리기와 일괄 수정 검증 정보. Flyway 사용 시 설치 이력도 저장 |

스키마는 `용도_data`, DB 접속 계정은 `용도_user`로 구분함. 외부 DB에 설치할 때는 [DB 명명 규칙](docs/database/DB-NAMING.md)에 따라 회사에서 사용하는 이름을 지정할 수 있음

Application 설치에서는 로그인·권한 관리, 업무 데이터 편집, SQL 조회, 테이블 관리에 사용할 DB 계정을 각각 지정함. 여러 용도에 같은 계정을 사용할 수 있음. [MySQL 기존 스키마와 계정 사용](docs/installation/MYSQL-DBA-OBJECTS.txt)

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

운영 명령은 `scripts/`가 보이는 설치 폴더에서 실행함. v2.1 이하 배포본은 실행 권한이 없으므로 각 폴더에서 한 번씩 `chmod u+x scripts/*.sh`를 실행함

### FULL 설치

[반입 파일 확인](docs/installation/README.txt)을 마친 뒤 설치 디렉터리에서 사용할 DB에 맞는 명령 **하나만** 실행함

| DB | 설치 명령 |
|---|---|
| PostgreSQL | `python3 scripts/select-install.py postgres full` |
| MySQL | `python3 scripts/select-install.py mysql full` |

```sh
./scripts/start.sh
```

첫 기동 시 웹 포트, 내부 DB 포트와 메인 관리자 비밀번호를 입력함. DB 계정과 시스템 테이블은 자동으로 생성됨. 다음 기동부터 기존 설정과 DB를 사용함

### Application 설치

[최초 기동](docs/installation/README.txt) 1단계에 따라 압축을 풀고 체크섬을 확인한 뒤 사용할 DB에 맞는 명령 하나를 실행함

```sh
# PostgreSQL
python3 scripts/select-install.py postgres application

# MySQL
python3 scripts/select-install.py mysql application
```

**Application은 WAS만 설치함.** DB 서버가 이미 있어도 ApplContainer를 처음 설치할 때는 DBA가 시스템 테이블과 초기 데이터를 먼저 구성해야 함

MySQL 단일 스키마와 기존 계정을 사용하면 아래 1~3단계 대신 [MySQL 단일 스키마 설치](docs/installation/MYSQL-DBA-OBJECTS.txt)를 따름. 데이터와 권한을 WAS에서만 변경하면 `DB_USE_TRIGGERS=false`로 트리거 없이 테이블을 생성하고 변경할 수 있음

1. `db.properties`에서 DB 계정명, 스키마·테이블 이름과 TLS 사용 여부를 확인함. 비밀번호는 비워 둠
2. 아래 명령으로 [DBA 전달용 파일](docs/installation/NATIVE-DB.txt)을 생성함. 설치 방식만 선택하면 `db/dba/`는 생성되지 않음

   ```sh
   python3 scripts/configure-db.py
   ```

3. 대상 DB 이름과 `db/dba/` 폴더 전체를 DBA에게 전달함. DBA가 폴더 안의 `README.txt`에 따라 계정과 시스템 객체를 생성하고 권한 부여와 초기 적재를 마친 뒤 `05-check.sql`로 설치 결과를 확인함

[ApplContainer가 이미 설치된 DB에 연결](docs/installation/EXTERNAL-DB.txt)할 때는 위 세 단계를 생략함. 기존 DB에 설치 SQL을 다시 실행하지 않음

DB 준비가 끝나면 `db.properties`에 DB 접속 정보와 비밀번호를 입력하고 실제 스키마·테이블 이름을 확인함. TLS를 사용할 때는 `db/tls/`에 [CA 인증서](docs/database/DB-TLS.txt)를 등록함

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

- **포트·조회 한도 변경** · `./scripts/stop.sh`로 중지하고 `env.properties`에서 `APP_PORT`, `GRID_LIMIT` 등을 수정한 뒤 `./scripts/start.sh`를 실행함. 단순 재시작으로는 변경한 환경변수가 반영되지 않음
- **DB 접속 정보 변경** · [설치 방식별 변경 절차](docs/operations/DB-ACCOUNTS.txt)에 따라 `db.properties`를 변경함
- **기동 오류 확인** · 아래 명령으로 WAS 로그를 확인함. FULL에서 DB 로그를 볼 때는 `application` 대신 `postgres` 또는 `mysql`을 사용함

```sh
./scripts/compose.sh -p "${COMPOSE_PROJECT_NAME:-applcontainer}" logs application
```

DBA가 직접 생성한 신규 테이블은 **Table Management → 테이블 목록 → 테이블 선택 → 관리 대상 등록**을 거쳐야 SQL Query와 Data Editor에 표시됨. MySQL 구조 변경 도중 오류가 발생하면 SQL을 다시 실행하기 전에 [History Management에서 복구 상태](docs/database/MYSQL.md#테이블-구조-변경)를 확인함

FULL에서 [컨테이너만 초기화](docs/operations/OPERATIONS.txt)할 때는 `./scripts/reset.sh`를 사용함. 컨테이너를 삭제하므로 평소 종료할 때는 `stop.sh`를 사용함

### 설치 폴더 이동

같은 서버에서 설치 경로를 변경할 때 [`relocate.sh`](docs/operations/OPERATIONS.txt)를 사용함. **기존 운영 계정으로 새 폴더에서** 실행함. 실행 중이거나 중지된 컨테이너를 확인하므로 이동 전에 컨테이너를 삭제하지 않음

이동하면 WAS 버전은 유지됨. 경로와 버전을 함께 변경하려면 기존 경로에서 먼저 업그레이드한 뒤 빈 폴더로 이동함. 새 tar를 푼 폴더는 이동 대상에서 제외함

`--check`는 서비스를 중지하거나 설정을 변경하지 않음. 출력된 프로젝트 이름, 설치 방식과 이동 경로를 확인한 뒤 적용함. **적용 중에는 접속이 끊김**

#### 이미 폴더를 옮겼고 이전 경로가 없는 경우

`.keys`, `.vault` 등 숨김 폴더도 함께 옮겼는지 확인함. `.install-state.json`이 없으면 기존 WAS 컨테이너에서 설치 정보를 찾음

```sh
cd /app/applcontainer
./scripts/relocate.sh --check
```

점검 결과가 기존 설치와 일치하면 같은 폴더에서 `./scripts/relocate.sh`를 실행함

#### 기존 폴더가 남아 있는 경우

아래는 `/home/user/applcontainer`에서 `/app/applcontainer`로 옮기는 예시임. **비어 있는 새 폴더**에서 기존 폴더의 스크립트를 실행함

```sh
mkdir -p /app/applcontainer
cd /app/applcontainer
/home/user/applcontainer/scripts/relocate.sh --from /home/user/applcontainer --check
```

점검 후 아래 명령으로 숨김 파일을 포함한 설치 폴더 전체를 복사함. 원본은 보존함

```sh
/home/user/applcontainer/scripts/relocate.sh --from /home/user/applcontainer
```

두 방식 모두 새 경로에서 컨테이너를 다시 만들고 기동함. FULL은 기존 DB 볼륨을 사용하고 Application은 WAS만 다시 만듦. 완료 후 새 폴더에서만 운영함

프로젝트가 여러 개이거나 기존 v2.0 배포본에서 `can't evaluate field Label` 오류가 발생하면 [설치 폴더 이동 오류 확인](docs/operations/TROUBLESHOOTING.txt) 11번을 참고함

### WAS와 운영 스크립트 업그레이드

새 배포본을 **별도 디렉터리**에 풀고 체크섬을 확인함. 새 폴더에서는 설치 방식 선택과 최초 기동을 생략함. 기존 WAS가 실행 중일 때 **기존 설치 폴더에서 새 배포본의 스크립트**를 실행함

```sh
cd /app/applcontainer
/app/new/applcontainer/scripts/upgrade.sh --check
/app/new/applcontainer/scripts/upgrade.sh
grep '^localhost/applcontainer:' IMAGES.txt
podman ps --format '{{.Names}} {{.Image}} {{.Status}}'
```

v2.1.1부터 새 배포본 폴더에서 `./scripts/upgrade.sh`를 실행해도 됨. 안내에 따라 기존 설치 경로를 입력함. `--check`는 교체 전 점검만 수행함

FULL과 Application을 자동으로 구분해 WAS와 운영 스크립트를 함께 갱신함. 기존 데이터와 설정은 유지함. 같은 WAS 이미지면 변경된 운영 파일만 반영함. 교체에 실패하면 이전 WAS와 운영 파일을 복구함

v1.7에서 v2.1.1로 바로 올릴 때도 같은 순서를 사용함. 기존 실행 파일에도 권한이 없으면 설치 폴더에서 `chmod u+x scripts/*.sh`를 실행함. PostgreSQL FULL은 테이블 삭제에 필요한 등록 정보 정리 권한을 자동으로 추가함. 기존 MySQL과 외부 DB에서 테이블 삭제를 사용하려면 [업그레이드 안내](docs/operations/UPGRADE.txt)에서 필요한 권한을 확인함

**Application에서 이전 버전이 계속 실행되면** [현재 버전 확인과 WAS만 다시 설치하는 방법](docs/operations/UPGRADE.txt) 5~6번을 확인함. 외부 DB에 최초 설치 SQL을 다시 실행하지 않음

## 관련 문서

- [화면 사용법](docs/usage/USAGE.md) · [기능별 테스트 예제와 실행 순서](example/README.md)
- [테이블 생성](example/first-table/README.md) · [CSV와 SQL 등록·수정·삭제](example/data-editor/README.md) · [Excel 등록](example/excel/README.md)
- [JOIN 6종](example/join/README.md) · [3,000행 조회와 일괄 수정](example/bulk/README.md) · [테이블 구조 변경](example/alter-table/README.md)
- [테이블 삭제와 이력 확인](example/drop-table/README.md)
- [문서 목록과 설치 안내](docs/README.md) · [최초 기동](docs/installation/README.txt) · [설치 점검표](docs/installation/CHECKLIST.txt)
- [DBA용 테이블 정의서](docs/database/DB-TABLES.md) · [DB 명명 규칙](docs/database/DB-NAMING.md)
- [네이티브 DB 최초 설치](docs/installation/NATIVE-DB.txt) · [기존 DB 연결](docs/installation/EXTERNAL-DB.txt)
- [운영](docs/operations/OPERATIONS.txt) · [WAS와 운영 스크립트 업그레이드](docs/operations/UPGRADE.txt) · [DB 접속 정보 변경](docs/operations/DB-ACCOUNTS.txt) · [오류 확인](docs/operations/TROUBLESHOOTING.txt)
- [PostgreSQL 서버 이관](docs/migration/SERVER-MIGRATION.txt) · [MySQL 서버 이관](docs/migration/MYSQL-SERVER-MIGRATION.txt)
- [시스템 구성과 데이터베이스 설계](docs/development/ARCHITECTURE.md) · [개발 환경 및 버전 선정](docs/development/DEVELOPMENT.md)
- [빌드 및 반입 파일 생성](docs/build/BUILD.md) · [테스트 방법과 결과](docs/test/TEST.md)

## 라이선스 (License)

소스 코드는 [BSD 3-Clause](LICENSE)를 따름

## 개발

이 프로젝트는 OpenAI Codex를 활용하여 개발되었습니다.
