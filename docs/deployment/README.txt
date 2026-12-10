ApplContainer 1.0.0 최초 기동

1. 서버 CPU에 맞는 tar와 .sha256 파일을 같은 디렉터리에 둡니다.
   uname -m 결과가 x86_64이면 amd64, aarch64이면 arm64입니다.
   Rootless Podman, podman-compose 1.0.6, Python 3.8 이상이 필요합니다.

   read -r archive
   sha256sum -c "$archive.sha256" && tar -xf "$archive"
   cd applcontainer
   sha256sum -c SHA256SUMS

2. DB와 서버 역할을 선택합니다. 다음은 한 서버에 MySQL과 WAS를 설치하는 예입니다.

   python3 scripts/select-install.py mysql combined

   첫 번째 값  postgres = PostgreSQL / mysql = MySQL
   두 번째 값  combined = DB·WAS / database = DB / application = WAS
   서버를 분리할 때는 각 서버에서 해당 CPU의 tar를 풀고 같은 DB를 선택합니다.

3. 선택한 역할에 맞게 생성된 .env를 확인합니다.

   통합 설치        APP_BIND와 APP_PORT를 확인합니다. 기본 웹 주소는 0.0.0.0:8080입니다.
   DB 전용          DB_BIND에 WAS가 접속할 DB 서버의 사내 IP를 지정합니다.
   PostgreSQL WAS   DB_HOST, DB_PORT, DB_NAME, DB_SSLMODE를 지정합니다.
   MySQL WAS        MYSQL_JDBC_URL을 지정합니다.
                    예: jdbc:mysql://db.intra:3306/?sslMode=VERIFY_IDENTITY
                    WAS의 JVM이 DB 인증서의 발급 기관을 신뢰해야 합니다.

4. 초기 계정을 설정하고 시작합니다. 분리 설치에서는 DB 서버를 먼저 기동합니다.

   python3 scripts/credentials.py init
   sh scripts/start.sh

   분리 설치 시 두 담당자는 사내 비밀 저장소에서 동일한 META_PASSWORD, CRUD_PASSWORD,
   QUERY_PASSWORD, DDL_PASSWORD, MIGRATION_PASSWORD를 받아 각 서버의 init 프롬프트에 입력합니다.
   DB 관리자 비밀번호는 DB 서버에서 생성됩니다. 각 서버는 자체 암호화 키를 사용합니다.
   웹 초기 계정은 admin이며 비밀번호는 WAS가 있는 서버의 init에서 입력한 값입니다.

5. 브라우저에서 http://WAS서버주소:8080/login 에 접속합니다.
