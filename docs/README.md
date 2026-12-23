# ApplContainer 문서

배포 파일을 받았다면 [최초 기동](installation/README.txt) 1단계에서 반입 파일을 확인합니다. 배포본에서는 최상위 `README.txt`를 열면 됩니다.

처음 설치할 때는 사용할 버전으로 바로 설치합니다. 설치 폴더를 이미 지웠다면 [남아 있는 컨테이너와 DB](installation/README.txt)를 확인합니다.

- **Application** · [기존 외부 DB에 다시 연결](operations/UPGRADE.txt)하면 같은 프로젝트의 WAS만 교체합니다.
- **FULL** · DB 볼륨이 남아 있고 설정이나 키가 없으면 기동을 중단합니다. [오류 확인 15번](operations/TROUBLESHOOTING.txt)에 따라 복구합니다.

기존 설치가 있다면 아래에서 필요한 작업만 선택합니다. 새 배포본에서 설치 방식을 다시 선택하지 않습니다.

- [같은 버전으로 이동](operations/OPERATIONS.txt) · 새 경로에 동일 버전을 풀고 `./scripts/relocate.sh`를 실행합니다.
- [기존 폴더에서 업그레이드](operations/UPGRADE.txt) · v2.2.0 이하에서 올릴 때는 새 배포본을 별도 폴더에 풀고 그 안에서 `./scripts/upgrade.sh`를 실행합니다. v2.3.0 이상이 설치된 경우 기존 폴더에 새 tar와 체크섬을 넣고 실행합니다.

## 설치 방식

| 설치 방식 | 실행할 서비스 | 설치 절차 |
|---|---|---|
| FULL | WAS와 PostgreSQL 또는 MySQL | [최초 기동 2-1](installation/README.txt) |
| Application | 외부 DB에 연결할 WAS | [최초 기동 2-2](installation/README.txt) |

두 방식 모두 최상위에 `env.properties`와 `db.properties`를 만듭니다. FULL은 내부 DB 설정을 자동으로 채우고 DB 포트를 호스트에 공개하지 않습니다. Application은 같은 서버에 직접 설치한 DB와 다른 서버에서 운영하는 DB에 모두 연결할 수 있습니다.

### Application에서 사용할 DB 준비

| DB 상태 | 진행 방법 |
|---|---|
| 시스템 테이블과 메인 관리자가 있음 | [기존 DB에 연결](installation/EXTERNAL-DB.txt) |
| MySQL 단일 스키마와 계정이 준비돼 있음 | [기존 계정으로 처음 설치](installation/MYSQL-DBA-OBJECTS.txt) |
| DB 서버만 있고 ApplContainer는 처음 설치함 | [DBA가 실행할 SQL 생성과 WAS 기동](installation/NATIVE-DB.txt) |

ApplContainer를 처음 설치할 때는 WAS 담당자가 `db.properties`에서 계정명과 스키마·테이블 이름을 확인한 뒤 `python3 scripts/configure-db.py`를 실행합니다. 생성된 `db/dba/`와 대상 DB 이름을 DBA에게 전달합니다. DBA는 [PostgreSQL](installation/DBA-POSTGRES.txt) 또는 [MySQL](installation/DBA-MYSQL.txt) 안내에 따라 SQL을 실행합니다. ApplContainer가 이미 설치된 DB에 WAS만 연결할 때는 SQL 생성과 실행을 생략합니다.

## 항목별 문서

| 구분 | 문서 |
|---|---|
| 설치 | [설치·인수 점검표](installation/CHECKLIST.txt) |
| 데이터베이스 | [테이블 정의서](database/DB-TABLES.md) · [스키마·테이블 명명 규칙](database/DB-NAMING.md) · [TLS 설정](database/DB-TLS.txt) · [MySQL 구성](database/MYSQL.md) |
| 운영 | [정지·재기동과 설정 변경](operations/OPERATIONS.txt) · [WAS와 운영 스크립트 업그레이드](operations/UPGRADE.txt) · [DB 접속 정보 변경](operations/DB-ACCOUNTS.txt) · [오류 확인](operations/TROUBLESHOOTING.txt) |
| 서버 이관 | [PostgreSQL](migration/SERVER-MIGRATION.txt) · [MySQL](migration/MYSQL-SERVER-MIGRATION.txt) |
| 사용법 | [화면별 사용법](usage/USAGE.md) · [기능별 테스트 예제와 SQL](../example/README.md) |
| 개발 | [시스템 구성](development/ARCHITECTURE.md) · [개발 환경](development/DEVELOPMENT.md) · [테스트](test/TEST.md) |
| 빌드 | [폐쇄망 반입 파일 생성](build/BUILD.md) |

## DB 연결 암호화 참고 자료

[PostgreSQL 서버 설정](https://www.postgresql.org/docs/18/ssl-tcp.html) · [pgJDBC 인증서 검증](https://jdbc.postgresql.org/documentation/ssl/) · [MySQL 서버 설정](https://dev.mysql.com/doc/refman/9.7/en/using-encrypted-connections.html) · [Connector/J 연결 설정](https://dev.mysql.com/doc/connector-j/en/connector-j-reference-using-ssl.html)
