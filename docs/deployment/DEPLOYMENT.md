# 폐쇄망 배포

서버 CPU에 맞는 1.0.0 tar와 같은 이름의 SHA-256 파일을 반입합니다. 한 서버에 함께 설치하거나 DB와 WAS를 나누어 설치할 때도 같은 tar를 사용합니다. 두 서버의 CPU가 다르면 각 서버에 맞는 파일을 받습니다. [최초 기동](README.txt)

| 설치할 서버 | PostgreSQL 선택 | MySQL 선택 |
| --- | --- | --- |
| 통합 | `python3 scripts/select-install.py postgres combined` | `python3 scripts/select-install.py mysql combined` |
| DB | `python3 scripts/select-install.py postgres database` | `python3 scripts/select-install.py mysql database` |
| WAS | `python3 scripts/select-install.py postgres application` | `python3 scripts/select-install.py mysql application` |

선택한 구성의 `compose.yaml`과 `.env`가 설치 디렉터리에 준비됩니다. 웹은 기본적으로 `0.0.0.0:8080`에 바인딩합니다. 통합 설치의 DB 포트는 내부 네트워크에서만 사용합니다.

## DB와 WAS를 나누어 설치할 때

1. DB 담당자가 DB 전용 구성을 선택하고 `.env`의 `DB_BIND`에 WAS에서 접근할 DB 서버의 사내 IP를 지정합니다. DB를 먼저 시작합니다.
2. DBA가 DB 주소·포트·이름·TLS 설정과 다섯 애플리케이션 계정의 비밀 저장소 항목을 WAS 담당자에게 전달합니다.
3. WAS 담당자가 WAS 전용 구성을 선택합니다. PostgreSQL은 `DB_HOST` 등 개별 설정, MySQL은 `MYSQL_JDBC_URL`을 사용합니다. 사내 CA를 사용하는 경우 WAS의 JVM에 발급 CA를 등록합니다.
4. 각 서버에서 `credentials.py init`을 실행해 그 서버에 필요한 계정을 입력하고 `sh scripts/start.sh`로 기동합니다. `.env`, `.keys`, `.vault`는 각 서버에서 관리합니다.

## 운영 문서

- [기존 PostgreSQL 설치 업그레이드](UPGRADE.txt)
- [PostgreSQL 서버 이관](SERVER-MIGRATION.txt)
- [MySQL 서버 이관](MYSQL-SERVER-MIGRATION.txt)
- [정지·재기동과 설정](OPERATIONS.txt) · [반입 파일 빌드](../build/BUILD.md)
