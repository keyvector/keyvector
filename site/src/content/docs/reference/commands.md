---
title: Commands
description: Every keyvector command and option.
---

```text
keyvector <command> [--config keyvector.conf] [options]
```

The config file defaults to `$APPLICATION_CONF_LOCATION`, then `./keyvector.conf`.

| Command | What it does |
|---|---|
| `run` | Follow the table's change stream and keep the index in sync. The ECS service runs this. |
| `backfill [--page-size N] [--batch-size N] [--limit N] [--skip-existing] [--next]` | Index the rows the table already had. `--next` fills a model migration's new index instead. |
| `resync KEY [KEY...]` | Re-read these rows and fix their vectors, or delete them if the row is gone. During a model migration, in both indexes. |
| `redrive [--queue-url URL]` | Resync every row parked in the dead-letter queue (in both indexes during a migration). |
| `verify [--sample N] [--all] [--vectors] [--fix] [--next]` | Compare the index with the table in both directions and report missing, stale, orphaned and stray vectors. Checks 1,000 rows and 1,000 vector keys by default; `--all` checks everything. `--vectors` also re-embeds the sampled rows to catch changed text. `--fix` resyncs the rows found out of step and deletes stray keys. Exits 1 when it finds drift it did not fix. `--next` checks a model migration's new index. See [Monitoring](/guides/monitoring/). |
| `query TEXT [--top-k N] [--filter JSON] [--no-rows] [--no-rerank] [--next]` | Semantic search; one JSON line per hit. With `rerank.model` set, results are reranked unless `--no-rerank`. `--next` searches a model migration's new index with its model. |
| `check` | Validate the configuration against AWS without writing anything, including a model migration's new model and index. |
| `fetch-model REPO [--revision R] [--onnx-file F] [--reranker]` | Download a model for `embedder.type = "local"` (or, with `--reranker`, for `rerank.model`) into the cache. Needs no config; the Dockerfile uses it to bake a model into the image. |

`run` serves `GET /health` on port 8081 (`HEALTH_PORT`) for container health checks, and publishes
[metrics](/guides/monitoring/) to CloudWatch once a minute. While a `next` block is set, `run` writes
every change to both indexes; see [Change the model without downtime](/guides/model-migration/).
