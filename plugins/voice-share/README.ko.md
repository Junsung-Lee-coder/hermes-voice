<div align="center">

# voice-share

[English](README.md) · **한국어**

</div>

## 하는 일

Hermes에 `voice-share` 플러그인(선택 사항)을 설치하면 Discord나 Hermes Desktop에서 나누던 대화를 폰과 워치에서 이어 갈 수 있습니다. 이전 대화 기록도 그대로 볼 수 있습니다.

## 필요한 것

Hermes Voice에 로그인할 때 공유할 대화와 같은 대시보드와 Hermes 프로필을 사용하세요. Hermes Agent 1.1.2에서 테스트했습니다. 따로 설치할 Python 패키지나 설정할 항목은 없습니다.

## 설치

Hermes가 실행 중인 컴퓨터에서 터미널을 열고 다음 명령을 실행합니다.

```sh
hermes plugins install Junsung-Lee-coder/hermes-voice/plugins/voice-share
```

Hermes는 플러그인 폴더만 내려받고 두 가지를 묻습니다. 둘 다 `y`를 입력합니다.

1. `Install anyway? Only continue if you trust the source. [y/N]` Hermes의 보안 검사가 `plugin.yaml:3`에서 `exfiltration` 주의 한 건을 표시합니다. 그 줄에 있는 플러그인 설명 문구가 검사 규칙에 걸리기 때문입니다.
2. `Enable 'voice-share' now? [y/N]`

스크립트에서 설치할 때는 설치 명령에 `--force --enable`을 붙이면 두 질문을 건너뜁니다.

- 다른 프로필에 설치하려면 `hermes -p <profile> plugins install Junsung-Lee-coder/hermes-voice/plugins/voice-share`를 사용합니다.
- 검토한 버전으로 고정하려면 설치 명령에 `--ref <commit>`을 붙입니다. `<commit>`에는 이 저장소의 커밋 SHA 40자리를 모두 입력합니다.
- `hermes plugins list`로 활성화 여부를 확인합니다. 꺼져 있으면 `hermes plugins enable voice-share`로 켭니다.

이미 실행 중인 게이트웨이는 플러그인을 바로 불러옵니다. Hermes는 Discord에 연결할 때 `/` 메뉴에 명령을 등록하므로, `hermes gateway restart`로 게이트웨이를 다시 시작하면 메뉴에도 명령이 나타납니다.

## 사용법

메시지가 하나 이상 있는 대화에서 쓸 수 있습니다. Discord나 Hermes Desktop에서 해당 대화를 열고 메시지를 보내듯 명령을 입력합니다. Discord 대화를 Desktop에서 열면 슬래시 명령이 작동하지 않으므로 Discord에서 입력하세요.

| 명령 | 하는 일 |
| --- | --- |
| `/voice-share` | 이 대화를 Hermes Voice와 공유합니다. |
| `/voice-status` | 이 대화를 공유 중인지 알려 줍니다. |
| `/voice-unshare` | 공유를 해제합니다. |

`/voice-share`를 보낸 뒤 폰의 대화 목록에서 **Refresh**를 누릅니다. 폰에 대화가 나타나면 워치에도 표시됩니다. `/voice-unshare`로 공유를 해제하면 다음 새로고침 때 앱 목록에서 빠지고 대화 자체는 그대로 남습니다.

`/new`로 새 대화를 시작하면 이전 대화는 계속 공유되고 새 대화는 공유되지 않습니다. 숨기거나 보관한 대화는 공유할 수 없습니다. 예약 작업, Kanban, 하위 에이전트, 앱의 라우팅 세션 같은 내부 세션도 마찬가지입니다.

공유하면 대화의 첫 세션에서 `created_source`가 앱의 표식인 `recorder-phone`으로 바뀝니다. 플러그인은 원래 라벨을 따로 저장해 두었다가 `/voice-unshare`를 보내면 복원합니다. 메시지와 제목, Discord 라우팅은 바뀌지 않습니다. Desktop 대화에 직접 표식을 달았다면 `/voice-unshare`를 보냈을 때 원래 라벨을 알 수 없다고 나옵니다. 이때는 [표식 안내](../../docs/created-source-marker.md)(영어)를 참고하세요.

## 대화창에 표시되는 내용

공유한 Discord 스레드에는 앱에서 글이나 음성으로 보낸 질문이 **Hermes Voice**라는 제목 아래 인용문으로 표시됩니다. Hermes의 답변도 같은 스레드에 올라옵니다. 첨부 파일은 `[image]`나 `[file: name]`으로 표시되며 서버 경로나 파일 내용은 나오지 않습니다.

Discord나 Desktop에서 직접 입력한 질문은 다시 올리지 않습니다. Desktop에서 시작한 대화는 앱과 Desktop 양쪽에서 그대로 이어집니다. 따로 메시지를 올릴 채팅방은 없습니다.

## 업데이트와 삭제

Hermes는 이 플러그인을 자동으로 업데이트하지 않습니다. `main` 브랜치의 최신 버전으로 바꾸려면 다음 명령을 실행하고, 설치할 때와 같은 보안 검사 질문에 `y`를 입력합니다.

```sh
hermes plugins update voice-share
```

`--ref`로 버전을 고정했다면 위 명령 대신 다음 명령에 새 커밋의 SHA 40자리를 모두 입력합니다.

```sh
hermes plugins install Junsung-Lee-coder/hermes-voice/plugins/voice-share --force --ref <new-commit>
```

파일을 남겨 두고 플러그인만 끄려면 `hermes plugins disable voice-share`를 실행합니다.

플러그인을 삭제해도 표식은 남으므로, 공유한 대화마다 먼저 `/voice-unshare`를 보냅니다. 그런 다음 플러그인을 꺼서 실행 중인 게이트웨이에서 내리고 삭제합니다.

```sh
hermes plugins disable voice-share
hermes plugins remove voice-share
```

## 테스트

테스트에는 소스에서 설치한 Hermes Agent의 Python 환경이 필요합니다. 테스트마다 임시 홈 디렉터리를 사용하며 네트워크나 모델, Discord 연결은 필요하지 않습니다. 저장소 루트에서 다음 명령을 실행합니다.

```sh
~/.hermes/hermes-agent/venv/bin/python -B plugins/voice-share/tests/test_voice_share.py
```

---

저장소와 같은 [MIT 라이선스](../../LICENSE)를 적용합니다.
