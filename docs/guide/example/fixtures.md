# PostgreSQL 개발 DB 초기 데이터

기본 스키마와 계정을 사용하는 PostgreSQL FULL 테스트 환경에서만 실행합니다. 애플리케이션 최초 기동과 Flyway 적용이 끝나야 합니다. 화면에서 직접 점검할 때는 [기능별 예제](README.md)를 사용합니다.

| 파일 | 생성 대상 | 용도 |
| --- | --- | --- |
| [development.sql](../../../example/fixtures/development.sql) | `fixture_rows` 3,000행, `fixture_numbers` 8행, 테스트 계정과 권한 | 문자열 기본 키, 자동 생성 키, 사용자 속성 매핑 |
| [join.sql](../../../example/fixtures/join.sql) | `fixture_join_groups`와 `fixture_join_rows` 각 3행 | [JOIN 예제](join.md)의 테이블과 데이터 준비 |

설치 폴더에서 필요한 명령만 실행합니다. 아래 예시는 기본 프로젝트 이름과 DB 이름을 사용합니다.

```sh
sh scripts/compose.sh -p applcontainer exec -T postgres psql -X -U postgres -d applcontainer < example/fixtures/development.sql
```

```sh
sh scripts/compose.sh -p applcontainer exec -T postgres psql -X -U postgres -d applcontainer < example/fixtures/join.sql
```

두 파일은 psql 명령과 권한 설정을 포함합니다. 이미 화면에서 JOIN 테이블을 만들었다면 `join.sql`을 실행하지 않습니다. `fixture`는 권한 확인용 계정입니다. 일반 사용자 로그인에는 EAI 인증이 필요합니다.

[전체 예제](README.md)
