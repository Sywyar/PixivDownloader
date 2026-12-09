# 네트워크 접근 및 외부 서비스

이 페이지는 각 기능의 연결 대상, 전송 데이터, 프록시 경로와 비활성화 방법을 설명합니다. 앞부분은 설치된 애플리케이션의 **런타임 요청**이며 빌드, 테스트, CI와 커뮤니티 제출의 개발 요청은 [개발, 빌드 및 배포 과정의 네트워크 접근](#개발-빌드-및-배포-과정의-네트워크-접근)에 별도로 정리했습니다. 이 요청은 애플리케이션을 일상적으로 실행하는 것만으로 발생하지 않습니다.

?> 코드에 고정된 기본 주소와 제어되는 동적 주소 범위를 나열합니다. 외부 서비스는 DNS, CDN, 리디렉션이나 임시 다운로드 링크로 자산을 배포할 수 있습니다. 관리자가 지정한 사용자 정의 URL은 실제 설정에 따라 달라집니다.

## 런타임 개요 및 프록시 경로

- **요청 발생 조건**: AI, 번역, TTS, 푸시, 이메일, CAPTCHA와 Douyin은 활성화되고 호출될 때만 네트워크에 연결합니다. 관리자나 프로그램 키의 HTTP API 호출(메타데이터 보완, 소스 탐색, 다운로드와 백그라운드 배치, AI·이메일·푸시 테스트, FFmpeg 설치, 업데이트 확인·다운로드)도 필요에 따라 담당 플러그인의 요청을 시작합니다(테스트 옵션은 해당 요청에만 적용되며 저장 설정을 바꾸지 않고, HTTP 배치는 클라이언트 연결이 끊어져도 계속 실행 가능. 작업 중지나 기능 비활성화로 후속 요청을 멈출 수 있음). `notification` 플러그인은 활성화 후 백그라운드에서 서명된 공지 색인을 주기적으로 가져옵니다. 온라인 업데이트와 자동 확인을 켜면 호스트가 시작 준비를 마친 후 GitHub Releases를 확인합니다. 데스크톱과 헤드리스 서비스는 준비 후 등록된 작품의 누락 메타데이터를 필요에 따라 백그라운드에서 보완합니다.
- **플러그인 마켓**: `plugin-catalog.enabled`, 공식 저장소와 커뮤니티 저장소는 기본적으로 켜져 있지만 애플리케이션 시작 자체로 원격 매니페스트를 가져오지는 않습니다. 관리자 페이지에서 플러그인 업데이트 확인, 마켓 열기/새로고침, 저장소 미리보기, 플러그인 설치 또는 취소 정보 수동 갱신을 할 때만 해당 저장소에 요청합니다.
- 다운로드 작업대를 열 때는 PostHog에 설문 요청을 보내지 않습니다.
- **아웃바운드 프록시 경로 및 재시도 경계**:
  - Pixiv, 온라인 업데이트, FFmpeg 자동 다운로드, 공식/커뮤니티 플러그인 저장소, 서버 CAPTCHA 검증과 공지 동기화는 호스트 또는 작업별 프록시 설정을 사용합니다.
  - AI, 번역, TTS와 Douyin은 기능별 또는 작업별 직접 연결 / 프록시 선택을 지원합니다. `direct-strict` 사용자 정의 플러그인 저장소는 직접 연결을 강제합니다.
  - SMTP는 `mail` 플러그인의 자체 연결과 선택적 SOCKS 프록시를 사용합니다. PostgreSQL JDBC는 대상 데이터베이스 서버에 직접 연결하며 HTTP 프록시를 사용하지 않습니다.
  - 브라우저 동일 출처 API, 소개 페이지의 Google Fonts, 브라우저 Web Speech API, CAPTCHA 프런트엔드 위젯, PostHog와 사용자 스크립트는 브라우저가 직접 요청하며 Java 백엔드 프록시를 거치지 않습니다.
  - 플러그인이 호스트 관리 HTTP 클라이언트를 사용할 때 전송 계층은 호출 제한, 서비스 불가 또는 연결 오류 시 요청을 자동 재전송하지 않으며, 재시도가 필요한 기능은 업무 계층에서 횟수와 대기 시간을 제어합니다.

S3 작품 저장소를 사용하면 `storage-s3` 플러그인이 설정한 Amazon S3 또는 Alibaba Cloud OSS 엔드포인트에 HTTPS로 연결해 비공개 작품을 업로드하고 읽거나 삭제합니다. 서비스에는 버킷 이름, 객체 키, 서명된 요청이 전송됩니다. 업로드할 때는 작품 파일도 전송됩니다. OSS는 같은 리전의 내부 엔드포인트도 지원합니다. 브라우저는 호스트의 갤러리 URL을 사용합니다. 서비스 사용을 중단하려면 기존 작품을 로컬로 이전한 뒤 플러그인을 비활성화하세요.

Amazon S3는 기본적으로 리전 엔드포인트를 사용합니다. 특정 VPC 인터페이스 엔드포인트를 사용하려면 해당 옵션을 켜고 AWS VPC 콘솔에서 버킷과 같은 리전에 있는 엔드포인트의 DNS 이름을 복사해 입력하세요. 게이트웨이 엔드포인트나 프라이빗 DNS를 사용하면 표준 리전 이름을 그대로 쓸 수 있습니다. 기본값은 직접 연결입니다. 서비스별로 전역 프록시 설정을 따르거나 앱에 설정된 HTTP 프록시를 항상 사용하도록 선택할 수 있습니다.

## 코어 호스트 및 기본 요청

- **로컬 가져오기 온라인 안내**: 설정이나 도구 페이지에서 '사용 방법과 예시'를 클릭할 때만 시스템 브라우저로 `https://sywyar.github.io/PixivDownloader/`를 엽니다(`cdn.jsdelivr.net`에서 docsify 리소스를, `raw.githubusercontent.com`에서 프로젝트 아이콘을 로드하며, URL에는 UI 언어 경로만 포함되고 작품 ID·로컬 경로·파일 내용·인증 정보는 포함되지 않음. Java 백엔드 프록시가 아닌 브라우저 네트워크 설정을 사용).
- **동일 출처 인증 및 국제화**: 로그인 페이지는 동일 출처 `/api/auth/check`, `/api/auth/login`, `/api/auth/invite-redeem`으로 세션을 확인하고 인증을 제출합니다. 복귀 주소는 동일 출처의 사이트 내부 경로만 허용합니다. 프런트엔드 페이지는 `/api/i18n/meta`, `/api/i18n/messages/{namespace}`와 동일 출처 `i18n-static/`에서 사전을 로드합니다. 요청당 시간 제한은 10초이며 누락된 사전은 1.5, 5, 15초 간격으로 최대 3회 재시도합니다. 외부 번역 서비스에 연결하지 않습니다.
- **로컬 GUI 채널**: 데스크톱 모드는 `http://127.0.0.1:{무작위 포트}/api/gui/**`로 상태를 폴링하고 작업을 제출합니다. 백엔드가 생성한 GUI token을 포함하며 로컬 직접 연결을 강제하고 프록시, 리디렉션과 전달 헤더를 거부합니다. `--no-gui` 모드에서는 이 포트를 만들지 않습니다.
- **외부 링크 확인**: 애플리케이션 Web 페이지에서 외부 HTTP(S) 링크를 누르면 대상 주소 확인 대화상자를 먼저 표시하며 확인한 후에만 브라우저로 엽니다.

| 소유자 | 대상 주소 | 용도 및 전송 내용 | 발생 조건 및 비활성화 방법 |
| --- | --- | --- | --- |
| 애플리케이션 호스트(업데이트 확인 및 다운로드) | `https://github.com/Sywyar/PixivDownloader/releases/latest/download/update.json` 및 `.sig`, nightly의 동명 매니페스트, 서명 검증된 매니페스트의 설치 패키지 URL(GitHub Release CDN 리디렉션 포함) | 업데이트 확인 및 내장 Ed25519 서명 검증. 매니페스트/서명 상한 1 MiB / 16 KiB. 사용자가 업데이트를 확인한 후에만 설치 패키지 다운로드. 상한 500 MiB, 정확한 크기와 SHA-256 확인. 현재 버전, Cookie나 자격 증명은 보내지 않음 | `update.enabled`와 `update.auto-check` 기본 활성화. nightly 사용 시 두 매니페스트를 독립 확인. 호스트 프록시를 사용하며 HTTPS 리디렉션은 최대 5회 허용. 이 프로젝트의 GitHub Release URL에서 시작하는 요청은 모든 리디렉션을 포함해 `github.com`, `githubusercontent.com` 및 해당 하위 도메인으로 제한. 프록시를 사용하면 프록시가 도메인을 해석하므로 로컬 Fake-IP의 영향을 받지 않음. 직접 연결과 사용자 지정 업데이트 URL은 매 리디렉션마다 공인 IP를 확인. 해당 설정을 끄면 비활성화 |
| 애플리케이션 호스트(소개 페이지 글꼴) | `https://fonts.googleapis.com/css2?...`, `https://fonts.gstatic.com/...` | 브라우저가 Noto Sans SC를 로드하며 표준 브라우저 연결 정보만 노출 | `intro.html`을 열 때 발생. 백엔드 프록시를 사용하지 않으며 도메인 차단 시 로컬 글꼴로 자동 대체 |
| 애플리케이션 호스트(연결 검사) | `https://www.pixiv.net/` | 백엔드의 Pixiv 연결 검사. Pixiv Cookie를 포함하지 않음 | 초기 설정 안내 또는 수동 검사 시 발생. 백그라운드 heartbeat 없음 |
| `notification` 플러그인 | `https://sywyar.github.io/PixivDownloader-Remote-Content/announcements/index.json`, 인접한 `.sig` 및 `.../announcements/<message-id>/<locale>.html` | 공식 Ed25519 서명, 유효 기간, 증가 순번과 본문 SHA-256 검증. 알 수 없거나 다이제스트가 바뀐 공지만 다국어 제어 HTML로 다운로드하여 로컬 저장. Cookie나 애플리케이션 자격 증명은 보내지 않음 | 시작 후 0~30분 무작위 대기, 이후 6시간마다(±15%) 확인. `ETag`/`Last-Modified` 조건부 요청과 재시도 지연 지원. 호스트 프록시 사용. `notification` 비활성화 또는 제거 시 중지 |

## Pixiv 다운로드, 탐색 및 가져오기

| 소유자 | 대상 주소 | 용도 및 전송 내용 | 발생 조건 및 비활성화 방법 |
| --- | --- | --- | --- |
| 애플리케이션 호스트(공유 조회 및 썸네일) | `https://www.pixiv.net/ajax/user/{id}?lang=zh`; HTTPS `*.pximg.net`, `embed.pixiv.net` | `/api/pixiv/user/{id}/meta`는 요청이 제공한 가져오기 자격 증명 사용. 예약 조회 `/api/pixiv/user/{id}/meta/schedule`는 해당 예약의 자격 증명과 프록시를 사용하며, 연결된 secret은 서버에서만 읽음. `/api/pixiv/thumbnail-proxy`는 해당 이미지 도메인만 접근하며 Cookie와 리디렉션 없이 요청당 최대 100 MiB | 페이지가 해당 로컬 API를 요청할 때 발생. User 소스의 일러스트·소설 예약에서 같은 사용자의 유효한 이름이 저장되어 있으면 재사용함. 새 예약, 사용자 변경 또는 이름 누락 시 이름을 조회하며 실패하면 예약을 저장하지 않음. 관련 미리보기를 중지하고 이러한 예약을 저장하지 않으면 해당 요청을 방지할 수 있음 |
| 애플리케이션 호스트(메타데이터 보완) | `https://www.pixiv.net/ajax/illust/{id}`, `/ajax/novel/{id}` | 등록된 작품 폴더의 이전 `.meta.json`을 먼저 가져오고 로컬 메타데이터로 보완. 여전히 누락된 경우에만 Cookie 없이 해당 API 요청. 요청당 최대 4 MiB. 404는 `data/backfill/unreachable.json`에 기록하며 연령 제한 응답은 자동 재시도 보류 | 데스크톱과 헤드리스 서비스가 준비된 후 백그라운드 자동 실행 또는 데스크톱 도구 / 독립 CLI에서 수동 실행. 저장된 전역 프록시 사용, 도구 페이지에서 이번 작업만 덮어쓰기 가능. 도구 페이지나 서비스 중지로 취소 |
| `pixiv-content` (공개 정보 조회) | `https://www.pixiv.net/ajax/search/artworks/**`, `/ajax/search/illustrations/**`, `/ajax/search/manga/**`, `/ajax/search/novels/**`, `/ajax/illust/**`, `/ajax/user/**`, `/ajax/series/**`, `/ajax/novel/**`, `/ranking.php`, `/ajax/ranking/novel` | 검색어, 작품 유형, 페이지 번호, 날짜 또는 ID를 Pixiv에 보냅니다. 그림과 소설을 검색하고 작가의 작품과 시리즈, 그림과 소설의 랭킹을 조회합니다. 호출자가 Pixiv 인증 정보를 지정할 수 있습니다. | 기본으로 설치됩니다. `/api/pixiv-content/` 아래의 API를 호출하면 호스트의 프록시 설정으로 접속합니다. 플러그인을 비활성화하면 요청이 중지됩니다. |
| `pixiv-content` (콘텐츠 탐색) | `/ajax/illust/{id}/recommend/init`, `/ajax/illusts/comments/roots`, `/ajax/user/{id}/profile/all`, `/ranking.php`, `/rpc/cps.php`, `/ajax/user/self`, `/ajax/user/{id}`, `https://*.pximg.net` | 관련 작품, 최상위 댓글, 작가 시리즈 및 작품 유형별 랭킹을 조회합니다. 태그 추천 검색어는 익명으로 보냅니다. 작가 프로필 이미지는 쿠키 없이 CDN에서 읽습니다. | 해당 API 호출 시 실행합니다. /me는 선택한 계정을 확인한 뒤 프로필을 조회합니다. |
| `pixiv-content` | `/ajax/search/*`, `/ajax/{illust,novel}/{new,discovery}`, `/ajax/{illust,novel}/recommend/*`, `/ajax/{illusts,novels}/comments/{roots,replies}`, `/ajax/top/*`, `/ajax/watch_list/*`, `/ajax/user/{id}/*`, `/ajax/user/{id}/{illustmanga,novels}/tag`, `/ajax/collection/{id}`, `/ranking.php` | 작가의 작품을 태그로 검색합니다. 여러 태그를 지정하면 후보 작품을 여러 번에 나누어 조회할 수 있습니다. 사용자, 태그, 공개 컬렉션을 검색하고 발견 피드, 신작, 추가 추천, 댓글 답글을 조회합니다. 홈 추천, 관심 목록, 북마크 태그에는 동일한 인증 계정을 사용합니다. 북마크 수 필터는 프리미엄 가입 여부도 확인합니다. | 기능 사용 시 요청합니다. 태그 검색어는 익명으로 전송합니다. 공개 컬렉션 표지 링크는 embed.pixiv.net을 가리킬 수 있습니다. |
| `pixiv-content` (개인 콘텐츠) | `https://www.pixiv.net/ajax/user/self`, `/ajax/user/{id}/illusts/bookmarks`, `/ajax/user/{id}/novels/bookmarks`, `/ajax/user/{id}/following`, `/ajax/follow_latest/illust`, `/ajax/follow_latest/novel`, `/ajax/user/{id}/profile/all`, `/ajax/user/{id}/profile/collections`, `/ajax/collection/{id}` | 선택한 Pixiv 쿠키로 로그인된 계정을 확인한 뒤, 같은 쿠키로 북마크(태그 및 공개 여부로 필터링 가능), 팔로우한 작가와 신작, 컬렉션을 조회합니다. 컬렉션에 담긴 작품을 읽기 전에 해당 계정 소유의 컬렉션인지 확인합니다. | `/api/pixiv-content/me/` 아래의 API를 호출할 때만 접속합니다. |
| `pixiv-content` (이미지와 우고이라) | `https://www.pixiv.net/ajax/illust/{id}/pages`, `/ajax/illust/{id}/ugoira_meta`, `/ajax/novel/{id}`, `/ajax/novel/{id}/insert_illusts`, `https://*.pximg.net` | Pixiv에서 작품의 개별 페이지, 우고이라 프레임, 소설 표지 및 본문 삽화 정보를 조회합니다. CDN에서 이미지나 프레임 ZIP을 가져올 때 해당 작품이나 소설 페이지를 `Referer`로 지정하고 Pixiv 쿠키는 보내지 않습니다. 플러그인이 로컬에서 프레임을 APNG로 변환합니다. | 작품 상세 정보를 조회할 때 개별 페이지 정보를 가져올 수 있으며 소설 상세 정보를 읽을 때 본문에 인용된 작품을 확인합니다. CDN에서는 이미지나 우고이라를 요청할 때만 파일을 받아옵니다. |
| `download-workbench` 플러그인 | `https://www.pixiv.net/ajax/illust/**`, `/ajax/user/**`, `/ajax/search/artworks/**`, `/ajax/series/**`, `/ajax/collection/**`, `/ajax/follow_latest/illust`, `/rpc/index.php`, `/ajax/illusts/bookmarks/add` | 일러스트/움짤/작가/시리즈/검색/컬렉션/팔로우 새 작품/커미션 메타데이터 가져오기. 일반 JSON 상한 4 MiB, 팔로우 새 작품의 총 페이지 수를 모르면 최대 1,000페이지 검사. '자동 북마크'를 켜면 다운로드 후 북마크 추가. 필요에 따라 Pixiv Cookie 포함 | 미리보기, 빠른 가져오기, 다운로드, 예약 작업, 북마크 수 필터 추가 조회(한 번에 최대 6개 병렬) 또는 시리즈 소개 추가 조회 시 발생. 플러그인이나 자동 북마크를 끄면 해당 요청 중지 |
| `download-workbench` 일괄 검색 및 검색 예약 | `https://www.pixiv.net/ajax/search/artworks/**`, `/ajax/search/novels/**` | 수동 미리보기는 현재 자격 증명, 검색 예약은 작업 자격 증명과 프록시로 페이지별 작품 수집 | 고정 페이지 검색은 현재 페이지 완료 후 다음 페이지를 요청하며, 실행 한도 도달 또는 현재 페이지에 재시도 대기 작품이 있으면 중단. 다운로드 설정의 페이지 요청 최소 간격은 수동 일괄 가져오기에도 적용되어 양수일 때 간격에 맞춰 미리보기를 요청함. 예약 비활성화로 이후 실행 중지 |
| `novel` 플러그인 | `https://www.pixiv.net/ajax/novel/**`, `/ajax/novel/series/**`, `/ajax/novel/series_content/**`, `/ajax/user/**/novels`, `/ajax/user/**/novels/bookmarks`, `/ajax/search/novels/**`, `/ajax/novels/bookmarks/add` | 소설 본문, 시리즈(응답 상한 1 MiB), 작가 소설, 북마크, 검색 결과와 다운로드 후 자동 북마크. 미리보기 직후 다운로드는 owner와 자격 증명에 연결된 256 KiB의 단기 일회용 티켓으로 검증된 응답 재사용 | 소설 미리보기, 합본, 검색과 예약 작업 시 발생. `novel` 비활성화 시 중지 |
| 애플리케이션 호스트(공유 이미지 전송) | HTTPS `*.pximg.net`. 썸네일에는 `embed.pixiv.net`도 허용 | 원본 이미지, 표지, 썸네일, Ugoira ZIP과 소설 내장 이미지(최대 512개 매핑) 다운로드. Pixiv Referer 포함. 2xx가 아니면 오류 본문을 버퍼링하지 않음 | 작품 다운로드, 표지/썸네일 또는 소설 파일 생성 시 발생 |
| 루트 폴더 사용자 스크립트 | `https://www.pixiv.net/ajax/**`, `*.pximg.net`; 설정한 백엔드 주소(프로그램 기본값은 `http://localhost:6999`. 백엔드에서 설치한 스크립트는 설치 주소를 사용하며 저장된 사용자 설정이 있으면 우선 적용) | Pixiv 페이지에서 브라우저 로그인 상태로 작품 읽기 또는 로컬 다운로드. 백엔드의 다운로드, 대기열, 컬렉션, 소설 상태, `/api/i18n/meta`(3초 제한) 및 도구 모음 세션/Cookie 동기화 API 호출. 소설 티켓 API에는 Pixiv Cookie를 보내지 않음 | Pixiv 페이지에서 스크립트를 조작할 때 브라우저/스크립트 관리자가 직접 연결. 스크립트 비활성화 시 중지 |
| `pixiv-batch-downloader-import` 플러그인 및 스크립트 | 로컬 `/api/pixiv-batch-downloader-import/token`, `/api/pixiv-batch-downloader-import`, `/api/pixiv-batch-downloader-import/history`; 스크립트 업데이트 소스 | 자동 가져오기는 PixivBatchDownloader 다운로드 이벤트의 메타데이터를 재사용하여 경로와 함께 solo 루프백 서비스로 전송. 브라우저와 데스크톱의 기록 가져오기는 로컬 기록과 원본 파일만 검증하며 Pixiv 메타데이터 요청, Cookie 사용, 원본 파일 업로드를 하지 않음. 완료 후 GUI에서 호스트 데이터 보완 시작을 확인할 수 있음 | 자동 가져오기는 다운로드, 기록 가져오기는 사용자 조작으로 시작. 기록 완료만으로 보완을 시작하지 않음. 스크립트/플러그인 비활성화 또는 작업 취소로 해당 가져오기 중지 |

또한 SDK `DownloadTasks.submit` 또는 관리자 `POST /api/download/tasks`로 작업을 제출하면 해당 플러그인이 메타데이터와 미디어를 가져옵니다. 작업 화면이 보이는 동안 동일 출처 `GET /api/download/tasks`를 2초마다 폴링하며 종료 상태는 5분간 유지합니다.

여러 Cookie는 잘못된 자격 증명 또는 상위 서버의 HTTP 401/429에 대해서만 선택 순서대로 시도합니다. 한 요청에서 각 후보는 최대 한 번 사용합니다. 429가 발생하면 계정별로 최소 30초 동안 기다리며 더 긴 Retry-After를 따릅니다. 한 메타데이터 요청의 후보들은 60초, 한 미디어 요청은 600초의 기한을 공유합니다. 공개 작품 읽기와 사용자 이름 조회는 계정을 바꿀 수 있지만 비공개 소스는 우선 계정의 후보만 사용합니다. 북마크 쓰기는 전환하거나 재전송하지 않습니다. 403, 404, 인증 확인 요구, 네트워크 오류, 5xx, 로컬 제한은 전환을 유발하지 않습니다. 취소, 플러그인 중지, 위험 보호가 우선합니다. 기존 프록시를 사용하며 폴링이나 외부 서비스를 추가하지 않고 자격 증명이 포함된 요청은 리디렉션을 따르지 않습니다.

## 서드파티 및 선택적 기능 플러그인

### `douyin` 플러그인(필요에 따라 설치하는 서드파티)

기본 배포 패키지에는 포함되지 않습니다. 수동 설치하고 활성화한 후 Douyin 작업을 실행할 때만 접근합니다.

- `https://www.douyin.com/aweme/v1/web/**`: 사용자 작품, 좋아요, 모음, 검색, 음악, 컬렉션, 계정과 작품 상세 정보를 가져옵니다. 사용자가 설정한 Douyin Cookie, Cookie에서 추출한 UIFID와 로컬에서 계산한 `x-secsdk-web-signature`를 포함합니다.
- HTTPS `*.douyin.com`, `*.iesdouyin.com`(`v.douyin.com` 등): 제한된 리디렉션으로 단축 링크를 해석합니다.
- HTTPS `*.douyinvod.com`, `*.douyinpic.com`, `*.douyinstatic.com`, `*.amemv.com`, `*.byteimg.com`, `*.bytedance.com`, `*.bytecdn.cn`, `*.pstatp.com`, `*.snssdk.com`: 동영상, 이미지 모음, 표지와 라이브 사진을 다운로드합니다.

경로는 '작업별 프록시 → 소스 기본 경로 → 호스트 전역 프록시' 순서로 선택하며 작업 중지나 플러그인 비활성화 시 요청을 중지합니다.

### `ai` 및 `translation` 플러그인

AI 플러그인은 OpenAI 호환 프로토콜을 사용합니다. 연결 테스트, 소설 번역과 다중 화자 분석은 선택한 기본 주소의 `/chat/completions`에 텍스트, 프롬프트, 모델 이름과 API Key를 보냅니다. 소설 번역에는 최대 1,000개의 용어 매핑 항목을 포함합니다. 다른 플러그인이 AI 플러그인으로 이미지를 인식할 때는 선택한 이미지도 같은 주소로 보냅니다. '이미지 입력 테스트'는 프로그램이 생성한 작은 두 색 이미지만 보냅니다. 데스크톱 설정에서 모델 목록 가져오기를 누르면 초안 기본 주소의 `/models`에 GET을 보냅니다. 먼저 익명으로 요청하고 401/403을 받았으며 키가 입력되어 있으면 Bearer 키로 한 번 재시도합니다. `https://api.anthropic.com/v1`은 [Anthropic 프로토콜](https://platform.claude.com/docs/en/api/models/list)에 따라 `anthropic-version`, `x-api-key`와 `after_id` 페이지 처리를 사용합니다. 모든 요청은 Cookie를 저장하거나 리디렉션을 따르지 않습니다.

| AI 프리셋 | 기본 주소 | AI 프리셋 | 기본 주소 |
| --- | --- | --- | --- |
| OpenAI | `https://api.openai.com/v1` | Zhipu | `https://open.bigmodel.cn/api/paas/v4` |
| Anthropic 호환 | `https://api.anthropic.com/v1` | Moonshot | `https://api.moonshot.cn/v1` |
| Gemini 호환 | `https://generativelanguage.googleapis.com/v1beta/openai` | Doubao / Volcengine Ark | `https://ark.cn-beijing.volces.com/api/v3` |
| xAI | `https://api.x.ai/v1` | Tencent Hunyuan / TokenHub | `https://tokenhub.tencentmaas.com/v1` |
| Mistral | `https://api.mistral.ai/v1` | Baidu Qianfan / ERNIE | `https://qianfan.baidubce.com/v2` |
| Groq | `https://api.groq.com/openai/v1` | iFLYTEK Spark | `https://spark-api-open.xf-yun.com/v1` |
| DeepSeek | `https://api.deepseek.com` | MiniMax | `https://api.minimax.cn/v1` |
| Alibaba Cloud Model Studio / Qwen | `https://dashscope.aliyuncs.com/compatible-mode/v1` | OpenRouter / SiliconFlow | `https://openrouter.ai/api/v1`, `https://api.siliconflow.cn/v1` |
| Ollama(로컬) | `http://localhost:11434/v1` | LM Studio(로컬) | `http://localhost:1234/v1` |

`translation`은 수동·자동 번역 시 선택한 엔진을 호출합니다. AI는 위 설정을 재사용합니다. Youdao는 단일 텍스트를 `https://openapi.youdao.com/api`, 배치를 `https://openapi.youdao.com/v2/api`로 보내며 텍스트·앱 ID·로컬에서 계산한 v3 서명을 전송합니다. 앱 비밀 키는 직접 보내지 않습니다. LibreTranslate는 관리자가 설정한 `{libretranslate-url}/translate`로 텍스트 또는 배열과 선택적 `api_key`를 JSON으로 전송합니다. 엔진별 `translation.<engine>.use-proxy`와 `read-timeout-seconds`를 설정합니다(기본값: 프록시 꺼짐, 읽기 120초). 연결 제한 시간은 30초입니다. 문자·배치·동시 요청·간격·재시도 설정은 [소설과 낭독](/ko/novel)을 참조하세요. 응답 읽기는 1 MiB와 실제 배치 입력 코드 포인트 수 × 16바이트 중 큰 값으로 제한하며 최대 16,000,000바이트입니다. 초과 응답은 거부합니다. 명시적인 호출 제한만 유한 횟수로 재시도하고 시간 초과 등은 자동 재전송하지 않습니다.

LibreTranslate를 선택한 상태에서 번역 대화상자를 열거나 언어를 다시 불러오면 `translation` 플러그인이 설정한 서비스의 `/languages`에 GET 요청을 보내 대상 언어를 가져옵니다. 본문이나 API 키는 보내지 않으며 위의 프록시, 시간 제한 및 1 MiB 응답 제한을 사용합니다. 대화상자를 열지 않거나 다른 엔진을 선택하면 이 조회를 하지 않습니다. Youdao는 포함된 공식 언어 표를 사용하며 추가 요청을 하지 않습니다.

수동 번역, 시리즈 번역 및 다운로드 후 자동 번역 시 `translation` 플러그인은 선택한 제목, 설명 또는 본문 구간과 대상 언어를 지정한 서비스로 보냅니다. 아래 클라우드 서비스는 선택한 경우에만 사용합니다. 기본 연결은 직접 연결이며 설정에서 엔진별로 프록시를 켤 수 있습니다. 엔진을 바꾸면 새 작업은 새 서비스로 전송합니다. 키와 토큰은 HTTPS로 전송합니다. 서명 방식에서는 액세스 ID와 서명을 보내며 비밀 키는 로컬에 보관합니다.

| 서비스 | HTTPS 대상 | 인증 방식 |
| --- | --- | --- |
| DeepL | `api-free.deepl.com/v2/translate`, `api.deepl.com/v2/translate` | `DeepL-Auth-Key` |
| Google 번역 | `translation.googleapis.com/language/translate/v2` | `X-Goog-Api-Key` |
| Microsoft Azure Translator | `api.cognitive.microsofttranslator.com/translate` | `Ocp-Apim-Subscription-Key, Ocp-Apim-Subscription-Region` |
| 바이두 번역 | `fanyi-api.baidu.com/api/trans/vip/translate` | `appid / MD5` |
| Tencent Cloud TMT | `tmt.tencentcloudapi.com/` | `TC3-HMAC-SHA256` |
| Volcengine 번역 | `translate.volcengineapi.com/?Action=TranslateText&Version=2020-06-01` | `HMAC-SHA256` |
| 차이윈 번역 | `api.interpreter.caiyunai.com/v1/translator` | `X-Authorization` |
| NiuTrans | `api.niutrans.com/NiuTransServer/translation` | `apikey` |
| Alibaba Cloud 기계 번역 | `mt.aliyuncs.com/` | `ACS3-HMAC-SHA256` |

DeepL은 번역 창에서 대상 언어를 불러오거나 새로 고칠 때 같은 호스트의 `/v3/languages?resource=translate_text`에도 키를 보냅니다. 아래의 다른 서비스는 내장 언어 목록을 사용합니다.

### `tts`, `push` 및 `mail` 플러그인

| 플러그인 | 서비스 / 채널 | 기본 대상 주소 |
| --- | --- | --- |
| `tts` | 브라우저 엔진 | 브라우저가 시스템 / 브라우저 Web Speech API 직접 호출. 백엔드를 거치지 않음 |
| `tts` | Edge TTS 및 버전 탐색 | `wss://speech.platform.bing.com/consumer/speech/synthesize/readaloud/edge/v1`, 동일 호스트 `/voices/list`; 핸드셰이크 403으로 버전 갱신 시 `https://edgeupdates.microsoft.com/api/products?view=enterprise` 요청 |
| `tts` | 클라우드 및 자체 호스팅 TTS | Xiaomi MiMo `https://api.xiaomimimo.com/v1/chat/completions`; Fish Audio `https://api.fish.audio/v1/tts`; MiniMax `https://api.minimax.io/v1/t2a_v2`(중국 내 `https://api.minimaxi.chat/v1/t2a_v2`); ElevenLabs `https://api.elevenlabs.io/v1/text-to-speech/{voice_id}`; Alibaba Cloud Model Studio `https://dashscope.aliyuncs.com/api/v1/services/aigc/multimodal-generation/generation`(국제 리전 `dashscope-intl.aliyuncs.com`) 및 반환된 임시 오디오 URL; Doubao `https://openspeech.bytedance.com/api/v1/tts`; VoxCPM / CosyVoice `{base-url}/audio/speech`(VoxCPM은 `/models`도 조회) |
| `push` | 푸시 채널 | Bark `https://api.day.app/push`(자체 호스팅으로 변경 가능); DingTalk `https://oapi.dingtalk.com/robot/send`; Feishu `https://open.feishu.cn/open-apis/bot/v2/hook/{key}`; WeCom `https://qyapi.weixin.qq.com/cgi-bin/webhook/send`; Telegram `https://api.telegram.org/bot{token}/sendMessage`; PushPlus `https://www.pushplus.plus/send`; ServerChan Turbo `https://sctapi.ftqq.com/{key}.send`; ServerChan³ `https://{uid}.push.ft07.com/send/{key}.send`; 사용자 정의 Webhook URL |
| `mail` | SMTP 프리셋 및 사용자 정의 | NetEase `smtp.163.com:465` / `126.com` / `yeah.net` / `qiye.163.com`; Tencent `smtp.qq.com:465` / `exmail.qq.com:465`; Sina `smtp.sina.com:465`; Gmail `smtp.gmail.com:587`; Outlook `smtp-mail.outlook.com:587`; Microsoft 365 `smtp.office365.com:587`; iCloud `smtp.mail.me.com:587`; Yahoo `smtp.mail.yahoo.com:465`; Alibaba 기업 이메일 `smtp.qiye.aliyun.com:465`; 또는 사용자 정의 SMTP + 선택적 SOCKS 프록시 |

자격 증명을 포함하는 TTS와 Push HTTP 요청은 Cookie를 저장하거나 리디렉션을 따르지 않습니다. 해당 플러그인이나 채널을 끄거나 자격 증명을 비우면 연결을 중지합니다.

### 플러그인 마켓, FFmpeg, 데이터베이스, 페이지 편집기 및 CAPTCHA

- **플러그인 마켓 및 취소 검사**:
  - 공식 저장소는 `https://raw.githubusercontent.com/Sywyar/PixivDownloader-plugins/master/manifest.json`(nightly는 `nightly-manifest.json`), 필요에 따른 기록 조각 `history/<pluginId>-<sha256>.json`, 버전 Release의 마켓 문서/스크린샷 첨부 파일과 플러그인 패키지 URL을 읽습니다.
  - 커뮤니티 저장소는 `https://raw.githubusercontent.com/Sywyar/PixivDownloader-community-plugins/master/generated/current.json`, 세대 폴더 조각, 취소 목록, 검토 기록과 서명된 Release 자산을 읽습니다.
  - 사용자 정의 저장소는 관리자가 가져온 `repository.json`(최대 64 KiB)과 그 안에서 선언한 `manifest-v1` / `paged-v2` 엔드포인트, `revocations.json`, `repository-update.json`을 읽습니다.
  - 설치된 플러그인의 업데이트 확인 결과는 5분간 캐시하며 일부 실패 시 30초입니다. 호환되는 이전 버전 대체 조회는 플러그인당 최대 10페이지이며 10초의 공유 시간 예산을 사용합니다. `plugin-catalog.enabled`나 해당 저장소 스위치를 끄면 비활성화됩니다.
- **FFmpeg 자동 설치**: 데스크톱 상태 페이지에서 다운로드하거나 Windows 설치 프로그램에서 FFmpeg 작업을 선택하면 `https://github.com/Sywyar/PixivDownloader-Remote-Content/releases/download/ffmpeg-stable/ffmpeg-release.json`, `.sig`와 해당 플랫폼의 `ffmpeg-*.zip`을 요청합니다. 공식 Ed25519 서명, 크기와 SHA-256을 검증한 후 압축을 풉니다. 데스크톱은 호스트 프록시를 사용하며 Windows 설치 프로그램은 현재 사용자의 시스템 HTTP/HTTPS 프록시를 우선 사용합니다.
- **사용자 스크립트 업데이트**: 저장소에서 설치한 개별 스크립트는 Tampermonkey가 `https://raw.githubusercontent.com/Sywyar/PixivDownloader/master/*.user.js`에 접근합니다. 백엔드에서 설치한 스크립트는 해당 백엔드의 `/api/scripts/*.user.js`를 가리킵니다.
- 관리자가 활성 플러그인의 설문을 열면 브라우저가 해당 플러그인에 설정된 HTTPS 서비스에 연결할 수 있습니다. PostHog 어댑터는 연결 주소가 플러그인의 허용 목록에 있는지 확인합니다.
- **PostgreSQL 데이터베이스 플러그인**: JDBC로 관리자가 설정한 `database.jdbc-url`에 연결합니다. 기본 포트는 5432이며 연결 사전 검사 시간 제한은 10초입니다. 데이터베이스 인증 정보, 업무 데이터와 전용 DB 데이터를 보내며 대상 서버에 직접 연결하고 HTTP 프록시를 거치지 않습니다. [설정 참조](/ko/configuration#주-데이터베이스-및-엔진-전환)를 참고하세요.
- **고정 외부 공인 대상이 없는 플러그인**: `gallery`, `gallery-tools`, `gui-compose`, `gui-swing`, `page-editor` 자체는 현재 인스턴스의 동일 출처 API만 사용하며 고정된 외부 공인 요청을 보내지 않습니다. `page-editor`는 로컬 GrapesJS와 CodeMirror를 내장하고 CDN과 원격 측정을 끕니다.
- **`captcha` 작업 CAPTCHA 플러그인**:
  - **ALTCHA(SHA-256 / PBKDF2), 문자 CAPTCHA(Hutool), 슬라이더 퍼즐(Tianai)**: 현재 인스턴스와 브라우저 로컬에서 모두 처리하며 외부 서비스에 접근하지 않습니다.
  - **Cloudflare Turnstile**: 연결하고 게시한 후 브라우저가 `https://challenges.cloudflare.com/turnstile/v0/api.js`와 iframe을 로드합니다. 제출 시 서버는 관리되는 HTTP로 `/turnstile/v0/siteverify`에 비밀 키와 티켓을 보냅니다. 애플리케이션 프록시를 상속하고 리디렉션과 Cookie는 금지합니다.
  - **Google reCAPTCHA v2**: 연결하고 게시한 후 브라우저가 `https://www.google.com/recaptcha/api.js?render=explicit` 및 `www.gstatic.com`, `recaptcha.google.com`을 로드합니다. 제출 시 서버는 관리되는 HTTP로 `https://www.google.com/recaptcha/api/siteverify`에 비밀 키와 티켓을 보냅니다. 컴포넌트를 제거하고 페이지를 다시 게시하면 외부 요청이 중지됩니다.

## 개발, 빌드 및 배포 과정의 네트워크 접근

다음 요청은 개발자나 CI가 소스 빌드, 의존성 해석, 테스트, 패키징, 서명, 배포 또는 커뮤니티 제출 도구를 실행할 때만 발생합니다. **설치된 클라이언트의 런타임은 이 요청을 보내지 않습니다.**

| 개발 단계 | 접근 대상 및 용도 |
| --- | --- |
| JDK 및 컨테이너 실행 환경 | CI의 `actions/setup-java`는 `api.adoptium.net`을 조회하고 GitHub Releases / CDN에서 Temurin 25 JDK, 체크섬, 서명을 다운로드(ProGuard 작업은 `jdk+jmods`로 동일 버전 JMOD도 다운로드. 요청에는 버전과 플랫폼 식별자만 포함되며 job 토큰을 쓸 수 있으나 앱 데이터는 보내지 않음). Docker 빌드와 SDK 프로젝트 `Plugin candidate` 워크플로는 Docker Hub registry / CDN에서 `eclipse-temurin:25-jre` 또는 다이제스트 고정 Temurin 25 JDK 이미지를 가져옴(runner / Docker 프록시 설정을 따르며 workflow나 `Dockerfile`로 소스 변경 가능. 일반 클라이언트 실행 시 발생하지 않음) |
| Maven / Gradle / sbt 및 npm 의존성 해석 | Maven Wrapper와 Java 모듈은 설정된 Maven 저장소/미러(기본 `https://repo.maven.apache.org/maven2`, `https://repo1.maven.org/maven2`, `https://plugins.gradle.org`)에서 빌드 도구와 의존성(`maven-toolchains-plugin`, Tink, PostgreSQL/SQLite/H2 JDBC, Hutool/Tianai/ALTCHA, Cupertino, WebP/JSON Schema/JCS, sbt-launch 등. Toolchains와 Compose는 로컬에 설치된 JDK 25만 사용하며 JDK를 자동 다운로드하지 않음)을 다운로드. 프런트엔드 검사와 플러그인 리소스 빌드는 잠금 파일의 npm 소스(현재 `https://registry.npmmirror.com`, Web 리소스 유지 시 간혹 `https://registry.npmjs.org`)에서 다운로드 |
| AOT 개발 준비 | `AOT Prepare`를 명시적으로 실행하면 위 Maven / Gradle 빌드와 유지관리자 리소스 생성이 호출됨(Maven 저장소, 미러, 프록시 및 오프라인 `-o` 설정을 따르며 의존성 좌표만 보내고 인스턴스 설정이나 사용자 데이터는 업로드하지 않음. 캐시 학습 자체는 로컬 격리 디렉터리에서 수행되며 기존 산출물의 CI 검증은 다시 빌드하지 않음) |
| 브라우저 및 데이터베이스 통합 검증 | Playwright 브라우저 설치는 `cdn.playwright.dev` / `playwright.download.prss.microsoft.com`에서 Chromium 다운로드. `page-editor-acceptance.mjs` CAPTCHA 검증을 명시적으로 실행하면 공식 공개 테스트 키로 Cloudflare Turnstile과 Google reCAPTCHA 테스트 엔드포인트 접근. PostgreSQL 컨테이너 검증은 Docker `postgres:17`을 가져오고 `PIXIV_TEST_POSTGRES_URL`의 격리 DB에만 연결 |
| 기여자 목록 | Maven이 앱 리소스를 빌드할 때 생성 스크립트는 저장소 이름과 현재 Git 기록에서 고른 커밋 SHA를 `api.github.com/graphql`에 보내 작성자와 공동 작성자를 조회합니다. `/repos/Sywyar/PixivDownloader`와 `/user/{id}`에서 저장소 소유자와 계정 정보를 조회하고, GitHub이 반환한 아바타를 `avatars.githubusercontent.com`에서 다운로드합니다. `GITHUB_TOKEN` 또는 `GH_TOKEN`은 API에만 전송합니다. 환경 또는 시스템의 HTTP(S) 프록시를 사용하며 요청당 제한 시간은 30초입니다. Maven `-o`를 사용하거나 토큰이 없으면 조회를 건너뜁니다. |
| 라이선스 및 로컬 패키징 스크립트 | 라이선스 유지 스크립트는 필요에 따라 `spdx/license-list-data` 조회. `package-local.ps1`은 오프라인 패키지 빌드 시 `ffmpeg-stable` 자산 다운로드 및 서명 검증. `package-installer-with-plugins.ps1 -PluginSource Catalog`는 공식 플러그인 저장소에서 서명 매니페스트와 패키지 다운로드 |
| CI 의존성 캐시 및 검증 파일 전송 | `actions/cache`와 `gradle/actions/setup-gradle`은 runner의 GitHub Actions 캐시 서비스를 통해 Maven/Gradle 의존성과 입력이 일치하는 Compose 컴파일·ProGuard 출력을 읽고 씀(주 브랜치 빌드 설정, SDK/Compose 소스 또는 ProGuard 규칙 변경 시 Linux/Windows에서 캐시 예열. 실제 Gradle 실행 작업만 Gradle 캐시를 초기화하고 공식 Wrapper 체크섬 서비스에 접근하며 Build Scan이나 의존성 그래프는 업로드하지 않음). SDK 빌드 작업은 고정 입력을 Actions artifact 서비스에 업로드하고 같은 실행의 후속 검증 작업이 artifact ID로 받아 SHA-256을 검증 |
| SDK 검증, 배포 및 저장소 간 Pages 빌드 | `sdk-legacy-plugin.mjs`는 고정된 `gui-swing-v1.0.2`를 받아 SDK 2.x가 SDK 1.x 플러그인을 로드 전에 거부하는지 검증. 주 저장소는 범용 SDK 소비자만 검증. 독립 저장소 `Sywyar/PixivDownloader-Plugin-Douyin`의 `Host compatibility` CI는 고정된 호스트 커밋을 가져오고 Maven 저장소에서 의존성을 받아 호환성 검증(읽기 전용 권한, 사용자 자격 증명 전송이나 플러그인 배포 없음. workflow 비활성화 또는 `HOST_REVISION` 갱신 가능). SDK 배포 워크플로는 Sonatype Central Portal에 SDK Maven 좌표 5개를 배포하고 `Sywyar/PixivDownloader-Plugin-SDK`에 서명된 Release와 Javadoc GitHub Pages 생성. SDK 프로젝트에서 `sdk-prepare` / `sdk-run` 최초 실행 시 고정 실행 패키지를 `~/.cache/pixivdownloader-sdk/`에 다운로드·캐시 |
| 주 저장소 CI, Gate Checks, Release 및 공지 재서명 | GitHub Actions가 Quality Gate, 배포 패키지 E2E, 서명된 플러그인 배포와 `Gate Checks` 실행. GitHub API와 App token으로 열린 PR에 필수 검사 발급. `PixivDownloader-Remote-Content`의 예약 워크플로는 `announcements/index.json.sig`를 검사·재서명하고 Pages 배포 실행 |
| 온라인 문서 배포 | `docs-v*` 태그를 푸시하면 GitHub 호스팅 러너가 `github.com`에서 태그가 가리키는 문서 커밋을 체크아웃합니다. 해당 커밋이 `gh-pages` 이력에 포함되는지 확인한 뒤 정적 사이트를 GitHub Actions 아티팩트 서비스에 업로드합니다. 워크플로는 `GITHUB_TOKEN`과 작업의 OIDC 토큰으로 `api.github.com/repos/Sywyar/PixivDownloader/pages/deployments`에 배포를 요청합니다. 아티팩트 서비스 주소는 GitHub가 제공하고 네트워크 연결은 호스팅 러너가 관리합니다. 관리자는 `Deploy documentation` 워크플로를 비활성화해 배포를 중지할 수 있습니다. |
| 공식 플러그인 다운로드 통계 및 릴리스 이월 | `publish-plugins.yml`은 기본 매일 18:33 UTC에 전체 Quality Gate 통과 후 `release` Environment의 저장소 간 토큰으로 `api.github.com/repos/Sywyar/PixivDownloader-plugins/releases`를 100개씩 읽어 안정판 각 버전과 현재 nightly 첨부 파일 다운로드 수를 집계하고 Git HTTPS로 `master`에 서명된 목록을 커밋(개인 키는 runner에 유지되며 `schedule` 제거로 일일 갱신 중지 가능. 배포 스크립트는 첨부 파일 교체 전에 `releases/{release_id}`로 누적 값과 첨부 파일 ID를 Release 본문에 기록해 재시도 시 중복 집계를 방지) |
| 커뮤니티 플러그인 제출 마법사, 격리 빌드 및 검토 배포 | 제출 진입점 `irm https://raw.githubusercontent.com/Sywyar/PixivDownloader-community-plugins/master/tools/submit.ps1 \| iex`는 서명된 `submission-channel.json`과 고정 커밋 도구를 다운로드. `no_proxy` → `https_proxy` / `all_proxy` → Windows 시스템 프록시 순서로 네트워크 해석. 파일당 60초, 최대 3회 시도. GitHub CLI / Git으로 커뮤니티 저장소와 제출자 fork 접근, 후보 Release 자산 및 문서 이미지 업로드. 커뮤니티 CI는 제어되는 Squid 프록시 컨테이너에서 승인된 Maven / Gradle 소스의 의존성만 미리 받고, 네트워크가 끊긴 컨테이너에서 플러그인을 재빌드. GitHub Actions OIDC / Sigstore(`fulcio.sigstore.dev`, `rekor.sigstore.dev`, `tuf-repo.github.com`)로 아카이브 증명을 생성하고 검토 병합 및 취소 목록 재서명 수행 |
| 커뮤니티 취소 목록의 정기 재서명 | `Renew community revocations`는 기본적으로 일정에 따라 실행됩니다. 갱신 PR을 만들거나 열려 있는 PR을 재사용하면 GitHub 호스팅 러너가 GitHub CLI와 작업의 `GITHUB_TOKEN`을 사용해 `master` 참조, PR 번호, 전체 head SHA를 `api.github.com/repos/Sywyar/PixivDownloader-community-plugins/actions/workflows/community-status.yml/dispatches`로 보내 보호된 서명 및 병합을 시작합니다. 유지보수 담당자는 Actions에서 갱신 워크플로를 비활성화해 정기 호출을 중지할 수 있습니다 |
