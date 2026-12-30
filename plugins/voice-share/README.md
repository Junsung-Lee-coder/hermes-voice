<div align="center">

# voice-share

**English** · [한국어](README.ko.md)

</div>

## What it does

The optional `voice-share` plugin lets you continue the same Discord or Hermes Desktop conversation on the Phone and Watch, with its history intact.

## Requirements

In Hermes Voice, sign in to the same dashboard and Hermes profile as the conversation you want to share. The plugin was tested with Hermes Agent 1.1.2 and has no Python dependencies or settings.

## Install

Run this in a terminal on the computer running Hermes.

```sh
hermes plugins install Junsung-Lee-coder/hermes-voice/plugins/voice-share
```

Hermes downloads only the plugin folder and asks two questions. Answer `y` to both.

1. `Install anyway? Only continue if you trust the source. [y/N]` Hermes's security scan reports one caution, `exfiltration` at `plugin.yaml:3`. The wording of the plugin's one-line description there matches one of the scan's rules.
2. `Enable 'voice-share' now? [y/N]`

In a script, add `--force --enable` to the install command to answer both.

- For another profile, use `hermes -p <profile> plugins install Junsung-Lee-coder/hermes-voice/plugins/voice-share`.
- To pin a reviewed version, add `--ref <commit>`. Replace `<commit>` with the full 40-character commit SHA from this repository.
- Check `hermes plugins list`. If the plugin is disabled, run `hermes plugins enable voice-share`.

A running gateway loads the plugin immediately. Discord's `/` menu lists the commands after the next gateway restart (`hermes gateway restart`) because Hermes registers them when it connects to Discord.

## Use

The conversation needs at least one message. Type commands as messages in that conversation in Discord or Hermes Desktop. Desktop doesn't accept slash commands in Discord conversations, so enter those in Discord.

| Command | What it does |
| --- | --- |
| `/voice-share` | Shares this conversation with Hermes Voice. |
| `/voice-status` | Tells you whether it's shared. |
| `/voice-unshare` | Stops sharing it. |

After `/voice-share`, tap **Refresh** in the Phone's conversation list. The conversation appears on the Phone first, then on the Watch. After `/voice-unshare`, the app drops it at the next refresh. The conversation itself stays intact.

`/new` starts an unshared conversation. The earlier one stays shared. You can't share hidden or archived conversations, or internal sessions such as scheduled jobs, Kanban, sub-agents and the app's routing session.

Sharing sets `created_source` on the first session to the app's marker, `recorder-phone`. The plugin saves the original label in its own state and restores it on `/voice-unshare`. Messages, titles and Discord routing stay unchanged. If you marked a Desktop conversation by hand, `/voice-unshare` reports that the original label is unknown. Follow the [marker guide](../../docs/created-source-marker.md) in that case.

## What appears in the chat

In a shared Discord thread, questions you type or speak in the app appear as quotes under **Hermes Voice**. Hermes's replies appear in the same thread. Attachments appear as `[image]` or `[file: name]`, without server paths or file contents.

Questions typed in Discord or Desktop aren't repeated. Desktop and the app show the same conversation, with no separate chat to post to.

## Update and remove

Hermes doesn't update this plugin by itself. To get the newest version from `main`, run the command below and answer `y` to the same scan question.

```sh
hermes plugins update voice-share
```

If you pinned a version with `--ref`, switch to another commit with its full SHA instead.

```sh
hermes plugins install Junsung-Lee-coder/hermes-voice/plugins/voice-share --force --ref <new-commit>
```

To turn the plugin off and keep its files, run `hermes plugins disable voice-share`.

Removal leaves the markers in place, so first send `/voice-unshare` in each shared conversation. Then disable the plugin, which unloads it from the running gateway, and remove it.

```sh
hermes plugins disable voice-share
hermes plugins remove voice-share
```

## Tests

From the repository root, run the tests with the Python environment from a Hermes Agent source install. They use temporary homes and need no network, model or Discord connection.

```sh
~/.hermes/hermes-agent/venv/bin/python -B plugins/voice-share/tests/test_voice_share.py
```

---

The repository's [MIT license](../../LICENSE) applies.
