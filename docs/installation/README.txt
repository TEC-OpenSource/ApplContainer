ApplContainer 최초 기동

1. 배포 파일 확인

   Rootless Podman, podman-compose 1.0.6, Python 3.8 이상이 필요합니다.
   uname -m이 x86_64이면 amd64, aarch64이면 arm64 파일을 사용합니다.
   빈 디렉터리에 tar와 .tar.sha256을 두고 실제 파일명으로 아래 명령을 실행합니다.
   두 번의 체크섬 검사가 모두 성공한 뒤 설정을 수정합니다.

   archive=applcontainer-1.3.0-linux-amd64.tar
   sha256sum -c "$archive.sha256"
   tar -xf "$archive"
   cd applcontainer
   sha256sum -c SHA256SUMS

2. 설치 방식 선택

   사용할 DB와 설치 방식에 맞는 명령 하나만 실행합니다.
   설치 명령이 최상위에 .env와 db.properties를 만듭니다. 이미 있는 파일은 유지합니다.
   기동 전에 .env에서 APP_BIND, APP_PORT, ADMIN_USERNAME을 확인합니다. 기본값은 0.0.0.0, 8080, admin입니다.

   2-1. FULL | WAS와 DB를 함께 설치

     PostgreSQL    python3 scripts/select-install.py postgres full
     MySQL         python3 scripts/select-install.py mysql full

     sh scripts/start.sh

     db.properties는 선택한 DB에 맞춰 자동으로 채워집니다. @vault는 그대로 둡니다.
     최초 기동 시 웹 관리자 비밀번호만 입력합니다. DB 계정과 시스템 테이블은 자동으로 생성됩니다.

   2-2. Application | 같은 서버 또는 다른 서버의 DB에 WAS만 연결

     PostgreSQL    python3 scripts/select-install.py postgres application
     MySQL         python3 scripts/select-install.py mysql application

     최상위에 만들어진 db.properties에서 DB 접속 정보와 스키마·테이블 이름을 확인합니다.
     TLS를 사용하면 docs/database/DB-TLS.txt에 따라 CA 인증서를 등록합니다.

     빈 DB에 처음 설치할 때

       계정명과 실제 이름을 지정하고 다음 명령을 실행합니다. 비밀번호는 아직 필요하지 않습니다.
       python3 scripts/configure-db.py

       db-dba/만 DBA에게 전달합니다. 설치가 끝나면 db.properties에 비밀번호를 입력합니다.
       sh scripts/start.sh --initial-admin

       웹 관리자 비밀번호를 두 번 입력합니다. 상세 절차는 docs/installation/NATIVE-DB.txt를 참고합니다.

     시스템 테이블과 메인 관리자가 이미 있을 때

       db.properties에 기존 접속 정보와 비밀번호를 입력합니다.
       sh scripts/start.sh

       상세 절차는 docs/installation/EXTERNAL-DB.txt를 참고합니다.

3. 로그인

   http://서버주소:8080/login 에서 메인 관리자 계정으로 로그인합니다.
   서버주소에는 IP나 호스트 이름을 입력합니다. 웹 포트를 변경했다면 APP_PORT 값을 사용합니다.
