---
title: Open-source Cassandra 5
description: Keep vectors for a self-managed Cassandra 5 table in a companion table in the same cluster, searched with Cassandra's own vector index. No AWS account needed.
---

Cassandra 5 can store vectors and search them (`vector<float, n>` with a storage-attached index),
but it doesn't create them. Something has to embed each row's text, write the vector, and keep it
right when the row changes, is deleted or expires. With `sink.type = "cassandra"`, Keyvector
does that into a **companion table** in your own cluster.

:::note[What works today]
`backfill`, `resync`, `verify [--fix]`, `query`, `check` and model migration all work against
Cassandra 5. **Following changes as they happen is next**: Keyvector will read Debezium's change
topic in Kafka. Until then, run `verify --all --fix` on a schedule to pick up changes. It
re-embeds only rows whose text changed.
:::

## Why a companion table

Keyvector never writes to your table. A write there would come back through the change stream
and loop, and your schema stays yours. The vectors go in `<table>_vectors` instead, one row per
vector:

```sql
CREATE TABLE media.movies_vectors (
  kv_key text PRIMARY KEY,      -- the source row's key, e.g. id=42 (id=42#0, #1... when chunked)
  kv_partition text,            -- the source row's partition key, in the same form
  vector vector<float, 384>,
  text_hash text,               -- what the vector was made from
  metadata_hash text,
  metadata_json text,           -- metadata as written, types intact
  metadata map<text, text>);    -- the same, as text, for filtering
```

There are three storage-attached indexes: on `vector` (cosine), `kv_partition` and
`entries(metadata)`.

A model change gets a second table, so the [zero-downtime migration](/guides/model-migration/)
works the same way it does on S3 Vectors.

## Set it up

1. Point the driver at your cluster and pick the sink. No `stream.region` is needed unless you
   use Bedrock:

   ```text
   keyvector {
     stream { keyspace-name = media, table-name = movies }
     sync { text-columns = [title, overview], metadata-columns = [genre, year] }
     embedder {
       type = local
       model = "sentence-transformers/all-MiniLM-L6-v2"
       model-revision = "1110a243fdf4706b3f48f1d95db1a4f5529b4d41"
       dimensions = 384
     }
     sink { type = cassandra }   # table defaults to movies_vectors
     metrics.enabled = false     # CloudWatch metrics are AWS-only
   }
   datastax-java-driver {
     basic {
       contact-points = ["127.0.0.1:9042"]
       load-balancing-policy.local-datacenter = datacenter1
     }
     # advanced.auth-provider { class = PlainTextAuthProvider, username = ..., password = ... }
   }
   ```

2. Create the table and its indexes. Running it again adds only what's missing:

   ```bash
   keyvector create-table
   keyvector check
   ```

   `check` confirms the cluster runs 5.0 or later, the table's dimension matches the model,
   and all three indexes exist.

3. Fill it, and search:

   ```bash
   keyvector backfill
   keyvector query "space travel" --top-k 5
   keyvector query "space travel" --filter '{"genre": "scifi"}'
   ```

## How it differs from S3 Vectors

- **Unchanged rows cost nothing.** Each vector stores a hash of the text it was made from. A row
  whose text hashes the same isn't embedded again. If only its metadata moved, it's rewritten
  with the stored vector. This matters because Cassandra's change stream has no "before" image
  and sends each change once per replica.
- **`verify` catches changed text without re-embedding.** It compares the hash. On S3 Vectors
  that needs `--vectors`.
- **Filters are equality only.** `{"genre": "drama", "year": 1999}` matches rows where every
  named column equals its value. Values are compared as text, so `1999` and `1999.0` are the
  same. List values can't be filtered. S3 Vectors' operators (`$in`, `$gt`, ...) are refused by
  name.
- **Distances match.** `query` reports cosine distance (0 is identical, 1 is unrelated), like
  S3 Vectors, so scores mean the same on either sink.
- **Searches read at `LOCAL_ONE`.** That's a Cassandra 5 rule for storage-attached index
  queries. Writes and lookups by key use `LOCAL_QUORUM`.

## Not yet

- Following changes live, through Debezium's Kafka topic. Expired rows (TTL) will expire their
  vectors too.
- Typed or range filters on metadata.
