WAS 서버 최초 기동

1.0.0부터 CPU별 공통 tar를 사용합니다. tar 안의 README.txt에 따라 체크섬을 검증하고 다음 중 하나를 선택합니다.

  python3 scripts/select-install.py postgres application
  python3 scripts/select-install.py mysql application

생성된 .env를 설정한 뒤 credentials.py init과 sh scripts/start.sh를 실행합니다.
