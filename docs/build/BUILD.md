# 폐쇄망 반입 파일 준비

인터넷에 연결된 빌드 장비에서 실행합니다. 이미 tar를 받았다면 [폐쇄망 배포 안내](../README.md)에서 설치 방법을 선택합니다.

## 준비

- Podman, Python 3.9 이상과 PyYAML이 필요합니다. `python3 -c "import yaml"`로 빌드에 사용할 Python에서 PyYAML을 읽을 수 있는지 확인합니다.
- 빌드 장비와 대상 서버의 CPU가 다르면 대상 아키텍처를 실행할 수 있는 빌더나 에뮬레이션이 필요합니다.
- 같은 버전의 파일이 출력 디렉터리에 있으면 교체됩니다. 이전 파일을 보존하려면 새 출력 디렉터리를 지정합니다.

## 빌드

프로젝트 루트에서 두 아키텍처를 모두 빌드합니다.

```sh
python3 scripts/package-deploy.py
```

ARM64용만 별도 경로에 만들 때는 다음과 같이 지정합니다. AMD64용은 `linux/amd64`를 사용합니다.

```sh
python3 scripts/package-deploy.py --platform linux/arm64 --output-dir dist/arm64
```

## 산출물과 전달

기본 출력 경로는 `dist/`입니다. 파일명은 `pom.xml`의 버전을 따릅니다. 아래는 1.2.0 예시입니다.

| 대상 서버 | 배포 파일 | 체크섬 파일 |
|---|---|---|
| Linux AMD64 (x86_64) | `applcontainer-1.2.0-linux-amd64.tar` | `applcontainer-1.2.0-linux-amd64.tar.sha256` |
| Linux ARM64 (aarch64) | `applcontainer-1.2.0-linux-arm64.tar` | `applcontainer-1.2.0-linux-arm64.tar.sha256` |

1. 출력 경로에서 `sha256sum -c 파일명.tar.sha256`으로 해당 tar를 검증합니다.
2. 애플리케이션을 실행할 서버의 CPU에 맞는 tar와 체크섬 파일을 함께 전달합니다.
3. 설치 담당자는 반입 후 [최초 기동](../installation/README.txt) 1단계에 따라 tar와 압축을 푼 파일을 각각 확인합니다.

각 tar에는 WAS·PostgreSQL·MySQL 이미지, FULL·Application 구성, 설치 스크립트, 문서와 예제가 들어 있습니다. FULL은 WAS와 선택한 DB 이미지를, Application은 WAS 이미지만 불러옵니다. 배포본 최상위의 `README.txt`에서 시작하고 상세 절차는 `docs/`에서 확인합니다.
