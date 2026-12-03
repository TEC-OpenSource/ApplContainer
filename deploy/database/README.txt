DB 서버 최초 기동

DB 담당자가 먼저 PostgreSQL과 백업 서비스를 시작합니다. Podman 4.4.1, podman-compose 1.0.6, Python 3.8 이상을 준비하고 같은 일반 사용자로 실행하세요.

1. 반입 파일 확인

tar와 같은 이름의 .sha256 파일을 한 디렉터리에 둡니다. 첫 줄을 실행한 뒤 전달받은 tar 파일명을 입력하세요.

  read -r archive
  sha256sum -c "$archive.sha256" && tar -xf "$archive"
  cd applcontainer-database
  sha256sum -c SHA256SUMS && podman load -i archives/postgres.oci.tar

2. DB 주소 설정

  umask 077
  cp -n .env.example .env

.env의 DB_BIND에 WAS에서 접속할 DB 서버의 사내 IP를 입력하세요. DB_PORT는 외부에 열 포트이며 기본값은 5432입니다. 해당 포트에는 WAS 서버에서 접속할 수 있도록 방화벽을 설정하세요. 백업 컨테이너는 DB 서버 안에서 postgres:5432에 연결합니다.

3. 계정 준비와 기동

처음 설치할 때 아래 다섯 계정에 서로 다른 비밀번호를 준비해 사내 비밀 저장소에 보관하세요. init이 항목별로 물어보면 입력합니다.

  META_PASSWORD       app_meta_user   사용자와 권한 조회
  CRUD_PASSWORD       app_crud        업무 데이터 등록·수정·삭제
  QUERY_PASSWORD      app_query       읽기 전용 SQL 조회
  DDL_PASSWORD        app_ddl         업무 테이블 생성·변경
  MIGRATION_PASSWORD  app_migration   시스템 스키마 갱신

  python3 scripts/credentials.py init
  sh scripts/start.sh

4. WAS 담당자에게 전달

DB 주소, 포트, DB 이름(기본 applcontainer), TLS 설정과 위 다섯 계정의 비밀 저장소 항목을 전달하세요. PostgreSQL 관리자·백업 계정의 비밀번호는 DB 서버에서 별도로 생성됩니다. DB 서버의 .env, .keys, .vault는 이 서버에 보관하세요.

수동 백업은 docs/BACKUP.txt, 복구는 docs/RESTORE.txt, DB 서버 교체는 docs/SERVER-MIGRATION.txt를 참고하세요.
