# MySQL 설치와 운영

폐쇄망 배포본에서는 FULL 또는 Application을 선택합니다. [설치 안내](../README.md)에서 DB 준비 상태에 맞는 절차를 확인합니다.

## 소스에서 MySQL로 실행

기존 PostgreSQL과 함께 시험할 때는 Compose 프로젝트 이름과 웹 포트를 다르게 지정합니다.

1. 프로젝트 루트에서 `cp env.mysql.properties.example env.mysql.properties`을 실행합니다. `env.mysql.properties` 권한을 600으로 설정하고 웹 관리자 비밀번호를 변경합니다. `db.local.properties.example`을 `db.properties`로 복사하고 권한을 600으로 설정한 뒤 MySQL 초기 비밀번호와 다섯 계정의 비밀번호를 입력합니다.
2. `APP_BIND`와 `APP_PORT`를 지정합니다. 로컬 기본값은 `127.0.0.1:8080`입니다. 사내 서버에서는 서비스 IP 또는 `0.0.0.0`에 바인딩할 수 있습니다. DB 포트는 호스트에 공개하지 않습니다.
3. 아래 명령으로 설치한 뒤 `/login`에서 설정한 관리자 계정으로 접속합니다. 이후 재시작 시 같은 프로젝트 이름과 볼륨을 사용합니다.

```sh
sh scripts/local-compose.sh --env-file env.mysql.properties -p applmysql -f compose.mysql.yaml up --build -d
sh scripts/local-compose.sh --env-file env.mysql.properties -p applmysql -f compose.mysql.yaml logs application
```

시험을 마치고 정지할 때는 `sh scripts/local-compose.sh --env-file env.mysql.properties -p applmysql -f compose.mysql.yaml down`을 실행합니다.

Podman 6.1.4와 podman-compose 1.0.6 조합에서 이미 실행 중인 프로젝트에 `up`을 반복하면 `io.podman.compose.config-hash` 레이블 오류가 날 수 있습니다. 서비스를 잠시 멈출 수 있는 시간에 같은 환경 파일·프로젝트·Compose 파일로 `down`을 실행한 뒤 `up -d`로 다시 시작합니다. 이때 볼륨 삭제 옵션 `-v`를 붙이면 데이터가 삭제됩니다.

MySQL 9.7 LTS 이미지 패치는 9.7.4.1로 고정합니다. JDBC 드라이버와 Flyway의 MySQL 모듈은 기존 Spring Boot BOM을 따릅니다. 현재 BOM의 Flyway는 MySQL 9.7이 공식 검증 범위(9.4)를 넘는다는 경고를 출력합니다. [MySQL 9.7 릴리즈 정보](https://dev.mysql.com/doc/relnotes/mysql/9.7/en/)

## 데이터와 권한

| 데이터베이스 | 내용 |
| --- | --- |
| table_data | InnoDB 업무 테이블 |
| policy_data | 테이블 등록, 조회·수정 권한, Excel·CSV 중복 요청, 권한 변경 잠금 |
| hr_data | 계정, 관리자 여부, 사용자 속성과 목록 설정 |
| log_data | 감사 이력, 일괄 수정·되돌리기 검증 정보와 Flyway 설치 이력(사용 시) |

기본 설치는 위 네 이름을 사용합니다. 업무 테이블 이름에는 영문·숫자·밑줄을 사용하고 영문 또는 밑줄로 시작합니다. `appl_work_`는 구조 변경에 사용하며 이전 버전의 `appl_saved_`도 예약된 이름입니다. 식별자 비교에는 기본 설치의 대소문자 구분 설정과 `utf8mb4_0900_bin`을 사용합니다. 문자열 기본 키에는 길이를 지정한 `VARCHAR`를 사용합니다.

기본 설치에서는 WAS가 테이블 구조, 데이터 변경, SQL 조회, 사용자·권한 관리에 각각 다른 계정을 사용합니다. Flyway 설치는 마이그레이션 계정도 사용합니다. 분리 구성은 업무 스키마에 권한을 부여합니다. 단일 구성은 계정에 직접 부여한 권한이나 로그인할 때 활성화되는 ROLE을 사용합니다. [기존 스키마와 계정 사용](../installation/MYSQL-DBA-OBJECTS.txt)에서는 용도별 계정을 자유롭게 지정할 수 있습니다. WAS는 등록된 업무 테이블과 사용자 권한을 검사하며 시스템 테이블을 제외합니다. DB 직접 접속에는 이 검사가 적용되지 않습니다. 사용자 속성은 서버에서 읽고, 행 수정·삭제 시 현재 행을 잠근 뒤 비교합니다. 계정·속성의 외부 변경도 DB 트리거가 같은 정책 잠금을 획득합니다. SQL Query의 FULL OUTER JOIN은 접근을 허용한 테이블로 두 외부 조인을 구성해 실행합니다.

## 테이블 구조 변경

미리보기는 복제한 테이블에서 실행합니다. 적용할 때는 사용자 확인과 정책 잠금 아래 원본 및 복제본을 잠그고, 한 번의 RENAME TABLE로 교체합니다. 교체와 감사 기록이 끝나면 이전 테이블을 삭제합니다. 초기화한 행 수는 `TABLE_RESET` 감사 이벤트에서 확인합니다. 외래 키 또는 외부 트리거가 있는 테이블의 구조 변경은 DBA 작업입니다.

프로세스가 교체 직후 중단되면 실제 테이블 ID와 레지스트리가 다를 수 있습니다. 앱은 일치하지 않는 테이블에 기존 권한을 적용하지 않습니다. DBA는 WAS와 직접 쓰는 클라이언트를 정지한 뒤 아래 정보를 대조합니다.

```sql
SELECT id, table_name, relation_id, policy_data.physical_id(table_name) AS actual_id
FROM policy_data.table_registry;
SHOW TABLES FROM table_data LIKE 'appl%';
```

단일 스키마에서는 `policy_data`와 `table_data`를 실제 스키마 이름으로 바꿉니다. `--existing-accounts`로 설치한 경우 `physical_id` 대신 `appl_managed_id`를 사용합니다. WAS는 설치된 함수를 확인하므로 계정 변경 시 테이블을 다시 등록할 필요가 없습니다.

미완료 작업의 보관 테이블 ID가 기존 `relation_id`와 정확히 일치할 때만 해당 원본을 복귀시킵니다. 새 테이블은 별도의 보관 이름으로 옮기고 원본을 업무 이름으로 되돌리는 두 변경을 같은 RENAME TABLE 문에 넣습니다. 권한과 감사 이력을 대조한 뒤 WAS를 기동합니다. 단순 재등록은 새 물리 테이블로 취급해 이전 권한을 해제하므로 원본 복귀 절차와 구분합니다.

[MySQL 서버 이관](../migration/MYSQL-SERVER-MIGRATION.txt)
