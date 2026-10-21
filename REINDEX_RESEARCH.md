# Fast, hermetic reindex: research and design proposal

Status: research. Nothing here is implemented yet. Target: Solr 10.0.0 / Lucene 10.3.2, large
SolrCloud collections (many shards, many docs, several replicas per shard).

File references are to upstream sources: `solr/core/src/java/org/apache/solr/...` (abbreviated
`o.a.s`) at tag `releases/solr/10.0.0`, `lucene/core/src/java/org/apache/lucene/...` (`o.a.l`) at
`releases/lucene/10.3.2`, and DIH from `SearchScale/dataimporthandler` `branch_9x` (no upstream DIH
targets Solr 10).

---

## 1. Why the existing options are slow and leave CPU idle

### 1.1 REINDEXCOLLECTION (`o.a.s/cloud/api/collections/ReindexCollectionCmd.java`)

It does not use `/export` or cursorMark. It runs this streaming expression (RCC:409-441):

```
daemon(id=T, terminate=true,
  commit(T,
    update(T, batchSize=100,
      topic(.rx_ck_S, S, q="*:*", fl="*", id="topic_T", rows=100, initialCheckpoint=0))))
```

| # | Bottleneck | Where |
|---|---|---|
| 1 | **One thread on one node.** One `DaemonStream` thread does read, convert, synchronous `add`, commit, checkpoint, repeat. Reads and writes never overlap. No `parallel`/workers. | `DaemonStream.java:226-235, 360-411` |
| 2 | **Quadratic paging.** Each batch, on each shard, runs `/select q=*:* fq={!frange l=ckpt}_version_ sort=_version_ asc rows=100`. The frange is cached, not a post-filter, so every batch builds a full-maxDoc DocSet and top-N sorts everything after the checkpoint. That is about N²/rows doc visits per shard. | `TopicStream.java:523-563`, `SolrStream.java:159-161`, `SolrIndexSearcher.java:1264-1267` |
| 3 | **A hard commit with a new searcher every ≤ numShards×100 docs.** `commit()` fires at each EOF, and the daemon re-opens the chain on every loop. The result is a flood of tiny segments, merge pressure and searcher warming. | `CommitStream.java:177-181` |
| 4 | **Tiny synchronous batches.** About 100/numShards docs per leader request. Each blocks until every replica has re-analyzed them. | `UpdateStream.java:349-376` |
| 5 | **Serialization.** JSON out of the source, Map→Tuple→SolrInputDocument, javabin to the leaders, javabin again from leader to each replica. | `SolrStream.java:281` |
| 6 | An extra checkpoint-document update per loop, plus 2s polling. | `TopicStream.java:350-372` |

### 1.2 DIH (full-import, including `SolrEntityProcessor`)

| # | Bottleneck | Where |
|---|---|---|
| 1 | **One producer thread** fetches, transforms, builds docs and indexes the local shard. `threads` was removed back in 3.6 (SOLR-3262). | `DataImporter.java:465-467`, `DocBuilder.java:445-594` |
| 2 | **N+1 child queries**, each an unprepared `Statement.execute`. The thread waits on the DB while the cluster idles. | `SqlEntityProcessor.java:70-75`, `JdbcDataSource.java:313-345` |
| 3 | **About one indexing thread per shard leader.** Forwarding uses one `ConcurrentUpdate` stream per destination: queue 100, 1 runner. | `StreamingSolrClients.java:43, 68-93` |
| 4 | Per-doc `AddUpdateCommand` through the whole chain. With `_default` that includes schemaless guessing and possible ZK schema edits. | `SolrWriter.java:75-86` |
| 5 | `SolrEntityProcessor`: rows=50 with start/rows paging, so each page costs more than the last. | `SolrEntityProcessor.java:69, 274-283` |

### 1.3 The SolrCloud update path itself (why "send more docs" stops scaling)

Any reindex that goes through `/update` hits these:

1. **One HTTP update request is indexed on one thread.** The loader decodes and calls `processAdd`
   inline (`JavabinLoader.java:93-135`). Per-core parallelism equals the number of concurrent
   requests to that core.
2. **Replicas do all the work again.** An NRT replica re-analyzes every document, so cluster CPU
   is about RF × indexing CPU. The leader also re-serializes each doc once per replica
   (`SolrCmdDistributor.java:246-257`). Each replica stream has 1 runner with a 100-doc queue,
   which back-pressures the leader's request thread.
3. **The leader waits for the slowest replica on every request**
   (`DistributedZkUpdateProcessor.java:1176-1349`).
4. **The tlog is a per-core serialization point.** `UpdateLog.add` holds `synchronized(this)`
   while it javabin-encodes the whole doc (`UpdateLog.java:810-854`,
   `TransactionLog.java:421-467`).
5. **Every add on a replica runs `lookupVersion`,** which is a terms seek on every segment
   (`DistributedUpdateProcessor.java:500`, `SolrIndexSearcher.java:935-956`).
6. **The defaults are tuned for NRT search, not bulk loading.** `ramBufferSizeMB=100`,
   `autoSoftCommit=3s` in `_default`, `overwrite=true` (delete term per doc), and CMS sized at
   cores/2 *per core*. Merge stalls block request threads.

**Root cause:** every option funnels documents through a narrow, synchronous, per-document, network-bound pipeline. Each document is serialized 3-5 times and analyzed RF times, while most cores sit waiting on round trips.

## 2. Why the existing options are not hermetic

| Gap | REINDEXCOLLECTION | DIH |
|---|---|---|
| Partial or empty index visible to searchers | No (separate target) | **Yes.** `clean=true` deletes `*:*` first; the next soft commit (3s) publishes it. |
| Rollback on failure | Cleanup can itself fail (`killDaemon` throws out of `finally`) | **None in SolrCloud** (SOLR-4895). The partial state becomes permanent. |
| Silent document loss | **Yes.** The topic checkpoint advances before upload, so a failed batch is skipped and persisted (`TopicStream.java:393-396`, `DaemonStream.java:390-398`). | **Yes.** Commit errors and forward errors are only logged, or surface after the watermark is saved. `timeAllowed` partial pages are dropped. |
| Final verification | **None** (`processedDocs` is recorded, never compared) | None |
| False success | A daemon restart looks like "finished", then the alias is swapped over partial data | Status and abort are per core and land on a random replica |
| Write fencing | readOnly is a raw state write with no reload and no wait; in-flight requests keep writing | No isolation; the result is a union with concurrent writers |
| Uncommitted source docs | Missed unless autoSoftCommit happens to run | n/a |
| Crash of the coordinator | Source left readOnly, `.rx_*` orphans, daemon still running, state stuck RUNNING | Half-built index |
| Concurrency guard | `LockLevel.NONE`, non-CAS ZK state writes | Per-core lock only |
| Fidelity | Indexed-only fields lost; copyField targets duplicated or rejected; nested blocks broken; DV multi-valued order lost | Depends on the source |

## 3. What the platform already gives us (verified in source)

- **Point-in-time read.** Use `RefCounted<SolrIndexSearcher> core.getSearcher()` +
  `getRawReader().leaves()` (unwrapped `SegmentReader`s, i.e. `CodecReader`s), or pin a commit
  with `IndexDeletionPolicyWrapper.getAndSaveLatestCommit()` + `DirectoryReader.open(commit)`.
- **Fast sequential stored-field reads.** `CodecReader.getFieldsReader().getMergeInstance()`
  decompresses each block once into a reused buffer. The normal `storedFields()` path
  re-decompresses the preset dictionary and sub-blocks for *every document*, which hurts most
  with `BEST_COMPRESSION`/DEFLATE (`Lucene90CompressingStoredFieldsReader.java:510-575`). Give each
  thread its own instance and read in ascending docID order.
- **Document reconstruction rules** already exist in Solr:
  - `RealTimeGetComponent.toSolrInputDocument` (private; logic to copy) skips copyField targets
    and unrecoverable fields.
  - `SolrDocumentFetcher.decorateDocValueFields` decodes DV-as-stored values.
  - `ChildDocTransformer` rebuilds nested blocks from the parent bitset + `_nest_path_` DV.
    Children sit contiguously just before their root.
- **Bulk writing without the cluster.** A standalone
  `new SolrIndexWriter(name, dir, solrIndexConfig.toIndexWriterConfig(core))` with the core's
  codec takes `addDocument(s)` from many threads (one DWPT each, no global lock), with no tlog, no
  update chain, no HTTP and no replica re-analysis. `DocumentBuilder.toDocument(sdoc, schema)`
  regenerates copyFields with the *target* schema.
- **Re-sharding while building.** `SolrIndexSplitter.split(...)` computes a hash-range bitset per
  segment by walking route-field terms, so no stored fields are read (`SolrIndexSplitter.java:653-779`).
- **Atomic per-core install**, the same sequence RestoreCore, SPLITSHARD link mode and IndexFetcher
  use: `core.modifyIndexProps("index.<ts>")` (atomic rename) → `getUpdateHandler().newIndexWriter(false)`
  → `core.getSearcher(true,false,wait,true)`, with rollback by deleting `index.properties`
  (`RestoreCore.java:85-190`, `SolrCore.java:1531-1561`).
- **Replica distribution without re-analysis.** Either:
  - `IndexFetcher` full copy from the leader (a fresh low-generation commit forces `isFullCopyNeeded`).
    It is sequential per file and unthrottled by default.
  - Or `INSTALLSHARDDATA` → `INSTALLCOREDATA` on every replica in parallel from a
    `BackupRepository` (requires readOnly).
- **Verification.** `IndexFingerprint` (used by PeerSync) and exact per-shard `numDocs`.
- **Plugin hooks.**
  - A custom CoreAdmin action via solr.xml `<coreAdminHandlerActions>` gets async execution,
    `REQUESTSTATUS` tracking and the "expensive" pool throttle for free
    (`CoreAdminHandler.java:159, 435-460`).
  - `ClusterSingleton` / container plugins are candidates for a cluster-level orchestrator.

## 4. Requirements (from the user)

- **Solr → Solr, cross-cluster.** Typical case: two production clusters A and B. B lost updates
  (e.g. network errors), so B is rebuilt from A.
- **No write freeze.** A and B keep serving reads and writes for the whole run.
- **Same shard layout usually, not always.** Different shard counts must also be efficient.
- **NRT replicas, on k8s.** Each pod has one or more replicas and a PowerFlex mount.
- **Solr 9 (standard) and 10.**
- **Saturate CPU and bandwidth.** The current options are single-threaded and synchronous.
- **Update processors.** Default: replace-semantics replay. Atomic-update replay is an option.
  Delete-by-query is used.

## 5. Design direction

Two modes, one framework:

| | `reprocess` | `mirror` |
|---|---|---|
| When | Chain or schema changed; full reindex | B must just match A |
| Data moved | Stored docs (javabin stream) | Segment files |
| Target CPU | Chain + analysis, multithreaded | Zero (file copy), or filtered `addIndexes` if the shard count differs |
| Keeps indexed-only fields | No (stored/DV only) | Yes |
| Version constraint | Any | Target Lucene major ≥ source (9→9, 9→10, 10→10) |

### 5.1 Pipeline (both modes)

1. **Create B′.** A new collection on B, with replicas placed like B's.
2. **Start buffering.** Every update arriving at B's live collection is also captured for B′ and
   held in order, the same way recovery uses `UpdateLog.bufferUpdates()`. This includes adds,
   deletes and DBQ.
3. **Pin the snapshot on A.** On each source shard: hard commit, pin the commit, record
   `numDocs` and an id digest. Writes on A continue. Buffering must start *before* this step.
4. **Transfer, all shards and all replicas in parallel.** Each B′ replica pulls its own hash
   range from a source replica on A (spread across A's replicas to share load):
   - `reprocess`: A streams the docs of its pinned commit as javabin. Each segment is scanned
     once with the merge-instance stored-fields reader, with several streams per shard. On B′,
     the chain runs in-process (no DUP), then a multithreaded standalone `SolrIndexWriter` writes
     with no tlog. Fetching, processing and writing are pipelined with bounded queues.
   - `mirror`: files of the pinned commit are fetched in parallel (IndexFetcher is sequential per
     file today). If the shard count differs, a filtered `addIndexes` by hash range is used, as in
     `SolrIndexSplitter`.
5. **Verify** each B′ replica against A's snapshot: counts and id digest per hash range.
6. **Install + replay.** Atomic `index.properties` switch, then replay the buffer in order. Full
   docs replace, so overlap with the snapshot is idempotent. Then verify again.
7. **Flip.** CAS update of B's alias to B′. The old collection is kept for rollback.

### 5.2 Why deletes matter

Only for step 6. A DBQ issued after the snapshot must also remove matching docs from B′. Ordered
replay of the buffer handles this. A replayed DBQ takes the global update write lock, so the
replay of a large DBQ-heavy buffer is the one serial tail.

## 6. Open questions

1. **How do writes reach B today?** The app sends to both clusters (dual-write), or A forwards
   to B (CrossDC/mirroring), or something else. This decides where the buffer feed comes from.

---

## 7. Cross-industry survey (Elasticsearch/OpenSearch, Cassandra/Scylla/HBase/Riak/FDB, CockroachDB/TiDB/Vitess/MongoDB/PG/MySQL, ClickHouse/Druid/Pinot/Vespa, Uber/Notion/Twitter/LinkedIn/Amazon/Shopify)

All figures in this section are published by others. None were measured here.

| Pattern | Who | Published effect |
|---|---|---|
| **Diff first, move only differences.** Bucket digests or Merkle trees, then drill down. | Scylla row-level repair, HBase HashTable/SyncTable, Riak TicTac AAE, FDB RangeDigest, Weaviate, Vitess VDiff, TiDB checksum | Scylla: 3.6% of the bytes moved at 99.9% sync; repair 6.8x faster |
| **Build off the serving path, ship segments/SSTs.** | TiDB fast DDL / Lightning, CockroachDB AddSSTable, Uber offline OpenSearch, Notion, Twitter Earlybird, Pinot, MapReduceIndexerTool, Solr INSTALLSHARDDATA (9.3+) | TiDB 24-72x; Uber 1M docs in 2 min vs 30 min; Notion 2+ weeks to <2 days; Lightning ~10x |
| **Read source files directly, not through the query API.** | OpenSearch Reindex-from-Snapshot, Cassandra Analytics, Bigtable Data Boost | RFS: 5 TiB / 3.9B docs in 35 min, ~1.9M docs/s, 200 workers, zero source load |
| **File/segment streaming instead of documents.** | Cassandra zero-copy streaming, Scylla file-based streaming, ES CCR bootstrap, ClickHouse FETCH PARTITION | Cassandra 5x, Scylla 25x |
| **Snapshot watermark + version-guarded catch-up (newer wins, idempotent).** | ES peer recovery (seq_no + retention leases), Notion (`version_type=external`), Vitess, gh-ost, MongoDB resharding | No write freeze |
| **Deletes as retained tombstones, or detected by id-set diff.** | ES soft deletes, CRDB delete-preserving temp index, Notion "phantom detection" | Correct catch-up of deletes |
| **Pipelined multi-in-flight transfer.** | ES CCR: 12 reads + 9 writes outstanding per shard | vs ES `_reindex`: 1 batch per slice, a known weakness |
| **Auto-pick ops replay vs full file copy.** | ES `RecoverySourceHandler` | — |
| **Time-local merge policy for window pruning.** | ES PR #92684 (LogByteSizeMergePolicy for time data), Druid intervals, Quickwit splits | — |
| **Run ledger + validation gates + atomic swap + rollback.** | Pinot lineage, Druid versions, Vitess SwitchTraffic/ReverseTraffic | — |

No upstream Solr SIP or JIRA proposes a parallel reindex. CrossDC (9.8+) has no bootstrap or resync. SIP-20 (shared storage) was abandoned.

## 8. Revised design: one engine, three steps, auto-selected path

1. **Diff (always first, cheap).**
   - Per-segment cached digests of `(id, contentVersion)` per hash bucket, on A and on B, computed in parallel from docValues.
   - `contentVersion` must be identical across clusters: a source timestamp or revision set by the indexing service, or a content hash from `SignatureUpdateProcessorFactory`. Solr's `_version_` and `IndexFingerprint` cannot be used across clusters.
   - The output is exact lists of ids that are missing, stale or extra on B, optionally restricted to a time window. Segments outside the window are skipped via PointValues min/max.
2. **Repair, with the path chosen from the diff size.**
   - **Small diff:** targeted repair into the live B. Fetch those ids from A, run them through B's chain, and write version-guarded (`DocBasedVersionConstraints`, newer wins), many batches in flight per shard leader. Extras are deleted.
   - **Large diff, chain change, or `full`:** build artifacts. Workers read A's pinned commit files directly (RFS-style) and build B's shard indexes, either with B's configset (`reprocess`) or as a segment copy (`mirror`). They run in parallel per shard x slice and are installed into a shadow collection. Catch-up from the snapshot watermark is version-guarded. Then alias swap, keeping the old collection for rollback.
3. **Verify.** Re-run the diff. Zero differences up to the cutoff is the only success condition. This is recorded in a run ledger: config/jar hashes, watermarks, digests, state.
