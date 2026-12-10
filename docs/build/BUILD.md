# 폐쇄망 반입 파일 준비

인터넷에 연결된 빌드 장비에서 Podman과 Python 3.9 이상을 사용합니다. 빌드 스크립트는 Compose 설정을 읽기 위해 PyYAML을 사용합니다. podman-compose가 설치된 Python 환경에는 이 모듈이 포함되어 있습니다. 다른 CPU용 이미지를 빌드할 때는 해당 아키텍처를 실행할 수 있는 빌더 또는 에뮬레이션이 필요합니다.

```sh
python3 scripts/package-deploy.py
```

기본 출력 폴더는 `dist/`입니다. 1.0.0의 배포 파일은 아래 두 개이며 각각 같은 이름의 `.sha256` 파일이 생성됩니다.

| 대상 서버 | 배포 파일 |
| --- | --- |
| Linux AMD64 (x86_64) | `applcontainer-1.0.0-linux-amd64.tar` |
| Linux ARM64 (aarch64) | `applcontainer-1.0.0-linux-arm64.tar` |

한 아키텍처만 빌드하거나 별도 폴더에 저장할 때는 아래처럼 지정합니다.

```sh
python3 scripts/package-deploy.py --platform linux/arm64 --output-dir dist
```

각 tar에는 해당 CPU용 WAS·PostgreSQL·MySQL 이미지, 여섯 가지 설치 구성과 예제가 들어 있습니다. 설치 시 DB와 역할을 선택하면 필요한 이미지만 로드합니다. WAS 전용 서버에는 DB 관리자 비밀번호가 필요하지 않습니다. [폐쇄망 설치 순서](../deployment/DEPLOYMENT.md)
