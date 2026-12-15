# 폐쇄망 배포

한 서버에 DB와 WAS를 함께 설치하려면 [최초 기동](README.txt)을 따릅니다. DB 서버가 따로 있으면 **시스템 테이블이 이미 있는지**, **누가 테이블을 설치하는지** 먼저 확인합니다.

v1.1에서 `db.properties`와 DBA용 SQL 생성 기능을 추가했습니다. 기존 v1.0 설치는 [업그레이드](UPGRADE.txt)에 따라 DB 볼륨과 암호화 키를 유지하고 WAS 이미지와 스크립트를 함께 교체합니다.

## 설치 방법 선택

| 설치 환경 | 시스템 테이블 설치 | WAS 접속 계정 | 순서 |
|---|---|---|---|
| 한 서버에 DB와 WAS 설치 | WAS에서 Flyway 실행 | 5개 자동 설정 | [통합 설치](README.txt) |
| 배포본의 DB와 WAS를 각각 설치 | WAS에서 Flyway 실행 | 5개 | [분리 설치](SPLIT-INSTALL.txt) |
| 회사에서 운영하는 DB 서버에 처음 설치 | DBA가 SQL 실행 | 4개 | [네이티브 DB 설치](NATIVE-DB.txt) |
| 현재 버전의 시스템 테이블과 메인 관리자가 있는 DB | 기존 구조 유지 | 4개 | [WAS만 연결](EXTERNAL-DB.txt) |
| 외부 DB에 WAS가 테이블을 설치하고 이후 버전도 관리 | WAS에서 Flyway 실행 | 5개 | [외부 DB에 Flyway 설치](FLYWAY.txt) |

네이티브 DB 설치는 DBA가 이후의 구조 변경도 직접 관리합니다. Flyway 설치에는 마이그레이션 계정이 하나 더 필요합니다. 기존 Flyway 설치를 계속 관리할 때는 원래 구성과 이력 테이블을 유지합니다.

## 반입 전 확인

1. [설치 점검표](CHECKLIST.txt)에서 서버 CPU, 포트, 운영 계정과 기존 볼륨을 확인합니다.
2. 각 서버에 맞는 tar와 같은 이름의 `.sha256` 파일을 반입합니다. 한 tar에 PostgreSQL과 MySQL이 모두 들어 있습니다. CPU가 서로 다르면 각 서버에 맞는 파일을 준비합니다.
3. 서버별로 [최초 기동](README.txt) 1단계까지 진행합니다. 이후 위 표에서 선택한 절차만 따릅니다.

배포본에서는 `README.txt`가 최상위에 있고 나머지 설치·운영 문서는 `docs/`에 있습니다. 명령은 압축을 풀어 만든 `applcontainer/`에서 실행합니다. DB 종류와 서버 역할을 선택하면 필요한 이미지만 불러오고 `compose.yaml`과 `.env`를 준비합니다.

## 담당자별 문서

| 작업 | 문서 |
|---|---|
| DBA에게 설치 요청 | [테이블 정의서](DB-TABLES.md) · [명명 규칙](DB-NAMING.md) · [DB 연결 암호화](DB-TLS.txt) |
| 첫 로그인과 서비스 인수 | [기동 점검](CHECKLIST.txt) · [화면 사용법](../usage/USAGE.md) |
| 기동·정지, 접속 주소, 조회 한도, IM 설정 | [운영](OPERATIONS.txt) |
| WAS에 저장한 DB 계정과 비밀번호 변경 | [접속 테스트와 저장](DB-ACCOUNTS.txt) |
| 초기화 오류, 접속 실패, 기동 지연 | [증상별 조치](TROUBLESHOOTING.txt) |
| 이전 버전에서 업그레이드 | [업그레이드](UPGRADE.txt) |
| DB를 같은 종류의 다른 서버로 이전 | [PostgreSQL](SERVER-MIGRATION.txt) · [MySQL](MYSQL-SERVER-MIGRATION.txt) |
| 인터넷이 연결된 장비에서 반입 파일 준비 | [빌드](../build/BUILD.md) |

## DB 연결 암호화 참고 자료

서버 인증서와 접속 이름을 확인할 때는 [PostgreSQL 서버 설정](https://www.postgresql.org/docs/18/ssl-tcp.html)과 [pgJDBC 인증서 검증](https://jdbc.postgresql.org/documentation/ssl/), [MySQL 서버 설정](https://dev.mysql.com/doc/refman/9.7/en/using-encrypted-connections.html)과 [Connector/J 연결 설정](https://dev.mysql.com/doc/connector-j/en/connector-j-reference-using-ssl.html)을 참고합니다.
