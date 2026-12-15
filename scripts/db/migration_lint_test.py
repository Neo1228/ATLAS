#!/usr/bin/env python3
"""migration-lint.py 시험. 실행: python3 scripts/db/migration_lint_test.py"""
import importlib.util
import json
import os
import subprocess
import sys
import tempfile
import unittest
from unittest import mock

HERE = os.path.dirname(os.path.abspath(__file__))
REPO = os.path.abspath(os.path.join(HERE, "..", ".."))
spec = importlib.util.spec_from_file_location("migration_lint", os.path.join(HERE, "migration-lint.py"))
lint = importlib.util.module_from_spec(spec)
# Python 3.14 dataclass 는 cls.__module__ 이 sys.modules 에 없으면 실패한다. 실행 전에 등록한다.
sys.modules["migration_lint"] = lint
spec.loader.exec_module(lint)

MIG = "mod/src/main/resources/db/migration"


def rules(sql, **kw):
    return sorted(f.rule for f in lint.lint_sql("V9__x.sql", sql, **kw))


class StatementRules(unittest.TestCase):
    def test_create_index_on_existing_table_is_flagged(self):
        self.assertEqual(rules("CREATE INDEX ix ON orders (a);"), ["create-index"])
        self.assertEqual(rules("CREATE UNIQUE INDEX IF NOT EXISTS ix ON ONLY public.orders (a) WHERE b;"), ["create-index"])

    def test_create_index_on_table_created_in_same_file_is_clean(self):
        self.assertEqual(rules("CREATE TABLE t (a int); CREATE INDEX ix ON t (a);"), [])

    def test_table_created_by_another_new_migration_is_clean(self):
        self.assertEqual(rules("CREATE INDEX ix ON t (a);", extra_new_tables={"t"}), [])

    def test_concurrently_needs_flyway_session_lock_config(self):
        sql = "CREATE INDEX CONCURRENTLY ix ON orders (a);"
        self.assertEqual(rules(sql), ["concurrency-config"])
        self.assertEqual(rules(sql, concurrency_ok=True), [])

    def test_concurrently_cannot_share_a_file_with_transactional_statements(self):
        mixed = "ALTER TABLE o ADD COLUMN a int;\nCREATE INDEX CONCURRENTLY ix ON o (a);"
        self.assertEqual(rules(mixed, concurrency_ok=True), ["mixed-concurrently"])
        drop_create = "DROP INDEX IF EXISTS ix;\nCREATE INDEX CONCURRENTLY ix ON o (a);"
        self.assertEqual(rules(drop_create, concurrency_ok=True), ["mixed-concurrently"])
        only_concurrent = "DROP INDEX CONCURRENTLY IF EXISTS ix;\nCREATE INDEX CONCURRENTLY ix ON o (a);"
        self.assertEqual(rules(only_concurrent, concurrency_ok=True), [])

    def test_add_check_and_foreign_key_need_not_valid(self):
        self.assertEqual(rules("ALTER TABLE o ADD CONSTRAINT c CHECK (a > 0);"), ["add-constraint"])
        self.assertEqual(rules("ALTER TABLE o ADD CONSTRAINT f FOREIGN KEY (a) REFERENCES p (id);"), ["add-constraint"])
        self.assertEqual(rules("ALTER TABLE o ADD CONSTRAINT c CHECK (a > 0) NOT VALID;"), [])
        self.assertEqual(rules("ALTER TABLE o ADD COLUMN p uuid REFERENCES parent (id);"), ["add-constraint"])

    def test_add_unique_builds_index_under_access_exclusive(self):
        self.assertEqual(rules("ALTER TABLE o ADD CONSTRAINT u UNIQUE (a);"), ["add-unique"])
        self.assertEqual(rules("ALTER TABLE o ADD PRIMARY KEY (a);"), ["add-unique"])
        self.assertEqual(rules("ALTER TABLE o ADD CONSTRAINT u UNIQUE USING INDEX ix;"), [])

    def test_alter_column_type(self):
        self.assertEqual(rules("ALTER TABLE o ALTER COLUMN a TYPE bigint;"), ["alter-column-type"])
        self.assertEqual(rules("ALTER TABLE o ALTER COLUMN a SET DATA TYPE bigint;"), ["alter-column-type"])

    def test_set_not_null_needs_prior_check_pattern(self):
        self.assertEqual(rules("ALTER TABLE o ALTER COLUMN a SET NOT NULL;"), ["set-not-null"])
        ok = ("ALTER TABLE o ADD CONSTRAINT c CHECK (a IS NOT NULL) NOT VALID;"
              "ALTER TABLE o ALTER COLUMN a SET NOT NULL;")
        self.assertEqual(rules(ok), [])

    def test_validate_in_same_transaction_is_flagged(self):
        sql = ("ALTER TABLE o ADD CONSTRAINT c CHECK (a > 0) NOT VALID; ALTER TABLE o VALIDATE CONSTRAINT c;")
        self.assertEqual(rules(sql), ["validate-same-tx"])
        # VALIDATE만 있는 파일(NOT VALID는 앞선 마이그레이션)은 정상 패턴이다
        self.assertEqual(rules("ALTER TABLE o VALIDATE CONSTRAINT c;"), [])

    def test_add_column_rewrite(self):
        self.assertEqual(rules("ALTER TABLE o ADD COLUMN g text GENERATED ALWAYS AS (lower(a)) STORED;"), ["add-column-rewrite"])
        self.assertEqual(rules("ALTER TABLE o ADD COLUMN id uuid DEFAULT uuidv7();"), ["add-column-rewrite"])
        self.assertEqual(rules("ALTER TABLE o ADD COLUMN n int NOT NULL DEFAULT 0;"), [])
        self.assertEqual(rules("ALTER TABLE o ADD COLUMN t timestamptz DEFAULT now();"), [])
        self.assertEqual(rules("ALTER TABLE o ADD COLUMN t timestamptz;"), [])

    def test_bulk_dml_on_existing_table(self):
        self.assertEqual(rules("UPDATE o SET a = 1;"), ["bulk-dml"])
        self.assertEqual(rules("DELETE FROM o WHERE a = 1;"), ["bulk-dml"])
        self.assertEqual(rules("CREATE TABLE t (a int); UPDATE t SET a = 1;"), [])

    def test_metadata_only_changes_are_clean(self):
        sql = """
        ALTER TABLE o ADD COLUMN a int;
        ALTER TABLE o ALTER COLUMN b DROP NOT NULL;
        ALTER TABLE o ALTER COLUMN b SET DEFAULT 0;
        ALTER TABLE o DROP COLUMN c;
        ALTER TABLE o DROP CONSTRAINT k;
        CREATE TRIGGER trg AFTER INSERT ON o FOR EACH ROW EXECUTE FUNCTION f();
        CREATE FUNCTION f() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN RETURN NEW; END; $$;
        CREATE TABLE n (id uuid REFERENCES o (id), a int CHECK (a > 0));
        """
        self.assertEqual(rules(sql), [])

    def test_each_action_of_a_multi_action_alter_is_checked(self):
        sql = "ALTER TABLE o ADD COLUMN a int NOT NULL DEFAULT 0, ADD CONSTRAINT c CHECK (a >= 0), ADD COLUMN b int;"
        self.assertEqual(rules(sql), ["add-constraint"])
        self.assertEqual(rules("ALTER TABLE o ADD CONSTRAINT c CHECK (a IN (1, 2)), ADD CONSTRAINT d CHECK (b IN (3, 4));"),
                         ["add-constraint", "add-constraint"])


class ConfigDetection(unittest.TestCase):
    def test_transactional_lock_false_under_postgresql_block(self):
        yml = "spring:\n  flyway:\n    enabled: true\n    postgresql:\n      transactional-lock: false\n  jpa:\n    x: 1\n"
        self.assertTrue(lint.concurrency_configured(yml))

    def test_other_values_and_other_blocks_do_not_count(self):
        self.assertFalse(lint.concurrency_configured("spring:\n  flyway:\n    postgresql:\n      transactional-lock: true\n"))
        self.assertFalse(lint.concurrency_configured("spring:\n  other:\n    transactional-lock: false\n"))
        self.assertFalse(lint.concurrency_configured("spring:\n  flyway:\n    postgresql:\n      x: 1\n  jpa:\n    transactional-lock: false\n"))
        self.assertFalse(lint.concurrency_configured(None))


class MultiTableLock(unittest.TestCase):
    def test_two_existing_tables_in_one_file(self):
        self.assertEqual(rules("ALTER TABLE a ADD COLUMN x int; ALTER TABLE b ADD COLUMN y int;"), ["multi-table-lock"])

    def test_same_table_twice_or_new_table_is_clean(self):
        self.assertEqual(rules("ALTER TABLE a ADD COLUMN x int; ALTER TABLE a ADD COLUMN y int;"), [])
        self.assertEqual(rules("CREATE TABLE n (id int); ALTER TABLE n ADD COLUMN x int; ALTER TABLE a ADD COLUMN y int;"), [])

    def test_allowed_with_reason(self):
        sql = ("ALTER TABLE a ADD COLUMN x int;\n-- migration-lint: allow multi-table-lock -- 앱이 두 표를 같은 트랜잭션에서 쓰지 않는다\n"
               "ALTER TABLE b ADD COLUMN y int;")
        self.assertEqual(rules(sql), [])


class Tokenizer(unittest.TestCase):
    def test_comments_strings_and_dollar_bodies_are_not_statements(self):
        sql = """
        -- CREATE INDEX ix ON o (a);
        /* CREATE INDEX ix2 ON o (b); /* nested */ CREATE INDEX ix3 ON o (c); */
        INSERT INTO log VALUES ('CREATE INDEX ix4 ON o (d); UPDATE o SET a = 1;');
        CREATE FUNCTION f() RETURNS void LANGUAGE sql AS $body$ CREATE INDEX ix5 ON o (e); $body$;
        SELECT 'it''s; fine';
        """
        self.assertEqual(rules(sql), [])

    def test_do_block_body_is_scanned(self):
        sql = "DO $$ BEGIN UPDATE o SET a = 1; ALTER TABLE o ALTER COLUMN b SET NOT NULL; END; $$;"
        self.assertIn("bulk-dml", rules(sql))
        self.assertIn("set-not-null", rules(sql))

    def test_line_numbers_point_at_the_statement(self):
        found = lint.lint_sql("V9__x.sql", "SELECT 1;\n\n-- note\nCREATE INDEX ix ON o (a);\n")
        self.assertEqual([f.line for f in found], [4])


class AllowList(unittest.TestCase):
    def test_allow_with_reason_applies_to_next_statement_only(self):
        sql = ("-- migration-lint: allow create-index -- 행 100건 미만의 설정 표\n"
               "CREATE INDEX a ON cfg (x);\n"
               "CREATE INDEX b ON cfg (y);\n")
        self.assertEqual(rules(sql), ["create-index"])

    def test_allow_without_reason_is_rejected_and_does_not_suppress(self):
        sql = "-- migration-lint: allow create-index\nCREATE INDEX a ON cfg (x);\n"
        self.assertEqual(rules(sql), ["allow-syntax", "create-index"])

    def test_allow_file_and_multiple_rules(self):
        sql = ("-- migration-lint: allow-file create-index,add-constraint -- 새 DB 부트스트랩 전용\n"
               "CREATE INDEX a ON cfg (x);\nALTER TABLE cfg ADD CONSTRAINT c CHECK (x > 0);\nUPDATE cfg SET x = 1;\n")
        self.assertEqual(rules(sql), ["bulk-dml"])

    def test_allow_names_must_match(self):
        sql = "-- migration-lint: allow add-constraint -- 사유\nCREATE INDEX a ON cfg (x);\n"
        self.assertEqual(rules(sql), ["create-index"])


def git(cwd, *args):
    subprocess.run(["git", "-C", cwd, "-c", "user.email=t@t", "-c", "user.name=t", *args], check=True,
                   capture_output=True)


class RepoRules(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.repo = self.tmp.name
        os.makedirs(os.path.join(self.repo, MIG))
        git(self.repo, "init", "-q", "-b", "main")
        os.makedirs(os.path.join(self.repo, "mod/src/main/resources"), exist_ok=True)
        self.write("V1__a.sql", "CREATE TABLE o (id int);")
        self.write("V2__b.sql", "ALTER TABLE o ADD COLUMN a int;")
        git(self.repo, "add", "-A")
        git(self.repo, "commit", "-q", "-m", "base")
        git(self.repo, "checkout", "-q", "-b", "pr")

    def tearDown(self):
        self.tmp.cleanup()

    def write(self, name, sql):
        with open(os.path.join(self.repo, MIG, name), "w", encoding="utf8") as f:
            f.write(sql)

    def run_lint(self, *extra):
        git(self.repo, "add", "-A")
        git(self.repo, "commit", "-q", "-m", "pr", "--allow-empty")
        proc = subprocess.run([sys.executable, os.path.join(HERE, "migration-lint.py"), "--repo", self.repo,
                               "--base", "main", "--head", "HEAD", "--json", *extra], capture_output=True, text=True)
        return proc.returncode, [(f["rule"], os.path.basename(f["file"])) for f in json.loads(proc.stdout or "[]")]

    def test_clean_new_migration_passes(self):
        self.write("V3__c.sql", "ALTER TABLE o ADD COLUMN b int;")
        self.assertEqual(self.run_lint(), (0, []))

    def test_risky_new_migration_fails_but_history_is_not_relinted(self):
        self.write("V3__c.sql", "CREATE INDEX ix ON o (id);")
        code, found = self.run_lint()
        self.assertEqual((code, found), (1, [("create-index", "V3__c.sql")]))

    def test_index_on_table_created_by_the_same_pr_is_clean(self):
        self.write("V3__c.sql", "CREATE TABLE n (id int);")
        self.write("V4__d.sql", "CREATE INDEX ix ON n (id);")
        self.assertEqual(self.run_lint(), (0, []))

    def test_duplicate_version(self):
        self.write("V3__c.sql", "SELECT 1;")
        self.write("V3__other.sql", "SELECT 2;")
        code, found = self.run_lint()
        self.assertEqual(code, 1)
        self.assertIn("version-duplicate", [r for r, _ in found])

    def test_version_not_above_base_maximum(self):
        self.write("V2_5__late.sql", "SELECT 1;")  # 형식 밖 이름은 무시
        self.write("V1__again.sql", "SELECT 1;")
        code, found = self.run_lint()
        self.assertEqual(code, 1)
        self.assertEqual({r for r, _ in found}, {"version-duplicate", "version-order"})

    def test_merge_ref_whose_main_advanced_is_judged_against_its_first_parent(self):
        # CI의 pull_request 체크아웃은 병합 커밋이다. 첫 부모(main 최신)를 기준으로 삼아 PR이 만든 변경만 본다.
        self.write("V3__mine.sql", "SELECT 2;")
        git(self.repo, "add", "-A")
        git(self.repo, "commit", "-q", "-m", "pr")
        git(self.repo, "checkout", "-q", "main")
        self.write("V3__merged_later.sql", "CREATE INDEX ix ON o (id);")  # main의 변경은 이 PR의 위반이 아니다
        git(self.repo, "add", "-A")
        git(self.repo, "commit", "-q", "-m", "main advanced")
        git(self.repo, "checkout", "-q", "-b", "mergeref", "main")
        git(self.repo, "merge", "-q", "--no-ff", "-m", "merge", "pr")
        proc = subprocess.run([sys.executable, os.path.join(HERE, "migration-lint.py"), "--repo", self.repo, "--base", "HEAD^1",
                               "--head", "HEAD", "--json"], capture_output=True, text=True)
        self.assertEqual(proc.returncode, 1)
        found = [(f["rule"], os.path.basename(f["file"])) for f in json.loads(proc.stdout)]
        self.assertEqual(sorted(found), [("version-duplicate", "V3__mine.sql"), ("version-order", "V3__mine.sql")])

    def test_module_directory_case_rename_is_not_an_immutable_migration_violation(self):
        root = MIG.split("/src/main/resources/db/migration")[0]
        # case-insensitive 파일시스템에서도 Git이 rename을 기록하도록 중간 이름을 거친다.
        git(self.repo, "mv", root, "mod-tmp")
        git(self.repo, "mv", "mod-tmp", "Mod")
        code, found = self.run_lint()
        self.assertEqual((code, found), (0, []))

    def test_renaming_a_merged_migration_filename_is_still_immutable(self):
        git(self.repo, "mv", f"{MIG}/V2__b.sql", f"{MIG}/V2__renamed.sql")
        code, found = self.run_lint()
        self.assertEqual(code, 1)
        self.assertIn("immutable-migration", [r for r, _ in found])

    def test_modifying_or_deleting_a_merged_migration(self):
        self.write("V2__b.sql", "ALTER TABLE o ADD COLUMN changed int;")
        os.remove(os.path.join(self.repo, MIG, "V1__a.sql"))
        code, found = self.run_lint()
        self.assertEqual(code, 1)
        self.assertEqual(sorted(found), [("immutable-migration", "V1__a.sql"), ("immutable-migration", "V2__b.sql")])

    def test_concurrently_is_clean_only_when_module_config_disables_transactional_lock(self):
        self.write("V3__c.sql", "CREATE INDEX CONCURRENTLY IF NOT EXISTS ix ON o (id);")
        self.assertEqual(self.run_lint(), (1, [("concurrency-config", "V3__c.sql")]))
        with open(os.path.join(self.repo, "mod/src/main/resources/application.yml"), "w", encoding="utf8") as f:
            f.write("spring:\n  flyway:\n    enabled: true\n    postgresql:\n      transactional-lock: false\n")
        self.assertEqual(self.run_lint(), (0, []))

    def test_open_pr_collision(self):
        self.write("V3__c.sql", "SELECT 1;")
        git(self.repo, "add", "-A")
        git(self.repo, "commit", "-q", "-m", "pr")
        added = [f"{MIG}/V3__c.sql"]
        payload = json.dumps([{"number": 7, "title": "x", "files": [{"path": f"{MIG}/V3__other.sql"}]},
                              {"number": 8, "title": "me", "files": [{"path": f"{MIG}/V3__c.sql"}]},
                              {"number": 9, "title": "y", "files": [{"path": f"{MIG}/V4__far.sql"}]}])
        done = subprocess.CompletedProcess([], 0, stdout=payload)
        with mock.patch.object(lint.subprocess, "run", return_value=done):
            found = lint.open_pr_collisions(self.repo, added, self_pr="8")
        self.assertEqual([(f.rule, "#7" in f.message) for f in found], [("version-collision", True)])

    def test_open_pr_lookup_failure_is_not_a_finding(self):
        with mock.patch.object(lint.subprocess, "run", side_effect=OSError("no gh")):
            self.assertEqual(lint.open_pr_collisions(self.repo, [f"{MIG}/V3__c.sql"], None), [])


class RealHistory(unittest.TestCase):
    """병합된 V1~V40에 대한 기준 사례. 측정(EXP-188)과 같은 분류를 유지하는지 고정한다."""

    @classmethod
    def setUpClass(cls):
        cls.found = {}
        for f in lint.all_migrations(REPO):
            with open(os.path.join(REPO, f), encoding="utf8") as fh:
                sql = fh.read()
            ok = lint.concurrency_configured(lint.module_config(REPO, None, f))
            for x in lint.lint_sql(f, sql, concurrency_ok=ok):
                cls.found.setdefault(os.path.basename(f).split("__")[0] if "application" in f else "inv-" + os.path.basename(f).split("__")[0], set()).add(x.rule)

    def test_known_blockers_are_flagged(self):
        self.assertIn("create-index", self.found["V39"])       # 사고 사례: 트랜잭션 안의 비동시 인덱스
        self.assertEqual(self.found["V10"], {"bulk-dml", "set-not-null", "create-index", "multi-table-lock"})
        self.assertIn("add-column-rewrite", self.found["V14"])
        for v in ("V4", "V19", "V20", "V22", "V25", "V26", "V28", "V30", "V33", "V38"):
            self.assertIn(v, self.found, v)

    def test_metadata_only_migrations_are_clean(self):
        for v in ("V3", "V6", "V7", "V9", "V11", "V16", "V23", "V24", "V27", "V29", "V31", "V32", "V34", "V35", "V36", "V40"):
            self.assertNotIn(v, self.found, v)


if __name__ == "__main__":
    unittest.main(verbosity=1)
