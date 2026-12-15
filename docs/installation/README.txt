ApplContainer 최초 기동

1. 배포 파일 확인

   Rootless Podman, podman-compose 1.0.6, Python 3.8 이상이 필요합니다.
   uname -m이 x86_64이면 amd64, aarch64이면 arm64 파일을 사용합니다.
   빈 디렉터리에 tar와 .tar.sha256을 두고 아래 예시의 파일명을 실제 파일명으로 바꿉니다.
   두 번의 체크섬 검사가 모두 성공해야 합니다.

   archive=applcontainer-1.2.0-linux-amd64.tar
   sha256sum -c "$archive.sha256"
   tar -xf "$archive"
   cd applcontainer
   sha256sum -c SHA256SUMS

2. 설치 방식 선택

   WAS와 DB를 함께 설치하면 2-1, 회사에서 운영하는 DB에 연결하면 2-2를 따릅니다.
   사용할 DB에 맞는 명령 하나만 실행합니다. 이후 명령은 applcontainer 디렉터리에서 실행합니다.

   2-1. FULL

     PostgreSQL    python3 scripts/select-install.py postgres full
     MySQL         python3 scripts/select-install.py mysql full

     .env에서 APP_BIND, APP_PORT, ADMIN_USERNAME을 확인합니다.
     기본값은 0.0.0.0, 8080, admin입니다. init에서 메인 관리자 비밀번호를 지정합니다.

     python3 scripts/credentials.py init
     sh scripts/start.sh

   2-2. Application

     빈 DB에 처음 설치할 때는 아래 문서 중 하나를 처음부터 따릅니다.
     DBA가 설치 SQL을 실행하는 경우    docs/installation/NATIVE-DB.txt
     WAS가 Flyway로 설치하는 경우      docs/installation/FLYWAY.txt

     시스템 테이블과 메인 관리자가 이미 있을 때는 아래 순서로 WAS만 설치합니다.

     PostgreSQL    python3 scripts/select-install.py postgres application
     MySQL         python3 scripts/select-install.py mysql application

     .env에서 APP_BIND와 APP_PORT를 확인합니다. db.properties가 없을 때만 복사합니다.

     umask 077
     test -f db.properties || cp db.properties.example db.properties
     vi db.properties

     DB 주소, 포트, DB 이름, 계정명과 비밀번호, 스키마·테이블 이름을 입력합니다.
     접속 설정은 docs/installation/EXTERNAL-DB.txt 2~3단계를 참고합니다.
     TLS를 사용할 때는 docs/database/DB-TLS.txt에 따라 CA 인증서를 먼저 등록합니다.

     sh scripts/start.sh

3. 로그인

   http://서버주소:8080/login 에서 새로 지정한 메인 관리자 또는 기존 메인 관리자로 로그인합니다.
   서버주소에는 IP나 호스트 이름을 입력합니다. 포트를 변경했다면 APP_PORT 값을 사용합니다.
