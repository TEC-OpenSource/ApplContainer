WAS 서버 최초 기동

앱 담당자는 DB 담당자가 PostgreSQL을 준비한 뒤 시작합니다. Podman 4.4.1, podman-compose 1.0.6, Python 3.8 이상을 준비하고 같은 일반 사용자로 실행하세요.

1. 반입 파일 확인

tar와 같은 이름의 .sha256 파일을 한 디렉터리에 둡니다. 첫 줄을 실행한 뒤 전달받은 tar 파일명을 입력하세요.

  read -r archive
  sha256sum -c "$archive.sha256" && tar -xf "$archive"
  cd applcontainer-application
  sha256sum -c SHA256SUMS && podman load -i archives/application.oci.tar

2. 접속 주소 설정

  umask 077
  cp -n .env.example .env

이 서버의 .env에서 DB_HOST, DB_PORT, DB_NAME, DB_SSLMODE를 DB 담당자가 전달한 값으로 설정하세요. DB_HOST에는 WAS에서 접속 가능한 DB 서버 주소를 씁니다. APP_BIND와 APP_PORT는 사용자가 접속할 웹 서비스 주소이며 기본값은 0.0.0.0과 8080입니다.

3. 비밀번호 입력과 기동

  python3 scripts/credentials.py init
  sh scripts/start.sh

init에서 다섯 DB 비밀번호를 물으면 DB 담당자가 보관한 META, CRUD, QUERY, DDL, MIGRATION 계정의 값을 각각 입력하세요. 마지막에는 웹에서 사용할 최초 메인 관리자 비밀번호를 직접 정합니다. 두 서버의 .env와 암호화 키는 각 서버에서 따로 관리합니다.

4. 로그인

사내 브라우저에서 http://WAS서버주소:8080/login 을 엽니다. 초기 계정은 admin이고, 비밀번호는 3단계에서 정한 값입니다. ADMIN_USERNAME이나 APP_PORT를 변경했다면 설정한 값을 사용하세요.
