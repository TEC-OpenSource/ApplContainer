# 폐쇄망 반입 파일 준비

인터넷에 연결된 빌드 장비에서 Podman과 Python 3.9 이상을 사용합니다. 대상 서버의 CPU는 `uname -m`으로 확인합니다. x86_64는 `linux/amd64`, aarch64는 `linux/arm64`입니다.

## DB와 WAS를 다른 서버에 설치할 때

아래 명령은 `dist/`에 담당자별 tar와 SHA-256 파일을 만듭니다.

```sh
python3 scripts/package-deploy.py --target split --platform linux/amd64
```

| 전달 대상 | 파일명 | 포함 내용 |
| --- | --- | --- |
| DB 담당자 | `applcontainer-database-{버전}-linux-{아키텍처}.tar` | PostgreSQL 이미지, 계정 초기화 SQL, 백업 서비스와 복구 문서 |
| WAS 담당자 | `applcontainer-application-{버전}-linux-{아키텍처}.tar` | 앱 이미지, 외부 PostgreSQL 연결 설정과 기동 안내 |

각 패키지에는 해당 서버의 `.env.example`, `compose.yaml`, `README.txt`가 있습니다. 빌드 장비의 비밀번호, 개인 키와 업무 데이터는 포함하지 않습니다. DB와 WAS의 CPU가 다르면 `--target database`와 `--target application`으로 각 서버에 맞는 아키텍처를 지정하세요.

## 한 서버에 함께 설치할 때

```sh
python3 scripts/package-deploy.py --target combined --platform linux/amd64
```

통합 파일명은 `applcontainer-{버전}-linux-{아키텍처}.tar`입니다. 산출물 경로는 모든 방식에서 `--output-dir`로 변경할 수 있습니다. [설치 순서](../deployment/DEPLOYMENT.md)
