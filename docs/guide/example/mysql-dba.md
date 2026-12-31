# MySQL 기존 계정과 단일 스키마 확인

DBA가 준비한 MySQL에 Application만 설치할 때 사용하는 예제입니다. FULL 설치에서는 이 폴더를 사용하지 않습니다.

1. MySQL 클라이언트에서 접속할 DB를 선택한 뒤 [check.sql](../../../example/mysql-dba/check.sql)을 실행합니다. 현재 DB, 접속 계정과 활성 ROLE을 확인합니다. 이 SQL은 DB 설정을 변경하지 않습니다.
2. [db.properties.example](../../../example/mysql-dba/db.properties.example)의 이름은 가상 예시입니다. 실제 접속 주소, DB와 계정 이름을 설치 폴더의 `db.properties`에 반영합니다. ROLE 이름은 입력하지 않습니다.
3. 처음 설치할 때만 설치 폴더에서 `python3 scripts/configure-db.py --existing-accounts`를 실행합니다. `db/dba/README.txt`에서 생성된 SQL과 실행 순서를 확인합니다. 기존 설치에는 초기 적재 SQL을 다시 실행하지 않습니다.

자세한 설정은 [MySQL 단일 스키마 설치](../installation/MYSQL-DBA-OBJECTS.txt)를 참고하세요.

[전체 예제](README.md)
