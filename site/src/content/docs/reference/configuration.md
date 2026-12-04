---
title: Configuration
description: The settings in keyvector.conf and their environment-variable overrides.
---

Configuration is a HOCON file; start from
[`keyvector.example.conf`](https://github.com/keyvector/keyvector/blob/main/keyvector.example.conf).
The `local` embedder caches models under `~/.cache/keyvector/models`, or `$KEYVECTOR_MODEL_CACHE`;
`HF_TOKEN` is sent for gated models.

Every value can be overridden by an environment variable named after its path, without the
`keyvector.` prefix, upper-cased, with dots and dashes as underscores. For example,
`keyvector.embedder.url` becomes `EMBEDDER_URL`. The CloudFormation template configures the
container entirely this way.

| Setting | Default | Meaning |
|---|---|---|
| `stream.region` | | The AWS region. Needed for Keyspaces, Bedrock and S3 Vectors; not for open-source Cassandra with a local or TEI embedder. |
| `stream.keyspace-name`, `stream.table-name` | | The table to sync. |
| `stream.application-name` | | Names the KCL lease tables. One per table; changing it starts the stream over. |
| `sync.text-columns` | | Columns joined (blank line between) as the text to embed. |
| `sync.text-template` | | Or a template, e.g. `"{title}: {overview}"`. Set exactly one of the two. |
| `sync.max-text-chars` | `8000` | Text is cut to this length. |
| `sync.metadata-columns` | `[]` | Columns stored with each vector, for filtering. |
| `sync.store-text-as` | | Also store the embedded text under this metadata key (make it non-filterable). |
| `sync.on-empty-text` | `delete` | `delete` the vector or `skip` when a row's text becomes empty. |
| `sync.key-columns` | | Only if stream records carry no primary key (they normally do). |
| `sync.chunk-words` | `0` | Split text into chunks of about this many words, one vector each. 0 turns chunking off. See [Long text and reranking](/guides/long-text/). |
| `sync.chunk-overlap-words` | a fifth of `chunk-words` | Words each chunk repeats from the one before. At most half of `chunk-words`. |
| `sync.max-chunks` | `100` | Chunks kept per row; text past them is not indexed. |
| `embedder.type` | `bedrock` | `local` (in process), `tei`, `bedrock` or `openai`. The example config uses `local`. |
| `embedder.model` | Titan V2 | A Hugging Face repo id (`local`), or a Bedrock or OpenAI model id. |
| `embedder.model-revision` | `main` | `local`: the Hugging Face revision. Pin a commit hash. |
| `embedder.model-path` | | `local`: a directory holding the model's files; nothing is downloaded. |
| `embedder.onnx-file` | | `local`: the ONNX file inside the model, if not `onnx/model.onnx` or `model.onnx`. |
| `embedder.max-tokens` | the model's | `local`: truncate text to this many tokens. |
| `embedder.threads` | all cores | `local`: ONNX Runtime threads. |
| `embedder.dimensions` | | Must equal the model's output and the index. |
| `embedder.url` | | TEI base URL, or an OpenAI-compatible base URL. |
| `embedder.api-key-env` | | Name of the environment variable holding an API key; never the key itself. |
| `embedder.batch-size` | `32` | Texts per request (Titan: always 1; Cohere: at most 96). |
| `embedder.concurrency` | `4` | Requests in flight. |
| `embedder.requests-per-minute` | `0` (Titan: `60`) | Most requests started per minute; 0 means no limit. |
| `embedder.document-prefix`, `query-prefix` | | For models that want them. |
| `sink.type` | `s3vectors` | `s3vectors`, or `cassandra` for a companion table in an open-source Cassandra 5 cluster. See [Open-source Cassandra 5](/guides/cassandra/). |
| `sink.vector-bucket`, `sink.vector-index` | | `s3vectors`: the index. |
| `sink.keyspace` | `stream.keyspace-name` | `cassandra`: the companion table's keyspace. |
| `sink.table` | `<table>_vectors` | `cassandra`: the companion table. `keyvector create-table` creates it. |
| `rerank.model` | | A Hugging Face cross-encoder with an ONNX export. Set it to rerank `keyvector query` results. |
| `rerank.model-revision` | `main` | Pin a commit hash. |
| `rerank.model-path` | | A directory holding the reranker's files; nothing is downloaded. |
| `rerank.candidates` | `50` | Vector matches the reranker re-scores. |
| `rerank.max-tokens` | the model's | Truncate each query and text pair to this many tokens. |
| `metrics.enabled` | `true` | Publish counts and lag to CloudWatch once a minute while `run` is running. |
| `metrics.namespace` | `Keyvector` | The CloudWatch namespace. The template's alarms expect the default. |
| `next.embedder` | the current `embedder` | A model migration's new model. Replaces `embedder` whole when given; keys are never mixed. See [Change the model without downtime](/guides/model-migration/). |
| `next.sink.vector-index` | | The new index a migration writes to alongside the current one. Required when `next` is set (with `sink.type = cassandra`, `next.sink.table` instead), and must not be the current one. |
| `next.sink.*`, `next.sync.*` | the current values | Override single sink or sync keys for the new index, e.g. `next.sync.chunk-words` to re-chunk. |
| `processor.max-attempts` | `10` | After this many failures a batch goes to the dead-letter queue, if set. |
| `processor.dead-letter-queue-url` | | SQS queue for batches that keep failing. Without one, the shard keeps retrying. |

The `datastax-java-driver` block configures the Cassandra driver that `backfill`, `resync`,
`verify`, `query` and the `cassandra` sink connect through: contact points, data center, TLS and
authentication. For Keyspaces it uses SigV4; for open-source Cassandra, plain contact points and,
if the cluster needs it, `PlainTextAuthProvider`.
