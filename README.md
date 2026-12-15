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
- **테이블 구조 변경** · `CREATE TABLE`로 테이블을 생성하고 `ALTER TABLE`로 컬럼과 키를 변경. 변경 전후 구조와 초기화할 행 수를 먼저 확인함
- **사용자 관리** · 관리자는 계정 상태와 사용자 속성을 관리. 관리자 권한 변경은 메인 관리자만 가능하며 기존 로그인 세션에도 반영됨
- **EAI 로그인과 IM 동기화** · 메인 관리자가 로그인·로그아웃 연동을 설정하고 Oracle 인사정보로 계정과 속성을 동기화함. 전체·사번별·일일 증분 동기화를 지원함
- **권한과 감사 이력** · 전체 사용자 또는 지정한 사용자에게 조회를 허용. 테이블마다 사용자 속성 매핑과 특정 행 지정 중 하나를 선택해 수정·삭제를 허용함. 데이터와 권한 변경 이력을 기록함

## 화면 구성

| 메뉴 | 경로 | 용도 |
|---|---|---|
| Table Explorer | `/` | 테이블 선택, 데이터 검색·필터·정렬, 셀 수정과 CSV 다운로드 |
| SQL Query | `/query` | SQL 입력 및 실행, 결과 조회와 CSV 다운로드 |
| Data Editor | `/crud` | 폼·SQL로 행 편집, 한 행·일괄 수정 되돌리기, 관리자 전용 행 등록과 Excel·CSV 업로드 |
| Table Management | `/tables` | 업무 테이블 생성·등록·구조 변경, 조회 권한, 속성 매핑과 행 지정 |
| User Management | `/users` | 사용자 속성·권한 관리, EAI 로그인 설정과 IM 동기화 |
| History Management | `/history` | 데이터·테이블·권한 변경 이력 조회, 변경 전후 값 확인 |

`/login`에서 로그인한 뒤 사용함. Table Management, User Management, History Management는 관리자에게만 표시함

## 데이터베이스 구성

설치 시 PostgreSQL 18 또는 MySQL 9.7 LTS를 선택함. 아래는 PostgreSQL 기준이며 MySQL은 테이블 등록·권한을 별도 `app_policy`에 저장함. [DB 선택 및 MySQL 설치](docs/deployment/MYSQL.md)

| 스키마 | 용도 |
|---|---|
| `table_data` | 업무 테이블, 테이블 목록, 조회 권한, 속성 매핑과 개별 행 권한 |
| `hr_data` | 로그인 계정, Role, 사용자 속성, EAI·IM 설정과 증분 기준 시각 |
| `log_data` | 감사 이력, 수정 되돌리기와 일괄 수정 검증 정보. Flyway 사용 시 설치 이력도 저장 |

## 개발 환경

* **Java** · Eclipse Temurin JDK 25.0.5.1+2 LTS
* **Backend** · Spring Boot 4.2.0, Spring MVC, Spring Security, Spring JDBC
* **Frontend** · Thymeleaf, JavaScript, AG Grid Community 36.3.0, Monaco Editor 0.58.0
* **Database** · PostgreSQL 18.7 또는 MySQL 9.7.4.1, Flyway
* **Build / Test** · Maven Wrapper, JUnit, Testcontainers
* **Container** · Rootless Podman, Compose

## 배포 구성

Linux AMD64와 ARM64용 폐쇄망 배포 파일을 제공함. 서버 CPU에 맞는 파일을 받아 PostgreSQL 또는 MySQL을 선택함

* **통합 설치** · 한 서버에서 WAS와 DB를 함께 실행하고 웹 포트만 공개함
* **분리 설치** · DB와 WAS를 같은 서버 또는 별도 서버에 각각 설치함. 설치 경로와 암호화 키를 따로 관리함
* **외부 DB 연결** · 기존 DB에 WAS만 연결하거나, 처음 설치할 때 DBA가 실행할 SQL을 회사의 계정명과 테이블명에 맞춰 생성함

외부 DB의 계정명·테이블명 설정과 DBA용 SQL 생성은 v1.1부터 지원함

## 관련 문서

- [화면 사용법](docs/usage/USAGE.md) · [자산 3,000건과 담당 팀 조회 예제](example/README.md)
- [폐쇄망 배포 안내](docs/deployment/DEPLOYMENT.md) · [최초 기동](docs/deployment/README.txt) · [설치 점검표](docs/deployment/CHECKLIST.txt)
- [DBA용 테이블 정의서](docs/deployment/DB-TABLES.md) · [DB 명명 규칙](docs/deployment/DB-NAMING.md)
- [네이티브 DB 최초 설치](docs/deployment/NATIVE-DB.txt) · [기존 DB 연결](docs/deployment/EXTERNAL-DB.txt)
- [운영](docs/deployment/OPERATIONS.txt) · [DB 접속 정보 변경](docs/deployment/DB-ACCOUNTS.txt) · [오류 확인](docs/deployment/TROUBLESHOOTING.txt)
- [업그레이드](docs/deployment/UPGRADE.txt) · [PostgreSQL 서버 이관](docs/deployment/SERVER-MIGRATION.txt) · [MySQL 서버 이관](docs/deployment/MYSQL-MIGRATION.md)
- [시스템 구성과 데이터베이스 설계](docs/development/ARCHITECTURE.md) · [개발 환경 및 버전 선정](docs/development/DEVELOPMENT.md)
- [빌드 및 반입 파일 생성](docs/build/BUILD.md) · [테스트 방법과 결과](docs/test/TEST.md)

## 라이선스 (License)

소스 코드는 [BSD 3-Clause](LICENSE)를 따름

## 개발

이 프로젝트는 OpenAI Codex를 활용하여 개발되었습니다.
