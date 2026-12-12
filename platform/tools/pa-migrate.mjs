#!/usr/bin/env node
/**
 * 旧 PA 数据 → canonical 的迁移入口（S2-0105）。
 *
 * 三个子命令都对应 `pa/canonical-migrate.mjs` 的纯函数，CLI 只负责读写文件与打印报告：
 *   node tools/pa-migrate.mjs --dry-run  <records.json> [--data-dir DIR]
 *   node tools/pa-migrate.mjs --apply    <records.json>  --data-dir DIR
 *   node tools/pa-migrate.mjs --rollback <migrationId>   --data-dir DIR
 *   node tools/pa-migrate.mjs --list                     --data-dir DIR
 *
 * `--dry-run` 不创建任何文件、不打开数据库；`--apply` 需要显式 `--data-dir`，
 * 因为正式迁移要写备份、迁移记录与游标。
 */
import { readFileSync } from "node:fs";

import { createPaStore } from "../pa/store.mjs";
import {
  dryRunCanonicalMigration,
  importCanonicalMigration,
  listCanonicalMigrations,
  rollbackCanonicalMigration,
} from "../pa/canonical-migrate.mjs";

function parseArgs(argv) {
  const options = { command: null, file: null, dataDir: null, migrationId: null, sourceNode: null, paId: null };
  for (let index = 0; index < argv.length; index += 1) {
    const arg = argv[index];
    const next = () => {
      index += 1;
      if (index >= argv.length) throw new Error(`${arg} requires a value`);
      return argv[index];
    };
    if (arg === "--dry-run") options.command = "dry-run";
    else if (arg === "--apply") options.command = "apply";
    else if (arg === "--rollback") {
      options.command = "rollback";
      options.migrationId = next();
    } else if (arg === "--list") options.command = "list";
    else if (arg === "--data-dir") options.dataDir = next();
    else if (arg === "--source-node") options.sourceNode = next();
    else if (arg === "--pa-id") options.paId = next();
    else if (arg === "--help" || arg === "-h") options.command = "help";
    else if (arg.startsWith("-")) throw new Error(`unknown option: ${arg}`);
    else if (options.file === null) options.file = arg;
    else throw new Error(`unexpected argument: ${arg}`);
  }
  return options;
}

function readRecords(file) {
  if (!file) throw new Error("records file is required");
  const parsed = JSON.parse(readFileSync(file, "utf8"));
  // 允许直接给数组，也允许 { messages: [...] } 包装（导出文件常见）。
  const records = Array.isArray(parsed) ? parsed : parsed?.messages;
  if (!Array.isArray(records)) throw new Error("records file must contain an array or { messages: [...] }");
  return records;
}

function print(value) {
  process.stdout.write(`${JSON.stringify(value, null, 2)}\n`);
}

function main(argv) {
  const options = parseArgs(argv);
  if (options.command === "help" || options.command === null) {
    print({
      usage: [
        "node tools/pa-migrate.mjs --dry-run <records.json>",
        "node tools/pa-migrate.mjs --apply <records.json> --data-dir <dir>",
        "node tools/pa-migrate.mjs --rollback <migrationId> --data-dir <dir>",
        "node tools/pa-migrate.mjs --list --data-dir <dir>",
      ],
    });
    return 0;
  }

  if (options.command === "dry-run") {
    const result = dryRunCanonicalMigration(readRecords(options.file), {
      sourceNode: options.sourceNode ?? undefined,
      paId: options.paId,
    });
    print(result);
    return result.ok ? 0 : 1;
  }

  if (!options.dataDir) throw new Error("--data-dir is required for --apply / --rollback / --list");
  const store = createPaStore({ dataDir: options.dataDir });
  try {
    if (options.command === "apply") {
      const result = importCanonicalMigration(readRecords(options.file), {
        store,
        dataDir: options.dataDir,
        sourceNode: options.sourceNode ?? undefined,
        paId: options.paId,
      });
      print({
        ok: result.ok,
        phase: result.phase,
        migrationId: result.migrationId,
        status: result.status,
        inserted: result.inserted ?? null,
        skipped: result.skipped ?? null,
        cursor: result.cursor ?? null,
        backupPath: result.backupPath ?? null,
        counts: result.report?.counts ?? null,
        conflicts: result.report?.conflicts ?? null,
        errors: result.report?.errors ?? null,
        error: result.error ?? null,
      });
      return result.ok ? 0 : 1;
    }
    if (options.command === "rollback") {
      const result = rollbackCanonicalMigration({ store, migrationId: options.migrationId });
      print(result);
      return result.ok ? 0 : 1;
    }
    print({ migrations: listCanonicalMigrations({ store }) });
    return 0;
  } finally {
    store.close();
  }
}

try {
  process.exitCode = main(process.argv.slice(2));
} catch (error) {
  process.stderr.write(`pa-migrate: ${error.message}\n`);
  process.exitCode = 1;
}