# 테스트 데이터 3,000건 등록과 JOIN

관리자 계정으로 테이블 두 개를 만들고 CSV를 등록합니다. PostgreSQL과 MySQL에서 같은 파일을 사용합니다. 아래 결과는 빈 테이블에 한 번씩 등록한 경우입니다.

## 1. Table Management에서 테이블 만들기

**테이블 생성** 탭의 입력칸에 내용이 있으면 전체 선택(Ctrl+A 또는 ⌘A)한 뒤 아래 파일 하나의 내용을 붙여넣습니다. 문장이 `CREATE TABLE`로 한 번만 시작하는지 확인하고 **테이블 생성**을 누릅니다. 두 번째 파일도 같은 방법으로 실행합니다.

| 파일 | 데이터 | 기본 키 |
| --- | --- | --- |
| [test_groups.sql](test_groups.sql) | 그룹 4개 | 그룹 코드 `group_code` |
| [test_rows.sql](test_rows.sql) | 문자열, 논리값, 숫자, 날짜, 시각 | 자동 생성되는 `id`. `row_code`도 고유함 |

## 2. Data Editor에서 CSV 등록하기

1. `test_groups`를 선택하고 **Excel·CSV 파일 선택**에서 [test_groups.csv](test_groups.csv)를 엽니다. **등록 미리보기**에서 4행을 확인한 뒤 등록합니다.
2. `test_rows`로 전환하고 [test_rows.csv](test_rows.csv)를 같은 방법으로 등록합니다. 미리보기에 표시되는 처음 20행과 전체 건수 3,000행을 확인합니다.

두 번째 행에는 쉼표, 세 번째 행에는 큰따옴표와 윤일(`2024-02-29`)이 있습니다. `#NULL`은 DB에 NULL로 저장됩니다. 같은 파일을 다시 등록하면 고유 키가 중복되어 전체 등록이 취소됩니다.

## 3. SQL Query에서 조회하기

한 번에 한 문장씩 실행합니다. 일반 사용자는 두 테이블 모두에 조회 권한이 필요합니다.

**전체 행 수** · 3,000건입니다.

```sql
SELECT COUNT(*) AS row_count
FROM test_rows;
```

**문자열 검색** · `R0001`의 그룹 코드는 `G01`이고 숫자 값은 -0.25입니다.

```sql
SELECT row_code, text_value, group_code, num_value
FROM test_rows
WHERE row_code = 'R0001';
```

**INNER JOIN** · 그룹이 있는 행 중 코드순으로 처음 10건을 조회합니다.

```sql
SELECT r.row_code, r.text_value, g.group_label
FROM test_rows AS r
INNER JOIN test_groups AS g ON r.group_code = g.group_code
ORDER BY r.row_code
LIMIT 10;
```

**LEFT JOIN** · 그룹이 없는 행은 30건입니다. 첫 번째 코드는 `R0100`입니다.

```sql
SELECT r.row_code, r.text_value
FROM test_rows AS r
LEFT JOIN test_groups AS g ON r.group_code = g.group_code
WHERE g.group_code IS NULL
ORDER BY r.row_code;
```

**그룹별 행 수** · G01, G02, G03은 각각 990건이고 G04는 0건입니다.

```sql
SELECT g.group_code, g.group_label, COUNT(r.row_code) AS row_count
FROM test_groups AS g
LEFT JOIN test_rows AS r ON g.group_code = r.group_code
GROUP BY g.group_code, g.group_label
ORDER BY g.group_code;
```

**Self Join** · 그룹 A를 상위 그룹으로 지정한 그룹 B, C, D가 표시됩니다.

```sql
SELECT child.group_label, parent.group_label AS parent_label
FROM test_groups AS child
INNER JOIN test_groups AS parent ON child.parent_code = parent.group_code
WHERE parent.group_code = 'G01'
ORDER BY child.group_code;
```
