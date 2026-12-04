---
title: Roadmap
description: What's planned next.
---

- ~~Embeddings with no model server~~: shipped as `embedder.type = "local"`
- ~~Chunking long text~~ and ~~reranking~~: shipped as `sync.chunk-words` and `rerank.model` ([guide](/guides/long-text/))
- ~~`keyvector verify`~~ and ~~CloudWatch metrics and alarms~~: shipped ([guide](/guides/monitoring/))
- ~~Zero-downtime model migration~~: shipped as `keyvector.next` ([guide](/guides/model-migration/))
- **Open-source Cassandra 5:** ~~the companion-table sink~~ shipped as `sink.type = "cassandra"` ([guide](/guides/cassandra/)); next, following Debezium's change topic in Kafka so changes arrive as they happen
- **Hybrid search:** keyword and vector together
- **More destinations:** OpenSearch Service, and DynamoDB's native vector search
- **More sources with change streams:** DynamoDB Streams
- **A smaller container image**

Ideas and requests are welcome as
[GitHub issues](https://github.com/keyvector/keyvector/issues).
