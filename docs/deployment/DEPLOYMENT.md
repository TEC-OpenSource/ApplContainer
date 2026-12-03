# 폐쇄망 배포

## DB와 WAS를 나누어 설치할 때

1. DB 담당자가 PostgreSQL과 백업 서비스를 시작합니다. `DB_BIND`에는 WAS가 접속할 DB 서버의 사내 IP를 지정합니다. [DB 서버 기동](../../deploy/database/README.txt)
2. DB 담당자가 WAS 담당자에게 DB 주소·포트·이름·TLS 설정을 전달합니다. 앱에서 사용하는 다섯 DB 계정의 비밀번호는 사내 비밀 저장소로 공유합니다. PostgreSQL 관리자 계정과 백업 계정은 DB 담당자가 관리합니다.
3. WAS 담당자가 별도 서버에서 앱을 시작하고 로그인합니다. 이 서버의 `DB_HOST`와 `DB_PORT`는 DB 담당자가 안내한 값입니다. [WAS 서버 기동](../../deploy/application/README.txt)

각 서버의 `.env`는 해당 패키지의 `.env.example`에서 만듭니다. `.keys`와 `.vault`도 각 서버에서 생성하고 별도로 백업합니다. 기본 DB 구성은 TLS 인증서를 설치하지 않습니다. 암호화 연결이 필요한 환경은 DBA가 서버 인증서와 접속 정책을 준비한 뒤 WAS에 신뢰할 CA와 `DB_SSLMODE`를 설정하세요.

## 한 서버에 설치할 때

앱, PostgreSQL, 백업 서비스를 같은 Podman 프로젝트에서 시작합니다. [단일 서버 기동](README.txt)

## 운영 문서

- [기존 버전 업그레이드](UPGRADE.txt)
- [자동·수동 백업과 무결성 확인](BACKUP.txt)
- [PostgreSQL 복구 및 데이터 검증](RESTORE.txt)
- [PostgreSQL 서버 이관과 WAS 연결 전환](SERVER-MIGRATION.txt)
- [재기동·인증정보 관리 및 장애 확인](OPERATIONS.txt)

웹 포트를 직접 게시하는 서버는 기본값 `APP_BIND=0.0.0.0`을 사용합니다. 특정 사내 NIC만 사용하려면 해당 IP를 지정합니다. 같은 호스트의 프록시만 접근할 때는 `127.0.0.1`을 지정합니다. 브라우저에서는 사내 IP 또는 DNS 이름으로 접속합니다.

인터넷 연결이 필요한 이미지 빌드와 OCI 내보내기는 [빌드 가이드](../build/BUILD.md)를 참고합니다.
