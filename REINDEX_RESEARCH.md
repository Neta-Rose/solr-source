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

## 4. Proposal: shard-local snapshot rebuild

The core idea is that **every shard rebuilds itself, on its own node, from a pinned local snapshot,
on all cores at once, writing segments directly**. Documents never cross the network and are never
serialized. Replicas receive finished segment files instead of re-analyzing. Nothing becomes
visible until every shard has been verified, and then a single alias flip publishes it.

```
            ┌──────────────── orchestrator (one node; job state in ZK, CAS-versioned) ───────────────┐
            │ 1 preflight  2 fence+commit  3 pin  4 build (all shards in parallel)  5 verify  6 install  7 flip │
            └───────┬─────────────────────────────────────────────────────────────────────────────────┘
                    │ async CoreAdmin REINDEXCORE per source shard leader (REQUESTSTATUS polling)
   node A           ▼                                   node B
   ┌───────────────────────────────────────┐            ┌──────── same, for its shards ──────┐
   │ pinned commit of S.shard1 (leader)    │
   │   leaf tasks ─► merge-instance stored │
   │   fields + DV ─► SolrInputDocument    │   T threads, one DWPT each
   │   ─► DocumentBuilder (TARGET schema)  │──► standalone SolrIndexWriter
   │                                       │       dataDir(T.shard1)/index.<job>
   └───────────────────────────────────────┘
```

### 4.1 Phases

1. **Preflight (fails before touching anything).**
   - Diff the source schema against the target schema. **Refuse** if any source field is
     unrecoverable (indexed, not stored, no DV), unless it is a copyField target or explicitly
     listed in `allowLoss`.
   - Warn about multi-valued DV-only fields, whose values come back sorted.
   - Check the target config loads, and check disk headroom on every node (≥ source index size
     plus margin).
2. **Fence + commit.**
   - Set the source `readOnly` via a real MODIFYCOLLECTION, which reloads the cores. Wait until
     every replica reports `core.readOnly`.
   - Hard-commit every shard so no uncommitted docs are missed. This avoids REINDEXCOLLECTION's
     race.
   - *(Future option: no write freeze. Buffer with `UpdateLog.bufferUpdates()`, or replay docs
     with `_version_ > snapshot max` before the flip.)*
3. **Pin.** On each source shard leader, pin the commit (`getAndSaveLatestCommit`). Record the
   generation, `numDocs`, max `_version_` and an id-set digest in the job znode.
4. **Build, in parallel across all shards.** On each source leader's node:
   - Leaf tasks, with big leaves split by docID range, each own a merge-instance stored-fields
     reader and its own DV iterators. They skip `liveDocs`-deleted docs.
   - Docs are reconstructed with RTG's rules: drop copyField targets, keep `_version_`, rebuild
     nested blocks in order.
   - Writes go to a standalone `SolrIndexWriter` built from the **target** schema/config. It uses
     a large RAM buffer, `addDocuments` with no delete terms (fresh index), no tlog, and NoMerge
     or a wide TieredMergePolicy with a bounded final merge.
   - The writer's directory is the target replica's sibling `index.<job>` dir. The target shard's
     replicas are placed on the same nodes as the source leaders (`createNodeSet`), so the
     install is a rename, not a copy.
   - If the shard count changes, each task routes docs to per-target-range writers using
     `DocRouter.Range.includes(sliceHash(id))`.
   - Thread budget is per node, shared across that node's cores.
5. **Verify, before anything is visible.** Per target shard:
   - `numDocs` equals the source count for its hash range.
   - The id-set digest matches. This is an order-independent 128-bit sum of id hashes, computed
     on both sides.
   - `CheckIndex`-lite: open a reader, check that segments are readable and the commit user data
     carries the job id.
   - Any mismatch, any per-doc failure (no silent skipping) or any lost task ⇒ abort. The source
     is untouched.
6. **Install.**
   - On the target leader, switch atomically: `modifyIndexProps` → `newIndexWriter` → new
     searcher.
   - Replicas take a full copy through IndexFetcher, or `INSTALLSHARDDATA`. Mode `rebuildOn=all`
     instead rebuilds on every replica node from its own local source replica: RF× CPU but zero
     network. NRT only.
   - Wait for all replicas to be active and their fingerprints to equal the leader's.
7. **Flip.**
   - Do a CAS update of the alias. Wait until every live node's `ZkStateReader` sees the new
     aliases version (no `sleep(100)`).
   - The old collection **stays readOnly**, so a stale client fails loudly instead of losing
     writes. It is kept for rollback until an explicit `finalize` (or a TTL) deletes it.

### 4.2 Hermeticity properties this gives

- **Atomic visibility.** Readers see the old collection or the complete, verified new one, never
  a mix.
- **No silent loss.** Exact count and digest checks per shard before the flip. Every failure is
  fatal by default.
- **Crash-safe and idempotent.**
  - All intermediate state lives in job-scoped dirs and job-scoped ZK nodes, written with CAS.
  - A crashed orchestrator or a lost node means the job is resumed or cleanly aborted from its
    znode. The source is never modified apart from the readOnly flag, and abort clears that.
  - Leader failover during the build restarts only that shard's task, from a commit pinned on
    the new leader. Counts are still verified.
- **Exclusive.** One job per source, enforced with a CAS-created znode (a `create` that fails if
  the node exists), not a read-then-write.
- **Point-in-time.** Every shard is read from one pinned commit taken after the fence and a hard
  commit.
- **Reversible.** The old collection is untouched and readOnly until `finalize`, so rollback is
  one alias flip.

### 4.3 Why it should be fast (to be proven by benchmark)

| Today | Proposed |
|---|---|
| 1 thread (DIH, daemon) or 1 thread per request | T threads × every shard leader at once; every node busy |
| Quadratic `/select` paging | Sequential per-segment scan, block decompressed once |
| JSON/javabin serialized 3-5× per doc | Zero serialization; in-process objects |
| Analysis × RF | Analysis × 1; replicas get files |
| tlog write + version lookup + delete term per doc | None of them (standalone writer, fresh index) |
| Commit every 100×numShards docs | One commit per shard at the end |
| Leader waits for slowest replica per batch | No replica traffic until the build is done |

The expected ceiling is the cluster's total analysis throughput: about `cores × per-core
analysis rate`, minus a bounded merge tail. I will measure it on a realistic corpus before
claiming numbers. The remaining serial costs are the final merge (Lucene merges are
single-threaded per merge in 10.3, so we leave N segments rather than forceMerge to 1) and the
replica file copy (network-bound, sequential per file in IndexFetcher).

### 4.4 Fit with this repo

- A new module, `source/admin/fast-reindex` (auto-discovered by `settings.gradle.kts`).
  - **Shard-local builder** = custom CoreAdmin action `REINDEXCORE` (async, expensive pool),
    registered in `docker/solr.xml` under `<coreAdminHandlerActions>`.
  - **Orchestrator** = a request handler or container plugin that drives the phases and stores
    job state in ZK.
- **Tests.**
  - Unit: doc reconstruction (copyField drop, nested blocks, DV-as-stored, `_version_`), digest
    algebra (order-independent, merge-associative), range routing.
  - Integration: `SolrCloudExtension` needs a replicas option (it currently hard-codes RF=1).
  - Oracles in the repo's style: a reindexed collection must return byte-identical stored
    docs, identical query results, and identical facet counts versus a reference collection
    built through `/update`.
  - Fault injection: kill a task mid-build, fail one doc, lose a leader. In each case the source
    stays served and nothing partial becomes visible.

## 5. Open questions (these change the design)

1. **Source of truth.**
   - Is the reindex *from Solr's own stored/DV fields* (the model above, REINDEXCOLLECTION-like)?
   - Or *from an external system* such as a DB (DIH-like)?
   - If external, the shard-local read side is replaced by partitioned parallel extraction, while
     the write/verify/install/flip half stays the same.
2. **Writes during reindex.** Is a readOnly freeze for the duration acceptable, or must writes
   continue (buffer + replay)?
3. **Topology changes.** Same shard count and router, or resharding as part of reindex?
4. **Update processors.** Are there processors whose output is *not* stored, so they must re-run?
   The builder can run a configurable processor sub-chain locally.
5. **Replica types and storage.**
   - NRT, TLOG or PULL?
   - Is a shared `BackupRepository` (S3/GCS/NFS) available for `INSTALLSHARDDATA`, or is
     leader→replica copy preferred?
6. **Unrecoverable fields.** Does your production schema have indexed-only (not stored, not DV)
   fields that are not copyField targets?
