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
| log_data | 감사 이력, 일괄 수정·삭제와 되돌리기 검증 정보, Flyway 설치 이력(사용 시) |

기본 설치는 위 네 이름을 사용합니다. 업무 테이블 이름에는 영문·숫자·밑줄을 사용하고 영문 또는 밑줄로 시작합니다. 이전 버전의 작업 이름인 `appl_work_`, `appl_saved_`는 계속 예약합니다. 식별자 비교에는 기본 설치의 대소문자 구분 설정과 `utf8mb4_0900_bin`을 사용합니다. 문자열 기본 키에는 길이를 지정한 `VARCHAR`를 사용합니다.

기본 설치에서는 WAS가 테이블 구조, 데이터 변경, SQL 조회, 사용자·권한 관리에 각각 다른 계정을 사용합니다. Flyway 설치는 마이그레이션 계정도 사용합니다. 분리 구성은 업무 스키마에 권한을 부여합니다. 단일 구성은 계정에 직접 부여한 권한이나 로그인할 때 활성화되는 ROLE을 사용합니다. [기존 스키마와 계정 사용](../installation/MYSQL-DBA-OBJECTS.txt)에서는 용도별 계정을 자유롭게 지정할 수 있습니다. WAS는 등록된 업무 테이블과 사용자 권한을 검사하며 시스템 테이블을 제외합니다. DB 직접 접속에는 이 검사가 적용되지 않습니다. 사용자 속성은 서버에서 읽고, 행 수정·삭제 시 현재 행을 잠근 뒤 비교합니다. 트리거 사용 시 계정·속성의 외부 변경도 DB 트리거가 같은 정책 잠금을 획득합니다. 트리거를 끈 경우에는 계정·속성도 WAS에서만 변경합니다. SQL Query의 FULL OUTER JOIN은 접근을 허용한 테이블로 두 외부 조인을 구성해 실행합니다.

## 테이블 삭제

신규 FULL 설치는 업무 DB에 한해 DDL 계정에 `DROP` 권한을 부여합니다. 기존 설치와 외부 MySQL은 [DBA용 권한 안내](../installation/DBA-MYSQL.txt)를 확인합니다. DBA가 객체를 관리하는 설치에서는 웹 삭제를 허용하지 않습니다.

MySQL이 `DROP TABLE`을 완료하면 삭제한 테이블을 트랜잭션으로 되돌릴 수 없습니다. WAS는 실행 직전에 `DROP_TABLE` 시작 이력과 미완료 상태를 저장하고, 실제 삭제를 확인한 뒤 등록 정보와 권한을 정리합니다.

중단된 작업은 WAS를 다시 시작하거나 **History Management → 삭제 결과 확인 및 정리**에서 처리합니다. 이때 삭제 SQL을 다시 실행하지 않습니다.

- 대상 테이블이 없다는 응답을 확인하면 등록 정보를 정리하고 이력을 남깁니다.
- 삭제가 거부되어 기존 테이블의 식별 정보, 구조와 행 수가 일치하면 이전 등록 상태를 유지합니다.
- 접속 권한이 없거나 실제 구조가 다르면 차단을 유지합니다. DBA와 대상 DB, 스키마, 실제 테이블 상태를 확인합니다. 정리가 끝날 때까지 같은 이름의 테이블을 다시 만들지 않습니다.

## 테이블 구조 변경

**미리보기에서는 DDL을 실행하지 않습니다.** WAS는 현재 컬럼과 키, 데이터, 매핑을 읽어 예상 구조를 계산합니다. 적용할 때 조건을 다시 확인하고 기존 InnoDB 테이블에 검증한 `ALTER TABLE` 한 문장을 실행합니다. WAS는 복제 테이블을 만들거나 이름을 바꾸지 않습니다. [MySQL 내부 작업](https://dev.mysql.com/doc/refman/8.4/en/innodb-online-ddl-space-requirements.html)에는 추가 디스크 공간이 필요할 수 있습니다.

[MySQL의 원자적 DDL](https://dev.mysql.com/doc/refman/8.4/en/atomic-ddl.html)은 InnoDB의 구조 변경 한 문장에 적용됩니다. 이후 권한 설정과 감사 기록을 포함해 전체를 되돌릴 수는 없습니다.

1. 변경 전 구조와 예상 구조, 행 수, 권한 영향을 기존 감사 이력에 기록합니다. 이 작업과 동시에 등록 버전을 음수로 바꿔 웹 접근을 차단합니다. 기록에 실패하면 ALTER를 실행하지 않습니다.
2. 변경 후 구조와 행 수가 예상과 일치하면 등록 정보, 권한과 감사 이력을 한 트랜잭션에서 갱신합니다. 성공한 구조 변경은 버전이 1 증가합니다. 기본 키 변경 시 기존 행 지정을 해제하고 삭제·이름 변경·타입 변경 대상 컬럼의 속성 매핑은 비활성화합니다.
3. ALTER가 거부되고 실제 구조와 테이블 식별 정보가 변경 전과 같으면 기존 버전과 권한을 유지합니다.

### 변경 중 중단된 경우

WAS를 기동하면 미완료 작업을 다시 확인합니다. 관리자는 **History Management** 위쪽의 **변경 전 · 예상 · 현재 구조 비교**에서 상태를 확인할 수 있습니다.

- 현재 구조가 예상과 같으면 누락된 등록 정보와 권한 처리를 완료합니다. 변경 전과 같으면 기존 상태를 확인하고 차단을 해제합니다. 두 경우 모두 행 수도 일치해야 합니다.
- DB 권한이 부족하다면 실패한 요청 ID와 단계로 원인을 확인합니다. 권한을 조정한 뒤 **구조 확인 및 복구**를 누릅니다. 복구는 ALTER를 재실행하지 않습니다.
- 구조가 어느 쪽과도 일치하지 않거나 행 수가 달라지면 차단을 유지합니다. DBA와 실제 구조 및 행 수를 대조한 뒤 복구를 다시 시도합니다. 등록 버전을 직접 수정하거나 같은 이름으로 테이블을 다시 만들지 않습니다.

복구는 반영된 구조와 WAS의 관리 정보를 맞추는 작업입니다. 삭제한 컬럼의 값은 복구하지 않습니다. 별도 작업 테이블이나 복구용 DB 객체를 만들지 않습니다.

[MySQL 서버 이관](../migration/MYSQL-SERVER-MIGRATION.txt)
