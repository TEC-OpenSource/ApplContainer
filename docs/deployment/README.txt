ApplContainer 1.1.0 최초 기동

1. 빈 디렉터리에 서버 CPU에 맞는 tar와 .tar.sha256 파일을 둡니다.
   Linux에서 Rootless Podman, podman-compose 1.0.6, Python 3.8 이상을 사용합니다.
   uname -m 결과가 x86_64이면 amd64, aarch64이면 arm64입니다.

   아래는 AMD64 예시입니다. archive에는 반입한 파일 이름을 입력합니다.
   각 명령이 성공한 후 다음 줄을 실행합니다. 검증에 실패하면 설치를 중단합니다.

   archive=applcontainer-1.1.0-linux-amd64.tar
   sha256sum -c "$archive.sha256"
   tar -xf "$archive"
   cd applcontainer
   sha256sum -c SHA256SUMS

2. 한 서버에 DB와 WAS를 함께 설치할 때는 아래 명령 중 하나만 실행합니다.
   다른 구성은 해당 문서에서 이어서 진행합니다. 아래 3단계는 통합 설치에만 해당합니다.

   PostgreSQL    python3 scripts/select-install.py postgres combined
   MySQL         python3 scripts/select-install.py mysql combined

   DB와 WAS를 따로 설치           docs/SPLIT-INSTALL.txt
   빈 DB에 DBA가 직접 설치        docs/NATIVE-DB.txt
   기존 DB에 WAS만 연결           docs/EXTERNAL-DB.txt
   외부 DB에 Flyway로 설치        docs/FLYWAY.txt

3. .env에서 웹 접속 주소(APP_BIND), 포트(APP_PORT), 관리자 ID(ADMIN_USERNAME)를 확인합니다.
   기본값은 0.0.0.0, 8080, admin입니다. 처음 실행할 때 관리자 비밀번호를 직접 입력합니다.

   python3 scripts/credentials.py init
   sh scripts/start.sh

4. 브라우저에서 http://서버주소:8080/login 을 열고 관리자 계정으로 로그인합니다.
   서버주소에는 접속할 서버의 IP 또는 호스트 이름을 입력합니다. 포트를 바꿨다면 APP_PORT 값을 사용합니다.
