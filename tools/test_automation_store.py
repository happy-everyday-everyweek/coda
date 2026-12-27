"""在真实 SQLite 上回放 Android 调度器的认领、续租与回收 SQL。"""

import pathlib
import re
import sqlite3
import tempfile
import unittest


SOURCE = pathlib.Path(__file__).resolve().parents[1] / (
    "app/src/main/java/com/coda/mobileui/core/AutomationCore.kt"
)


def scheduler_sql():
    # 直接执行 Kotlin 常量，避免测试维护另一套 SQL。
    statements = {}
    for name, sql in re.findall(r'const val (\w+) = """(.*?)"""', SOURCE.read_text(), re.S):
        for key, value in statements.items():
            sql = sql.replace("$" + key, value)
        statements[name] = sql
    return statements


class AutomationStoreTest(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.path = pathlib.Path(folder.name) / "tasks-index.sqlite"
        self.db = sqlite3.connect(self.path)
        self.addCleanup(lambda: self.db.close())
        self.sql = scheduler_sql()
        # 从原建表语句升级一行已存在的任务，覆盖旧库的版本默认值。
        source = SOURCE.read_text()
        schema = source.split("private val schemaStatements =", 1)[1].split("CREATE INDEX", 1)[0]
        self.db.execute("".join(re.findall(r'"([^"]+)"', schema)))
        self.db.execute("""INSERT INTO automations(automation_id, prompt, cron_expr, workspace_key,
            workspace_path, next_run_at, created_at, updated_at) VALUES ('a','old','* * * * *','w','w',1,0,0)""")
        additions = source.split("val additions =", 1)[1].split("for (definition", 1)[0]
        for column in re.findall(r'"([^"]+)"', additions):
            self.db.execute("ALTER TABLE automations ADD COLUMN " + column)

    def claim(self, revision="", owner="owner", now=10):
        return self.db.execute(self.sql["CLAIM"], (
            now, owner, now + 60, owner + "-cmd", owner, now, "a", revision, now,
        )).rowcount

    def due(self):
        return self.db.execute("SELECT revision,prompt FROM automations WHERE " + self.sql["DUE"], (100,)).fetchone()

    def test_pause_or_edit_after_select(self):
        rev, _ = self.due()
        self.db.execute("UPDATE automations SET enabled=0")
        self.assertEqual(self.claim(rev), 0)
        self.db.execute("UPDATE automations SET enabled=1,prompt='new',revision='edit'")
        self.assertEqual(self.claim(rev), 0)
        self.assertEqual(self.due(), ("edit", "new"))
        self.assertEqual(self.claim("edit"), 1)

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
