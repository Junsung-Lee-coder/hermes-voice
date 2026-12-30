import contextvars
import logging
import re
import sqlite3
import threading
from contextlib import closing, contextmanager

import hermes_constants


log = logging.getLogger(__name__)
MARKER = "recorder-phone"
MAX_HOPS = 64
LOCAL_CHATS = {"local", "cli", "tui", "gui", "desktop"}
LOCAL_PLATFORMS = LOCAL_CHATS | {"", "acp"}
PROTECTED = {"subagent", "kanban", "cron", "acp", "tool", "oneshot", "recorder-phone-router"}
MISSING = "No stored conversation yet. Send a message first."
NOTICE = " Questions sent from the app and their replies also appear in this chat."
# Hermes names attachments by server path and appends the contents of attached files to the message.
_EXPANSION = re.compile(r"\n\n--- (?:Context Warnings ---\n- |Attached Context ---\n\n).*", re.S)
_REFERENCE = re.compile(
    r"""(?<![\w/])@(image|file|folder):(?:`([^`\n]+)`|"([^"\n]+)"|'([^'\n]+)'|(\S+))"""
)
_NOTE = re.compile(
    r"\[(?:The user (?:sent|attached) an? |(?=(?:image|audio|video) attached))"
    r"(image|audio|video|text document|document)\b.*\]$", re.I | re.M
)
_HINT = re.compile(r"^\[Examine it with the vision_analyze tool .*\]\n?", re.M)


@contextmanager
def _store(write=False):
    path = hermes_constants.get_hermes_home() / "state.db"
    mode = "rw" if write else "ro"
    uri = f"{path.absolute().as_uri()}?mode={mode}"
    with closing(sqlite3.connect(uri, uri=True, timeout=5)) as db, db:
        db.row_factory = sqlite3.Row
        if write:
            db.execute("PRAGMA wal_autocheckpoint=0")
        db.execute("BEGIN IMMEDIATE" if write else "BEGIN")
        yield db


def _lineage(db, session_id):
    seen = set()
    while session_id and session_id not in seen:
        row = db.execute(
            "SELECT id, parent_session_id, started_at, ended_at, end_reason, "
            "source, created_source, hidden, archived FROM sessions WHERE id = ?",
            (session_id,),
        ).fetchone()
        if row is None:
            break
        yield row
        seen.add(session_id)
        session_id = row["parent_session_id"]


def _chain(db, session_id):
    chain = []
    for row in _lineage(db, session_id):
        if chain and not (
            row["end_reason"] == "compression"
            and row["ended_at"] is not None
            and chain[-1]["started_at"] >= row["ended_at"]
        ):
            break
        chain.append(row)
        if len(chain) == MAX_HOPS + 1:
            break
    return chain


def _set_label(db, row, label):
    changed = db.execute(
        "UPDATE sessions SET created_source = ? WHERE id = ? AND created_source IS ?",
        (label, row["id"], row["created_source"]),
    )
    if changed.rowcount != 1:
        raise sqlite3.IntegrityError("Session label was not updated")


def _share(ctx, db, chain, platform):
    current, root = chain[0], chain[-1]
    original = root["created_source"]
    if original == MARKER:
        return "Already shared with Hermes Voice."
    if current["hidden"]:
        return "This conversation is hidden and cannot be shared."
    if current["archived"] == 1:
        return "This conversation is archived. Unarchive it first."
    # Hermes can pass a protected source (for example, acp) as the platform too.
    sources = LOCAL_CHATS if platform in PROTECTED else LOCAL_CHATS | {platform}
    if current["source"] not in sources or original not in sources | {None, "", "unknown"}:
        return "Only ordinary chats can be shared with Hermes Voice."

    ctx.state.set(root["id"], {"created_source": original})
    _set_label(db, root, MARKER)
    reply = ("Shared with Hermes Voice. Refresh the conversation list on your phone. "
             "The watch will show it after the phone does. Undo with /voice-unshare.")
    return reply if platform in LOCAL_PLATFORMS else reply + NOTICE


def _original(ctx, db, root, platform):
    # Branch and reset children can inherit the marker without a record of their own.
    for row in _lineage(db, root["id"]):
        record = ctx.state.get(row["id"])
        if record is not None:
            return record
    if platform not in LOCAL_PLATFORMS and root["source"] == platform and platform != MARKER:
        return {"created_source": root["source"]}


def _unshare(ctx, db, chain, platform):
    root = chain[-1]
    if root["created_source"] != MARKER:
        return "This conversation is not shared."
    record = _original(ctx, db, root, platform)
    if record is None:
        return "The marker was not set by /voice-share, so the original label is unknown."
    for row in reversed(chain):
        if row["created_source"] == MARKER:
            _set_label(db, row, record["created_source"])
    return ("No longer shared. The app will drop it at the next refresh. "
            "The conversation is unchanged here.")


def _status(_ctx, _db, chain, platform):
    if chain[-1]["created_source"] != MARKER:
        return "Not shared. Conversations created in the app are listed there anyway."
    reply = "Shared with Hermes Voice."
    if chain[0]["archived"] == 1:
        reply += " It is archived and will not be listed until unarchived."
    return reply if platform in LOCAL_PLATFORMS else reply + NOTICE


def _handler(ctx, action):
    def handler(raw_args, *, session_id="", platform="", **_):
        if not session_id:
            return MISSING
        try:
            with _store(write=action is not _status) as db:
                chain = _chain(db, session_id)
                return action(ctx, db, chain, platform) if chain else MISSING
        except (sqlite3.Error, OSError, ValueError, RuntimeError):
            return "Could not access the conversation store. Please try again."

    return handler


def _text(message):
    if isinstance(message, list):
        message = "\n".join(
            part["text"] for part in message
            if isinstance(part, dict) and part.get("type") == "text"
            and isinstance(part.get("text"), str)
        )
    if not isinstance(message, str):
        return ""
    if "@" in message.partition("\n\n--- ")[0]:
        message = _EXPANSION.sub("", message)
    message = _HINT.sub("", _NOTE.sub(lambda note: f"[{note[1].split()[-1].lower()}]", message))
    return _REFERENCE.sub(_attachment, message).strip()


def _attachment(reference):
    kind = reference[1]
    path = next(value for value in reference.groups()[1:] if value)
    if kind == "image":
        return "[image]"
    if not path.startswith(("/", "~", "attachments/")):
        return reference[0]
    return f"[{kind}: {path.rstrip('/').rpartition('/')[2]}]"


def _post(ctx, message):
    try:
        handle = ctx.post_message(message)
        if not handle.ok:
            log.warning("Voice post failed: %s", handle.error)
    except Exception as exc:
        log.warning("Voice post failed: %s", type(exc).__name__)


def _is_app_turn():
    # Relays also submit without a client label. A leftover steer inherits the app's
    # context, but only the admission's own event carries its submission ID.
    from gateway.session_context import _SESSION_TURN_EVENT
    from gateway.session_display import admission_submission
    from gateway.session_finite import finite_turn_required
    from gateway.session_ingress import admission_author, viewer_turn
    from gateway.session_surface import _surface_turn

    if viewer_turn.get() is None or admission_author.get() is not None:
        return False
    if finite_turn_required() is not False:
        return False
    if (_surface_turn.get() or {}).get("surface") not in (None, "voice-live"):
        return False
    submission_id = admission_submission(_SESSION_TURN_EVENT.get()).get("submission_id")
    return isinstance(submission_id, str) and re.fullmatch(r"[0-9a-f]{32}", submission_id) is not None


def register(ctx):
    for name, action, description in (
        ("voice-share", _share, "Share this conversation with Hermes Voice."),
        ("voice-unshare", _unshare, "Stop sharing this conversation with Hermes Voice."),
        ("voice-status", _status, "Check whether this conversation is shared with Hermes Voice."),
    ):
        ctx.register_command(
            name, _handler(ctx, action), description=description, busy_policy="dispatch"
        )

    def pre_llm_call(*, session_id="", user_message="", platform="", **_):
        try:
            if platform in LOCAL_PLATFORMS:
                return
            if not _is_app_turn():
                return
            if ctx.in_delegated_child() or ctx.fork_origin():
                return
            if ctx.turn_client() is not None:
                return
            with _store() as db:
                chain = _chain(db, session_id)
            if not chain or chain[-1]["created_source"] != MARKER:
                return
            text = _text(user_message)
            if not text:
                return
            message = "**Hermes Voice**\n" + "\n".join("> " + line for line in text.splitlines())
            threading.Thread(
                target=contextvars.copy_context().run, args=(_post, ctx, message), daemon=True
            ).start()
        except Exception as exc:
            log.warning("Voice hook failed: %s", type(exc).__name__)

    ctx.register_hook("pre_llm_call", pre_llm_call)
