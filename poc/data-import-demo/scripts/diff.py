"""Compares every root document (children included) on the given clusters with prod. Usage: diff.py control [version]"""
import sys

from solr import CLUSTERS, COLLECTIONS, ROOTS_ONLY, count, get

SYSTEM_FIELDS = {"_version_", "_root_", "_nest_path_", "_nest_parent_"}
PAGE = 1000
SHOWN_DIFFERENCES = 3


def canonical(value):
    if isinstance(value, dict):
        return dict(sorted((k, canonical(v)) for k, v in value.items() if k not in SYSTEM_FIELDS))
    if isinstance(value, list):
        values = [canonical(v) for v in value]
        if values and all(isinstance(v, dict) and "id" in v for v in values):
            values.sort(key=lambda v: v["id"])
        return values
    return value


def show(doc_id, target, prod):
    print(f"    {doc_id}:")
    for field in sorted(set(target) | set(prod)):
        if target.get(field) != prod.get(field):
            print(f"      {field}: target={target.get(field, '<missing>')!r:.120} prod={prod.get(field, '<missing>')!r:.120}")


def compare(cluster, collection):
    nested = COLLECTIONS[collection]
    target, prod = CLUSTERS[cluster], CLUSTERS["prod"]
    params = {"q": "*:*", "rows": PAGE, "fl": "*,[child limit=-1]" if nested else "*"}
    roots = [ROOTS_ONLY] if nested else []
    checked = missing = different = 0
    cursor = "*"
    while True:
        page = get(f"{target}/{collection}/select", {**params, "fq": roots, "sort": "id asc", "cursorMark": cursor})
        documents = {d["id"]: canonical(d) for d in page["response"]["docs"]}
        if documents:
            ids = "{!terms f=id}" + ",".join(documents)
            found = {d["id"]: canonical(d) for d in
                     get(f"{prod}/{collection}/select", {**params, "fq": [ids, *roots]})["response"]["docs"]}
            for doc_id, document in documents.items():
                checked += 1
                if doc_id not in found:
                    missing += 1
                elif document != found[doc_id]:
                    different += 1
                    if different <= SHOWN_DIFFERENCES:
                        show(doc_id, document, found[doc_id])
        if page["nextCursorMark"] == cursor:
            break
        cursor = page["nextCursorMark"]
    identical = checked - missing - different
    ok = missing == 0 and different == 0 and checked > 0
    print(f"  {'OK  ' if ok else 'DIFF'} {cluster}/{collection}: {checked:,} roots ({count(target, collection):,} docs) | "
          f"prod has {count(prod, collection, roots=True):,} roots ({count(prod, collection):,} docs) | "
          f"identical {identical:,}, not in prod {missing:,}, different {different:,}")
    return ok


if __name__ == "__main__":
    results = [compare(cluster, collection) for cluster in sys.argv[1:] for collection in COLLECTIONS]
    sys.exit(0 if all(results) else 1)
