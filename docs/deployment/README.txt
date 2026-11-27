ApplContainer v0.2.0 폐쇄망 설치·복구 안내

1. 준비 및 최초 설치

Linux x86_64 서버에는 linux-amd64, aarch64 서버에는 linux-arm64 패키지를 사용합니다. 아래 명령은 서버에서 컨테이너를 운영할 일반 사용자로 실행합니다. 모든 Podman 명령은 같은 사용자로 실행합니다. 반입 디렉터리에서 시작합니다.

  uname -m
  podman --version
  podman-compose --version
  python3 --version

배포 대상은 Rootless Podman 4.4.1, podman-compose 1.0.6입니다. Python 3.8 이상과 sha256sum, tar가 필요합니다. 암호화에는 반입한 이미지의 OpenSSL을 사용합니다. 다음은 amd64 예시입니다.

  sha256sum -c applcontainer-0.2.0-linux-amd64.tar.sha256
  tar -xf applcontainer-0.2.0-linux-amd64.tar
  cd applcontainer
  sha256sum -c SHA256SUMS
  podman load -i archives/application.oci.tar
  podman load -i archives/postgres.oci.tar
  cat IMAGES.txt
  umask 077
  cp -n .env.example .env

두 검증에서 OK가 표시되어야 합니다. archives에는 앱과 DB 이미지가 들어 있습니다. 백업 서비스도 같은 DB 이미지를 사용합니다. docs에는 웹 테이블 생성 및 예제 데이터가 있습니다. db는 초기화·이관 SQL, scripts는 기동·인증정보·백업 도구입니다.

.env에서 APP_BIND, APP_PORT, ADMIN_USERNAME 및 백업 설정을 확인합니다. 기본 APP_BIND=0.0.0.0은 모든 IPv4 인터페이스에 웹 포트를 게시합니다. 사내망 카드만 사용할 때는 그 IP, 같은 서버의 프록시만 사용할 때는 127.0.0.1을 지정합니다. DB 포트는 호스트에 게시하지 않습니다.

  python3 scripts/credentials.py init
  sh scripts/start.sh
  podman-compose -p applcontainer ps
  podman-compose -p applcontainer logs application

init에서 최초 관리자 암호를 숨김 입력합니다. 새 DB의 역할별 암호는 안전한 난수로 생성합니다. 각 서비스의 키와 암호문을 만들고 실제 복호화를 확인합니다. start.sh는 로컬 이미지와 키를 확인하고 podman-compose -p applcontainer up --no-build -d 로 기동합니다. 각 이미지에는 pull_policy: never가 적용됩니다. 서비스가 준비되면 .env에서 가져온 평문 암호와 최초 관리자 암호문을 제거합니다. 이후 명령은 applcontainer 디렉터리에서 실행합니다.

사내 PC에서 http://서버의사내IP:8080/login 에 접속합니다. 초기 사용자 이름은 admin, 암호는 init에서 입력한 값입니다. 첫 테이블은 docs/example_sql.txt를 사용합니다. 정지 및 재기동은 다음과 같습니다.

  podman-compose -p applcontainer down
  sh scripts/start.sh

DB와 백업은 별도 볼륨입니다. 볼륨을 유지하면 재기동 후에도 데이터가 남습니다. down -v는 영구 데이터를 삭제할 수 있습니다.

2. v0.1 업그레이드

기존 WAS를 정지하고 DB는 실행 상태로 둡니다. 기존 프로젝트 이름, .env, 배포본 및 전체 덤프를 보존합니다. 기존 설치 디렉터리에서 다음을 실행합니다.

  podman-compose -p applcontainer stop application
  DB_CONTAINER=$(podman ps -q --filter label=io.podman.compose.project=applcontainer --filter label=com.docker.compose.service=postgres)
  umask 077
  podman exec "$DB_CONTAINER" pg_dump -U postgres -d applcontainer -Fc > pre-v02.dump
  podman exec -i "$DB_CONTAINER" pg_restore --exit-on-error -f /dev/null < pre-v02.dump

새 패키지를 별도 디렉터리에 풀고 이미지 로드와 체크섬 확인을 마칩니다. 새 설치 디렉터리에 기존 .env를 권한 0600으로 복사하고 원래 프로젝트 이름을 유지합니다. 셸의 DB_CONTAINER는 계속 이전 DB 컨테이너를 가리켜야 합니다.

  python3 scripts/credentials.py upgrade
  python3 scripts/credentials.py upgrade-db --db-container "$DB_CONTAINER"

DB 준비가 끝나면 기존 설치 디렉터리에서 원래 사용한 Compose 도구로 기존 컨테이너를 내립니다. 같은 프로젝트의 DB 볼륨은 그대로 사용합니다. 다음은 podman-compose를 사용한 경우입니다.

  podman-compose -p applcontainer down

새 설치 디렉터리에서 시작합니다.

  sh scripts/start.sh

upgrade는 기존 비밀번호를 그대로 암호화합니다. 새 백업 계정만 새 비밀번호를 사용할 수 있습니다. upgrade-db는 DB 관리자 연결로 V3 실행에 필요한 권한과 백업 계정을 준비합니다. 신규 서비스는 일반 DB Role로 동작합니다. Flyway는 기존 PK, 시퀀스, 인덱스, 데이터, 사용자 및 권한을 보존하고 Schema History를 log_data로 이동합니다. 보관된 행별 담당 권한의 건수는 Table Management에서 확인하고 속성 매핑으로 재설정합니다. 실패하면 WAS를 중지한 뒤 오류를 해결해 재시도합니다. v0.1로 되돌릴 때는 별도 빈 DB에 업그레이드 전 덤프를 복구하고 이전 앱을 연결합니다.

3. 백업 설정

backup 서비스는 PostgreSQL 18.7 이미지를 사용합니다. WAS가 중지되어도 동작합니다. BACKUP_TIME 기본값은 02:00, BACKUP_TZ는 Asia/Seoul, BACKUP_RETENTION_DAYS는 30입니다. 지정 시각 이후 재기동하면 그날의 미실행 백업을 수행합니다. Excel 파일·요청·행 한도는 EXCEL_FILE_LIMIT, EXCEL_REQUEST_LIMIT, EXCEL_ROW_LIMIT으로 설정합니다. BACKUP_STORAGE는 DB와 별도의 named volume backups입니다. 다른 디스크를 사용할 때는 rootless Podman이 쓸 수 있는 전용 호스트 디렉터리를 지정합니다. 파일은 컨테이너 postgres UID만 읽을 수 있도록 저장합니다.

  podman-compose -p applcontainer exec -T backup sh /opt/appl-scripts/backup.sh manual
  podman-compose -p applcontainer logs backup
  podman-compose -p applcontainer exec -T backup sh -c 'cd /backup && sha256sum -c applcontainer_YYYYMMDD_HHMMSS.dump.sha256'

로그에서 SUCCESS, 파일 크기, 소요 시간을 확인합니다. 실패하면 DB 접속, 전용 계정 권한, 시간대와 남은 공간을 확인합니다. 정상 덤프를 완전히 읽고 검증한 뒤 오래된 파일을 정리합니다. 보호 대상 계정의 해시와 업무 정보도 덤프에 포함됩니다. .env, DB Role 비밀번호, TLS 키 및 백업 저장장치의 암호화 키는 덤프와 별도 보관합니다. DB 밖으로 반출할 때는 접근 권한과 암호화된 저장장치를 관리합니다.

4. 별도 PostgreSQL 복구 및 서버 이관

새 PostgreSQL 18 클러스터에서 복구를 연습합니다. 같은 이름의 운영 DB가 없는 대상에서 수행합니다. DBA가 원본과 같은 이름의 LOGIN Role을 준비합니다. 별도 초기화용 DB에서 db/init/01-roles.sql을 실행해 계정과 Role 멤버십을 만들 수 있습니다. POSTGRES_DB에는 이 초기화용 DB를 지정하고 각 비밀번호는 운영 비밀 저장소를 통해 전달합니다. 새 클러스터 안에 applcontainer DB가 없는 상태로 다음 절차를 진행합니다.

  sha256sum -c applcontainer_YYYYMMDD_HHMMSS.dump.sha256
  pg_restore --exit-on-error --create -d postgres applcontainer_YYYYMMDD_HHMMSS.dump
  psql -X -v ON_ERROR_STOP=1 -d applcontainer -f db/upgrade/rebind.sql
  psql -X -d applcontainer -c 'TABLE table_data.table_registry'
  psql -X -d applcontainer -c 'SELECT count(*) FROM hr_data.users'
  psql -X -d applcontainer -c 'SELECT count(*) FROM log_data.audit_log'

pg_dump는 클러스터 Role을 포함하지 않습니다. 추가 Role이나 tablespace를 사용한다면 DBA가 별도로 재구성합니다. 원본 ACL과 소유자를 복구합니다. rebind.sql은 복구된 업무 테이블의 소유자를 확인하고 새 PostgreSQL OID를 등록합니다. 업무 행 수, 키, 사용자, 개별 조회 권한, 속성 매핑, 감사 이력과 Flyway 버전을 원본과 대조합니다. 계정 로그인 및 제한된 사용자 조회·수정도 확인합니다. 리허설 후 실제 이관 시 쓰기를 중단하고 최종 덤프로 같은 절차를 수행합니다.

외부 DB를 사용할 때는 DB_HOST, DB_PORT, DB_NAME, DB_SSLMODE, 연결 풀 크기와 시간 제한을 .env에 지정합니다. DB_TABLE_SCHEMA, DB_USER_SCHEMA, DB_LOG_SCHEMA의 기본값은 table_data, hr_data, log_data입니다. 새 DB의 최초 V3 적용 전에 정합니다. 기존 DB를 연결할 때는 이미 생성된 이름을 사용합니다. 복구 시 다른 업무 스키마 이름을 사용한 경우 rebind.sql 실행 명령에 -v table_schema=해당이름 을 추가합니다. 외부 DB의 Role 및 Schema 준비는 DBA가 수행합니다. TLS verify-full 사용 시 서버 인증용 CA 파일을 컨테이너에서 접근할 수 있게 설치합니다.

외부 서버에서 별도의 로그인 계정을 사용하는 경우 .env의 META_USER, CRUD_USER, QUERY_USER, DDL_USER, MIGRATION_USER를 지정할 수 있습니다. 기본값은 app_meta_user, app_crud, app_query, app_ddl, app_migration입니다. DBA가 각 로그인에 해당 역할만 부여하고 이 DB에서 접속 시 그 역할을 사용하도록 설정합니다. 예를 들어 DDL 로그인 이름이 deploy_ddl이면 다음을 적용합니다. 새 테이블의 소유자는 복구 절차에서 확인하는 app_ddl이 됩니다.

  GRANT app_ddl TO deploy_ddl;
  GRANT CONNECT ON DATABASE applcontainer TO deploy_ddl;
  ALTER ROLE deploy_ddl IN DATABASE applcontainer SET role TO 'app_ddl';

반입 디렉터리에서 외부 DB의 인증정보를 준비하고 WAS를 시작합니다.

  python3 scripts/credentials.py upgrade --external
  sh scripts/start.sh external

외부 DB 서버 측에서는 동일한 PostgreSQL 클라이언트 이미지와 scripts/backup.sh를 실행합니다. PGHOST, PGPORT, PGDATABASE, PGUSER, PGPASSWORD, PGSSLMODE, TZ, BACKUP_TIME, BACKUP_RETENTION_DAYS, BACKUP_DIR을 서비스 환경으로 설정합니다. /backup은 DB 저장 영역과 분리합니다. 다른 DBMS로 이관할 때는 DB별 DDL, 잠금, 권한 및 백업 절차를 다시 구현하고 검증합니다.

PostgreSQL 공식 문서
https://www.postgresql.org/docs/18/app-pgdump.html
https://www.postgresql.org/docs/18/app-pgrestore.html


5. 인증정보 보관과 장애 확인

.vault는 서비스별 AES-256-GCM CMS 암호문, .keys는 RSA 개인키와 인증서입니다. 두 경로를 분리해 백업하고 운영 계정의 접근 권한을 유지합니다. 상위 디렉터리는 0700입니다. 개인키 파일 하나만 서비스에 읽기 전용으로 마운트합니다. 컨테이너에서 복호화한 값은 서비스별 tmpfs에 저장합니다. Spring은 configtree에서 읽고, 백업 클라이언트는 비공개 pgpass 파일을 사용합니다. podman inspect 및 Compose 인자에는 경로만 남습니다.

추가 입력 없는 재기동을 위해 운영 계정이 개인키를 읽을 수 있습니다. 호스트 관리자 또는 해당 서비스가 침해되면 마운트된 데이터도 접근할 수 있습니다. .keys를 잃으면 대응하는 개인키 백업에서 복구해야 합니다. 키 백업도 없으면 DBA가 Role 암호를 별도로 재설정하고 새 자격증명 세트를 준비합니다. 기존 운영 볼륨에서 init을 다시 실행하지 않습니다.

이미지 누락은 IMAGES.txt와 podman images로 확인하고 OCI 아카이브를 다시 로드합니다. 키 누락·암호문 손상은 .keys와 .vault의 같은 시점 사본을 복원한 뒤 python3 scripts/credentials.py check 로 확인합니다. 설정 변경은 같은 프로젝트 이름과 볼륨으로 적용합니다. SELinux를 사용하는 호스트에서는 파일의 마운트 레이블 변경을 허용하는 디렉터리를 사용합니다. 건강 확인 실패는 podman-compose -p applcontainer logs application 및 logs postgres 에서 확인합니다.

Podman 6.1.4와 podman-compose 1.0.6을 함께 쓸 때 기존 컨테이너가 있으면 up 명령이 config-hash를 읽는 중 “cannot index slice/array”로 종료될 수 있습니다. 중지된 기존 컨테이너를 그대로 시작할 때는 podman-compose -p applcontainer start를 사용합니다. 구성을 바꾸거나 일부 컨테이너를 다시 만들 때는 위의 down 후 start.sh 순서를 따릅니다. DB·백업 볼륨은 유지됩니다.
