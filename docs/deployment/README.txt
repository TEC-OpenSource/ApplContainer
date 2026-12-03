단일 서버 최초 기동

단일 서버용 통합 패키지에서 앱, PostgreSQL, 백업 서비스를 함께 시작하는 방법입니다. 서버를 나누어 설치할 때는 각 반입 파일 안의 README.txt를 따르세요.

1. 반입 파일 확인

Rootless Podman 4.4.1, podman-compose 1.0.6, Python 3.8 이상을 준비합니다. tar와 .sha256 파일을 같은 디렉터리에 두고, 첫 줄을 실행한 뒤 tar 파일명을 입력하세요.

  read -r archive
  sha256sum -c "$archive.sha256" && tar -xf "$archive"
  cd applcontainer
  sha256sum -c SHA256SUMS
  podman load -i archives/application.oci.tar
  podman load -i archives/postgres.oci.tar

2. 접속 주소와 관리자 설정

  umask 077
  cp -n .env.example .env

웹 서비스는 기본적으로 모든 인터페이스의 8080 포트를 사용합니다. 사내 IP에만 연결하려면 .env의 APP_BIND에 해당 IP를 지정하세요.

  python3 scripts/credentials.py init
  sh scripts/start.sh

3. 로그인

브라우저에서 http://서버의사내IP:8080/login 을 엽니다. 계정은 admin, 비밀번호는 init에서 입력한 값입니다.
