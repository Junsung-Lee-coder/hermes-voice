import importlib.util
import os
import queue
import sqlite3
import sys
import tempfile
import threading
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import Mock, patch


PLUGIN_DIR = Path(__file__).resolve().parents[1]
# The Hermes checkout containing the venv also contains persistence_assembly.
sys.path.insert(0, str(Path(sys.prefix).parent))
MARKER = "recorder-phone"
APP_SUBMISSION_ID = "0123456789ab4def8123456789abcdef"


class State(dict):
    def set(self, key, value):
        self[key] = value


class Context:
    def __init__(self):
        self.commands = {}
        self.options = {}
        self.hooks = {}
        self.state = State()
        self.in_delegated_child = Mock(return_value=False)
        self.fork_origin = Mock(return_value="")
        self.turn_client = Mock(return_value=None)
        self.post_message = Mock(return_value=SimpleNamespace(ok=True))

    def register_command(self, name, handler, *, description, busy_policy):
        self.commands[name] = handler
        self.options[name] = (description, busy_policy)

    def register_hook(self, name, callback):
        self.hooks[name] = callback


class VoiceShareTests(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory(prefix="voice #?% ")
        self.home = Path(self.enterContext(temporary))
        self.enterContext(patch.dict(os.environ, HERMES_HOME=str(self.home),
                                     HOME=str(self.home), TMPDIR=str(self.home)))
        # TemporaryDirectory has already cached the system temp directory.
        self.enterContext(patch.object(tempfile, "tempdir", str(self.home)))
        from persistence_assembly import open_persistence, profile_scope

        scope = profile_scope()
        self.assertEqual(scope.profile_dir, self.home)
        self.store = self.enterContext(open_persistence(scope, eager=True))
        self.db = sqlite3.connect(self.home / "state.db", isolation_level=None)
        self.addCleanup(self.db.close)
        self.db.row_factory = sqlite3.Row
        spec = importlib.util.spec_from_file_location("voice_share", PLUGIN_DIR / "__init__.py")
        self.plugin = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(self.plugin)
        self.ctx = Context()
        self.plugin.register(self.ctx)

    def create(self, sid="chat", source="discord", label=..., **fields):
        from persistence.conversation.sessions import NewSession

        self.store.sessions.create(NewSession(sid, source, **fields))
        if label is not ...:
            self.db.execute("UPDATE sessions SET created_source=? WHERE id=?", (label, sid))

    def row(self, sid="chat"):
        return dict(self.db.execute("SELECT * FROM sessions WHERE id=?", (sid,)).fetchone())

    def command(self, action, sid="chat", platform="discord"):
        handler = self.ctx.commands["voice-" + action]
        return handler("", session_id=sid, platform=platform, session_key="ignored")

    def test_registration(self):
        self.assertEqual(set(self.ctx.commands), {"voice-share", "voice-unshare", "voice-status"})
        for description, policy in self.ctx.options.values():
            self.assertTrue(description)
            self.assertEqual(policy, "dispatch")
        self.assertEqual(list(self.ctx.hooks), ["pre_llm_call"])

    def test_round_trip_changes_only_created_source(self):
        from persistence.conversation.messages import NewMessage

        self.create("discord", chat_id="42", thread_id="7", session_key="room",
                    user_id="5", origin={"platform": "discord"}, model="test")
        self.create("desktop", "local", "desktop")
        self.store.sessions.create_exclusive("legacy", source="local")
        self.create("blank", "local", "")
        self.create("unknown", "local", "unknown")
        for sid, original in (("discord", "discord"), ("desktop", "desktop"), ("legacy", None),
                              ("blank", ""), ("unknown", "unknown")):
            with self.subTest(sid=sid):
                platform = "discord" if sid == "discord" else "desktop"
                self.store.sessions.set_title(sid, f"Title {sid}")
                self.store.messages.append(sid, NewMessage("user", "Keep this message"))
                before = self.row(sid)
                self.assertEqual(before["created_source"], original)
                messages = self.db.execute("SELECT * FROM messages").fetchall()
                self.assertIn("created in the app", self.command("status", sid, platform))
                with patch.object(self.ctx.state, "set", wraps=self.ctx.state.set) as save:
                    reply = self.command("share", sid, platform)
                    for word in ("Shared", "Refresh", "phone", "watch", "/voice-unshare"):
                        self.assertIn(word, reply)
                    self.assertIn("already shared", self.command("share", sid, platform).lower())
                    save.assert_called_once_with(sid, {"created_source": original})
                self.assertEqual(self.row(sid), {**before, "created_source": MARKER})
                status = self.command("status", sid, platform)
                self.assertIn("Shared", status)
                for text in (reply, status):
                    self.assertEqual("replies also appear in this chat" in text,
                                     platform == "discord")
                self.assertIn("No longer shared", self.command("unshare", sid, platform))
                self.assertEqual(self.row(sid), before)
                self.assertEqual(self.db.execute("SELECT * FROM messages").fetchall(), messages)
                self.assertEqual(self.ctx.state[sid], {"created_source": original})
                self.assertIn("not shared", self.command("unshare", sid, platform))

    def test_compression_marks_only_root_and_skips_unmarked_children(self):
        self.create("root", "local", "desktop")
        self.store.sessions.end("root", "compression")
        self.create("middle", parent_session_id="root")
        self.store.sessions.end("middle", "compression")
        self.create(parent_session_id="middle")
        before = {sid: self.row(sid) for sid in ("root", "middle", "chat")}
        self.assertIn("Shared", self.command("share"))
        self.assertEqual(self.ctx.state, {"root": {"created_source": "desktop"}})
        self.assertEqual(self.row("root"), {**before["root"], "created_source": MARKER})
        self.assertEqual(self.row("middle"), before["middle"])
        self.assertEqual(self.row(), before["chat"])
        self.assertIn("Shared", self.command("status"))
        self.assertIn("No longer shared", self.command("unshare"))
        for sid, row in before.items():
            self.assertEqual(self.row(sid), row)

    def test_unshare_restores_copied_marker_and_rolls_back_on_partial_failure(self):
        from persistence.conversation.lineage import CompressionChild
        from persistence.conversation.messages import NewMessage

        self.create("root", "local", None)
        self.command("share", "root", "desktop")
        self.store.lineage.publish_compression_child(
            "root", CompressionChild("chat", "local"), [NewMessage("user", "Summary")],
            require_compression_lease=False,
        )
        # Hermes can insert the child before closing the parent. Exercise the equality edge.
        self.db.execute("UPDATE sessions SET started_at=? WHERE id='chat'",
                        (self.row("root")["ended_at"],))
        before = {sid: self.row(sid) for sid in ("root", "chat")}
        self.assertEqual(before["chat"]["created_source"], MARKER)
        self.db.execute("""CREATE TRIGGER skip_child BEFORE UPDATE OF created_source ON sessions
                           WHEN old.id='chat' BEGIN SELECT RAISE(IGNORE); END""")
        self.assertIn("try again", self.command("unshare", platform="desktop"))
        self.assertEqual(self.row("root"), before["root"])
        self.assertEqual(self.row(), before["chat"])
        self.db.execute("DROP TRIGGER skip_child")
        self.assertIn("No longer shared", self.command("unshare", platform="desktop"))
        for sid, row in before.items():
            self.assertEqual(self.row(sid), {**row, "created_source": None})

    def test_non_compression_edges_stop_at_child(self):
        self.create("parent", label=MARKER)
        self.create(parent_session_id="parent")
        start = self.row()["started_at"]
        for reason, end in (("reset", start), ("compression", None), ("compression", start + 1)):
            with self.subTest(reason=reason, end=end):
                self.db.execute("UPDATE sessions SET end_reason=?, ended_at=? WHERE id='parent'",
                                (reason, end))
                self.assertIn("Not shared", self.command("status"))

    def test_lineage_stops_after_64_hops_and_before_revisiting_a_row(self):
        self.db.executemany(
            """INSERT INTO sessions (id, source, created_source, parent_session_id,
                                     started_at, ended_at, end_reason)
               VALUES (?, 'discord', ?, ?, 1, 1, 'compression')""",
            [(str(i), "discord" if i else MARKER, str(i - 1) if i else None) for i in range(66)],
        )
        self.assertIn("Shared", self.command("status", "64"))
        self.assertIn("Not shared", self.command("status", "65"))
        self.db.execute("UPDATE sessions SET parent_session_id='1' WHERE id='0'")
        self.assertIn("Shared", self.command("status", "1"))
        self.assertIn("unknown", self.command("unshare", "1", "desktop"))

    def test_branch_and_reset_find_nearest_record_after_parent_unshares(self):
        from persistence.conversation.sessions import SessionLineageKind

        self.create("parent", "local", "desktop")
        self.command("share", "parent", "desktop")
        self.create("branch", "local", MARKER, parent_session_id="parent",
                    lineage_kind=SessionLineageKind.BRANCH)
        self.create("reset", "local", MARKER, parent_session_id="branch",
                    lineage_kind=SessionLineageKind.RESET)
        self.command("unshare", "parent", "desktop")
        self.assertIn("No longer shared", self.command("unshare", "reset", "desktop"))
        self.assertEqual(self.row("reset")["created_source"], "desktop")
        self.assertEqual(self.row("branch")["created_source"], MARKER)
        self.assertIn("No longer shared", self.command("unshare", "branch", "desktop"))
        self.assertEqual(self.row("branch")["created_source"], "desktop")
        self.assertEqual(self.ctx.state, {"parent": {"created_source": "desktop"}})

    def test_manual_marker_only_falls_back_to_matching_messaging_platform(self):
        self.create(label=MARKER)
        before = self.row()
        self.assertIn("Already shared", self.command("share"))
        self.assertFalse(self.ctx.state)
        self.assertIn("unknown", self.command("unshare", platform="telegram"))
        self.assertEqual(self.row(), before)
        self.assertIn("No longer shared", self.command("unshare"))
        self.assertEqual(self.row(), {**before, "created_source": "discord"})
        for source in (MARKER, "local", "desktop"):
            self.create(source, source, MARKER)
            before = self.row(source)
            reply = self.command("unshare", source, "desktop")
            self.assertIn("not set by /voice-share", reply)
            self.assertIn("unknown", reply)
            self.assertEqual(self.row(source), before)
        self.assertIn("unknown", self.command("unshare", MARKER, MARKER))

    def test_nearest_record_takes_precedence_over_platform_and_older_records(self):
        self.create("parent", label=MARKER)
        self.create("branch", label=MARKER, parent_session_id="parent")
        self.create(label=MARKER, parent_session_id="branch")
        self.ctx.state.set("parent", {"created_source": "desktop"})
        self.ctx.state.set("branch", {"created_source": None})
        self.command("unshare")
        self.assertIsNone(self.row()["created_source"])
        self.assertEqual(self.row("branch")["created_source"], MARKER)

    def test_refuse_hidden_and_archived_callers_and_report_archive(self):
        self.create("root")
        self.store.sessions.end("root", "compression")
        self.create(parent_session_id="root")
        for flag in ("hidden", "archived"):
            with self.subTest(flag=flag):
                self.db.execute(f"UPDATE sessions SET {flag}=1 WHERE id='chat'")
                before = self.row(), self.row("root")
                self.assertIn(flag, self.command("share"))
                self.assertEqual((self.row(), self.row("root")), before)
                self.assertFalse(self.ctx.state)
                self.db.execute(f"UPDATE sessions SET {flag}=0 WHERE id='chat'")
        self.command("share")
        self.store.sessions.set_archived("chat", True, notify=False)
        self.assertIn("until unarchived", self.command("status"))
        self.assertIn("No longer shared", self.command("unshare"))

    def test_refuse_special_sources_and_labels(self):
        for label in ("subagent", "kanban", "cron", "acp", "tool", "oneshot",
                      "recorder-phone-router", "telegram"):
            for source, original in (("discord", label), (label, "discord")):
                with self.subTest(source=source, original=original):
                    sid = f"{source}-{original}"
                    self.create(sid, source, original)
                    before = self.row(sid)
                    self.assertIn("ordinary", self.command("share", sid))
                    self.assertEqual(self.row(sid), before)
        self.assertFalse(self.ctx.state)

    def test_platform_match_cannot_expose_protected_labels(self):
        for label in ("subagent", "kanban", "cron", "acp", "tool", "oneshot",
                      "recorder-phone-router"):
            with self.subTest(platform=label):
                self.create(label, "local", label)
                self.assertIn("ordinary", self.command("share", label, label))
                self.assertEqual(self.row(label)["created_source"], label)
        self.assertFalse(self.ctx.state)
        self.create(source="telegram")
        self.assertIn("Shared", self.command("share", platform="telegram"))

    def test_connection_modes_and_transaction_boundaries(self):
        self.create()
        connect = sqlite3.connect
        traces = []

        def trace(path, *, uri, timeout):
            db = connect(path, uri=uri, timeout=timeout)
            statements = []
            db.set_trace_callback(statements.append)
            traces.append((path, uri, timeout, db, statements))
            return db

        with patch("sqlite3.connect", side_effect=trace):
            for action in ("share", "status", "unshare"):
                self.command(action)
        self.assertEqual(len(traces), 3)
        for (path, uri, timeout, db, statements), mode in zip(traces, ("rw", "ro", "rw")):
            self.assertTrue(uri)
            self.assertEqual(timeout, 5)
            self.assertTrue(path.endswith(f"?mode={mode}"))
            with self.assertRaises(sqlite3.ProgrammingError):
                db.execute("SELECT 1")
            if mode == "rw":
                self.assertIn("PRAGMA wal_autocheckpoint=0", statements)
                self.assertEqual(statements.count("BEGIN IMMEDIATE"), 1)
                self.assertEqual(statements.count("COMMIT"), 1)
            else:
                self.assertFalse(any(sql.startswith("UPDATE") for sql in statements))

    def test_missing_session_and_profile_without_store(self):
        for handler in self.ctx.commands.values():
            self.assertIn("Send a message first", handler(""))
            self.assertIn("Send a message first", handler("", session_id="missing"))
        self.create()
        other = self.home / "another profile"
        other.mkdir()
        path = other / "state.db"
        with patch.dict(os.environ, HERMES_HOME=str(other)):
            for action in ("share", "unshare", "status"):
                self.assertIn("try again", self.command(action))
                self.assertFalse(path.exists())
            path.write_bytes(b"invalid database")
            self.assertIn("try again", self.command("share"))
            self.assertEqual(path.read_bytes(), b"invalid database")
        self.assertEqual(self.row()["created_source"], "discord")

    def test_locked_database(self):
        self.create()
        before = self.row()
        self.db.execute("BEGIN IMMEDIATE")
        try:
            self.assertIn("try again", self.command("share"))
        finally:
            self.db.rollback()
        self.assertEqual(self.row(), before)
        self.assertFalse(self.ctx.state)

    def test_failed_save_never_marks_the_conversation(self):
        self.create()
        before = self.row()
        with patch.object(self.ctx.state, "set", side_effect=OSError):
            self.assertIn("try again", self.command("share"))
        self.assertEqual(self.row(), before)
        self.assertIn("Shared", self.command("share"))

    def hook(self, message="Question", *, platform="discord", sid="chat"):
        result = self.ctx.hooks["pre_llm_call"](
            session_id=sid, platform=platform, user_message=message, turn_id="ignored"
        )
        self.assertIsNone(result)

    def attach(self, *, author=None, submission_id=APP_SUBMISSION_ID, surface=None, finite=False):
        from gateway.platforms.event import MessageEvent
        from gateway.session_context import _SESSION_TURN_EVENT
        from gateway.session_display import submission_turn_scope
        from gateway.session_finite import finite_turn_scope
        from gateway.session_ingress import admission_author, viewer_turn
        from gateway.session_surface import surface_turn_scope

        event = MessageEvent(text="Question", message_id="admission")
        self.addCleanup(viewer_turn.reset, viewer_turn.set(object()))
        self.addCleanup(admission_author.reset, admission_author.set(author))
        self.addCleanup(_SESSION_TURN_EVENT.reset, _SESSION_TURN_EVENT.set(event))
        self.enterContext(submission_turn_scope(event.message_id, submission_id))
        self.enterContext(surface_turn_scope({"surface": surface} if surface is not None else None))
        self.enterContext(finite_turn_scope(finite))

    def test_hook_mirrors_typed_app_question(self):
        self.attach()
        self.create(label=MARKER)
        self.assertEqual(self.mirrored("Question"), "**Hermes Voice**\n> Question")

    def test_hook_mirrors_live_voice_app_question(self):
        self.attach(surface="voice-live")
        self.create(label=MARKER)
        self.assertEqual(self.mirrored("Question"), "**Hermes Voice**\n> Question")

    def test_hook_mirrors_relay_envelope_pasted_in_app(self):
        self.attach()
        self.create(label=MARKER)
        message = "[relay-tool] relay-wake:123\n<relay>Question</relay>"
        self.assertEqual(self.mirrored(message),
                         "**Hermes Voice**\n> [relay-tool] relay-wake:123\n> <relay>Question</relay>")

    def assert_hook_skips_before_store(self):
        with patch.object(self.plugin, "_store", wraps=self.plugin._store) as store:
            with patch("threading.Thread") as thread:
                self.hook()
                thread.assert_not_called()
            store.assert_not_called()
        self.ctx.post_message.assert_not_called()

    def test_hook_skips_non_app_admissions(self):
        self.create(label=MARKER)
        for case, metadata in (
            ("wake", {"author": {"is_bot": True}, "submission_id": "relay-wake:123"}),
            ("bot author", {"author": {"is_bot": True}}),
            ("declared non-bot author", {"author": {"is_bot": False}}),
            ("namespaced id", {"submission_id": "relay:" + APP_SUBMISSION_ID}),
            ("missing id", {"submission_id": None}),
            ("uppercase id", {"submission_id": APP_SUBMISSION_ID.upper()}),
            ("short id", {"submission_id": APP_SUBMISSION_ID[:-1]}),
            ("non-hex id", {"submission_id": "g" * 32}),
            ("CLI surface", {"surface": "cli"}),
            ("finite", {"finite": True}),
            ("unbound finite", {"finite": None}),
        ):
            with self.subTest(case=case):
                self.attach(**metadata)
                self.assert_hook_skips_before_store()

    def test_hook_skips_leftover_steer_in_app_admission(self):
        from gateway.platforms.event import MessageEvent
        from gateway.session_context import _SESSION_TURN_EVENT
        from gateway.session_display import admission_submission

        self.attach()
        self.create(label=MARKER)
        self.assertEqual(admission_submission(_SESSION_TURN_EVENT.get()),
                         {"submission_id": APP_SUBMISSION_ID})
        steer = MessageEvent(text="Question", message_id="steer")
        self.addCleanup(_SESSION_TURN_EVENT.reset, _SESSION_TURN_EVENT.set(steer))
        self.assertEqual(admission_submission(_SESSION_TURN_EVENT.get()), {})
        self.assert_hook_skips_before_store()

    def test_hook_warns_and_skips_when_gateway_name_is_missing(self):
        from gateway import session_context, session_display, session_finite, session_ingress, session_surface

        self.attach()
        self.create(label=MARKER)
        for module, name in (
            (session_ingress, "viewer_turn"),
            (session_ingress, "admission_author"),
            (session_finite, "finite_turn_required"),
            (session_surface, "_surface_turn"),
            (session_context, "_SESSION_TURN_EVENT"),
            (session_display, "admission_submission"),
        ):
            with self.subTest(name=name), patch.dict(vars(module)):
                delattr(module, name)
                with self.assertLogs(self.plugin.log, "WARNING") as logs:
                    self.assert_hook_skips_before_store()
                self.assertIn("Voice hook failed: ImportError", logs.output[0])

    def test_hook_skips_local_platforms_and_missing_viewer_before_context_checks(self):
        from gateway.session_ingress import viewer_turn

        with patch.object(self.plugin, "_store") as store:
            self.assertIsNone(viewer_turn.get())
            self.hook()
            self.attach()
            with patch.dict(sys.modules, {"gateway.session_ingress": None}):
                with self.assertNoLogs(self.plugin.log):
                    for platform in ("", "local", "cli", "tui", "gui", "desktop", "acp"):
                        self.hook(platform=platform)
                with self.assertLogs(self.plugin.log, "WARNING") as logs:
                    self.hook()
                self.assertIn("ModuleNotFoundError", logs.output[0])
            self.ctx.in_delegated_child.assert_not_called()
            store.assert_not_called()
        self.ctx.post_message.assert_not_called()

    def test_hook_skips_delegates_forks_and_announced_clients_before_store(self):
        self.attach()
        with patch.object(self.plugin, "_store") as store:
            self.ctx.in_delegated_child.return_value = True
            self.hook()
            self.ctx.fork_origin.assert_not_called()
            self.ctx.in_delegated_child.return_value = False
            self.ctx.fork_origin.return_value = "side question"
            self.hook()
            self.ctx.turn_client.assert_not_called()
            self.ctx.fork_origin.return_value = ""
            for client in ({"name": "Desktop"}, {"name": "Webapp"}, {}):
                self.ctx.turn_client.return_value = client
                self.hook()
            store.assert_not_called()
        self.ctx.post_message.assert_not_called()

    def test_hook_requires_shared_root_and_nonempty_text(self):
        self.attach()
        self.create("root")
        self.store.sessions.end("root", "compression")
        self.create(label=MARKER, parent_session_id="root")
        with patch("threading.Thread") as thread:
            self.hook(sid="missing")
            self.hook()
            self.command("share")
            for empty in (None, "  \n", [], [{"type": "image_url", "text": "ignored"}],
                          [{"type": "text", "text": "  "}, {"type": "text", "text": None}]):
                self.hook(empty)
            thread.assert_not_called()
        self.ctx.post_message.assert_not_called()

    def mirrored(self, message, *, error=None, failure=None):
        from gateway.session_ingress import viewer_turn

        posts = queue.Queue()

        def post(text):
            posts.put((threading.current_thread(), viewer_turn.get(), text))
            if failure:
                raise failure
            return SimpleNamespace(ok=not error, error=error)

        self.ctx.post_message.side_effect = post
        self.hook(message)
        thread, viewer, text = posts.get(timeout=2)
        self.assertIsNot(thread, threading.current_thread())
        self.assertTrue(thread.daemon)
        self.assertIs(viewer, viewer_turn.get())
        thread.join(timeout=2)
        self.assertFalse(thread.is_alive())
        return text

    def test_hook_quotes_every_line_and_keeps_viewer_context(self):
        self.attach()
        self.create("root", label=MARKER)
        self.store.sessions.end("root", "compression")
        self.create(parent_session_id="root")
        self.assertEqual(self.mirrored("  First\r\n\nLast  "),
                         "**Hermes Voice**\n> First\n> \n> Last")
        parts = [{"type": "text", "text": "  Hello"}, {"type": "image", "text": "private"},
                 {"type": "text", "text": "second\nthird "}]
        self.assertEqual(self.mirrored(parts), "**Hermes Voice**\n> Hello\n> second\n> third")
        self.assertEqual(self.ctx.post_message.call_count, 2)

    def test_attachments_are_named_without_paths_or_contents(self):
        home = "/srv/hermes/home"
        body = "\n\n--- Attached Context ---\n\n\U0001f4c4 @file:/x/a.txt (4 tokens)\n```\nsecret\n```"
        for message, shown in (
            (f"[Sam] \n@image:{home}/upload_1.png", "[Sam] \n[image]"),
            (f"@image:{home}/1.png\n@image:`{home}/my 2.png`", "[image]\n[image]"),
            (f"[Sam] see image\n@image:{home}/upload_1.png", "[Sam] see image\n[image]"),
            (f"[Sam] @file:{home}/attachments/note.txt\nsee file\n\nlast{body}",
             "[Sam] [file: note.txt]\nsee file\n\nlast"),
            (f"@file:`{home}/attachments/my note.txt`{body}", "[file: my note.txt]"),
            ("@file:attachments/note.txt\nsee file", "[file: note.txt]\nsee file"),
            ("@file:a.py ok\n\n--- Context Warnings ---\n- @file:a.py: file not found", "@file:a.py ok"),
            ("read @url:https://example.com/a\n\n--- Attached Context ---\n\n\U0001f310 whole page",
             "read @url:https://example.com/a"),
            (f"What is it?\n\n[Image attached at: {home}/1.png]", "What is it?\n\n[image]"),
            (f"listen\n\n[Audio attached at: {home}/a.mp3 | 0m40s]", "listen\n\n[audio]"),
            (f"[The user attached an image: 1.png]\n[Examine it with the vision_analyze tool using image_url: "
             f"{home}/1.png]\n\nwhat is this", "[image]\n\nwhat is this"),
            (f"[The user sent a document: 'a.pdf'. It is saved at: {home}/a.pdf. Read it.]\n\nsummary",
             "[document]\n\nsummary"),
        ):
            with self.subTest(message=message):
                self.assertEqual(self.plugin._text(message), shown)

    def test_typed_words_stay_as_typed(self):
        for words in ("mail me@file:x or a/@image:y", "see @file:src/main.py and @url:https://example.com/a",
                      "one\n\n--- Attached Context ---\n\ntwo", "[image] of [the user] in /srv/a",
                      "Image attached at: noon", "[note] The user sent an image"):
            with self.subTest(words=words):
                self.assertEqual(self.plugin._text(words), words)

    def test_hook_and_post_failures_log_only_codes_or_types(self):
        self.attach()
        self.create(label=MARKER)
        with self.assertLogs(self.plugin.log, "WARNING") as logs:
            self.mirrored("private question", error="send_failed")
            self.mirrored("private question", failure=OSError("private details"))
            self.ctx.turn_client.side_effect = RuntimeError("private details")
            self.hook("private question")
        self.assertEqual(len(logs.records), 3)
        for record, code in zip(logs.records, ("send_failed", "OSError", "RuntimeError")):
            self.assertIn(code, record.getMessage())
            self.assertNotIn("private", record.getMessage())
            self.assertIsNone(record.exc_info)


if __name__ == "__main__":
    unittest.main()
