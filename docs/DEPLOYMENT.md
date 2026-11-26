# 폐쇄망 서버 배포

인터넷이 가능한 빌드 장비에서 애플리케이션과 PostgreSQL 이미지를 OCI 아카이브로 저장해 배포 tar를 생성합니다. 폐쇄망 서버에는 tar와 SHA-256 파일을 함께 반입합니다. 서버에는 rootless Podman, Compose Provider, tar, sha256sum이 필요합니다. JDK·Maven·프런트엔드 라이브러리는 이미지에 포함됩니다.

## 1. 인터넷 구간에서 배포 파일 생성

서버에서 `uname -m`으로 CPU 종류를 확인합니다. `x86_64`는 `linux/amd64`, `aarch64`는 `linux/arm64`를 선택합니다. 기존 Jenkins 반입 패키지와 같이 기본 대상은 x86_64 Linux 서버입니다.

빌드 장비에 Podman과 Python 3.9 이상을 준비하고 저장소 루트에서 실행합니다. macOS에서는 Podman Machine이 실행 중이어야 합니다. 다른 CPU용 이미지를 빌드할 경우 해당 아키텍처의 실행을 지원하는 빌드 환경이 필요합니다.

```sh
python3 scripts/package-deploy.py --platform linux/amd64
```

기본 산출물 경로입니다.

```text
dist/applcontainer-0.1.0-linux-amd64.tar
dist/applcontainer-0.1.0-linux-amd64.tar.sha256
```

다른 경로에 저장할 때는 `--output-dir /원하는/산출물/경로`를 지정합니다. ARM 서버에는 `--platform linux/arm64`로 생성한 tar를 사용합니다. 패키지에는 두 OCI 이미지, 이미지 ID·플랫폼 목록, 빌드 항목이 없는 Compose 파일, DB 초기화 SQL, 서버용 `.env.example`, 문서와 파일별 체크섬이 들어갑니다. 로컬 `.env`, 업무 데이터와 DB 볼륨은 반입 대상에서 제외합니다.

## 2. 폐쇄망 서버에서 무결성 확인과 이미지 로드

두 파일을 같은 폴더에 둡니다. 아래 명령은 amd64 패키지 기준입니다. 신규 패키지는 빈 디렉터리에 풀고 이미지 로드와 Compose 실행은 같은 계정에서 진행합니다.

```sh
sha256sum -c applcontainer-0.1.0-linux-amd64.tar.sha256
tar -xf applcontainer-0.1.0-linux-amd64.tar
cd applcontainer
sha256sum -c SHA256SUMS
cat IMAGES.txt
podman load -i archives/application.oci.tar
podman load -i archives/postgres.oci.tar
```

## 3. 최초 환경 설정

```sh
umask 077
cp -n .env.example .env
```

`.env`에서 `POSTGRES_PASSWORD`, `META_PASSWORD`, `CRUD_PASSWORD`, `QUERY_PASSWORD`, `DDL_PASSWORD`, `MIGRATION_PASSWORD`와 `ADMIN_PASSWORD`를 설정합니다. 서버용 예시는 비밀번호를 비워 두며, 최초 관리자 이름은 `admin`입니다. 이 값들은 최초 DB 볼륨과 계정 초기화에 사용합니다. 기존 환경을 갱신할 때는 기존 `.env`와 같은 Compose 프로젝트 이름을 사용합니다.

| 서버 접속 방식 | APP_BIND | 접속 주소 |
| --- | --- | --- |
| 사내망에서 서버 웹 포트로 직접 접속 | `0.0.0.0` (반입본 기본값) | `http://서버의-사내망-IP:8080` 또는 사내 DNS 이름 |
| 여러 NIC 중 사내망 NIC에서만 접속 | 서버에 할당된 사내 IPv4 주소 | 해당 IP 또는 DNS 이름 |
| 같은 호스트의 리버스 프록시를 통해 접속 | `127.0.0.1` | 프록시에 설정한 서비스 주소 |

`APP_BIND`는 Podman이 웹 포트를 게시할 **호스트 주소**입니다. `0.0.0.0`은 모든 IPv4 인터페이스에서 수신합니다. 브라우저에는 서버의 실제 IP나 DNS 이름을 입력합니다. 호스트 방화벽에서 사내 클라이언트의 `APP_PORT`(기본 TCP 8080) 접근이 허용되어야 합니다. PostgreSQL 5432는 Compose 내부 네트워크에서만 사용합니다. 저장소에서 실행하는 개발용 Compose 기본값은 `127.0.0.1`입니다. [Podman 포트 게시 규칙](https://docs.podman.io/en/latest/markdown/podman-run.1.html)

## 4. 기동과 확인

```sh
podman compose up --no-build --pull never -d
podman compose ps
podman port "$(podman compose ps -q application)" 8080/tcp
podman port "$(podman compose ps -q postgres)"
```

기본 설정에서 웹 포트 매핑은 `0.0.0.0:8080`이며 PostgreSQL 포트 매핑의 출력은 비어 있습니다. 두 컨테이너가 준비되면 서버의 `/actuator/health` 응답에서 `"status":"UP"`을 확인합니다. 사내 PC에서 웹 주소를 열고 최초 설정한 관리자로 로그인합니다. 테이블 생성과 권한 부여는 [사용 방법](USAGE.md)을 참고합니다.

두 서비스 모두 `pull_policy: never`로 실행합니다. 이미지가 없다는 오류가 나오면 같은 계정으로 두 아카이브를 로드했는지, `podman images`의 태그와 아키텍처가 `IMAGES.txt`와 일치하는지 확인합니다.

## 5. 종료와 재기동

```sh
podman compose down
podman compose up --no-build --pull never -d
```

배포용 Compose 프로젝트 이름은 `applcontainer`이며 PostgreSQL은 명명된 볼륨 `applcontainer_database`를 사용합니다. `down`은 컨테이너와 네트워크를 정리합니다. `down -v`는 업무 테이블·계정·권한·감사 이력이 저장된 볼륨도 삭제합니다.

개발용 빌드·버전·검증 절차는 [개발 환경과 검증](DEVELOPMENT.md), DB 계정과 데이터 구조는 [애플리케이션 구성](ARCHITECTURE.md)에 정리했습니다.
