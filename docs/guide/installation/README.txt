ApplContainer 설치 및 기본 운영

처음 설치할 때는 원하는 버전으로 바로 설치합니다. 이전 버전을 설치하거나 upgrade.sh를 실행할 필요가 없습니다.
APP_HOME은 scripts 디렉터리의 상위 폴더입니다. 다음 중 필요한 절차 하나만 진행합니다.

   신규 설치         아래 1번과 2번을 진행한 뒤 ./scripts/start.sh를 실행합니다.
   같은 버전 이동    새 위치에 같은 버전을 풀고 ./scripts/relocate.sh를 실행합니다. docs/guide/operations/OPERATIONS.txt 참고
   기존 경로 업그레이드   v2.5.2 이하에서 올릴 때는 새 tar를 별도 폴더에 풀고 새 폴더에서 실행합니다.
                         이후에는 기존 설치 폴더에 새 tar와 .sha256을 넣고 실행합니다.
                         ./scripts/upgrade.sh --check로 추가될 설정을 확인합니다. 필수값은 기존 설치 폴더에 입력합니다.
                         점검이 끝나면 같은 위치에서 ./scripts/upgrade.sh를 실행합니다.
                         여러 버전이 있으면 같은 CPU용 최신 버전을 선택합니다. v2.4.0 이하의 스크립트에는 한 쌍만 넣습니다.
                         설치 폴더에 넣은 두 파일은 성공 후 APP_HOME/upgrade/completed/로 이동합니다.
                         자세한 절차는 docs/guide/operations/UPGRADE.txt 2번을 참고합니다.

기존 설치를 유지하려면 원래 폴더를 지우지 않습니다. 이동과 업그레이드 때는 2번의 설치 방식을 다시 선택하지 않습니다.

기존 폴더를 이미 삭제했고 새로 설치할 경우

   podman ps -a --format '{{.Names}} {{.Image}} {{.Status}} {{.Ports}}'
   podman volume ls

   설치에 사용한 계정으로 확인합니다. 프로젝트 이름을 따로 지정했다면 기존 COMPOSE_PROJECT_NAME을
   그대로 사용합니다. 기본값은 applcontainer입니다. 기존 컨테이너를 먼저 삭제할 필요가 없습니다.

   Application
     v2.1.2에서 기존 WAS 확인 중 오류가 났다면 아래 1번에 따라 v2.7.0을 빈 폴더에 풉니다.
     이미 ApplContainer가 설치된 외부 MySQL에 연결할 때는 새 폴더에서 다음 순서로 진행합니다.

       python3 scripts/select-install.py mysql application
       vi db.properties
       ./scripts/start.sh

     기존 설치 SQL과 별도 패치는 실행하지 않습니다. @vault만 복사하면 이전 키가 없어 접속할 수 없습니다.
     접속 정보는 아래 2-2번의 B를 참고합니다. PostgreSQL은 mysql 대신 postgres를 입력합니다.
     db.properties에 실제 DB 접속 정보와 스키마·테이블 이름을 다시 입력하고 ./scripts/start.sh를 실행합니다.
     처음 기동할 때 같은 프로젝트에 같은 버전 또는 이전 버전의 Application WAS가 있으면 교체합니다.
     DB 접속을 확인한 뒤 기존 WAS를 중지합니다. 새 WAS가 정상 응답하면 기존 WAS 컨테이너만 제거합니다.
     외부 DB와 데이터는 유지합니다. 포트가 같아도 됩니다. 자세한 절차는 docs/guide/operations/UPGRADE.txt 6번을 참고합니다.

   FULL
     기존 프로젝트의 PostgreSQL 또는 MySQL 볼륨이 남아 있고 원래 설정이나 키가 없으면 기동을 중단합니다.
     DB와 컨테이너는 그대로 둡니다. docs/guide/operations/TROUBLESHOOTING.txt 15번에 따라 원래 설치를 복원합니다.
     볼륨과 컨테이너가 모두 없고 처음 설치하는 경우에는 아래 1번과 2-1번을 진행합니다.

1. 배포 파일 확인

   Rootless Podman, podman-compose 1.0.6, Python 3.8 이상이 필요합니다.
   uname -m이 x86_64이면 amd64, aarch64이면 arm64 파일을 사용합니다.
   빈 디렉터리에 tar와 .tar.sha256을 두고 실제 파일명으로 아래 명령을 실행합니다.
   두 번의 체크섬 검사가 모두 성공한 뒤 설정을 수정합니다.

   archive=applcontainer-2.7.0-linux-amd64.tar
   sha256sum -c "$archive.sha256"
   tar -xf "$archive"
   cd applcontainer
   sha256sum -c SHA256SUMS

   아래 명령은 scripts 폴더가 보이는 위치에서 실행합니다. 실행 권한이 없으면 chmod u+x scripts/*.sh를 한 번 실행합니다.
   기존 설치의 버전을 올릴 때는 여기서 멈추고 docs/guide/operations/UPGRADE.txt를 따릅니다.
   설치 폴더만 옮길 때는 docs/guide/operations/OPERATIONS.txt의 설치 폴더 이동 절차를 따릅니다.

2. 설치 방식 선택

   사용할 DB와 설치 방식에 맞는 명령 하나만 실행합니다.
   설치 명령이 최상위에 env.properties와 db.properties를 만듭니다. 이미 있는 파일은 유지합니다.
   env.properties는 WAS 기동 설정, db.properties는 DB 접속 설정입니다.
   기동 전에 env.properties에서 APP_BIND와 ADMIN_USERNAME을 확인합니다. 기본값은 0.0.0.0과 admin입니다.
   Application은 같은 파일에서 웹 접속 포트(APP_PORT, 기본 8080)도 확인합니다.

   FULL과 Application은 첫 기동 시 im-secrets/IM_SETTINGS_KEY를 자동으로 만들어 WAS에 연결합니다.
   기존 DB에 저장한 IM 비밀번호를 계속 사용하려면 기동 전에 원래 키 파일을 같은 위치에 둡니다.
   기존 키는 덮어쓰지 않습니다. docs/guide/operations/OPERATIONS.txt 4번을 참고합니다.

   2-1. FULL | WAS와 DB를 함께 설치

     PostgreSQL    python3 scripts/select-install.py postgres full
     MySQL         python3 scripts/select-install.py mysql full

     ./scripts/start.sh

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
     아래 A 대신 docs/guide/installation/MYSQL-DBA-OBJECTS.txt를 따릅니다.
     데이터 변경을 WAS에서만 처리한다면 해당 문서의 DB_USE_TRIGGERS=false 설정을 사용할 수 있습니다.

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

          db/ 전체를 보내지 않습니다. db/tls/, env.properties, db.properties, .keys, .vault, im-secrets는 전달하지 않습니다.

       ③ DBA가 README.txt에 따라 설치하고 05-check.sql의 필수 항목이 모두 OK인지 확인한 뒤
          DB 접속 정보를 받습니다. 그때까지 WAS를 기동하지 않습니다.
          상세 절차는 docs/guide/installation/NATIVE-DB.txt를 참고합니다.

     B. WAS 기동 | A를 완료했거나 ApplContainer가 이미 설치된 DB에 연결할 때

       기존 설치에 WAS만 연결하면 A를 건너뜁니다. 기존 DB에 01~04를 일괄 재실행하지 않습니다.
       db.properties에 DB 접속 주소, 계정명과 비밀번호를 입력하고 실제 스키마·테이블 이름을 확인합니다.
       TLS를 사용하면 docs/guide/database/DB-TLS.txt에 따라 CA 인증서를 등록합니다.

          ./scripts/start.sh

       사용자 테이블이 비어 있으면 웹 로그인에 사용할 메인 관리자 비밀번호를 두 번 입력합니다.
       기존 계정이 있으면 그대로 로그인합니다. 상세 절차는 docs/guide/installation/EXTERNAL-DB.txt를 참고합니다.

3. 로그인

   http://서버주소:웹포트/login 에서 메인 관리자 계정으로 로그인합니다.
   예를 들어 웹 포트가 9090이면 http://서버주소:9090/login 으로 접속합니다.

   테스트 환경에서 기능을 점검하려면 docs/guide/example/README.md를 엽니다. 테이블 생성과 한 행 등록은
   docs/guide/example/first-table.md, 파일 등록과 SQL 수정·삭제는 docs/guide/example/data-editor.md를 따릅니다.

4. 종료 및 재기동

   설치에 사용한 계정으로 이 README.txt가 있는 디렉터리에서 실행합니다.
   COMPOSE_PROJECT_NAME을 별도로 지정했다면 기동할 때와 같은 값을 사용합니다.

   종료
     ./scripts/stop.sh

   FULL은 WAS와 DB를 함께 중지합니다. Application은 WAS만 중지합니다.
   컨테이너, DB 볼륨, 설정과 암호화 키는 유지됩니다. 평소 종료할 때는 reset.sh를 사용하지 않습니다.

   다시 기동
     ./scripts/start.sh

   설치 방식과 DB는 자동으로 확인합니다. 2단계의 설치 명령은 다시 실행하지 않습니다.
   웹 포트나 조회 한도를 변경할 때는 종료 후 env.properties를 수정하고 다시 기동합니다.

   설정 변경 없이 WAS만 재시작
     ./scripts/compose.sh -p "${COMPOSE_PROJECT_NAME:-applcontainer}" restart application

5. 상태와 로그 확인

   컨테이너 상태
     ./scripts/compose.sh -p "${COMPOSE_PROJECT_NAME:-applcontainer}" ps

   WAS 로그
     ./scripts/compose.sh -p "${COMPOSE_PROJECT_NAME:-applcontainer}" logs application

   FULL에서 DB 로그를 확인하려면 application 대신 postgres 또는 mysql을 사용합니다.
   기동 오류는 docs/guide/operations/TROUBLESHOOTING.txt를 확인합니다.
   업그레이드는 서비스를 실행한 상태에서 docs/guide/operations/UPGRADE.txt를 따릅니다.

6. 설치 폴더 이동

   같은 서버에서 설치 경로를 변경할 때 기존 운영 계정으로 새 폴더에서 실행합니다.
   기존 컨테이너를 삭제하지 않습니다. --check는 서비스와 설정을 변경하지 않습니다.

   이미 폴더 전체를 옮겼고 이전 경로가 없는 경우

     cd /app/applcontainer
     ./scripts/relocate.sh --check

   .keys, .vault와 im-secrets도 함께 옮겨야 합니다. .install-state.json이 없으면 기존 WAS 컨테이너에서
   설치 정보를 찾습니다. 프로젝트 이름과 경로가 일치하면 ./scripts/relocate.sh를 실행합니다.

   기존 폴더가 남아 있고 같은 버전과 CPU의 tar가 있는 경우

     위 1번에 따라 새 경로에 압축을 풀고 체크섬을 확인합니다. 설치 방식을 선택하지 않습니다.
     새 applcontainer 폴더에서 아래 명령을 실행하면 기존 설정과 키를 복사하고 새 경로에서 기동합니다.

       ./scripts/relocate.sh

   같은 버전의 tar가 없어 기존 설치 폴더를 직접 복사하는 경우

     mkdir -p /app/applcontainer
     cd /app/applcontainer
     /home/user/applcontainer/scripts/relocate.sh --from /home/user/applcontainer --check

   /home/user/applcontainer는 기존 폴더, /app/applcontainer는 비어 있는 새 폴더입니다.
   점검 후 아래 명령으로 설치 파일을 복사합니다. 기존 폴더는 보존합니다.

     /home/user/applcontainer/scripts/relocate.sh --from /home/user/applcontainer

   적용 중에는 접속이 끊깁니다. FULL은 기존 DB 볼륨을 연결하고 Application은 WAS만 다시 만듭니다.
   기동이 끝나면 새 폴더에서만 운영합니다. 이동 오류는 docs/guide/operations/TROUBLESHOOTING.txt 11번을 확인합니다.
