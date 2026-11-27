# ApplContainer

사내 소프트웨어 관리에 필요한 업무 테이블을 SQL로 구성하고 브라우저에서 조회·수정하는 데이터 관리 플랫폼 프로토타입

![Java](https://img.shields.io/badge/Language-Java_25_LTS-ED8B00)
![Spring Boot](https://img.shields.io/badge/Framework-Spring_Boot_4.2-6DB33F?logo=springboot&logoColor=white)
![PostgreSQL](https://img.shields.io/badge/Database-PostgreSQL_18-4169E1?logo=postgresql&logoColor=white)
![Podman](https://img.shields.io/badge/Container-Podman-892CA0?logo=podman&logoColor=white)

## 프로젝트 소개

소프트웨어 목록, 라이선스, 서버 자산처럼 구조가 서로 다른 업무 데이터를 한 곳에서 관리하기 위한 웹 애플리케이션

관리자가 업무에 맞춰 테이블을 생성하거나 PostgreSQL에 있는 테이블을 등록함. JDBC 메타데이터에서 컬럼, 자료형, 기본값과 Primary Key를 읽어 조회 화면과 입력 폼을 구성함. 등록한 테이블은 애플리케이션을 재시작하지 않고 바로 조회할 수 있음

관리자는 테이블별로 조회할 수 있는 사용자를 지정함. 일반 사용자가 행을 수정하거나 삭제할 때는 저장된 사용자 속성과 해당 행의 컬럼 값을 비교함

## 주요 기능

- **테이블 탐색** · 등록한 테이블의 행을 검색·정렬·필터링하고 현재 조회 결과를 CSV로 다운로드
- **셀 편집과 행 관리** · 셀에서 값을 직접 수정하거나 입력 폼에서 행을 등록·수정·삭제. 여러 사용자가 같은 행을 변경하면 충돌을 표시함
- **Excel 등록** · 관리자가 한 시트의 xlsx 파일로 여러 행을 등록. 한 행이라도 저장에 실패하면 전체 등록을 취소함
- **SQL 조회** · 읽기 전용 계정으로 `SELECT`를 실행하고 결과·실행 시간을 표시. JOIN에 포함된 모든 테이블의 조회 권한을 확인함
- **테이블 구조 변경** · `CREATE TABLE`로 테이블을 생성하고 `ALTER TABLE`로 컬럼과 키를 변경. 변경 전후 구조와 초기화할 행 수를 먼저 확인함
- **사용자 관리** · 관리자가 계정 상태, 사용자 속성과 Role을 변경. 기존 로그인 세션에도 변경한 권한을 적용함
- **권한과 감사 이력** · 전체 사용자 또는 지정한 사용자에게 조회를 허용. 사용자 속성과 업무 컬럼의 값이 모두 일치하는 행만 수정·삭제할 수 있음. 데이터와 권한 변경 이력을 기록함
- **자동 백업** · PostgreSQL 데이터를 매일 02:00(한국 시간)에 백업. 백업 컨테이너는 WAS와 독립적으로 실행하며 정상 백업을 30일간 보관함

## 화면 구성

| 메뉴 | 경로 | 용도 |
|---|---|---|
| Table Explorer | `/` | 테이블 선택, 데이터 검색·필터·정렬, 셀 수정과 CSV 다운로드 |
| SQL Query | `/query` | SQL 입력 및 실행, 결과 조회와 CSV 다운로드 |
| CRUD Management | `/crud` | 동적 입력 폼으로 행 등록·수정·삭제, Excel 등록 |
| Table Management | `/tables` | 업무 테이블 생성·등록·구조 변경, 조회 권한과 속성 매핑 |
| User Management | `/users` | 계정 활성 상태, Role과 사용자 속성 관리 |

`/login`에서 로그인한 뒤 사용함. Table Management와 User Management는 관리자에게만 표시함

## 데이터베이스 구성

| 스키마 | 용도 |
|---|---|
| `table_data` | 업무 테이블, 테이블 목록, 조회 권한, 수정·삭제 권한 매핑 |
| `hr_data` | 로그인 계정, Role, 계정 활성 상태와 사용자 속성 |
| `log_data` | 데이터·관리 작업의 감사 이력, 초기화 전 테이블 백업과 Flyway 이력 |

## 개발 환경

* **Java** · Eclipse Temurin JDK 25.0.5.1+2 LTS
* **Backend** · Spring Boot 4.2.0, Spring MVC, Spring Security, Spring JDBC
* **Frontend** · Thymeleaf, JavaScript, AG Grid Community 36.3.0, Monaco Editor 0.58.0
* **Database** · PostgreSQL 18.7, Flyway
* **Build / Test** · Maven Wrapper, JUnit, Testcontainers
* **Container** · Rootless Podman, Compose

폐쇄망에는 애플리케이션과 PostgreSQL의 OCI 이미지, Compose 설정을 담은 tar를 반입함. AG Grid와 Monaco Editor는 애플리케이션이 로컬 리소스로 제공함. 배포 계정의 비밀번호는 AES-256-GCM으로 암호화해 보관하며 시작할 때 컨테이너 메모리에서 복호화함. 외부 PostgreSQL로 이전할 때는 백업을 복구한 뒤 WAS의 DB 연결 설정을 변경함

## 관련 문서

- [테이블 생성과 데이터 관리](docs/examples/USAGE.md)
- [시스템 구성과 데이터베이스 설계](docs/development/ARCHITECTURE.md)
- [백업·복구와 v0.1 이관](docs/deployment/README.txt)
- [폐쇄망 배포 및 운영](docs/deployment/DEPLOYMENT.md)
- [빌드 및 반입 파일 생성](docs/build/BUILD.md)
- [테스트 방법과 결과](docs/test/TEST.md)
- [개발 환경 및 버전 선정](docs/development/DEVELOPMENT.md)

## 라이선스 (License)

소스 코드는 [BSD 3-Clause](LICENSE)를 따름

## 개발

이 프로젝트는 OpenAI Codex를 활용하여 개발되었습니다.
