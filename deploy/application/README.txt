WAS 서버 최초 기동

서버 CPU에 맞는 배포본을 풀고 최상위 README.txt 1단계에서 체크섬을 확인합니다.
DB 준비 상태에 맞는 문서 하나를 선택합니다. WAS 서버에서 실행할 명령은 해당 문서에 있습니다.

   배포본의 DB와 WAS를 각각 설치     docs/SPLIT-INSTALL.txt
   DBA가 빈 DB에 SQL로 최초 설치     docs/NATIVE-DB.txt
   기존 DB에 WAS만 연결              docs/EXTERNAL-DB.txt
   외부 DB에 Flyway로 최초 설치      docs/FLYWAY.txt

네 가지 구성 모두 WAS 서버에서는 application을 선택합니다. DB 서버의 .env와 암호화 키는 복사하지 않습니다.
