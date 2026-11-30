---
title: Change the model without downtime
description: Move a live index to a new embedding model, or new chunking, by writing every change to a new index alongside the old one, then cutting over once it is full and verified.
---

Vectors from two models can't share an index: they live in different spaces, often with a
different number of dimensions. So changing the model means building a new index, and every row
has to be embedded again. Keyvector does this while the old index keeps serving queries:

1. **Dual write.** Name the new model and index in a `next` block. From then on, every change
   on the stream is written to both indexes.
2. **Fill.** `keyvector backfill --next` embeds the rows the table already has into the new index.
3. **Verify.** `keyvector verify --next` checks the new index against the table.
4. **Switch queries.** Point your application at the new index, with the new model.
5. **Cut over.** Make the new model and index the main ones, and delete the old index when
   you're sure.

Until step 5, the old index is up to date and nothing in it has changed, so backing out means
removing the `next` block.

The same steps change chunking (`sync.chunk-words`) or the embedded text without a gap: a
`next` block can override `sync` settings as well as the model.

## 1. Start writing to both indexes

Create the new index with the new model's dimension (the CloudFormation stack does this for
you, see below):

```bash
aws s3vectors create-index --vector-bucket-name my-vectors --index-name movies-bge \
  --data-type float32 --dimension 384 --distance-metric cosine
```

If you store the text with each vector (`sync.store-text-as`), declare that key non-filterable
on the new index as you did on the old one (`--metadata-configuration
'{"nonFilterableMetadataKeys":["text"]}'`).

Add a `next` block to `keyvector.conf` and restart `keyvector run`:

```hocon
keyvector {
  # ...the current embedder, sink and sync blocks stay as they are...

  next {
    embedder {
      type = "local"
      model = "BAAI/bge-small-en-v1.5"
      model-revision = "<commit hash>"   # pin one from the model's page
      dimensions = 384
      query-prefix = "Represent this sentence for searching relevant passages: "
    }
    sink.vector-index = "movies-bge"
  }
}
```

The rules for the block:

- **`next.embedder` replaces `embedder` whole.** Keys are never mixed between the two: the old
  model's pinned revision, prefixes or dimensions would be wrong for the new one. Leave
  `next.embedder` out to keep the current model, which is what a chunking-only change does.
- **`next.sink` and `next.sync` fall back to the current values key by key.** Usually only
  `next.sink.vector-index` is set; `next.sync.chunk-words = 150` turns chunking on in the new
  index only.
- **`next.sink.vector-index` is required**, and must not be the index already in use.

`keyvector check` validates both indexes:

![Terminal output of keyvector check with a next block: nine checks pass, covering the stream, the table, the current all-MiniLM model and 384-dimension index, and the next Titan model and 256-dimension index](../../../assets/notes/live-test/check-migration.png)

When `run` starts, it refuses a new index whose
dimension doesn't match the new model, and logs `Model migration under way`.

While the block is set:

- **A batch is finished only when both indexes have it.** If writing to the new index fails, the
  whole batch is retried, exactly as when the current index fails. Every write is idempotent,
  so repeating the half that succeeded does no harm. The current index is written first.
- **`resync` and `redrive` fix a row in both indexes.**
- **The metrics count the current index only.** A sustained failure of the new index shows up
  as `LagSeconds` climbing and `BatchAttemptsFailed`, not as different row counts.
- **Every changed row is embedded twice**, once per model. With `type = "local"` both models
  are in memory, so allow for the second one (about 100 MB for a small model, more for a
  large one).

## 2. Fill the new index

```bash
keyvector backfill --next
```

It reads every row and writes it to the new index only. If it stops, run it again with
`--skip-existing` to carry on where it left off. Start it after the dual-writing `run` is up, so
that a row changed during the backfill also reaches the new index through the stream.

## 3. Verify it

```bash
keyvector verify --next --all --fix
keyvector verify --next --sample 200 --vectors
```

The first checks every row and every vector key, and fixes what is out of step. A row the
backfill read just before the stream changed it can be left one version behind, and this is
what catches it. The second re-embeds a sample with the new model and compares the vectors,
which shows the new index holds the new model's vectors and not something else. Both must
report `"clean": true` before you go on. See [Monitoring and verify](/guides/monitoring/).

## 4. Switch your queries

Try the new index before your users do:

```bash
keyvector query --next "a heist that goes wrong"
```

Then point your application at the new index. **Embed queries with the new model too**, with
its query prefix if it has one: an old-model query vector against the new index returns
results with no error and no meaning. Both indexes are still current, so if the new results
are worse, switch back.

## 5. Cut over

Once queries use the new index, move the new settings into the main blocks and delete the `next`
block:

```hocon
embedder {
  type = "local"
  model = "BAAI/bge-small-en-v1.5"
  model-revision = "<commit hash>"   # pin one from the model's page
  dimensions = 384
  query-prefix = "Represent this sentence for searching relevant passages: "
}
sink.vector-index = "movies-bge"
```

Restart `run`. From now on only the new index is written to, and the old one stops changing.
Delete it when you no longer need a way back:

```bash
aws s3vectors delete-index --vector-bucket-name my-vectors --index-name movies
```

## Tested against live AWS

On 30 November 2026, an index of 302 movies was moved from all-MiniLM (in process, 384
dimensions) to Bedrock Titan V2 (256 dimensions) while changes kept arriving. Five rows changed
while the connector was stopped, and five more were inserted during the backfill. Every one
reached both indexes, each with its own model's vectors:

![Terminal output: backfill --next embeds 315 rows; verify --next --all is clean at 320 rows; verify --next --vectors is clean; queries return the same top movie on the current and the new index](../../../assets/notes/live-test/migration.png)

After cutover, a new row reached `movies-titan` only. The kit is `e2e/migrate.conf` and
`e2e/cutover.conf`; the full results are on the [status page](/project/status/).

## With the CloudFormation stack

The stack takes the migration as parameters. The new model must be of the same `Embedder` type;
with `Embedder=tei` the template refuses, because its TEI sidecar serves one model. In that case,
migrate with a config file and a second TEI server, or move to `local`.

Start the migration (this creates the new index, retained like the first, and lets the task
role write to it and, on Bedrock, call the new model):

```bash
aws cloudformation deploy --stack-name keyvector-movies --template-file deploy/keyvector.yaml \
  --capabilities CAPABILITY_IAM --parameter-overrides \
    NextVectorIndexName=movies-bge NextEmbedderModel=BAAI/bge-small-en-v1.5 \
    NextModelRevision=<commit hash> NextDimensions=384 \
  --no-fail-on-empty-changeset
```

Other parameters keep their values. Run the backfill and verify as one-off tasks
(`["backfill","--next"]`, then `["verify","--next","--all","--fix"]`), switch your queries,
then cut over:

```bash
aws cloudformation deploy --stack-name keyvector-movies --template-file deploy/keyvector.yaml \
  --capabilities CAPABILITY_IAM --parameter-overrides \
    VectorIndexName=movies-bge CreateVectorIndex=false \
    EmbedderModel=BAAI/bge-small-en-v1.5 \
    ModelRevision=<commit hash> Dimensions=384 \
    NextVectorIndexName=''
```

This path through the template has been checked with cfn-lint but not yet deployed. Both index resources leave the stack at this point, and both indexes are kept
(`DeletionPolicy: Retain`): the new one goes on being used, and the old one waits for you to
delete it.
