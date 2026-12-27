"""在真实 SQLite 上回放 Android 调度器的认领、续租与回收 SQL。"""

import pathlib
import re
import sqlite3
import tempfile
import unittest


ROOT = pathlib.Path(__file__).resolve().parents[1]
SOURCE = ROOT / "app/src/main/java/com/coda/mobileui/core/AutomationCore.kt"
KERNEL_SCHEMA = ROOT / "kernel/zcode/packages/services/src/session/tasksDatabase/schema-v1.ts"


def scheduler_sql():
    # 直接执行 Kotlin 常量，避免测试维护另一套 SQL。
    statements = {}
    for name, sql in re.findall(r'const val (\w+) = """(.*?)"""', SOURCE.read_text(), re.S):
        for key, value in statements.items():
            sql = sql.replace("$" + key, value)
        statements[name] = sql
    return statements


class AutomationStoreTest(unittest.TestCase):
    def create_schema(self):
        schema = SOURCE.read_text().split("private val schemaStatements =", 1)[1].split("CREATE INDEX", 1)[0]
        self.db.execute("".join(re.findall(r'"([^"]+)"', schema)))

    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.path = pathlib.Path(folder.name) / "tasks-index.sqlite"
        self.db = sqlite3.connect(self.path)
        self.addCleanup(lambda: self.db.close())
        self.sql = scheduler_sql()
        # 从原建表语句升级一行已存在的任务，覆盖旧库的版本默认值。
        self.create_schema()
        self.db.execute("""INSERT INTO automations(automation_id, prompt, cron_expr, workspace_key,
            workspace_path, next_run_at, created_at, updated_at) VALUES ('a','old','* * * * *','w','w',1,0,0)""")
        additions = SOURCE.read_text().split("val additions =", 1)[1].split("for (definition", 1)[0]
        for column in re.findall(r'"([^"]+)"', additions):
            self.db.execute("ALTER TABLE automations ADD COLUMN " + column)

    def claim(self, revision="", owner="owner", now=10):
        return self.db.execute(self.sql["CLAIM"], (
            now, owner, now + 60, owner + "-cmd", owner, now, "a", revision, now,
        )).rowcount

    def due(self, now=100):
        return self.db.execute("SELECT revision,prompt FROM automations WHERE " + self.sql["DUE"], (now,)).fetchone()

    def settle(self, owner="owner", next_run=None):
        return self.db.execute(self.sql["SETTLE"], (20, next_run, "settled", "a", owner, "owner-cmd")).rowcount

    def toggle(self, enabled, revision="owner", now=12):
        return self.db.execute(self.sql["TOGGLE"], (
            int(enabled), now + 60_000 if enabled else None, None, now, "toggle", "a", revision, "w",
        )).rowcount

    def fail(self, retry, owner="owner", now=120_010):
        return self.db.execute(self.sql["FAIL"], (
            retry, now + 300_000, "error", now, "failed", "a", owner, "owner-cmd",
        )).rowcount

    def edit(self):
        return self.db.execute("UPDATE automations SET prompt='edited' WHERE " + self.sql["EDITABLE"]).rowcount

    def test_title_after_acceptance_before_settlement_counts_once(self):
        self.db.execute("UPDATE automations SET recurring=0, max_runs=1, target_task_id='bound'")
        self.assertEqual(self.claim(), 1)
        # 模拟内核已接收、ACK 仍在回调队列时，另一连接改名。
        self.db.commit()
        with sqlite3.connect(self.path) as editor:
            self.assertEqual(editor.execute(self.sql["RENAME"], ("new", "edit", 12, "a", "w")).rowcount, 1)
        self.assertIsNone(self.due(60_000))
        self.assertEqual(self.settle(), 1)
        self.assertEqual(self.settle(), 0)
        self.assertEqual(self.db.execute("""SELECT title,run_count,scheduled_run_count,enabled,
            lifecycle_status,dispatch_id,next_run_at FROM automations""").fetchone(),
                         ("new", 1, 1, 0, "completed", None, None))
        self.assertEqual(self.claim("settled", "second", 60_000), 0)

    def test_pause_after_acceptance_keeps_accounting_and_pause(self):
        self.assertEqual(self.claim(), 1)
        self.assertEqual(self.toggle(False), 1)
        self.assertEqual(self.settle(next_run=60_000), 1)
        self.assertEqual(self.db.execute("""SELECT scheduled_run_count,enabled,lifecycle_status,next_run_at
                                         FROM automations""").fetchone(), (1, 0, "paused", None))

    def test_timeout_releases_owner_then_replays_original_ids(self):
        self.assertEqual(self.claim(), 1)
        self.db.execute("UPDATE automations SET dispatch_session_id='session'")
        retry_at = 420_010
        self.assertEqual(self.fail("SAME_COMMAND"), 1)
        self.assertEqual(self.db.execute(self.sql["RENEW"], (900_000, "owner")).rowcount, 0)
        self.db.execute(self.sql["RENAME"], ("new", "edited", 120_011, "a", "w"))
        self.assertIsNone(self.due(retry_at - 1))
        rev, _ = self.due(retry_at)
        self.assertEqual(self.claim(rev, "replacement", retry_at), 1)
        self.assertEqual(self.db.execute("SELECT dispatch_id,dispatch_session_id FROM automations").fetchone(),
                         ("owner-cmd", "session"))
        self.assertEqual(self.settle(), 0)
        self.assertEqual(self.settle("replacement"), 1)
        self.assertEqual(self.db.execute("SELECT run_count FROM automations").fetchone(), (1,))

    def test_cancelled_input_is_not_due_again(self):
        self.assertEqual(self.claim(), 1)
        self.assertEqual(self.fail("NONE"), 1)
        self.assertIsNone(self.due(86_400_000))
        self.assertEqual(self.db.execute("SELECT enabled,lifecycle_status,run_count FROM automations").fetchone(),
                         (0, "failed", 0))

    def test_three_lost_acks_then_reenable_cannot_duplicate_one_shot(self):
        self.db.execute("UPDATE automations SET recurring=0, max_runs=NULL")
        self.assertEqual(self.claim(), 1)
        self.db.execute("UPDATE automations SET dispatch_session_id='created'")
        # 内核首次即接收；同键重放的两个 duplicate 应答也丢失。
        now, owner = 120_010, "owner"
        for next_owner in ("second", "third", "query"):
            self.assertEqual(self.fail("SAME_COMMAND", owner, now), 1)
            if next_owner == "query":
                self.assertEqual(self.toggle(True, "failed", now), 0)
                self.assertEqual(self.edit(), 0)
            now += 300_000
            self.assertIsNone(self.due(now - 1))
            self.assertEqual(self.claim(self.due(now)[0], next_owner, now), 1)
            self.assertEqual(self.db.execute("SELECT enabled,dispatch_id,dispatch_session_id FROM automations").fetchone(),
                             (int(next_owner != "query"), "owner-cmd", "created"))
            owner = next_owner
        # 查询也可能超时；不得换键、抢跑或允许过期回调结算。
        self.assertEqual(self.fail("SAME_COMMAND", "query", now), 1)
        self.assertIsNone(self.due(now + 299_999))
        self.assertEqual(self.claim("failed", "reconcile", now + 300_000), 1)
        self.assertEqual(self.settle("third"), 0)
        self.assertEqual(self.settle("reconcile"), 1)
        self.assertEqual(self.toggle(True, "settled"), 0)
        self.assertIsNone(self.due(86_400_000))
        self.assertEqual(self.db.execute("SELECT run_count,enabled,lifecycle_status,dispatch_id FROM automations").fetchone(),
                         (1, 0, "completed", None))

    def test_pause_during_lost_ack_reconciles_then_unlocks_edits(self):
        self.db.execute("UPDATE automations SET target_task_id='bound'")
        self.assertEqual(self.claim(), 1)
        self.assertEqual(self.toggle(False), 1)
        self.assertEqual(self.fail("SAME_COMMAND"), 1)
        self.assertEqual(self.edit(), 0)
        self.assertEqual(self.toggle(True, "failed"), 0)
        self.assertEqual(self.claim(self.due(420_010)[0], "query", 420_010), 1)
        self.assertEqual(self.db.execute("SELECT enabled,target_task_id,dispatch_id FROM automations").fetchone(),
                         (0, "bound", "owner-cmd"))
        self.assertEqual(self.settle("query", next_run=500_000), 1)
        self.assertEqual(self.edit(), 1)
        self.assertIsNone(self.due(86_400_000))
        self.assertEqual(self.db.execute("SELECT run_count,enabled,lifecycle_status,next_run_at FROM automations").fetchone(),
                         (1, 0, "paused", None))

    def test_pause_before_send_releases_claim_and_allows_edits(self):
        self.assertEqual(self.claim(), 1)
        self.assertEqual(self.toggle(False), 1)
        self.assertEqual(self.fail("NEW_COMMAND"), 1)
        self.assertEqual(self.edit(), 1)
        self.assertIsNone(self.due(86_400_000))
        self.assertEqual(self.db.execute("""SELECT running,dispatch_id,dispatch_session_id,retry_at,
            enabled,lifecycle_status,run_count,last_error FROM automations""").fetchone(),
                         (0, None, None, None, 0, "paused", 0, None))

    def test_no_writer_before_first_send_then_pause_allows_edit_and_reenable(self):
        self.db.execute("UPDATE automations SET target_task_id='bound'")
        self.assertEqual(self.claim(), 1)
        # tick 和所有者检查已通过，tryCall 同步返回 NOT_SENT；随后用户暂停。
        self.assertEqual(self.fail("NEW_COMMAND"), 1)
        self.assertEqual(self.toggle(False, "failed"), 1)
        self.assertIsNone(self.due(86_400_000))
        self.assertEqual(self.edit(), 1)
        self.assertEqual(self.toggle(True, "toggle"), 1)
        self.assertEqual(self.db.execute("SELECT dispatch_id,dispatch_attempts FROM automations").fetchone(),
                         (None, 0))

    def test_no_writer_during_replay_does_not_release_ambiguous_key(self):
        self.db.execute("UPDATE automations SET target_task_id='bound'")
        self.assertEqual(self.claim(), 1)
        self.assertEqual(self.fail("SAME_COMMAND"), 1)
        self.assertEqual(self.claim("failed", "replay", 420_010), 1)
        self.assertEqual(self.fail("SAME_COMMAND", "replay", 420_011), 1)
        self.assertEqual(self.toggle(False, "failed"), 1)
        self.assertEqual(self.edit(), 0)
        self.assertEqual(self.toggle(True, "toggle"), 0)
        self.assertEqual(self.claim(self.due(720_011)[0], "query", 720_011), 1)
        self.assertEqual(self.settle("query"), 1)

    def test_orphaned_third_send_only_reconciles_original_key_after_restart(self):
        self.db.execute("UPDATE automations SET target_task_id='bound', recurring=0")
        self.assertEqual(self.claim(), 1)
        self.assertEqual(self.fail("SAME_COMMAND"), 1)
        self.assertEqual(self.claim("failed", "second", 420_010), 1)
        self.assertEqual(self.fail("SAME_COMMAND", "second", 420_011), 1)
        self.assertEqual(self.claim("failed", "third", 720_011), 1)
        # 第三帧已发，未执行 FAIL 就退出或丢失回调。后续查账自身也可能成为孤儿。
        for now in (720_072, 720_133, 720_194):
            self.db.commit()
            self.db.close()
            self.db = sqlite3.connect(self.path)
            self.assertEqual(self.db.execute(self.sql["RECOVER"], (now,)).rowcount, 1)
            rev, _ = self.due(now)
            self.assertEqual(self.toggle(True, rev), 0)
            self.assertEqual(self.edit(), 0)
            owner = f"query-{now}"
            self.assertEqual(self.claim(rev, owner, now), 1)
            self.assertEqual(self.db.execute("""SELECT enabled,lifecycle_status,dispatch_attempts,
                target_task_id,dispatch_id,next_run_at FROM automations""").fetchone(),
                             (0, "failed", 3, "bound", "owner-cmd", None))
        self.assertEqual(self.settle("third"), 0)
        self.assertEqual(self.settle(owner), 1)
        self.assertIsNone(self.due(86_400_000))

    def test_cold_resubmission_uses_same_durable_budget(self):
        self.assertEqual(self.claim(), 1)
        self.assertEqual(self.db.execute(self.sql["RESUBMIT"], ("a", "owner", "owner-cmd")).rowcount, 1)
        self.assertEqual(self.fail("SAME_COMMAND"), 1)
        self.assertEqual(self.claim("failed", "third", 420_010), 1)
        self.assertEqual(self.db.execute(self.sql["RESUBMIT"], ("a", "third", "owner-cmd")).rowcount, 0)
        self.assertEqual(self.fail("NEW_COMMAND", "third", 420_011), 1)
        self.assertIsNone(self.due(86_400_000))
        self.assertEqual(self.db.execute("SELECT enabled,dispatch_attempts,dispatch_id FROM automations").fetchone(),
                         (0, 3, None))

    def test_pause_between_retries_survives_query_owner_crash(self):
        self.db.execute("UPDATE automations SET target_task_id='bound'")
        self.assertEqual(self.claim(), 1)
        self.assertEqual(self.fail("SAME_COMMAND"), 1)
        self.assertEqual(self.toggle(False, "failed"), 1)
        self.assertIsNone(self.due(420_009))
        self.assertEqual(self.claim(self.due(420_010)[0], "query", 420_010), 1)
        self.assertEqual(self.db.execute(self.sql["RECOVER"], (420_071,)).rowcount, 1)
        self.assertEqual(self.claim(self.due(420_071)[0], "again", 420_071), 1)
        self.assertEqual(self.fail("NONE", "again"), 1)
        self.assertEqual(self.edit(), 1)
        self.assertIsNone(self.due(86_400_000))

    def test_pause_or_edit_after_select(self):
        rev, _ = self.due()
        self.assertEqual(self.toggle(False, rev), 1)
        self.assertEqual(self.claim(rev), 0)
        self.assertIsNone(self.due())
        self.assertEqual(self.toggle(True, "toggle"), 1)
        self.db.execute("UPDATE automations SET prompt='new',revision='edit'")
        self.assertEqual(self.claim(rev), 0)
        self.assertEqual(self.due(60_012), ("edit", "new"))
        self.assertEqual(self.claim("edit", now=60_012), 1)

    def test_due_predicates_rechecked_at_claim(self):
        for change in ["lifecycle_status='paused'", "next_run_at=200", "retry_at=200",
                       "dispatch_status='claimed'", "running=1"]:
            with self.subTest(change=change):
                self.db.execute("SAVEPOINT selected")
                rev, _ = self.due()
                self.db.execute("UPDATE automations SET " + change)
                self.assertIsNone(self.due())
                self.assertEqual(self.claim(rev), 0)
                self.db.execute("ROLLBACK TO selected")

    def test_slow_live_callback_then_process_restart(self):
        self.assertEqual(self.claim(), 1)
        self.db.execute("UPDATE automations SET dispatch_session_id='session'")
        # 即使本地 tick 因休眠迟到，先给活回调续租再回收。
        self.db.execute(self.sql["RENEW"], (160, "owner"))
        self.assertEqual(self.db.execute(self.sql["RECOVER"], (100,)).rowcount, 0)
        self.assertIsNone(self.due())
        # 进程死亡后不再续租；接管必须保留同一会话和 commandId。
        self.db.commit()
        self.db.close()
        self.db = sqlite3.connect(self.path)
        self.assertEqual(self.db.execute(self.sql["RECOVER"], (159,)).rowcount, 0)
        self.assertEqual(self.db.execute(self.sql["RECOVER"], (161,)).rowcount, 1)
        rev, _ = self.due()
        self.assertEqual(self.claim(rev, "new", 161), 1)
        self.assertEqual(self.db.execute("SELECT dispatch_id,dispatch_session_id FROM automations").fetchone(),
                         ("owner-cmd", "session"))
        # 旧回调不得释放第二次认领。
        self.assertEqual(self.db.execute("UPDATE automations SET running=0 WHERE " + self.sql["OWNED"],
                                         ("a", "owner", "owner-cmd")).rowcount, 0)

    def test_legacy_claim_is_recoverable(self):
        self.db.execute("UPDATE automations SET running=1, dispatch_status='claimed'")
        self.assertEqual(self.db.execute(self.sql["RECOVER"], (100,)).rowcount, 1)
        self.assertIsNotNone(self.due())


class KernelFirstStoreTest(AutomationStoreTest):
    """内核先创建共享库时也要能升级、接管、结算。"""

    def create_schema(self):
        schema = KERNEL_SCHEMA.read_text().split("export const AUTOMATION_SCHEMA = `", 1)[1].split("`", 1)[0]
        self.db.executescript(schema)
