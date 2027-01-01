# v0.1.0 fallback-review residuals

## Large-draft process-death recovery (known risk)

When the combined estimate for drafts, buffers and tab metadata exceeds 96,000
characters, `WorkspaceActivity.onSaveInstanceState` saves a recovery index rather
than the full snapshot in the Android state bundle. `WorkspaceRecovery.write`
serializes one file for that snapshot, flushes it, calls `fd.sync()` and renames
it on the main thread. Simply queuing this work would let Android kill the process
after the callback returns but before the file named by the index exists. This
follow-up retains the synchronous handoff.

The risk is UI latency on slow or contended storage, particularly with several
dirty editors (the file-open limit is 2 MiB each). After process death, restore
also reads and parses the snapshot on the main thread. The delay has not been
measured on a device. Before a future async redesign, test:

- combined snapshots just below and above the threshold, and 1, 3, and 6 dirty
  editors at 96 KiB, 512 KiB, 1 MiB, and 2 MiB each;
- fast internal storage and deliberately delayed/near-full storage;
- cold save, rotation, background/foreground, and immediate process kill after the
  save callback, followed by restore;
- p50/p95/p99 save and restore-to-first-frame latency, ANR/input-dispatch stalls,
  bytes written, and whether every editor restores exactly;
- repeated kill/restart cycles (at least 30 per size/storage cell). Test process
  interruption during the write separately from kills after the callback returns.

Record the benchmark build, device/OS, free space, editor count/size, and raw
latency/recovery results. A safe redesign should pre-stage versioned snapshots and
parse them off the main thread, but it must retain a synchronous final ownership
handoff (or an equivalent OS-backed durability barrier) and prove the immediate-kill
cases above before changing the lifecycle path.
