---
title: Changing the embedding model on a live index
description: How Keyvector moves a vector index to a new model while it keeps serving queries, and what a live run against AWS showed, including one log line that looked like a bug.
date: 2026-11-30
authors: yogesh
tags: [embeddings, release, testing]
excerpt: Vectors from two models can't share an index, so a new model means re-embedding every row. Keyvector now does that beside the old index, while changes keep arriving, and cuts over only when the new one checks out.
---

Sooner or later you want a different embedding model. A better one comes out, or you want one
that runs in your VPC instead of calling an API, or the one you have does poorly on your text.
Changing it is harder than changing a setting, because **vectors from two models can't be
compared.** Each model puts text in its own space, often with a different number of dimensions:
all-MiniLM writes 384 numbers per text, Titan V2 writes 256. A query embedded with one model
against vectors from the other returns results, with no error and no meaning.

So a new model needs a new index, and every row has to be embedded again. On a table that never
stops changing, the hard part is **doing that without a gap**: no window where search is down,
and no change that lands in the old index and misses the new one.

## What Keyvector does

You add a `next` block naming the new model and the new index. From then on, every change on
the stream is written to both indexes. Then you fill the new one, check it, and cut over:

```bash
keyvector backfill --next                 # embed the existing rows with the new model
keyvector verify --next --all --fix       # compare the new index with the table
keyvector query --next "..."              # try it before your users do
```

A few rules decide whether this is safe, and each has a test that fails without it:

- **A batch is done only when both indexes have it.** If the new index fails, the whole batch is
  retried, as when the current one fails. Writes are idempotent, so repeating the half that
  succeeded is harmless. The cost is that a broken new index holds up the stream, which is why
  `keyvector check` tests both before anything runs.
- **The old index is written first and never changes otherwise.** Until cutover it is complete,
  so backing out is deleting the `next` block.
- **The new model's settings replace the old ones whole.** Settings are normally inherited key
  by key, and that would have been a trap here: the old model's pinned revision, query prefix or
  dimension count, carried over to the new model, would load the wrong files or embed queries
  wrong, and nothing would fail.
- **The new index must be a new index.** Pointing `next` at the index already in use is
  refused, since two models' vectors in one index is the thing this exists to prevent.

The order matters too. The dual-writing connector starts **before** the backfill, so a row that
changes while the backfill runs reaches the new index through the stream. The backfill can still
read a row just before the stream changes it and write the older version after, which is why the
next step is `verify --all --fix`: it reads every row and puts right whatever is behind.

## The live run

We tested it against real AWS: a Keyspaces table of 302 movies with its change stream on, and
two S3 Vectors indexes. The index started on all-MiniLM, running inside Keyvector, and moved to
Amazon Bedrock's Titan Text Embeddings V2: a different model, a different provider and a
different dimension.

To make the gap visible if there was one, changes kept arriving at the awkward moments. Five
rows changed while the connector was stopped for the restart that added the `next` block. Five
more were inserted while the backfill was running, too late for its scan.

![Terminal output: backfill --next embeds 315 rows; verify --next --all is clean at 320 rows; verify --next --vectors is clean; queries return the same top movie on the current and the new index](../../../assets/notes/live-test/migration.png)

- The restarted connector applied the five offline changes to **both** indexes.
- `backfill --next` embedded 315 rows with Titan in about five minutes, paced to the 60 requests
  a minute a new account gets.
- `verify --next --all` and `verify --all` were both clean: **320 rows, 320 vectors in each**. The
  five rows the backfill never saw had arrived through the stream.
- `verify --next --vectors` re-embedded 60 rows with Titan and found every stored vector matched.
- Three test queries, each written for one movie, put that movie first on both indexes.
- After cutover, one more insert reached the Titan index and not the old one.

## One thing that looked like a bug, and one that was real

Reading the log after the restart, every batch said `Applied` twice, the first time with nothing
after it. It looked like a first attempt failing on the new index and being retried. It wasn't:
the new index's write printed the same line as the old one's. Nothing had failed, but a log line
that makes a working system look broken will be misread at the worst moment, so the new index's
line now begins `Next index: applied`.

The lag graph shows a spike of 87 seconds at the restart. That one is real and expected: those
were the five changes made while the connector was down, waiting for it to come back. Everywhere
else, lag was about a second.

![A CloudWatch graph of LagSeconds: about 1 second during live changes, and 87 seconds once, for changes made while the connector was stopped](../../../assets/notes/live-test/cloudwatch-lag.png)

## Try it

The steps, the configuration and the CloudFormation parameters are in
[Change the model without downtime](/guides/model-migration/). The test kit, including the two
configs used here, is [`e2e/`](https://github.com/keyvector/keyvector/tree/main/e2e) in the
repo. The one path not yet run live is the template's own migration parameters; the guide says
so.
