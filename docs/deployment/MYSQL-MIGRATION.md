# MySQL 서버 이관

기존 MySQL을 다른 MySQL 서버로 옮길 때는 [DB 이전과 WAS 전환 절차](MYSQL-SERVER-MIGRATION.txt)를 따릅니다. 대상 서버의 InnoDB 테이블 ID와 권한을 확인한 뒤 WAS를 연결합니다.

- DB를 옮기지 않고 WAS 접속 정보만 변경한다면 [DB 접속 정보 변경](DB-ACCOUNTS.txt)을 참고합니다.
- PostgreSQL을 사용한다면 [PostgreSQL 서버 이관](SERVER-MIGRATION.txt)을 따릅니다.

두 절차 모두 같은 종류의 DB 서버 간 이관을 다룹니다.
