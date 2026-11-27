# 빌드와 반입 파일 생성

## 1. 인터넷 구간에서 배포 파일 생성

서버에서 `uname -m`으로 CPU 종류를 확인합니다. `x86_64`는 `linux/amd64`, `aarch64`는 `linux/arm64`를 선택합니다. 기본 대상은 x86_64 Linux 서버입니다.

빌드 장비에 Podman과 Python 3.9 이상을 준비하고 저장소 루트에서 실행합니다. macOS에서는 Podman Machine이 실행 중이어야 합니다. 다른 CPU용 이미지를 빌드할 경우 해당 아키텍처의 실행을 지원하는 빌드 환경이 필요합니다.

```sh
python3 scripts/package-deploy.py --platform linux/amd64
```

기본 산출물 경로입니다.

```text
dist/applcontainer-0.2.0-linux-amd64.tar
dist/applcontainer-0.2.0-linux-amd64.tar.sha256
```

다른 경로에 저장할 때는 `--output-dir /원하는/산출물/경로`를 지정합니다. ARM 서버에는 `--platform linux/arm64`로 생성한 tar를 사용합니다. 패키지에는 두 OCI 이미지, 이미지 ID·플랫폼 목록, 빌드 항목이 없는 Compose 파일, DB 초기화 SQL, 서버용 `.env.example`, 문서와 파일별 체크섬이 들어갑니다. 로컬 `.env`, 업무 데이터와 DB 볼륨은 반입 대상에서 제외합니다.

배포 장비의 작업은 [폐쇄망 배포](../deployment/README.txt)를 참고합니다.
