# 서드파티 플러그인 SDK

서드파티 플러그인은 SDK 개발 패키지의 독립 프로젝트 템플릿에서 시작합니다. JDK 25, Node.js 및 패키지에 포함된 빌드 도구와 실행 매니페스트만 있으면 되며 주 저장소를 복제할 필요가 없습니다.

SDK 2.x는 JDK 25, Spring Framework 7, Servlet 6.1, Jackson 3를 기반으로 하며 Spring Boot 4 호스트에 대응합니다. SDK 1.x 플러그인은 설치 및 시작 검사에서 즉시 거부됩니다.

- **SDK 1.x에서 2.x로 이전할 때의 주요 변경 사항**(`plugin.requires`만 바꿔서는 로드할 수 없으며 새 계약에 맞게 수정한 뒤 다시 컴파일해야 함):
  - **자식 컨텍스트 및 설명자**: `PixivPluginProvider`는 `featurePlugin()`만 유지하며, Spring 자식 컨텍스트 `@Bean` 설정 클래스는 `plugin.properties`의 `pixiv.configuration-classes`로 선언합니다.
  - **데이터베이스 및 UI 계약**: `PluginDataSource`를 방언 독립적인 `PluginDatabase`로, SQL 문자열을 `TableSpec.check`의 중립 표현식으로, `DesktopUiHost.resolveDatabasePath`를 데이터베이스 대상 계약으로 교체합니다. 리소스 bundle에는 `LocaleBundlePolicy`를 명시해야 합니다.
  - **자격 증명 및 예약 작업 뷰**: 취득 자격 증명 헤더는 `X-Acquisition-Credential`로 통일되었으며, 예약 작업 자격 증명 연결/해제는 공통 `POST` / `DELETE /api/schedule/tasks/{id}/credential`을 사용합니다(활성화 토큰과 권한 요구 사항 충족 필요). `ScheduleTaskView`에서 `type`, `lastStatus`, `lastMessage`, `runStartedTime`, `pendingRetryArmed`가 제거되고 `sourceType`, `runState`, `lastOutcome`, `suspendReason`/`suspendCode`, `outcomeCode`/`outcomeMessage`, `lastRunTime`을 사용합니다.
  - **Jackson 3 및 Spring 7**: Jackson 데이터 바인딩 클래스는 `tools.jackson.*`로 이동했으며(어노테이션은 `com.fasterxml.jackson.annotation` 유지), Spring `HttpHeaders`의 `Map` 뷰가 필요할 때는 `asMultiValueMap()`을 호출합니다.

| 개발 작업 | 관련 절 |
| --- | --- |
| 첫 플러그인 생성 및 로컬 디버깅 | [템플릿으로 시작](#템플릿으로-시작) · [로컬 개발](#로컬-개발) |
| 새 다운로드 작품 유형 또는 독립 갤러리 추가 | [새 다운로드 유형 추가 전체 흐름](#새-다운로드-유형-추가-전체-흐름) · [플러그인 자체 갤러리 추가](#플러그인-자체-갤러리-추가) |
| 설정, 암호화된 자격 증명, 파일과 전용 데이터베이스 관리 | [설정, 자격 증명 및 파일](#설정-자격-증명-및-파일) · [GUI에 의존하지 않는 자격 증명 및 일반 작업 검증](#gui에-의존하지-않는-자격-증명-및-일반-작업-검증) |
| 플러그인 간 서비스 계약 또는 페이지 편집기 컴포넌트 선언 | [독립 서비스 계약 및 조합](#독립-서비스-계약-및-조합) · [멀티모달 모델 호출](#멀티모달-모델-호출) · [일반 슬롯 및 페이지 컴포넌트](#일반-슬롯-및-페이지-컴포넌트) |
| SDK 업그레이드, 커뮤니티 마켓 제출 또는 자체 저장소 배포 | [외부 프로젝트 유지 관리 및 SDK 업그레이드](#외부-프로젝트-유지-관리-및-sdk-업그레이드) · [마켓 자료 제출](#마켓-자료-제출) · [서명 및 배포](#서명-및-배포) |

아래 `SDK_VERSION`, 패키지 이름, 플러그인 ID, 경로, SHA-256과 서명은 모두 자리표시자이므로 실제 값으로 바꾸세요. 코드 조각은 해당 템플릿의 문맥에 넣고 import와 업무 구현을 보완해야 합니다. 인터페이스 지원 여부는 선택한 [SDK Release](https://github.com/Sywyar/PixivDownloader-Plugin-SDK/releases)와 [버전별 Javadoc](https://sywyar.github.io/PixivDownloader-Plugin-SDK/)을 기준으로 합니다.

참고 소스: [플러그인 템플릿](https://github.com/Sywyar/PixivDownloader/tree/master/plugin-templates) · [SDK Info](https://github.com/Sywyar/PixivDownloader/tree/master/pixivdownload-sdk-info) · [Plugin API](https://github.com/Sywyar/PixivDownloader/tree/master/pixivdownload-plugin-api) · [Core API](https://github.com/Sywyar/PixivDownloader/tree/master/pixivdownload-core-api) · [서명 도구](https://github.com/Sywyar/PixivDownloader/tree/master/pixivdownload-plugin-signature) · [Douyin 전체 예제 플러그인](https://github.com/Sywyar/PixivDownloader-Plugin-Douyin). Douyin은 다운로드, 설정, 프록시, 대기열, 예약 작업, 전용 DB와 독립 갤러리를 보여 주지만 공식 배포 모음에는 포함되지 않습니다. 새 프로젝트는 `plugin-templates`에서 시작하세요.

## 플러그인 라이선스 및 배포 채널

PixivDownloader와 공식 플러그인은 [AGPL-3.0](https://github.com/Sywyar/PixivDownloader/blob/master/LICENSE)을 사용하며 [플러그인 링크 예외](https://github.com/Sywyar/PixivDownloader/blob/master/PLUGIN-LINKING-EXCEPTION.txt)가 동봉된 버전에는 추가 허가를 제공합니다. 공개 SDK / API만으로 개발하고 예외 조건을 충족하는 독립 서드파티 플러그인은 MIT 등의 라이선스를 선택할 수 있습니다. 프로젝트 템플릿을 복사하거나 수정할 때는 원본 저작권 고지와 예외 텍스트를 보존해야 합니다. 호스트, SDK와 공식 플러그인에는 계속 AGPL-3.0이 적용됩니다.

[공식 커뮤니티 플러그인 저장소](https://github.com/Sywyar/PixivDownloader-community-plugins)는 오픈 소스 플러그인만 등록합니다. 완전한 GitHub 소스와 오픈 소스 라이선스 공개, 재현 가능한 빌드와 수동 심사 통과가 필요합니다.

## 작품 저장소 엔진

완전 신뢰 플러그인은 자식 컨텍스트에 `WorkStorageProvider` 빈 하나를 등록할 수 있습니다. `memory://example-store/library`는 스킴, 공급자 플러그인 ID, 플러그인 내 저장 위치를 지정합니다. 객체 키는 엔진이 해석합니다. 배포판은 기존 `file:/` 위치에 `storage-filesystem`을 연결하고 데이터베이스에 등록된 경로를 사용합니다.

기능 플러그인의 진입 클래스에 `@WorkStorageProvider.Protocol("memory")`를 지정하면 백엔드가 중지된 상태에서도 설정에 표시됩니다. 프로토콜은 엔진의 `scheme()`과 일치해야 합니다. 필드와 섹션을 `GuiConfigGroups.WORK_STORAGE`에 넣으세요. 사용자가 **설정 → 저장소**에서 해당 플러그인을 선택하면 설정 항목이 표시됩니다.

작품 이전에는 `stat`, `read`, `publish`를 사용합니다. 대상은 새 객체만 만드는 쓰기를 지원해야 하며, `commit` 시점에 새 객체를 검증할 수 있거나 이번 게시에서 다시 읽어 확인한 SHA-256을 제공해야 합니다. `removeVerified(ref, sha256)`는 다이제스트를 확인한 뒤 지정된 원본 객체를 삭제합니다. 이미 없는 객체는 재시도 시 성공으로 처리하고 내용이 바뀌면 삭제를 거부해야 합니다. 실제 삭제는 호스트가 호출한 `removeVerified` 안에서 완료해야 합니다. `publish`가 삭제를 미루는 경우 `removeVerified`를 구현하세요. 정리를 완료할 수 없으면 정해진 사유를 담은 `IOException`을 던지세요. 호스트는 대상을 다시 검증한 뒤 재시도합니다. 데스크톱 플러그인은 `DesktopUiHost.workStorageMigration()`을 통해 미리보기, 시작, 상태 조회 및 취소를 지원할 수 있습니다.

참조를 전환하기 전에 호스트는 `isMigrationSourceCurrent(ref, expected, sha256)`를 호출합니다. 기본 구현은 `stat`이 반환한 버전과 크기를 비교합니다. 소유자나 콘텐츠 다이제스트를 기록하는 엔진은 현재 객체와 복사한 내용이 그 기록과 일치하는지도 이 메서드에서 확인합니다. `false`를 반환하면 해당 작품의 이전을 중단하고 원본 참조를 유지합니다.

다운로드 중에 스토리지 제공자는 `WorkUploadProgress.CURRENT`로 업로드한 바이트 수를 알릴 수 있습니다. 현재 스레드에 추적기가 바인딩되어 있으면 배치마다 `schedule(bytes)`를 한 번 호출하고, 스토리지가 수신을 확인한 바이트만 `acknowledge(bytes)`로 더합니다. 재시도 시 같은 바이트를 중복 집계하지 않으며 로컬 쓰기와 버킷 내부 복사는 제외합니다. `beginPublication(observer)`로 집계된 수치를 받아 현재 업로드 단계와 측정값을 다운로드 진행 수신기에 전달합니다. 전송이 끝나면 최종 경로에 게시하는 단계가 이어집니다.

다운로드 단계는 `DownloadStepProgress.CURRENT`가 바인딩되어 있을 때 진행 상황을 보고할 수 있습니다. 플러그인의 i18n 네임스페이스, 표시 이름 키, 단위, 처리량과 총량을 전달합니다. 단위는 `COUNT`, `BYTES`, `MILLISECONDS` 중 하나입니다. 총량을 모르면 `0`을 지정합니다. 내부 단계가 끝나면 수신기에 `null`을 보내 바깥 단계로 표시를 되돌립니다. 워크벤치와 일괄 다운로드 사용자 스크립트는 상태 응답의 `stepProgress`에서 번역된 이름과 수치를 읽습니다. `overallPercent`는 작품 전체의 진행률입니다. 별도 작업 스레드를 사용할 때는 시작 전에 수신기를 확보하고 스레드가 끝나기 전에 단계를 해제하세요.

`DownloadProgressBudget.CURRENT`가 바인딩되어 있으면 `child(weight, totalWeight)`로 이번 다운로드에서 실행하는 작업별 비중을 할당합니다. 각 하위 작업은 `measuring` 안에서 측정값을 보고하고 완료 시 `finish()`를 호출합니다. 병렬 작업에는 각각 비중을 할당하고 재시도에는 같은 비중을 사용합니다. 객체 스토리지 제공자는 업로드 추적기의 `verifyAfterUpload()`를 확인하고, 다시 읽은 데이터가 로컬 SHA-256과 일치하면 `verified(ref, sha256)`를 호출합니다.

작품 유형에 자체 상태 API가 있으면 `packetWorkProgress(workId, runIdentity, signal)`에서 해당 실행의 `stepProgress`와 `overallPercent`를 반환합니다. 단계에는 `label`, `detail`, `unit`, `completed`, `total`, `failed`가 들어갑니다.

Swing과 Compose는 조작할 수 있는 항목이 없는 설정 그룹과 그로 인해 비게 된 상위 메뉴를 숨깁니다. 수정할 수 있는 필드, 활성 버튼이나 링크, 경고 또는 오류가 있으면 그룹이 표시됩니다. 단일 선택 필드의 유일한 값이 이미 선택되어 있으면 그룹을 숨길 수 있습니다. 저장된 값이 유효하지 않거나 사용자가 후보를 확인해야 하는 경우에는 선택할 수 있습니다. 섹션 경고와 오류에는 `GuiConfigSectionNoticeStyle.WARNING` 또는 `ERROR`를 사용하세요.

작품 접근 권한을 확인한 후 `WorkStorageAccess`를 사용합니다. `stat`은 길이와 버전을 반환하며 `open`이 반환한 스트림은 호출자가 닫습니다. 로컬 파일이 필요한 디코더에는 `withFile`을 사용하고 콜백 안에서 처리를 마칩니다. `read`에서는 버전을 확인한 뒤 요청한 위치로 이동한 스트림을 `fromStream`에 전달하거나 로컬 파일을 `fromFile`에 전달합니다. 엔진이 연 스트림은 반환 전에 닫습니다.

다운로드를 임시 저장할 때는 `DownloadPathGuard.claimDirectoryIf`를 호출해 레이아웃과 작품 디렉터리의 소유권을 한 트랜잭션에 기록합니다. 호스트는 로컬 파일 시스템에 파일을 게시할 때 상위 디렉터리를 만듭니다. 객체 스토리지에서는 디렉터리 경로가 논리 경로로 쓰일 수 있습니다. 작품의 나머지 페이지를 받을 때는 `PartialArtwork.verifiedFiles`에 `WorkStorageAccess`를 전달해 등록된 저장 위치에서 페이지를 검증합니다.

`publish`는 준비된 파일, 삭제 대상, 새 파일만 허용하거나 기존 파일의 SHA-256을 확인하는 조건을 받습니다. 전체 작업을 검증한 뒤 기록 트랜잭션에서 호출 스레드가 `commit.commit()`을 한 번 실행합니다. 기록을 저장하지 못하면 이전 파일을 복구할 수 있어야 합니다. 파일 시스템 엔진은 호스트의 파일 작업 저널을 사용합니다.

`writeLocation`은 설정한 대상의 영구 저장 위치를 반환합니다. 호스트는 위치와 객체 키를 함께 기록합니다. 제공자는 `WorkStorageRead.fromStream`으로 요청 범위의 바이트를 전달할 수 있습니다. 파일이 필요한 디코더에는 호스트가 콜백 동안 사용할 임시 파일을 제공합니다.

`requiresStorageRead()`가 `true`이면 `read`는 해당 호출에서 저장 매체로부터 지정된 버전을 직접 읽어야 합니다. 빈 객체도 읽어야 하며 읽기 캐시는 건너뜁니다. 저장 매체에서 읽을 수 없으면 `IOException`을 던지세요. 호스트는 마이그레이션 원본과 정리 기록을 보존합니다. 외부 읽기 전용 작품을 일괄 압축 파일에 넣을 때는 선택한 로컬 파일을 `ArchiveExportEntry.externalFile(...)`에 전달하세요.

`WorkStorageChanges.paths()`는 쓰기 키별로 파일 이름을 포함한 작품 경로를 제공합니다. 상대 디렉터리는 그대로 유지되고 Windows 드라이브 문자는 첫 번째 디렉터리가 됩니다. 경로를 기준으로 파일을 저장하는 제공자는 이 값을 사용할 수 있습니다.

저장소를 사용할 수 없으면 `ACCESS_DENIED` 또는 `NETWORK` 등 원인을 지정해 `WorkStorageUnavailableException`을 던집니다. 호스트는 플러그인 경계를 넘어 원인을 전달하며 갤러리 읽기 요청에는 HTTP 503을 반환합니다. 다운로드 중에는 `DownloadAttempt.CURRENT_ID`로 같은 실행의 로그를 연결할 수 있습니다. 별도 작업 스레드를 시작하면 해당 스레드에서 `attempt.diagnosticScope()`를 바인딩하세요.

## 신뢰 및 SDK 아키텍처 경계

- **실행 모드 및 신뢰 경계**: `declarative-process`는 별도 worker JVM에서 리소스와 프로토콜을 격리하고 `host-process-full-trust`는 호스트 JVM에서 실행됩니다. 둘 다 현재 OS 계정을 공유하므로 운영체제 수준의 보안 샌드박스가 아닙니다. Ed25519 서명은 게시자 신원과 바이트 무결성만 증명합니다. 설치 전에는 여전히 작성자와 소스를 신뢰해야 합니다([플러그인 관리](/ko/plugin-management) 참고).
- **컴파일 의존성 방향**: 서드파티 플러그인은 단일 `pixivdownload-sdk`(`provided`) 의존성을 선언합니다. 이를 통해 `pixivdownload-sdk-info`, `pixivdownload-plugin-api`, `pixivdownload-core-api` 및 호스트가 제공하는 PF4J, Spring, Servlet, Jackson 컴파일 의존성을 전달받습니다. 세 API 모듈과 BOM을 별도로 사용할 수도 있습니다. **`pixivdownload-app`, 호스트 내부 구현 클래스, 공식 플러그인 전용 클래스, 호스트 `DataSource` 또는 비공개 프런트엔드 전역 변수에 의존해서는 안 됩니다.**
- **기능 제공 및 부재 시 처리**: 플러그인은 `PixivFeaturePlugin`으로 기능을 제공하고 `plugin.properties` / `pixiv.configuration-classes`로 독립 Spring 자식 컨텍스트 설정 클래스를 선언합니다. 비활성화, 제거 또는 세대 교체 시 호스트는 publication별로 라우트, 정적 리소스, i18n, 탐색 항목, 다운로드 유형, 대기열과 예약 기능을 철회합니다. 호출자는 기능 부재를 처리해야 하며 null 포인터나 미완성 작업을 남겨서는 안 됩니다.
- **데스크톱 UI 경계**: 호스트는 `GuiConfigContribution` 등의 툴킷 독립 순수 데이터 계약으로 설정, 안내와 상태를 모읍니다. `gui-compose`(기본값)와 `gui-swing`(대체 UI)이 각각 렌더링하며 기능 플러그인은 Swing / Compose 컴포넌트를 반환하지 않습니다.

### `PixivFeaturePlugin` 주요 기여 진입점

| 메서드 | 제공 내용 |
| --- | --- |
| `id`, `displayName`, `description`, `displayNamespace`, `iconKey`, `colorToken`, `kind` | 플러그인 신원, i18n 표시 키와 제어되는 아이콘/색상/분류 token |
| `start`, `stop` | 플러그인 자체 로컬 리소스 수명 주기. `stop`은 멱등이어야 함 |
| `privateSchema`, `privateStorageMigrations` | 현재 owner의 기준 전용 테이블 구조 및 순차 데이터 마이그레이션 선언 |
| `schema`, `sharedMainStorage` | 호스트 주 DB 협업용 관리 테이블과 공개 저장 영역 신청. 다른 owner 테이블 접근 불가 |
| `routes`, `staticResources`, `i18n` | Web 라우트 접근 정책, classpath 정적 리소스 매핑, 프런트엔드 i18n namespace |
| `navigation`, `startupRoutes`, `landings`, `pageSections`, `uiSlots`, `drilldowns` | 탐색 항목, 시작 도착점, 페이지 영역, Web UI 슬롯과 상세 이동 링크 |
| `guiConfigContributions`, `guiOnboardingSteps`, `guiThemes` | 데스크톱 설정 필드/그룹/작업/프리셋, 안내 단계와 시작 시 테마 |
| `userscripts`, `scheduledSourceDescriptors`, `downloadTypes` | 사용자 스크립트 리소스, 예약 작업 소스 설명자와 다운로드 작업 화면의 작품 유형 설명자 |

## 템플릿으로 시작

| 템플릿 | 용도 | 포함 내용 |
| --- | --- | --- |
| `minimal-feature-plugin` | 선언적 페이지, 탐색 및 i18n | `declarative-process` worker, PF4J 진입점, route/static/i18n과 thin JAR 테스트. Spring 자식 컨텍스트 없음 |
| `download-type-plugin` | 새 다운로드 작품 유형과 갤러리 | `host-process-full-trust`, 다운로드 유형 설명자, 5가지 가져오기 모드, 대기열, 예약 소스, Vue 슬롯, 독립 갤러리와 프런트엔드/백엔드 테스트 |
| `typed-service-plugin` | 플러그인 간 타입 서비스 및 원격 호출 | 독립 `api` / `contract` / `provider` / `consumer` 다중 모듈 프로젝트와 Schema/클라이언트 생성 |

저장소 밖으로 복사한 템플릿은 주 저장소 parent를 상속하지 않는 독립 Maven 프로젝트입니다. `mvn clean verify`로 바로 검증할 수 있습니다. 주 저장소 안에서는 `mvn -f plugin-templates/pom.xml clean verify`를 사용할 수 있습니다.

Maven 의존성 선언은 다음과 같습니다. Java 컨트롤러가 이름을 명시하지 않은 `@PathVariable` / `@RequestParam`을 사용하면 `<maven.compiler.parameters>true</maven.compiler.parameters>` 또는 `-parameters`를 설정해야 합니다.

```xml
<dependency>
    <groupId>io.github.sywyar.pixivdownloader</groupId>
    <artifactId>pixivdownload-sdk</artifactId>
    <version>SDK_VERSION</version>
    <scope>provided</scope>
</dependency>
```

Gradle은 `compileOnly("io.github.sywyar.pixivdownloader:pixivdownload-sdk:SDK_VERSION")`, sbt는 `"io.github.sywyar.pixivdownloader" % "pixivdownload-sdk" % "SDK_VERSION" % Provided`를 사용합니다. 템플릿을 복사한 후 Maven `artifactId`, 전역 고유 플러그인 ID, Java 패키지 이름과 클래스 접두사, 버전, 라우트 접두사, 정적 리소스 폴더, 전용 테이블 이름과 i18n namespace를 일관되게 바꾸세요.

## 플러그인 패키지 설명자 및 자식 컨텍스트 구성

JAR 루트에는 `plugin.properties`가 있어야 합니다.

```properties
plugin.id=example-download
plugin.version=0.1.0
plugin.requires=2.0
plugin.class=com.example.pixivdownload.downloadtype.ExampleDownloadPf4jPlugin
plugin.provider=Example Developer
plugin.description=Example download type.
pixiv.display-namespace=example-download
pixiv.display-name-key=plugin.name
pixiv.description-key=plugin.summary
pixiv.icon-key=download
pixiv.color-token=green
pixiv.execution-mode=host-process-full-trust
pixiv.configuration-classes=com.example.pixivdownload.downloadtype.ExampleDownloadConfiguration
pixiv.lifecycle-policy=process-restart
```

- `plugin.id`는 `PixivFeaturePlugin.id()`와 정확히 같아야 합니다. `plugin.requires`는 필요한 SDK 버전을 선언합니다. 안정 버전은 `requiredMajor == hostMajor && requiredMinor <= hostMinor`로 일치 여부를 판단합니다. 프리릴리스는 `alpha.N` / `beta.N` / `rc.N`을 사용하고 정확히 일치해야 합니다.
- `pixiv.execution-mode`는 필수이며 `declarative-process` 또는 `host-process-full-trust`입니다. `pixiv.lifecycle-policy`는 `hot-reload`(기본값), `backend-restart`, `process-restart`를 선택할 수 있습니다. `pixiv.risk-signals`에는 위험 신호 token을 선언할 수 있습니다.
- `pixiv.desktop-only`의 기본값은 `false`입니다. 데스크톱 전용 플러그인은 이 값을 `true`로 설정할 수 있습니다. 헤드리스 모드에서는 백엔드 플러그인이 직접 또는 간접적으로 이 플러그인을 필수로 요구할 때만 로드합니다. 건너뛴 패키지도 플러그인 관리 페이지에 설치된 상태로 표시됩니다.
- `plugin.dependencies`에는 의존하는 외부 PF4J 패키지를 지정합니다. `core` 같은 호스트 내장 구성 요소를 필수 의존성으로 지정하면 설치 디렉터리에 쓰기 전에 거부됩니다. 필요한 호스트 SDK 버전은 `plugin.requires`로 선언하세요.
- 데스크톱 UI 제공자는 `DesktopUiHost.stopBackend(afterStop, onFailure)`로 백엔드 중지를 요청할 수 있습니다. 데이터에 독점 접근해야 하는 도구는 `afterStop`에서 시작하세요. 요청이 수락되면 결과에 따라 콜백 하나만 호출됩니다. `false`가 반환되면 요청이 즉시 거부된 상태이며 콜백은 호출되지 않습니다.
- 데스크톱 다운로드 루트도 변경하려면 디렉터리 이전 요청을 보내기 전에 `DesktopUiHost.validateDownloadTemplateRoot(root)`를 호출하세요. 검증과 이전이 성공하면 `saveDownloadTemplateRoot(root)`를 호출해 기존 템플릿의 뒷부분을 유지하세요.
- 외부 진입점은 `PixivPluginProvider`를 구현하고 유일한 `PixivFeaturePlugin`을 반환합니다. Spring 자식 컨텍스트의 명시적 `@Bean` 설정 클래스는 설명자의 `pixiv.configuration-classes`로 선언하며 호스트 패키지 스캔에 의존하면 안 됩니다.

```java
public final class ExampleDownloadPf4jPlugin
        extends org.pf4j.Plugin implements PixivPluginProvider {
    @Override
    public PixivFeaturePlugin featurePlugin() {
        return new ExampleDownloadPlugin();
    }
}
```

### Web 라우트, 정적 리소스, i18n, 알림 템플릿 및 설문 슬롯

SDK 2.x는 기존 바이너리에서 사용하는 경로 선언을 유지합니다. 호스트는 `AccessPolicy.VISITOR`를 `ADMIN`으로, `VISITOR_AND_INVITED_GUEST`를 `INVITED_GUEST`로 처리합니다. 페이지 요청에서 식별하는 사용자는 관리자 또는 초대받은 게스트입니다. 기존 플러그인은 `Audience.VISITOR`를 계속 참조할 수 있습니다. `ApplicationModeProvider.getMode()`는 항상 `"solo"`를 반환합니다. 사용 중단 예정인 방문자 할당량 및 다중 사용자 설정 서비스는 할당량이나 설정 변경을 적용하지 않습니다.

모든 Controller 경로, 정적 리소스와 HTML 페이지는 같은 플러그인이 `routes()`에서 `AccessPolicy`를 선언해야 합니다. `publicRoute`, `invitedGuest`, `admin`, `local`, `gui`를 지원하며 선언하지 않은 `path + method`는 404를 반환합니다.

```java
@Override
public List<WebRouteContribution> routes() {
    return List.of(
            WebRouteContribution.admin("/example-download-gallery.html"),
            WebRouteContribution.admin("/example-download-gallery/**"),
            WebRouteContribution.admin("/api/example-download/gallery"));
}
```

- **업무 알림 템플릿**: 시나리오 owner가 자식 컨텍스트에 `NotificationTemplateContributor` Bean을 등록하고 순수 값 `NotificationTemplateContribution(scenarioId, medium, locale, titleTemplate, bodyTemplate)`을 반환합니다. 제목 하나당 최대 16 KiB, 본문 1 MiB, 플러그인당 최대 256개 / 8 MiB이며 신뢰하지 않는 값을 넣기 전에 HTML 이스케이프해야 합니다.
- **PostHog 설문 및 알림함**: Web 플러그인은 `plugin.dependencies=posthog?@1.0`을 선언하고 `/pixiv-posthog/pixiv-posthog.js`를 로드하여 `window.PixivPostHog.createSurveyClient`와 `captureSurveyWithAck`를 호출할 수 있습니다. 관리자 알림함에 계속 표시할 메시지가 필요하면 `new SurveyInboxMessage(...).toUiSlotContribution()`으로 `notification.inbox` 슬롯을 제공합니다.

## 새 다운로드 유형 추가 전체 흐름

다운로드 유형은 같은 플러그인이 함께 제공합니다.

1. **`DownloadTypeDescriptor` 선언**: `PixivFeaturePlugin.downloadTypes()`에서 descriptor를 반환합니다. `contractVersion = DownloadTypeDescriptor.PACKET_CONTRACT_VERSION`, 전역 고유 `type`, i18n 키, 아이콘과 색상 token, 동일 출처 동작 모듈 `moduleUrl`, 지원하는 가져오기 모드 `single-import` / `user` / `series` / `search` / `quick`, `cancelSupported`, 필터와 설정 허용 목록을 포함합니다. JavaScript가 반환하는 descriptor에도 `contractVersion: 2`를 지정하세요. 호스트는 버전 1인 타입 선언을 거부합니다. JavaScript 모듈이 버전을 생략하거나 버전 1을 선언하면 워크벤치는 해당 타입을 활성화하지 않습니다.
2. `moduleUrl`에서 `PixivBatch.queueTypes.registerModule(initializer)`를 호출합니다. 초기화 함수는 `{descriptor}`를 반환합니다. 이 서술자의 `packetSource`에 수집원 식별자를 지정하고, 동기 함수 `packetDefinition(items)`에서 선택한 작품의 정의를 일반 JSON 객체로 반환합니다. 선언한 `import`, `acquisition.*`, `filters`, `settings` 훅도 구현합니다. 비동기 미리보기에는 활성화 시 받은 취소 신호를 전달하고 `onCleanup()`에서 리스너를 해제합니다.
   작품 카드는 워크벤치가 그립니다. `acquisition.*`에서 `render`, `cardId`, `gridCardId`, `innerCardHtml`을 생략할 수 있습니다. 이 훅이 필수인 이전 버전도 지원한다면 기존 구현을 유지하세요.
3. **백엔드에서 신뢰할 수 있는 신원 해석**: Controller에 부모 컨텍스트의 `RequestOwnerIdentityResolver`를 주입하여 현재 요청의 신원을 해석합니다. 요청 본문이나 인수가 스스로 제공한 owner UUID를 신뢰해서는 안 됩니다. 파일을 내구성 있게 저장하고 기록을 커밋한 후에만 완료로 표시합니다.
4. **`QueueOperations` 및 실제 Quiesce / Drain 구현**: `workKey`는 불투명 문자열이며 호스트가 `POST /api/download/queue/{queueType}/cancel`의 JSON 요청 본문으로 전달합니다. 비동기나 백그라운드 작업이 있는 대기열은 `prepareQuiesce`를 재정의하여 새 작업 수락을 중지하고 양의 세대를 가진 실제 `QueueDrain`을 반환해야 합니다. 진행 중인 작업이 0이 된 후 drain을 완료합니다.
5. `scheduledSourceDescriptors()`에서 수집원을 선언하고 자식 컨텍스트에 `ScheduledSourceExecutor`와 `ScheduledWorkExecutor` 빈을 등록합니다. 수집원은 작품 유형과 ID를 전달하고 작품 실행기는 파일 저장과 데이터베이스 커밋이 끝나면 결과를 반환합니다. 다음 페이지로 넘어가기 전에 `context.workSink().drain()`으로 현재 페이지의 처리를 기다리고 `context.isPending(key)`로 재시도 대상을 확인할 수 있습니다. 선택적 UI 슬롯은 `WebUiSlotContribution`으로 선언하고 호스트의 `PixivVue.mountUiSlot`으로 마운트합니다.
   `finishRun(context)`에서 `completedPacketWorks()`를 호출하면 이 실행기가 패킷에서 처리한 작품의 결과를 읽을 수 있습니다. 이전 실행에서 다운로드한 작품과 결과 속성이 있는 다른 패킷의 재사용 작품이 포함됩니다. `reportPacketWorkResult(key, resultCode)`로 후속 작업의 결과 코드를 저장합니다. 기존 다운로드 및 건너뛰기 집계는 유지됩니다. 반복 예약 작업에서 `completedPacketWorks()`는 빈 맵을 반환합니다.
   사용자가 해결해야 하는 로컬 출력 충돌이 발생하면 작품 실행기는 범주가 `OUTPUT_CONFLICT`인 `ScheduledExecutionException`을 구체적인 이유 코드와 함께 던질 수 있습니다. 호스트는 해당 작품을 실패로 기록하고 다른 작품을 계속 처리합니다. 수동 다운로드 패킷에서는 충돌을 해결한 뒤 다시 시도할 수 있습니다. 주기 일정은 대기 기록을 유지하고 소스의 재처리 정책에 따라 다음 실행에서 재시도합니다. 충돌은 재시도 횟수를 소모하지 않습니다. `reportPacketWorkResult`에 잘못된 코드를 전달하면 오류 코드가 `schedule.work.invalid-result`인 `ScheduledExecutionException`이 발생합니다.
6. **통합 작업 제출 진입점 `POST /api/download/tasks` 연결(`DownloadSubmissionHandler`)**: 플러그인 자식 컨텍스트에 `DownloadSubmissionHandler` Bean을 등록합니다:
   - `workType()`에서 작품 유형 ID를 반환하고, OpenAPI에 입력 스키마를 포함하려면 `inputSchemaResource()`에서 플러그인 내 JSON Schema의 절대 클래스패스 경로를 반환합니다.
   - `submit`에서 옵션을 검증하고 정상 반환 전에 호스트가 전달한 `DownloadAttempt`를 `DownloadLifecycle.track`으로 등록합니다.
   - **오류 및 사유 코드 전달**: 호스트는 SDK 기본 메서드 `submitAndReportFailure`를 호출해 플러그인 프록시 너머로 실패 사유를 전달합니다(기존 처리기는 계속 `submit`만 구현 가능). 원본 메타데이터 조회에서 명확히 404가 반환되면 `new DownloadTaskException(DownloadTaskException.Code.WORK_NOT_FOUND)`를 던져 최초 제출이 `404 WORK_NOT_FOUND`를 반환하게 하고(특정 페이지나 첨부 파일만 누락된 경우 해당 리소스 실패 의미 유지), 제출 옵션이 잘못된 경우 JSON Pointer와 안정적인 사유 코드를 담은 `InputFieldException`(예: `/options/pages`와 `out_of_range`, 진단 정보에 입력 원본값이나 자격 증명 포함 금지)을 던집니다.
   - **진행률 보고**: 현재 단계의 전체 작업량이 알려진 양수일 때 해당 시도에 등록한 큐 핸들로 `DownloadLifecycle.reportProgress(attempt, task, progress)`를 호출합니다(`DownloadTaskProgress` 단위는 `PAGES`, `IMAGES`, `BYTES` 중 하나이며 완료 수와 전체 수는 같은 단위 사용. 최종 결과는 종료 이벤트로 결정).

`plugin-templates/download-type-plugin`은 Pixiv 외부 수집원의 예제입니다. 두 작품을 선택하면 프런트엔드가 아래 정의를 반환합니다. 수집원은 `example-download.ids`, 작품 유형은 `example-download`로 등록합니다. 다른 플러그인은 자체 정의 스키마를 사용할 수 있습니다.

```json
{"ids":["42","43"]}
```

작업대는 정의의 스냅샷을 수집원의 현재 `activationToken`과 함께 제출합니다. 한 번에 선택한 작품 유형은 같은 `packetSource`를 사용해야 합니다. 작업대는 첫 번째 유형의 `packetDefinition`에 전체 목록을 전달하므로 이 함수가 선택한 모든 유형을 처리해야 합니다. 서버가 정의를 검증하고 작품을 찾아 실행하므로 페이지를 닫아도 처리가 계속됩니다. 인증 정보는 별도 경로로 전달합니다.

다운로드 후 진행률을 표시하려면 `ScheduledWorkResult.liveStatusAvailable`을 설정하고 실제로 접수한 작업 ID를 결과 속성에 저장합니다. 선택적 함수 `packetResultProgress(row, signal)`는 해당 작업을 조회하여 `{liveStatus, done}`을 반환합니다. 일치하는 기록이 없으면 `null`을 반환합니다. `done` 상태가 되거나 페이지를 떠나거나 선택한 Packet이 바뀌면 폴링이 종료됩니다. 상태 문구는 표시할 때 번역하고 취소 신호를 받으면 요청을 정리하세요.

명시적으로 선택한 작품을 묶으려면 수집원 정의 스키마의 루트에 `x-packet-items`를 선언하세요. `array`는 작품 배열을 가리키며 `id`와 `type`은 각 항목을 기준으로 하는 JSON Pointer입니다. 유형이 고정되어 있으면 `type` 대신 `workType`을 사용하세요. 선언을 생략하면 수집원 정의 전체가 유지됩니다.

`"x-packet-items": {"array":"/items","id":"/id","type":"/type"}`

## 플러그인 자체 갤러리 추가

각 다운로드 유형 플러그인은 자체 갤러리 HTML, CSS/JS, 라우트, i18n과 Controller를 모두 소유합니다. `/pixiv-gallery.html`과 `/api/gallery/**`는 공식 Pixiv 갤러리 플러그인에만 속하며 범용 갤러리 집계 API는 없습니다.

갤러리 상단의 유형 전환 막대에 연결하려면 자체 갤러리 HTML 상단에 다음을 넣으세요.

```html
<nav data-nav-slot="gallery.type-switch"></nav>
```

그리고 `navigation()`에서 `NavigationPlacements.GALLERY_TYPE_SWITCH` 탐색 항목을 제공합니다. 사이드바 진입점은 `gallery.sidebar`, `gallery.sidebar.tools`, `novel.sidebar`, `novel.sidebar.tools`를 사용합니다.

```java
new NavigationContribution(
        "example-gallery-type-switch",
        Set.of(NavigationPlacements.GALLERY_TYPE_SWITCH),
        "example-download", "nav.gallery",
        "/example-download-gallery.html", "images",
        AccessPolicy.ADMIN, 50)
```

## 설정, 자격 증명 및 파일

| 데이터 분류 | 디스크 경로 | 플러그인 접근 방법 |
| --- | --- | --- |
| 호스트 설정 및 플러그인 스위치 | `config/config.yaml` | `DownloadSettings`, `OutboundProxySettings` 등의 안정된 Core API 인터페이스로 읽기 전용 접근 |
| 플러그인 업무 설정 | `config/plugins/{pluginId}.properties` | 자식 컨텍스트 `Environment`(`Binder.get(environment).bind(...)` 권장)와 `GuiConfigContribution` |
| 플러그인 민감 자격 증명 | `config/credentials/{pluginId}.properties` | 호스트가 암호화하여 저장. 현재 owner가 선언한 민감 키만 자식 컨텍스트 `Environment` 또는 `PluginCredentials`에 주입 |
| 플러그인 상태 및 영구 데이터 | `state/{pluginId}/`, `data/{pluginId}/` | `RuntimePathProvider`를 주입하여 `stateDirectory()`, `dataDirectory()` 호출 |
| 다운로드 작품 파일 | `{rootFolder}/{pluginId}/` 또는 플러그인 사용자 정의 폴더 | `DownloadSettings.getRootFolder()`에서 파생. `state/`나 `data/`에 기록하면 안 됨 |

- **데이터베이스 접근**: 새 플러그인은 `PluginDatabase`를 주입하고 `privateSchema()`와 `privateStorageMigrations()`로 구조를 선언하며 `read(work)` / `transaction(work)`로 SQL 방언에 독립적인 작업을 수행합니다. SQLite와 PostgreSQL을 지원합니다. 주 DB 협업에는 `PluginMainDatabase`를 주입하여 현재 owner의 관리 테이블이나 신청한 `sharedMainStorage()`에 접근합니다.
- **데이터베이스 제공자의 쓰기 트랜잭션 시작**. 한 번에 하나의 쓰기만 허용하는 데이터베이스라면 같은 물리 데이터베이스를 가리키는 모든 대상의 `DatabaseConnectionTarget.writeStartLock()`에서 동일한 공정 잠금을 반환할 수 있습니다. 호스트는 연결을 빌리기 전에 순서를 기다리고 쓰기 트랜잭션이 시작되면 이 잠금을 해제합니다. `prepareTransaction(connection, readOnly, lockWaitMillis)`를 구현할 때는 지정된 시간 동안만 쓰기 잠금을 기다리고, 연결을 풀에 반환하기 전에 설정을 복원하세요. 잠금 경합으로 트랜잭션이 시작되지 않은 경우에만 SQLState가 `55P03`인 `SQLTimeoutException`을 던집니다. 호스트는 연결을 다시 빌려 시작을 재시도할 수 있습니다. 대기 시간이 지나면 호출자에게 `DATABASE_BUSY`가 반환됩니다. 업무 콜백은 최대 한 번 실행됩니다. 기존 제공자는 인수가 두 개인 메서드를 계속 사용할 수 있습니다. 이 경합으로 작품 다운로드가 실패하면 다운로드 옵저버는 `DownloadEvent.FailureReason.DATABASE_BUSY`를 받습니다.
- **아웃바운드 HTTP / WebSocket**: `OutboundHttpClientFactory` / `OutboundWebSocketClientFactory`를 주입하여 플러그인 Bean이 소유하고 소멸 시 `close()`하는 클라이언트를 만듭니다. `exchangeStream`이 반환한 응답 스트림은 모든 분기에서 닫아야 합니다. 직접 `HttpClient`, `ProxySelector`를 만들거나 호스트 HTTP 설정 클래스에 의존하면 안 됩니다.
- **Pixiv 접근**: `www.pixiv.net`의 JSON을 읽을 때는 core-api의 `PixivAjaxClient`를, `*.pximg.net`의 이미지나 우고이라 아카이브를 읽을 때는 `PixivMediaClient`를 주입합니다. `OutboundHttpClientFactory`로 Pixiv에 직접 요청하지 마세요. 호스트가 브라우저 요청 헤더를 붙이고 프록시 설정과 응답 크기 상한을 적용하며, 리디렉션은 따르지 않습니다. 저장된 자격 증명을 쓰는 요청은 호스트의 자격 증명 재시도 규칙에 따라 후보 자격 증명으로 바꿉니다. `PixivAjaxClient`는 `/ajax/**`, `/rpc/**`, 그리고 쿼리에 `format=json`이 있는 루트 경로의 `*.php` 페이지를 받으며, 실패하면 `PixivAjaxException`을 던집니다. `PixivMediaClient.open(source, referer, maximumBytes)`는 전달한 Pixiv 페이지만 `Referer`로 보내고 Cookie는 보내지 않습니다. 반환된 `PixivMediaStream`은 모든 분기에서 닫아야 하며, 바이트 상한 초과와 일반 전송 실패는 `exceededLimit()`로 구분합니다. 범용 클라이언트가 Pixiv로 보내는 요청을 호스트가 막지는 않지만, 로그인 Cookie는 있고 브라우저 헤더가 없는 요청은 Pixiv 앞단의 보호 기능에서 바로 거부될 수 있습니다(HTTP 403).
- **스트리밍 응답 중단**: 응답 전송이 시작된 뒤 업스트림 내용이 잘리거나 바이트 상한을 넘거나 변환에 실패하면, 먼저 기본 로그 수준으로 원인과 필요한 업무 맥락을 기록한 다음 core-api의 `ResponseStreamAbortedException`을 던집니다. 호스트는 연결만 종료하며 오류 본문을 쓰지 않고, 서버 입출력 오류로 다시 기록하지도 않습니다. 클라이언트 연결 끊김은 기존대로 호스트가 처리합니다.

핫 리로드 중에 접속 주소와 자격 증명 등을 함께 갱신하려면 호스트 프로세스의 `@ConfigurationProperties` Bean에서 `AtomicConfigurationProperties<T>`를 구현합니다. Bean을 만들 때 자식 컨텍스트의 `Binder`로 초깃값을 바인딩합니다. `snapshotType()`은 record와 같은 불변 타입을 반환하고, `publish(T)`는 스냅샷 전체를 한 번에 교체합니다. 요청마다 스냅샷을 한 번 읽고 모든 필드를 그 값에서 가져옵니다.

데스크톱 설정을 저장할 때 `requiredWhen`은 저장 후 적용되는 값으로 평가하며 같은 플러그인의 자격 증명도 조건에 사용할 수 있습니다. 비밀번호 입력란이 비어 있거나 공백만 포함하면 계속 유효한 기존 자격 증명을 유지합니다. `DesktopUiHost`에서 애플리케이션 설정과 플러그인 자격 증명을 함께 다룰 때는 `applicationConfig()` 쓰기 잠금을 먼저 획득한 뒤 자격 증명의 owner 잠금을 획득하세요.

## 독립 서비스 계약 및 조합

SDK 2.x는 플러그인 간 타입 서비스를 지원합니다. `typed-service-plugin` 템플릿을 참고하세요.

- 계약 전달 플러그인은 `pixiv.contract-api`와 `pixiv.contract-sha256`으로 원본 순수 JDK API JAR을 선언하며 `process-restart`를 사용합니다. 제공자는 `serviceExports()`에서 구현을 내보내고 소비자는 `serviceImports()`에서 의존성을 선언하며 `PluginServices`를 주입합니다.
- `find(key)`, `require(key)`, `findAll(key)` 또는 수명 주기 바인딩 `bind(keys, activation)` / `bindAll(keys, activation)`을 호출하여 정확한 publication에 연결된 프록시를 얻습니다.
- 호출 시점에 호스트 API를 통해 상위 플러그인의 기능을 사용할 수 있는지 확인하고, 기능이 없거나 호출이 거부되면 해당 기능에 의존하는 작업에서만 처리하세요.
- `sdk-tools.jar`로 JSON Schema, 원격 호출 어댑터를 생성하고 바이너리 호환성을 검사합니다.

```text
java -jar sdk-tools.jar schema <api-module> <classpath>
java -jar sdk-tools.jar remote <consumer-module> <classpath> example.one.Service example.two.Service
java -jar sdk-tools.jar contract-evolution <old-api.jar> <new-api.jar> <new-report.json>
```

큰 정수는 record 필드에 `@ValueProperty(encoding = ValueEncoding.DECIMAL_STRING)`을 표시합니다. `UUID`, `Instant`, `Duration`, `float`, `double`은 SDK가 정한 고정 무손실 문자열 인코딩을 사용합니다.

### 멀티모달 모델 호출

AI 플러그인은 1.1.0부터 계약 `multimodal-inference-contract`를 통해 텍스트와 이미지 추론을 제공합니다. 텍스트와 이미지를 입력하면 텍스트를 반환합니다. 추론에는 사용자가 'AI 모델' 페이지에 저장한 공급자, 모델, 자격 증명과 프록시를 사용하므로 소비자는 API 키를 다루지 않습니다. 이미지를 인식할 수 있는지는 선택한 모델에 따라 다르며, 사용자는 '이미지 입력 테스트'로 확인할 수 있습니다.

AI 플러그인 1.1.0은 호스트 SDK 2.0을 지원합니다. AI 플러그인 1.2.0에는 호스트 SDK 2.1이 필요합니다.

1. `multimodal-inference-contract` 플러그인 패키지에서 `lib/pixivdownload-multimodal-inference-api.jar`를 꺼내 `provided` 의존성으로 컴파일에 사용합니다. 자신의 플러그인 패키지에는 포함하지 마세요.
2. `plugin.properties`에 `plugin.dependencies=multimodal-inference-contract@>=1.0`을 선언합니다. `ai`에는 의존할 필요가 없으며, AI 플러그인이 없어도 자신의 플러그인은 시작됩니다.
3. `serviceImports()`에서 `KEY`를 반환하고 `PluginServices`를 주입한 뒤, 작업할 때마다 `find`로 기능을 확인합니다.

```java
static final ServiceKey<MultimodalInference> KEY =
        new ServiceKey<>(MultimodalInference.CONTRACT_ID, MultimodalInference.class);

static String describe(PluginServices services, byte[] png) throws ServiceAccessException {
    MultimodalInference inference = services.find(KEY).orElse(null);
    if (inference == null) return null;
    var caps = inference.capabilities();
    String prompt = "Describe this image.";
    if (!caps.configured() || !caps.mediaTypes().contains("image/png")
            || caps.maxMediaPerRequest() < 1 || caps.maxMessages() < 1 || caps.maxParts() < 2
            || png.length == 0 || png.length > caps.maxMediaBytes()
            || png.length > caps.maxRequestMediaBytes() || prompt.length() > caps.maxTextChars()) {
        return null;
    }
    var upload = inference.open("image/png", png.length);
    if (upload.status() != MultimodalInference.Status.OK) return null;
    try {
        int size = MultimodalInference.CHUNK_BYTES;
        for (int offset = 0; offset < png.length; offset += size) {
            byte[] chunk = Arrays.copyOfRange(
                    png, offset, Math.min(png.length, offset + size));
            var appended = inference.append(upload.media(), offset, chunk);
            if (appended != MultimodalInference.Status.OK) return null;
        }
        var message = new MultimodalInference.Message(
                MultimodalInference.Role.USER, List.of(
                        new MultimodalInference.Part(prompt, null),
                        new MultimodalInference.Part(null, upload.media())));
        var result = inference.infer(new MultimodalInference.Request(
                "example.describe", List.of(message), null, false, caps.fingerprint()));
        return result.status() == MultimodalInference.Status.OK ? result.text() : null;
    } finally {
        try {
            inference.close(upload.media());
        } catch (ServiceAccessException failure) {
            if (failure.reason() != ServiceAccessException.Reason.UNAVAILABLE) throw failure;
        }
    }
}
```

이 예제는 모든 실패를 `null`로 합치지만, 실제 기능에서는 상태마다 다른 안내를 표시하세요. 기능이 없으면 `find`는 빈 값을 반환합니다. 제공자가 여러 개이면 `ServiceAccessException`(원인 `AMBIGUOUS`)을 던지므로 `findAll`로 선택하세요. 제공자가 철회되면 이미 얻은 프록시는 `ServiceAccessException`을 던지고 업로드 핸들도 무효가 됩니다.

| 상태 | 처리 방법 |
| --- | --- |
| `NOT_CONFIGURED` | AI를 활성화하고 유효한 주소와 모델을 입력하도록 안내 |
| `REJECTED` | 키, 모델의 이미지 지원 여부, 콘텐츠 제한을 확인하도록 안내. 자동으로 재시도하지 않음 |
| `BUSY`, `RATE_LIMITED` | 잠시 후 재시도 |
| `MEDIA_UNAVAILABLE` | 이미지를 다시 업로드 |
| `LIMIT_EXCEEDED` | `capabilities()`에 따라 이미지 크기나 텍스트 양을 줄이거나 파트를 합침 |
| `CONFIG_CHANGED` | 작업을 일시 중지하고 사용자의 확인을 기다림 |
| `INVALID_REQUEST` | 요청을 수정하고 이미지 내용이 선언한 형식과 일치하는지 확인 |
| `UNSUPPORTED` | 현재 제공자에 해당 기능이 없으므로 다른 입력이나 제공자를 사용 |
| `FAILED` 및 알 수 없는 상태 | 실패로 처리. 요청 비용이 이미 청구되었을 수 있음 |

호스트가 요청을 복사한 뒤 제공자가 `capabilities()`에 공개한 한도를 확인합니다. 복사는 통과했지만 제공자의 한도를 넘은 요청은 모델을 호출하기 전에 `LIMIT_EXCEEDED`를 반환합니다. 호스트의 인수와 결과는 추정 복사 용량 1 MiB, 값 노드 16,384개, 깊이 32단계의 한도를 공유합니다. 입력이 호스트 한도를 넘으면 제공자가 실행되기 전에 `ServiceAccessException`이 발생하며 이유는 `INVALID_VALUE`입니다. 반환값이 복사 계약을 위반해도 `INVALID_VALUE`가 발생할 수 있습니다. 기능 진입점에서 예외를 잡아 `reason()`과 제공자 상태를 구분해 처리하고 자동 재시도는 피하세요.

콘텐츠 필터가 적용되거나 모델이 명시적으로 거부하면 `REJECTED`를 반환합니다. 필터가 적용되지 않았는데 사용할 수 있는 본문이 없거나 본문이 `maxReplyChars`를 넘으면 `FAILED`를 반환합니다. 처리 방법은 `status`로 판단하세요. `detail`은 제공자가 화면에 바로 표시할 수 있도록 생성한 요약입니다.

GUI와 `POST /api/admin/ai/image-test`는 이미지 테스트를 한 번에 한 건만 실행할 수 있습니다. 테스트가 이미 진행 중이면 엔드포인트는 모델을 호출하지 않고 HTTP 200과 `success: false`, `code: "busy"`를 반환합니다.

- 제공자의 한도는 `capabilities()`에서 확인하세요. AI 플러그인은 JPEG, PNG, WebP를 받습니다. 이미지는 장당 최대 6 MiB이며, 한 요청에 최대 20장, 합계 12 MiB까지 보낼 수 있습니다. 요청당 메시지는 최대 256개, 파트는 최대 2,048개, 텍스트는 합계 131,072 UTF-16 코드 단위까지 허용됩니다. 모델을 호출하기 전에 이 한도를 검사하고, 최대 262,144 코드 단위의 응답을 위한 공간을 확보합니다. 추론은 동시에 두 건까지 처리하며 이미지 핸들은 5분 동안 사용하지 않으면 만료됩니다.
- **호출 방법**: `infer`는 동기식이며 몇 분이 걸릴 수 있으므로 잠금을 보유한 상태나 UI 스레드에서 호출하지 마세요. 이미지 핸들은 닫기 전까지 여러 요청에 사용할 수 있으며 `finally`에서 닫아야 합니다. 이미지는 사용자 메시지에만 넣을 수 있습니다. `callType`은 로그에만 사용되며 소문자, 숫자, 점, 밑줄, 하이픈으로 된 64자 이하 값입니다.
- **영구 작업**: `capabilities().fingerprint()`를 저장하고 재개할 때 `expectedFingerprint`로 전달하세요. 주소나 모델이 바뀌면 `CONFIG_CHANGED`를 반환하며, 키만 바꾸는 것은 영향을 주지 않습니다.
- **사용자 데이터**: 이미지는 사용자가 설정한 모델 서비스로 전송되므로 관련 기능은 사용자가 직접 시작해야 합니다.
- **호환성**: 같은 주 버전 안에서 메서드, 상태, record 필드가 추가될 수 있으며 기존 생성자는 유지됩니다. 상태를 처리하는 `switch`에는 `default` 분기가 필요합니다.

SDK 2.1 이상에서 데스크톱 동작이 설정 가능한 HTTP 엔드포인트로 자격 증명을 보내는 경우 `GuiConfigActionPayloadField.originScopedCredential(payloadPath, fieldKey, originFieldKey)`로 비밀번호를 매핑하고 같은 소유자의 주소 필드를 문자열로 함께 보내세요. 비밀번호가 비어 있으면 Swing과 Compose는 편집 중인 주소와 저장된 주소의 스킴, 호스트, 유효 포트가 일치할 때만 저장된 자격 증명을 사용합니다. 직접 입력한 자격 증명이 우선합니다.

페이로드 검증에 실패한 동작은 자격 증명 정리 대상으로 등록되지 않습니다. 출처가 다른 주소를 저장하거나 환경 아카이브에서 복원하면 이전 자격 증명이 삭제됩니다. 필수 필드는 저장 후 사용할 수 있는 값으로 검사합니다. 구형 데스크톱 UI는 업데이트 안내를 표시하며 독립적인 설정과 동작은 계속 사용할 수 있습니다.

## GUI에 의존하지 않는 자격 증명 및 일반 작업 검증

- **`PluginCredentials`**: 플러그인은 `credentialKeys()`에서 현재 owner 접두사 아래의 민감 키를 선언할 수 있습니다. 최대 128개, 값당 64 KiB, 배치당 1 MiB이며 같은 이름의 GUI 필드도 민감 항목으로 표시해야 합니다. `PluginCredentials`를 주입하여 원자적 `read`, `update`, `delete`를 수행합니다.
- **HTTP Hooks**: `OperationHook` Bean에서 `id()`, `definition()`, `generation()`, `invoke(...)`를 구현합니다. 호스트는 실제 Spring 매핑에서 owner, HTTP 메서드, 경로 템플릿과 매칭 조건을 가져옵니다. 일반 컨트롤러와 동적 외부 컨트롤러에 Hook 주석이나 Guard 호출을 추가할 필요가 없습니다. 승인된 연결은 endpoint 또는 명시적으로 설정한 그룹을 선택하며, `OperationEndpoint`는 선택적인 작업 그룹 정보입니다.
- **설정과 검색**: 관리자는 `/api/web/operation-hooks/catalog`, `definitions`, `configuration`을 조회합니다. 기존 설정을 보존하고 같은 접두사의 `prepare`에 `{revision, settings}`를 보낸 뒤 대상, 영향받는 페이지와 권한을 검토하여 `publish`에 `{plan, approvals}`를 보냅니다. 설정은 `groups`와 `bindings`를 포함합니다. 연결은 `id/hook/operation/endpoint/phase/order/completion/configuration/fields`를 지정하며 `operation`과 `endpoint` 중 하나를 선택합니다. `resolveTargets`와 `getFormEndpoints(pageId, formId, actionId)`는 같은 해석기를 사용합니다. 미선언, 모호함, 권한 부족, 사용 불가 결과를 처리해야 합니다. 검색은 호출 또는 연결 권한을 부여하지 않습니다.
- **실행과 데이터**: `BEFORE_INVOKE`는 호스트 인증·권한 검사, CSRF 및 요청 수용 검사 뒤, 컨트롤러 전에 `CONTINUE/REJECT/CHALLENGE`를 반환합니다. 기본 입력은 메타데이터뿐입니다. 본문, 쿼리, 결과 필드는 승인된 `fields` 허용 목록으로 제한하여 추출하며 자격 증명 필드는 금지합니다. servlet 객체나 업무 action은 전달하지 않습니다. `AFTER_COMPLETION`은 `SUCCEEDED/FAILED/BLOCKED/TIMED_OUT/CANCELLED` 또는 `ALL`을 선택합니다. 성공은 HTTP 상태가 400 미만이라는 뜻이며, 본문 안의 업무 성공, 트랜잭션 커밋, 백그라운드 작업 완료를 뜻하지 않습니다. SSE, 다운로드와 비동기 요청은 전체 스트림을 저장하지 않고 완료 메타데이터를 관찰합니다.
- **챌린지와 수명 주기**: 호스트의 `POST /api/operation-hooks/prepare`와 `X-Pixiv-Hook-Ticket`이 준비, 게시 리비전 확인과 일회 소비를 처리합니다. DTO에 증명 필드를 넣거나 요청을 무조건 재전송하지 않습니다. 필수 전처리 provider가 없거나 실패·시간 초과되면 실행을 거부합니다. 후처리 실패는 원래 HTTP 결과를 바꾸지 않으며 영구 전달을 보장하지 않습니다. 시간 초과 뒤에도 Java 작업이 계속되면 같은 세대의 임대를 실제 종료까지 유지합니다. 한도는 페이지당 연결 16개와 양식 관계 128개, 연결당 필드 16개, 실행 중 HTTP 요청 64개, worker 8개, 대기 작업 64개입니다. 전처리 누적 대기와 후처리 대기는 각각 10초입니다.
- **진단과 로컬 호출**: 기본 영어 로그에 상관 ID, 호출 ID, 신뢰된 플러그인 generation/publication, 콜백 진입점, 연결 출처, handler·메서드·경로 템플릿, 단계와 결과를 기록합니다. 증명이나 본문은 기록하지 않습니다. `OperationVerification`은 대화형 전처리 Hook에 연결됩니다. `OperationGuard`는 명시적인 로컬 동기 작업에 사용하며 같은 HTTP 진입점에서 중복 호출하지 않습니다. 컴포넌트는 [작업 CAPTCHA](/ko/captcha)를 참고하세요.

### 어노테이션으로 고정 HTTP 대상 선언하기

SDK 2.x에서는 플러그인 자식 컨텍스트의 싱글턴 `@Bean` 메서드에 `@HttpHook`을 붙여 고정 HTTP 콜백을 선언할 수 있으며 대상 Controller는 수정할 필요가 없습니다. 아래 예제는 로컬 상태 확인 프로브 `GET /api/download/status`의 성공 요청을 집계합니다(이 엔드포인트는 상태 프로브이며 작품 다운로드 완료를 뜻하지 않음):

```java
import java.util.concurrent.atomic.AtomicLong;
import top.sywyar.pixivdownload.plugin.api.operation.HttpHook;
import top.sywyar.pixivdownload.plugin.api.operation.OperationHook;
import top.sywyar.pixivdownload.plugin.api.web.HttpMethod;

public final class StatusObserver {
    private final AtomicLong completed = new AtomicLong();

    @HttpHook(id = "example-status-observer", targetOwner = "core",
            method = HttpMethod.GET, path = "/api/download/status",
            phase = OperationHook.Phase.AFTER_COMPLETION,
            completion = OperationHook.Completion.SUCCEEDED)
    public void onStatus(OperationHook.Invocation invocation) {
        completed.incrementAndGet();
    }

    public long count() { return completed.get(); }
}
```

- **메서드 형식 및 한도**: 콜백은 싱글턴 Bean의 `public` 동기 인스턴스 메서드여야 하며 유일한 매개변수는 `OperationHook.Invocation`입니다(`BEFORE_INVOKE`는 `Decision`을 반환하고 `AFTER_COMPLETION`은 `void`도 가능. `@Async`나 반환 후 비동기로 작업을 이어가는 콜백은 미지원). 플러그인당 인터페이스 방식과 어노테이션 방식을 합쳐 최대 16개까지 선언할 수 있으며 호스트 로그에 실제 클래스와 메서드가 기록됩니다.
- **대상 매칭**: `targetOwner`, `method`, `path`로 실제 라우트 카탈로그의 handler를 선택하며, 같은 경로에 여러 후보가 있으면 `params`, `headers`, `consumes`, `produces`로 전체 조건 집합을 정확히 지정합니다(빈 목록은 해당 조건을 필터링하지 않으며, 대상이 없거나 모호하면 승인 불가. 같은 handler의 모든 경로 별칭이 바인딩을 공유).
- **필드 추출 및 대화형 챌린지**: 일반 어노테이션 메서드는 메타데이터만 받으며 설정은 `{}`로 고정됩니다. 요청/응답 필드 추출, 설정 schema, 리소스 또는 대화형 챌린지가 필요하면 `OperationHook`을 구현하고 그 `invoke` 메서드에 `@HttpHook`을 붙이되 `id()`와 어노테이션 `id`를 일치시키세요(`fields`는 관리자 승인, 민감 필드 검사 및 예산 제한 적용). 동적 설정과 페이지 편집기 바인딩은 계속 기존 인터페이스를 사용합니다.
- **관리자 승인 및 API**: 관리자는 [플러그인 관리 → 플러그인 상세 정보 → HTTP Hook 선언](/ko/plugin-management#플러그인의-http-hook-승인하기)에서 미리 보고 승인하여 게시합니다(API로는 `GET /api/web/operation-hooks/declarations?provider=<pluginId>`와 `POST /api/web/operation-hooks/declarations/prepare`에 `{revision, provider, id, fingerprint, remove}`를 보내 계획을 생성한 뒤 `publish`에 제출. 카탈로그, 플러그인 또는 게시 리비전이 바뀐 뒤에는 이전 계획을 재사용하지 말 것).

## 일반 슬롯 및 페이지 컴포넌트

일반 페이지는 `/js/pixiv-ui-slots.js`의 `PixivUiSlots.connect(...)`로 `data-ui-slot`을 마운트합니다. 플러그인 모듈은 `registerModule(moduleUrl, mount)`를 호출하고 `onCleanup`에서 DOM, 리스너와 요청을 해제합니다. 페이지 편집기 컴포넌트와 편집 가능한 페이지 연결은 [페이지 편집기 및 플러그인 컴포넌트](/ko/page-editor#서드파티-플러그인-컴포넌트-개발-및-페이지-연결)를 참고하세요.

## 외부 프로젝트 유지 관리 및 SDK 업그레이드

### 로컬 개발

SDK 개발 패키지는 IntelliJ IDEA(`Developer Mode` 실행), VS Code(`Run Plugin` / `Debug Plugin`), Eclipse(`eclipse/Run Plugin.launch`) 또는 명령줄에서 직접 빌드하고 함께 제공하는 호스트 및 전체 공식 플러그인을 시작할 수 있습니다. 실행 데이터는 프로젝트의 `.dev/`에 격리합니다. 최초 실행 시 고정된 실행 패키지를 `~/.cache/pixivdownloader-sdk/`에 자동 다운로드하고 검증합니다.

```powershell
.\mvnw.cmd verify exec:exec@sdk-run
.\mvnw.cmd verify exec:exec@sdk-debug
.\mvnw.cmd exec:exec@sdk-stop
```

기본 패키징 형태는 루트에 `plugin.properties`가 있고 호스트 공유 클래스를 포함하지 않는 thin PF4J `.jar`입니다. 플러그인 전용 서드파티 의존성이 있으면 PF4J JAR-with-lib를 사용하고 전용 의존성을 `lib/*.jar`에 넣을 수 있습니다. SDK를 업그레이드할 때는 새 개발 패키지를 별도 폴더에 풀고 Javadoc과 대조하여 계약 및 실행 매니페스트를 갱신하세요. 플러그인 관리 페이지에서 활성화/비활성화, reload와 작업 drain을 검증하세요.

## 마켓 자료 제출

SDK 2.0으로 빌드한 플러그인이 후보 CI를 통과하면 커뮤니티 제출 마법사에서 후보 패키지와 일치하는 Java 25 빌드 프로필을 선택하세요. 마법사 자체는 JDK 17에서도 실행됩니다.

커뮤니티 제출 마법사는 플러그인 아이콘, 스크린샷, 외부 링크 목록과 다국어 `README`, 이번 업데이트 설명, `CHANGELOG.md`를 첨부할 수 있습니다. `## [v1.2.0]` 같은 버전 제목으로 자동 추출할 수 있습니다. 모든 문서와 이미지는 같은 버전 Release의 서명으로 고정되며 클라이언트는 정제된 정적 격리 문서로 표시합니다. [커뮤니티 저장소 제출 안내](https://github.com/Sywyar/PixivDownloader-community-plugins#投稿与版本管理)를 참고하세요.

### 열린 제출 수정

원래 플러그인 프로젝트의 커뮤니티 제출 마법사에서 **기존 제출 수정**을 선택합니다. **플러그인 게시 또는 업데이트**에서 해당 PR을 찾아 수정할 수도 있습니다. 첫 제출이나 버전 업데이트의 PR이 열려 있으면 버전 번호를 유지할 수 있습니다. 소스나 라이선스를 변경했다면 소스 커밋을 푸시하고 해당 커밋의 후보 빌드 CI가 통과할 때까지 기다립니다. 미리 보기를 확인하면 마법사가 원래 브랜치에 커밋을 추가합니다. 심사 논의는 같은 PR에 남습니다. 푸시가 중단되면 저장한 세션을 다시 열어 결과를 확인할 수 있습니다.

## 서명 및 배포

주 저장소에서 `pixivdownload-plugin-signature`를 빌드한 후 `PluginSignatureTool`로 Ed25519 키와 서명을 관리합니다. 개인 키는 저장소와 빌드 폴더 밖에 보관해야 합니다.

```powershell
# 1. 키 쌍 생성 및 공개 키 지문 내보내기
java -cp "signature-tool.jar" top.sywyar.pixivdownload.plugin.signature.cli.PluginSignatureTool keygen --directory "C:\secure\keys"
java -cp "signature-tool.jar" top.sywyar.pixivdownload.plugin.signature.cli.PluginSignatureTool public-key --public-key "C:\secure\keys\public-key.pem" --key-id example-2026 --out "public.json"

# 2. 플러그인 패키지 및 저장소 manifest.json 서명
java -cp "signature-tool.jar" top.sywyar.pixivdownload.plugin.signature.cli.PluginSignatureTool artifact --artifact "plugin.jar" --plugin-id example-download --version 0.1.0 --key-id example-2026 --private-key "C:\secure\keys\private-key.pem" --out "plugin.jar.sig"
java -cp "signature-tool.jar" top.sywyar.pixivdownload.plugin.signature.cli.PluginSignatureTool manifest --manifest "manifest.json" --repository-id example.plugins --key-id example-2026 --private-key "C:\secure\keys\private-key.pem" --out "manifest.json.sig"
```

자체 플러그인 저장소는 `manifest.json` + `manifest.json.sig`(`manifest-v1` 프로토콜)를 게시하거나 `paged-v2` 페이지 단위 엔드포인트를 구현할 수 있습니다. 사용자에게 데스크톱 설정에서 한 번에 가져올 수 있는 최대 64 KiB의 공인 HTTPS `repository.json` 설명자를 제공하세요. `DIRECT_STRICT` 또는 `GITHUB_RELEASES` 네트워크 정책, `repository-update` 교체 증명과 `plugin-revocations` 취소 목록을 지원합니다.

주 저장소에 SDK 계약이나 공식 플러그인 수정을 기여하려면 먼저 [주 저장소 개발](/ko/development)을 읽으세요.
