# ApplContainer

사내 소프트웨어 관리에 필요한 업무 테이블을 SQL로 구성하고 브라우저에서 조회·수정하는 데이터 관리 플랫폼 프로토타입

![Java](https://img.shields.io/badge/Language-Java_25_LTS-ED8B00)
![Spring Boot](https://img.shields.io/badge/Framework-Spring_Boot_4.2-6DB33F?logo=springboot&logoColor=white)
![PostgreSQL](https://img.shields.io/badge/Database-PostgreSQL_18-4169E1?logo=postgresql&logoColor=white)
![Podman](https://img.shields.io/badge/Container-Podman-892CA0?logo=podman&logoColor=white)

## 프로젝트 소개

소프트웨어 목록, 라이선스, 서버 자산처럼 구조가 서로 다른 업무 데이터를 한 곳에서 관리하기 위한 웹 애플리케이션

관리자가 업무에 맞춰 테이블을 생성하거나 PostgreSQL에 있는 테이블을 등록함. JDBC 메타데이터에서 컬럼, 자료형, 기본값과 Primary Key를 읽어 조회 화면과 입력 폼을 구성함. 등록한 테이블은 애플리케이션을 재시작하지 않고 바로 조회할 수 있음

관리자는 테이블별 조회 권한과 행별 담당자를 지정함. 일반 사용자는 허용된 테이블의 전체 행을 조회할 수 있으며, 담당자로 지정된 행을 수정할 수 있음. 사용자·권한·감사 이력은 `app_meta`에, 업무 데이터는 `managed_data`에 저장함

## 주요 기능

- **테이블 탐색** · 등록한 테이블의 행을 검색·정렬·필터링하고 현재 조회 결과를 CSV로 다운로드
- **셀 편집과 행 관리** · 그리드에서 셀을 직접 편집하거나 테이블 구조에 맞춘 폼으로 행을 등록·수정·삭제. 동시 수정으로 충돌하면 변경을 거부하며, Primary Key가 없거나 복합 키인 테이블은 조회 전용으로 표시
- **SQL 조회** · Monaco Editor에서 허용된 테이블을 대상으로 `SELECT`를 실행하고 결과와 실행 시간을 확인. 읽기 전용 DB 계정으로 실행하며 조회 시간과 결과 건수를 제한
- **업무 테이블 관리** · `CREATE TABLE`로 새 테이블을 만들거나 기존 업무 테이블을 등록하고 컬럼, Primary Key와 제약조건을 확인
- **권한 및 변경 이력** · 테이블 조회 권한과 담당 행을 지정하고 데이터 변경, 테이블 등록, 권한 변경을 감사 이력에 기록

## 화면 구성

| 메뉴 | 경로 | 용도 |
|---|---|---|
| Table Explorer | `/` | 테이블 선택, 데이터 검색·필터·정렬, 셀 수정과 CSV 다운로드 |
| SQL Query | `/query` | SQL 입력 및 실행, 결과 조회와 CSV 다운로드 |
| CRUD Management | `/crud` | 동적 입력 폼으로 행 등록·수정·삭제 |
| Table Management | `/tables` | 업무 테이블 생성·등록, 컬럼 상세와 사용자 권한 관리 |

`/login`에서 로그인한 뒤 사용함. Table Management는 관리자에게만 표시함

## 개발 환경

* **Java** · Eclipse Temurin JDK 25.0.5.1+2 LTS
* **Backend** · Spring Boot 4.2.0, Spring MVC, Spring Security, Spring JDBC
* **Frontend** · Thymeleaf, JavaScript, AG Grid Community 36.3.0, Monaco Editor 0.58.0
* **Database** · PostgreSQL 18.7, Flyway
* **Build / Test** · Maven Wrapper, JUnit, Testcontainers
* **Container** · Rootless Podman, Compose

폐쇄망에는 애플리케이션과 PostgreSQL의 OCI 이미지, Compose 설정을 담은 tar를 반입함. AG Grid와 Monaco Editor는 애플리케이션이 로컬 리소스로 제공함

## 관련 문서

- [테이블 생성과 데이터 관리](docs/USAGE.md)
- [시스템 구성과 데이터베이스 설계](docs/ARCHITECTURE.md)
- [폐쇄망 배포 및 운영](docs/DEPLOYMENT.md)
- [개발 환경, 버전 선정과 검증](docs/DEVELOPMENT.md)

## 라이선스 (License)

소스 코드는 [BSD 3-Clause](LICENSE)를 따름

## 개발

이 프로젝트는 OpenAI Codex를 활용하여 개발되었습니다.
