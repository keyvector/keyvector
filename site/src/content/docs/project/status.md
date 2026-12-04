---
title: Status and testing
description: What has been tested against live AWS, and what hasn't yet.
---

**Pre-release, version 0.1.** 302 unit tests cover:
- the sync rules
- key encoding
- the embedders
- throttling and retries
- the dead-letter behaviour
- chunking: splitting, stale-chunk removal, deletes, metadata-only changes, and a batch that fails halfway
- query result folding and reranking
- the in-process reranker, whose scores are compared with Hugging Face TEI's
- the in-process embedder, whose vectors are compared with Hugging Face TEI's for two models
  (all-MiniLM-L6-v2 and bge-small-en-v1.5) and must match exactly
- `verify`'s five kinds of drift, and `--fix`
- the metrics, including lag on a stuck batch
- model migration: writing to both indexes, retries, counting once, and the `next` settings
- the Cassandra 5 sink: skipping unchanged rows by their stored hash, chunked or not; and, against
  a real Cassandra 5 when `KEYVECTOR_CASSANDRA` names one, writes, search order and distances,
  filters and the stored hashes

## Tested against open-source Cassandra 5 (3 December 2026)

Cassandra 5.0.9 in Docker, one node, with the in-process all-MiniLM-L6-v2 and, for the
migration, bge-small-en-v1.5. No AWS account was involved. There's no change stream for
open-source Cassandra yet, so this covers the batch commands.

| Step | Result |
|---|---|
| `keyvector check`, before and after `create-table` | Named the missing table and printed its CQL; then every check passed |
| Backfill, then backfill again | 5 rows embedded, then 0 embedded and 5 unchanged: the stored hashes caught them |
| Query, with and without filters | Expected rows first; `{"genre": "drama"}` and `{"year": 2013}` filtered; an S3 Vectors operator was refused by name |
| Four edits made behind Keyvector's back | `verify --all` found the missing, stale and orphaned rows, including a changed overview, which S3 Vectors only catches with `--vectors` |
| `resync` of a metadata-only change | Reused the stored vector |
| `verify --all --fix`, then `verify --all` | Fixed, then clean |
| Model migration into a second, chunked table | `backfill --next`, `resync` writing both tables, `verify --next` and `verify` clean, `query --next` found the right row |

## Tested end to end against live AWS (2 November 2026)

The test used Keyspaces CDC in us-east-1, S3 Vectors, Bedrock Titan V2 and a local Hugging Face
TEI running all-MiniLM-L6-v2. The kit is
[`e2e/`](https://github.com/keyvector/keyvector/tree/main/e2e) in the repo.

| Step | Result |
|---|---|
| `keyvector check` | All five checks passed on both models |
| Backfill | 302 rows became exactly 302 vectors, including keys containing spaces, `&` and `=` |
| 61 live changes | All accounted for: 31 embedded, 10 metadata-only changes reused the stored vector, 10 changes to an unembedded column wrote nothing, 10 deletes removed vectors. Only rows whose text changed got new vectors |
| Stop, change 5 rows, restart | Exactly those 5 applied |
| Model server stopped mid-run | Nothing lost: the batches waited and landed when it came back |
| A second connector replaying the whole stream on top of a backfill | Converged on the same index |
| Semantic queries | Expected rows first; metadata filters worked |

The test also found four bugs, all fixed. The
[dev note](/notes/what-broke-against-real-aws/) covers them.

## Repeated with the in-process embedder (3 November 2026)

The same kit, with `embedder.type = "local"`: no model server and no Bedrock, with
all-MiniLM-L6-v2 running inside the connector on a laptop.

| Step | Result |
|---|---|
| `keyvector check` | All five checks passed, including loading the pinned model |
| Backfill | 302 rows in 17 seconds, exactly 302 vectors |
| 61 live changes | The same split: 31 embedded, 10 reused, 10 unchanged, 10 deleted |
| Stop, change 5 rows, restart | Exactly those 5 applied |
| Semantic queries | Each test query's target first, including a row that only ever arrived through the stream |

[What Keyvector creates in your AWS account](/notes/what-keyvector-creates-in-your-aws-account/)
shows this run in the AWS console.

## Chunking and reranking against live AWS (9 November 2026)

The same kit with `e2e/chunked.conf`: 10-word chunks, so every row spans several, and the
ms-marco-MiniLM cross-encoder for queries. `e2e.py verify-chunks` checks every row holds exactly
chunks `#0` to `#n-1`, with `n` equal to what an independent Python port of the chunker predicts.

| Step | Result |
|---|---|
| `keyvector check` | All six checks passed, including loading the reranker |
| Backfill | 302 rows became exactly the predicted 914 chunk vectors |
| 61 live changes, plus 5 overviews cut to one word | 36 rows re-embedded (97 chunks), 10 reused, 10 unchanged, 10 deleted with every chunk; the 5 shortened rows lost their extra chunks; 936 vectors, as predicted |
| Stop, change 5 rows, restart | Exactly those 5 applied; 942 vectors, as predicted |
| Reranked queries | Each test query's target first, including one that only arrived through the stream; the target scored 3.4 where the next result scored −11 |

## Verify, metrics and model migration against live AWS (30 November 2026)

The same kit, with the in-process all-MiniLM as the starting model, `e2e/migrate.conf` adding a
`next` block that moves to Bedrock Titan V2 in a second index, and `e2e/cutover.conf` for the
cutover.

| Step | Result |
|---|---|
| `keyvector verify --all` on a fresh backfill | Clean: 302 rows, 302 vector keys |
| Four faults made by hand (a vector deleted, a genre changed, a stray `#3` chunk key, a vector for a row that doesn't exist) | Each found and named: 1 missing, 1 stale, 1 stray, 1 orphaned; exit 1 |
| `verify --all --fix`, then `verify --all` | 3 rows re-embedded, the orphan and the stray deleted; then clean, exit 0 |
| 61 live changes, read back from CloudWatch | `RowsEmbedded` 31, `RowsReused` 10, `RowsDeleted` 10, `RowsUnchanged` 10, nothing rejected, failed or dead-lettered; lag about 1 second |
| `keyvector check` with a `next` block (all-MiniLM, 384 dimensions, to Bedrock Titan V2, 256) | All nine checks passed, both models and both indexes |
| Restart with the `next` block, after 5 changes made while stopped | The 5 changes reached both indexes, each with its own model's vectors |
| `backfill --next`, with 5 rows inserted while it ran | 315 rows embedded with Titan; the 5 new rows arrived through the stream |
| `verify --next --all` and `verify --all` | Both clean: 320 rows, 320 vectors in each index |
| `verify --next --vectors --sample 60` | Clean: Titan's fresh vectors matched the stored ones |
| `query --next` | Each test query's target first, on both indexes |
| Cutover (Titan as the main model, no `next`), then one insert | In `movies-titan`, not in `movies-minilm`; `verify --all` clean at 321 rows |

Screenshots of this run are in [What's new](/project/whats-new/).

## Not yet tested live

- The Fargate deployment template (`deploy/keyvector.yaml`), including its model migration parameters
- The dead-letter queue and `redrive`
- TTL expiry
