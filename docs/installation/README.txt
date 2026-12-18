ApplContainer 최초 기동

1. 배포 파일 확인

   Rootless Podman, podman-compose 1.0.6, Python 3.8 이상이 필요합니다.
   uname -m이 x86_64이면 amd64, aarch64이면 arm64 파일을 사용합니다.
   빈 디렉터리에 tar와 .tar.sha256을 두고 실제 파일명으로 아래 명령을 실행합니다.
   두 번의 체크섬 검사가 모두 성공한 뒤 설정을 수정합니다.

   archive=applcontainer-1.7.0-linux-amd64.tar
   sha256sum -c "$archive.sha256"
   tar -xf "$archive"
   cd applcontainer
   sha256sum -c SHA256SUMS

2. 설치 방식 선택

   사용할 DB와 설치 방식에 맞는 명령 하나만 실행합니다.
   설치 명령이 최상위에 env.properties와 db.properties를 만듭니다. 이미 있는 파일은 유지합니다.
   env.properties는 WAS 기동 설정, db.properties는 DB 접속 설정입니다.
   기동 전에 env.properties에서 APP_BIND와 ADMIN_USERNAME을 확인합니다. 기본값은 0.0.0.0과 admin입니다.
   Application은 같은 파일에서 웹 접속 포트(APP_PORT, 기본 8080)도 확인합니다.

   2-1. FULL | WAS와 DB를 함께 설치

     PostgreSQL    python3 scripts/select-install.py postgres full
     MySQL         python3 scripts/select-install.py mysql full

     sh scripts/start.sh

     처음 기동할 때 아래 순서로 입력합니다. 포트는 Enter를 누르면 대괄호 안의 값을 사용합니다.

       웹 접속 포트 [8080]
       내부 DB 포트 [5432]    MySQL 기본값은 3306입니다.
       메인 관리자 비밀번호

     웹 포트는 env.properties의 APP_PORT, 내부 DB 포트는 db.properties의 DB_PORT에 저장됩니다.
     DB 포트는 호스트에 공개되지 않습니다. @vault는 그대로 둡니다.
     같은 설치 폴더와 프로젝트에서 다시 기동하면 기존 설정과 DB를 사용합니다.

   2-2. Application | 같은 서버 또는 다른 서버의 DB에 WAS만 연결

     PostgreSQL    python3 scripts/select-install.py postgres application
     MySQL         python3 scripts/select-install.py mysql application

     MySQL에서 DBA가 준비한 단일 스키마와 계정을 그대로 사용해 처음 설치하는 경우에는
     아래 A 대신 docs/installation/MYSQL-DBA-OBJECTS.txt를 따릅니다.

     Application은 WAS만 설치합니다. DB 서버가 이미 있어도 ApplContainer를 처음 설치한다면
     아래 A부터 진행합니다. 설치 방식을 선택하면 인증서 폴더 db/tls/가 생성됩니다.
     DBA 전달 폴더 db/dba/는 A 단계에서 생성합니다.

     A. ApplContainer 최초 설치 | DBA에게 설치 파일 전달

       ① db.properties에서 DB 계정명, 스키마·테이블 이름과 DB_SSL_ENABLED를 확인합니다.
          DB 비밀번호는 비워 둡니다. 이름을 정한 뒤 아래 명령으로 DBA 전달 파일을 만듭니다.

          python3 scripts/configure-db.py

       ② 설치 폴더에 생성된 db/dba/ 전체와 대상 DB 이름을 DBA에게 전달합니다.

          db/dba/
            README.txt         DBA 작업 순서와 계정별 용도
            01-accounts.sql    계정 생성
            02-create.sql      스키마, 테이블, 인덱스, 함수와 트리거 생성
            03-grant.sql       WAS 계정별 권한 부여
            04-insert.sql      기본 사용자 속성, 연동 설정과 MySQL 잠금 행 적재
            05-check.sql       테이블별 행 수와 필수 초기 데이터 확인

          db/ 전체를 보내지 않습니다. db/tls/, env.properties, db.properties, .keys, .vault는 전달하지 않습니다.

       ③ DBA가 README.txt에 따라 설치하고 05-check.sql의 필수 항목이 모두 OK인지 확인한 뒤
          DB 접속 정보를 받습니다. 그때까지 WAS를 기동하지 않습니다.
          상세 절차는 docs/installation/NATIVE-DB.txt를 참고합니다.

     B. WAS 기동 | A를 완료했거나 ApplContainer가 이미 설치된 DB에 연결할 때

       기존 설치에 WAS만 연결하면 A를 건너뜁니다. 기존 DB에 01~04를 일괄 재실행하지 않습니다.
       db.properties에 DB 접속 주소, 계정명과 비밀번호를 입력하고 실제 스키마·테이블 이름을 확인합니다.
       TLS를 사용하면 docs/database/DB-TLS.txt에 따라 CA 인증서를 등록합니다.

          sh scripts/start.sh

       사용자 테이블이 비어 있으면 웹 로그인에 사용할 메인 관리자 비밀번호를 두 번 입력합니다.
       기존 계정이 있으면 그대로 로그인합니다. 상세 절차는 docs/installation/EXTERNAL-DB.txt를 참고합니다.

3. 로그인

   http://서버주소:웹포트/login 에서 메인 관리자 계정으로 로그인합니다.
   예를 들어 웹 포트가 9090이면 http://서버주소:9090/login 으로 접속합니다.
