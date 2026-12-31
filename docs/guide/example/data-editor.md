# CSV 업로드와 SQL 등록·수정·삭제

`test_input`에 5행을 등록하고 `S001` 한 행만 수정하거나 삭제합니다. CSV를 사용할 수 없다면 같은 데이터를 INSERT로 등록합니다.

## 1. 테이블 생성

**Table Management → 테이블 생성**에서 [create.sql](../../../example/data-editor/create.sql)을 실행합니다. `code`가 기본 키입니다. **Data Editor**에서 `test_input`을 선택합니다.

## 2. 영문 2행과 한글 2행 등록

아래 표의 각 행에서 CSV 또는 SQL 중 한 가지를 선택합니다. 같은 데이터를 두 번 넣으면 기본 키가 중복됩니다.

| 대상 | CSV 업로드 | SQL 직접 입력 | 확인할 내용 |
| --- | --- | --- | --- |
| C001, C002 | [ascii.csv](../../../example/data-editor/ascii.csv) | [insert-ascii.sql](../../../example/data-editor/insert-ascii.sql) | `A, B`가 한 칸에 표시되고 `#NULL`은 NULL로 저장됩니다. |
| K001, K002 | [korean.csv](../../../example/data-editor/korean.csv) | [insert-korean.sql](../../../example/data-editor/insert-korean.sql) | 한글, 쉼표와 큰따옴표가 유지됩니다. |

- **CSV** · **폼 입력 → 파일 등록 → Excel·CSV 파일 선택**에서 파일을 엽니다. **등록 미리보기**에서 2행을 확인하고 **등록**을 누릅니다.
- **SQL** · **SQL 직접 입력**에서 파일을 한 줄씩 실행합니다. 매번 **변경 내용 확인 → 행 등록**을 누릅니다.

## 3. INSERT와 SELECT

**Data Editor → SQL 직접 입력**에서 [insert.sql](../../../example/data-editor/insert.sql)로 `S001`을 등록합니다. **SQL Query**에서 [select.sql](../../../example/data-editor/select.sql)을 실행하면 아래 5행이 표시됩니다.

| code | note | amount |
| --- | --- | ---: |
| C001 | Alpha | 10.50 |
| C002 | A, B | NULL |
| K001 | 한글 테스트 | -1.25 |
| K002 | 쉼표, "큰따옴표" | 0.00 |
| S001 | SQL 입력 | 25.75 |

## 4. 한 행 수정, 되돌리기와 삭제

**Data Editor → SQL 직접 입력**에서 아래 순서대로 진행합니다. **SQL Query**를 다른 탭에 열고 [select-one.sql](../../../example/data-editor/select-one.sql)로 `S001`의 상태를 확인합니다.

| 순서 | 작업 | 조회 결과 |
| --- | --- | --- |
| 1 | [update.sql](../../../example/data-editor/update.sql) → **변경 내용 확인 → 행 수정** | 메모가 `수정 확인`, 금액이 `30.00`입니다. |
| 2 | 같은 탭에서 **최근 수정 되돌리기** | `SQL 입력`과 `25.75`로 돌아옵니다. |
| 3 | [delete.sql](../../../example/data-editor/delete.sql) → **변경 내용 확인 → 행 삭제** | `S001` 조회 결과가 0행입니다. 전체는 4행입니다. |
| 4 | 같은 탭에서 **최근 삭제 되돌리기** | `S001`이 삭제 전 값으로 복원되어 전체가 5행입니다. |

미리보기에서 삭제 대상이 `S001`인지 확인합니다. 되돌리기 전까지 Data Editor 탭을 닫거나 브라우저에서 새로 고치지 않습니다. 변경 이력은 관리자가 **History Management**에서 `test_input`으로 검색합니다.

## CSV를 UTF-8로 읽을 수 없는 경우

먼저 `ascii.csv`와 `korean.csv`를 각각 미리 봅니다. 영문은 통과하고 한글만 실패하면 한글 파일의 저장 형식과 전송 전후의 파일을 확인합니다. 영문 파일까지 실패하면 실제로 선택한 파일이 일반 텍스트 CSV인지 확인합니다.

배포본의 예제는 설치 폴더에서 아래 명령으로 원본과 같은지 확인할 수 있습니다. 해당 배포본에 포함된 CSV만 검사합니다.

```sh
grep '  example/.*[.]csv$' SHA256SUMS | sha256sum -c -
```

브라우저에서 선택한 파일이 다른 PC에 있다면 그 파일의 SHA-256도 비교합니다. Windows PowerShell에서는 파일이 있는 폴더에서 `Get-FileHash .\korean.csv -Algorithm SHA256`을 실행합니다. 결과가 다르면 원본을 다시 복사해 편집기로 열지 않고 등록합니다.

[전체 예제](README.md)
