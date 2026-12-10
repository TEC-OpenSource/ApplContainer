# 업무 자산 3,000건과 담당 팀 조회

관리자 계정으로 예제 테이블 두 개를 만들고 CSV를 등록합니다. 웹 화면만 사용합니다. 아래 결과는 빈 테이블에서 시작한 경우입니다.

## 1. Table Management에서 테이블 만들기

**테이블 생성** 탭에서 아래 파일의 내용을 하나씩 붙여넣고 각각 **테이블 생성**을 누릅니다.

| 파일 | 테이블 | 기본 키 |
| --- | --- | --- |
| [sample_teams.sql](sample_teams.sql) | 담당 팀 | 팀 코드 `team_code` |
| [sample_assets.sql](sample_assets.sql) | 업무 자산 | 자동 생성되는 `id`. 자산 코드 `asset_code`도 고유함 |

## 2. Data Editor에서 CSV 등록하기

1. `sample_teams`를 선택하고 **Excel·CSV 파일 선택**에서 [sample_teams.csv](sample_teams.csv)를 엽니다. **등록 미리보기**에서 4행을 확인한 뒤 등록합니다.
2. `sample_assets`로 전환하고 [sample_assets.csv](sample_assets.csv)를 같은 방법으로 등록합니다. 미리보기에 표시되는 처음 20행과 전체 건수 3,000행을 확인합니다.

테이블마다 파일을 한 번씩 등록하세요. 같은 파일을 다시 등록하면 팀 코드 또는 자산 코드가 중복되어 전체 등록이 취소됩니다. 일반 사용자가 두 테이블을 JOIN하려면 관리자가 두 테이블 모두에 조회 권한을 부여해야 합니다.

## 3. SQL Query에서 조회하기

코드 블록 하나를 복사해 한 번에 한 문장씩 실행합니다.

**자산 건수** · `asset_count`는 3,000입니다.

```sql
SELECT COUNT(*) AS asset_count
FROM sample_assets;
```

**자산 한 건 찾기** · `LAB-0001`의 담당 팀 코드는 `OPS`입니다.

```sql
SELECT asset_code, title, team_code, inspected_on
FROM sample_assets
WHERE asset_code = 'LAB-0001';
```

**담당 팀 확인** · 자산 코드순으로 처음 10건의 자산명과 담당 팀 이름을 조회합니다.

```sql
SELECT a.asset_code, a.title, t.team_name
FROM sample_assets AS a
INNER JOIN sample_teams AS t ON a.team_code = t.team_code
ORDER BY a.asset_code
LIMIT 10;
```

**담당 팀이 없는 자산** · 30건입니다. 첫 자산 코드는 `LAB-0100`입니다.

```sql
SELECT a.asset_code, a.title
FROM sample_assets AS a
LEFT JOIN sample_teams AS t ON a.team_code = t.team_code
WHERE t.team_code IS NULL
ORDER BY a.asset_code;
```

**팀별 자산 수** · 응용서비스팀, 데이터베이스팀, 운영팀은 각각 990건이고 검증팀은 0건입니다.

```sql
SELECT t.team_code, t.team_name, COUNT(a.asset_code) AS asset_count
FROM sample_teams AS t
LEFT JOIN sample_assets AS a ON t.team_code = a.team_code
GROUP BY t.team_code, t.team_name
ORDER BY t.team_code;
```

**상위 팀 조회** · 운영팀 산하의 응용서비스팀, 데이터베이스팀, 검증팀이 표시됩니다.

```sql
SELECT child.team_name, parent.team_name AS parent_name
FROM sample_teams AS child
INNER JOIN sample_teams AS parent ON child.parent_code = parent.team_code
WHERE parent.team_code = 'OPS'
ORDER BY child.team_code;
```
