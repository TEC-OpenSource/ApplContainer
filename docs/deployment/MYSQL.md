# MySQL 설치와 운영

폐쇄망 배포본은 [통합 설치](README.txt) 또는 [DB·WAS 분리 설치](SPLIT-INSTALL.txt)에서 MySQL을 선택합니다. 회사의 MySQL 서버를 쓰면 [DBA 직접 설치](NATIVE-DB.txt), [기존 DB에 WAS만 연결](EXTERNAL-DB.txt), [Flyway 설치](FLYWAY.txt) 중 한 가지를 선택합니다.

## 소스에서 MySQL로 실행

기존 PostgreSQL과 함께 시험할 때는 Compose 프로젝트 이름과 웹 포트를 다르게 지정합니다.

1. 프로젝트 루트에서 `cp .env.mysql.example .env.mysql`을 실행합니다. `.env.mysql` 권한을 600으로 설정하고 초기화 전에 DB 계정별 비밀번호와 최초 관리자 비밀번호를 변경합니다.
2. `APP_BIND`와 `APP_PORT`를 지정합니다. 로컬 기본값은 `127.0.0.1:8080`입니다. 사내 서버에서는 서비스 IP 또는 `0.0.0.0`에 바인딩할 수 있습니다. DB 포트는 호스트에 공개하지 않습니다.
3. 아래 명령으로 설치한 뒤 `/login`에서 설정한 관리자 계정으로 접속합니다. 이후 재시작 시 같은 프로젝트 이름과 볼륨을 사용합니다.

```sh
podman-compose --env-file .env.mysql -p applmysql -f compose.mysql.yaml up --build -d
podman-compose --env-file .env.mysql -p applmysql -f compose.mysql.yaml logs application
```

시험을 마치고 정지할 때는 `podman-compose --env-file .env.mysql -p applmysql -f compose.mysql.yaml down`을 실행합니다.

Podman 6.1.4와 podman-compose 1.0.6 조합에서 이미 실행 중인 프로젝트에 `up`을 반복하면 `io.podman.compose.config-hash` 레이블 오류가 날 수 있습니다. 서비스를 잠시 멈출 수 있는 시간에 같은 환경 파일·프로젝트·Compose 파일로 `down`을 실행한 뒤 `up -d`로 다시 시작합니다. 이때 볼륨 삭제 옵션 `-v`를 붙이면 데이터가 삭제됩니다.

MySQL 9.7 LTS 이미지 패치는 9.7.4.1로 고정합니다. JDBC 드라이버와 Flyway의 MySQL 모듈은 기존 Spring Boot BOM을 따릅니다. 현재 BOM의 Flyway는 MySQL 9.7이 공식 검증 범위(9.4)를 넘는다는 경고를 출력합니다. [MySQL 9.7 릴리즈 정보](https://dev.mysql.com/doc/relnotes/mysql/9.7/en/)

## 데이터와 권한

| 데이터베이스 | 내용 |
| --- | --- |
| table_data | InnoDB 업무 테이블 |
| app_policy | 테이블 등록, 조회·수정 권한, Excel·CSV 중복 요청, 권한 변경 잠금 |
| hr_data | 계정, 관리자 여부, 사용자 속성과 목록 설정 |
| log_data | 감사 이력, 일괄 수정·되돌리기 검증 정보와 Flyway 설치 이력(사용 시) |

기본 설치는 위 네 이름을 사용합니다. 업무 테이블 이름에는 영문·숫자·밑줄을 사용하고 영문 또는 밑줄로 시작합니다. `appl_work_`는 구조 변경에 사용하며 이전 버전의 `appl_saved_`도 예약된 이름입니다. 식별자 비교에는 기본 설치의 대소문자 구분 설정과 `utf8mb4_0900_bin`을 사용합니다. 문자열 기본 키에는 길이를 지정한 `VARCHAR`를 사용합니다.

기본 설치에서는 WAS가 테이블 구조, 데이터 변경, SQL 조회, 사용자·권한 관리에 각각 다른 계정을 사용합니다. Flyway 설치는 마이그레이션 계정도 사용합니다. 조회와 CRUD 계정은 등록한 업무 테이블에만 개별 권한을 받습니다. 사용자 속성은 서버에서 읽고, 행 수정·삭제 시 현재 행을 잠근 뒤 비교합니다. 계정·속성의 외부 변경도 DB 트리거가 같은 정책 잠금을 획득합니다. SQL Query의 FULL OUTER JOIN은 접근을 허용한 테이블로 두 외부 조인을 구성해 실행합니다.

## 소스에서 MySQL 컨테이너만 실행

DB 담당자는 `.env.mysql`에 `DB_BIND=DB서버의_사내_IP`와 `DB_PORT=3306`을 지정합니다. DB 서버에서 아래 명령으로 MySQL만 실행합니다. 방화벽에서 WAS 서버의 접속을 허용하고, DB 관리자는 서버 내부에서 접속합니다.

```sh
podman-compose --env-file .env.mysql -p applmysqldb -f compose.mysql.database.yaml up -d
```

이 명령은 MySQL만 기동합니다. [DB 서버 인증서 설정](DB-TLS.txt)을 확인하고 [소스에서 외부 DB에 연결](../development/DEVELOPMENT.md#소스에서-외부-db에-연결) 절차를 따릅니다.

## 테이블 구조 변경

미리보기는 복제한 테이블에서 실행합니다. 적용할 때는 사용자 확인과 정책 잠금 아래 원본 및 복제본을 잠그고, 한 번의 RENAME TABLE로 교체합니다. 교체와 감사 기록이 끝나면 이전 테이블을 삭제합니다. 초기화한 행 수는 `TABLE_RESET` 감사 이벤트에서 확인합니다. 외래 키 또는 외부 트리거가 있는 테이블의 구조 변경은 DBA 작업입니다.

프로세스가 교체 직후 중단되면 실제 테이블 ID와 레지스트리가 다를 수 있습니다. 앱은 일치하지 않는 테이블에 기존 권한을 적용하지 않습니다. DBA는 WAS와 직접 쓰는 클라이언트를 정지한 뒤 아래 정보를 대조합니다.

```sql
SELECT id, table_name, relation_id, app_policy.physical_id(table_name) AS actual_id
FROM app_policy.table_registry;
SHOW TABLES FROM table_data LIKE 'appl%';
```

미완료 작업의 보관 테이블 ID가 기존 `relation_id`와 정확히 일치할 때만 해당 원본을 복귀시킵니다. 새 테이블은 별도의 보관 이름으로 옮기고 원본을 업무 이름으로 되돌리는 두 변경을 같은 RENAME TABLE 문에 넣습니다. 권한과 감사 이력을 대조한 뒤 WAS를 기동합니다. 단순 재등록은 새 물리 테이블로 취급해 이전 권한을 해제하므로 원본 복귀 절차와 구분합니다.

[MySQL 서버 이관](MYSQL-MIGRATION.md)
