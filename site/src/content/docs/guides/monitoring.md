---
title: Monitoring and verify
description: The CloudWatch metrics and alarms that say whether Keyvector is keeping up, and keyvector verify, which checks that the index actually matches the table.
---

Two questions to answer about a running sync: **is it keeping up?** (metrics and alarms) and
**is the index right?** (`keyvector verify`). The first is continuous; the second you run when
you want proof, after a backfill, an outage or a configuration change.

## Metrics

While `keyvector run` is running, it publishes to CloudWatch once a minute, in the `Keyvector`
namespace with `Keyspace` and `Table` as dimensions:

| Metric | Unit | What it counts |
|---|---|---|
| `LagSeconds` | Seconds | Age of the oldest change not yet applied; when every shard is caught up, how old the newest change was when it was applied |
| `RowsEmbedded` | Count | Rows whose text was embedded and written |
| `RowsReused` | Count | Rows rewritten with their stored vector, because only the metadata changed |
| `RowsDeleted` | Count | Rows whose vectors were deleted |
| `RowsUnchanged` | Count | Changes that touched neither the text nor the metadata, so nothing was written |
| `RowsRejected` | Count | Rows whose key is too long to store, skipped |
| `BatchAttemptsFailed` | Count | Attempts to apply a batch that failed and will be retried |
| `RowsDeadLettered` | Count | Rows parked in the dead-letter queue after every retry failed |

The counts are published every minute, zeros included. Lag is published only when there is
something to measure, so an idle table reports none rather than a misleading zero.

**A stuck shard keeps reporting its lag.** Lag is measured on the batch still being retried, not
only on batches that succeed, so a shard that cannot apply a batch shows a lag that climbs
minute by minute instead of falling silent.

KCL, the library that reads the stream, publishes its own metrics under the application name.
Keyvector's are the ones to alarm on.

From a live run against AWS: 61 changes, counted exactly, then a restart (the lag spike is the
changes that waited while the connector was stopped) and a model migration:

![A CloudWatch graph of Keyvector's row counts per minute: a peak of 31 rows embedded and 10 each reused, deleted and unchanged](../../../assets/notes/live-test/cloudwatch-rows.png)

![A CloudWatch graph of LagSeconds: about 1 second during live changes, and 87 seconds once, for changes made while the connector was stopped](../../../assets/notes/live-test/cloudwatch-lag.png)

To switch them off, or change the namespace:

```hocon
metrics {
  enabled = true
  namespace = "Keyvector"
}
```

## Alarms

The CloudFormation template creates two alarms:

- **Lag.** The lag has been over `LagAlarmSeconds` (default 900, fifteen minutes) for five
  minutes running. The usual causes are an embedder that is down or throttled, or a table being
  written faster than one worker can embed: check the logs for failed attempts, then raise
  `DesiredCount` or the embedder's capacity.
- **Dead letters.** Any rows were parked in the dead-letter queue. Fix the cause in the logs,
  then run `keyvector redrive` to bring those rows back in line.

Set `AlarmEmail` to be emailed when either fires (confirm the subscription email from SNS first).
Left empty, the alarms still show in the CloudWatch console with no one to tell.

## Verify

```bash
keyvector verify
```

`verify` checks the index against the table in both directions, and writes nothing unless you
pass `--fix`.

**Table to index.** Each sampled row is worked out exactly as a backfill would, and its vector
is looked up:

- **missing**: the row should have a vector and has none;
- **stale**: the stored metadata, chunk count or stored text differs from what the row gives now;
- **orphaned**: the row's text is now empty and `on-empty-text` is `delete`, but a vector is still
  there.

**Index to table.** Each sampled vector key is traced back to its row:

- **orphaned**: the row is gone, or would no longer be indexed;
- **stray**: the key is the wrong shape for the current settings, such as a chunk key with
  chunking off, a whole-row key with it on, or a chunk past the row's chunk count. These are
  leftovers the next change to that row may not clean up;
- **unreadable**: not a Keyvector key at all. It's reported but never deleted, since nothing says
  it is Keyvector's to delete.

It prints one JSON object and **exits 1 when it finds drift**, so it can run in a scheduled task or
a CI job:

```json
{"clean":false,"rows_checked":1000,"keys_checked":1000,"rows_skipped":0,
 "missing":2,"stale":0,"orphaned":1,"strays":0,"unreadable":0,"text_compared":true,
 "examples":{"missing":["id=4471","id=9012"],"orphaned":["id=118"]}}
```

`examples` lists up to 20 keys of each kind; pass any of them to `keyvector resync`.

| Option | What it does |
|---|---|
| `--sample N` | Rows to check, and vector keys to trace back. Default 1,000 of each. |
| `--all` | Check every row and every vector key. Reads the whole table and lists the whole index. |
| `--vectors` | Also re-embed the sampled rows and compare with the stored vectors. Costs one embedding per row. |
| `--fix` | Resync every row found missing, stale or orphaned, then delete the strays. Safe while `run` is running, because a resync reads each row's current state. |

Against live AWS, with four faults made by hand:

![Terminal output: keyvector verify reports one missing, one stale, one orphaned and one stray vector and exits 1; verify --fix re-embeds 3 rows and deletes the orphan and the stray; a second verify is clean and exits 0](../../../assets/notes/live-test/verify-drift-and-fix.png)

### What it can and can't see

**A vector can't be read back into words**, so a changed text is only visible when the index
stores the text (`sync.store-text-as`), the chunk count changed, or you pass `--vectors`. Without
any of these, a row whose text changed but whose metadata didn't looks correct, and the output
says `"text_compared": false`. `--vectors` treats a cosine similarity below 0.999 as different
text. The local embedder and TEI give the same vector for the same text; an API that is not
fully deterministic could flag a row that did not change, so check a flagged row before fixing it.

**The sample is the first rows the table returns**, which Keyspaces orders by partition token, so
it is spread across the table rather than the oldest or newest rows. The index side samples in
the order S3 Vectors lists keys. Use `--all` for a complete answer.

**A row changed during the check** can show as stale until the stream applies it a moment later.
Run it again before acting on a handful of stale rows on a busy table; `--fix` is safe either way.
