"""Creates products and orders on every cluster and fills prod with generated documents (once)."""
import datetime
import json
import os
import random
import time
import urllib.error
import urllib.request
from concurrent.futures import ThreadPoolExecutor

from solr import CLUSTERS, COLLECTIONS, count, get

PROD = CLUSTERS["prod"]
PARQUET_BUCKET = "http://s3:8333/demo"
SHARDS = 2
BATCH = 2000
SIZES = {"products": int(os.environ["PRODUCTS"]), "orders": int(os.environ["ORDERS"])}

BRANDS = [f"brand-{i:02d}" for i in range(40)]
CATEGORIES = ["shoes", "shirts", "books", "toys", "garden", "kitchen", "audio", "cameras"]
WORDS = ("running fast blue red light heavy smart classic modern vintage portable wireless "
         "compact premium durable organic quiet bright soft strong").split()
STATUSES = ["new", "paid", "shipped", "delivered", "returned"]
EPOCH = datetime.datetime(2025, 1, 1, tzinfo=datetime.timezone.utc)


def sentence(rng, words):
    return " ".join(rng.choice(WORDS) for _ in range(words))


def timestamp(rng):
    return (EPOCH + datetime.timedelta(minutes=rng.randrange(600_000))).strftime("%Y-%m-%dT%H:%M:%SZ")


def product(n, rng):
    return {
        "id": f"p{n:07d}",
        "name": f"{sentence(rng, 3)} {n}",
        "brand": rng.choice(BRANDS),
        "category": rng.choice(CATEGORIES),
        "price": round(rng.uniform(1, 999), 2),
        "stock": rng.randrange(0, 500),
        "rating": round(rng.uniform(0, 5), 3),
        "active": rng.random() > 0.2,
        "created": timestamp(rng),
        "tags": rng.sample(WORDS, rng.randrange(1, 5)),
        "description": sentence(rng, 25),
        "popularity": rng.randrange(0, 10_000),
    }


def order(n, rng):
    items = []
    for i in range(rng.randrange(1, 5)):
        item = {"id": f"o{n:07d}-i{i}", "doc_type": "item", "sku": f"sku-{rng.randrange(5000):05d}",
                "item_name": sentence(rng, 3), "qty": rng.randrange(1, 10), "price": round(rng.uniform(1, 300), 2)}
        if rng.random() < 0.3:
            item["discounts"] = [{"id": f"o{n:07d}-i{i}-d{d}", "doc_type": "discount", "code": f"SALE{rng.randrange(50)}",
                                  "amount": round(rng.uniform(1, 30), 2)} for d in range(rng.randrange(1, 3))]
        items.append(item)
    return {"id": f"o{n:07d}", "doc_type": "order", "customer": f"customer-{rng.randrange(20_000):05d}",
            "status": rng.choice(STATUSES), "total": round(sum(i["price"] * i["qty"] for i in items), 2),
            "created": timestamp(rng), "notes": sentence(rng, 12), "items": items}


BUILDERS = {"products": product, "orders": order}


def wait_for(base):
    while True:
        try:
            get(f"{base}/admin/collections", {"action": "LIST"})
            return
        except OSError:
            time.sleep(2)


def ensure_bucket():
    while True:
        try:
            urllib.request.urlopen(urllib.request.Request(PARQUET_BUCKET, method="PUT"), timeout=30).read()
            return
        except urllib.error.HTTPError as error:
            if error.code == 409:
                return
            raise
        except OSError:
            time.sleep(2)


def ensure_collection(base, name):
    if name not in get(f"{base}/admin/collections", {"action": "LIST"})["collections"]:
        get(f"{base}/admin/collections", {"action": "CREATE", "name": name, "collection.configName": name,
                                         "numShards": SHARDS, "replicationFactor": 1})


def post_batch(collection, start):
    rng = random.Random(start)
    build = BUILDERS[collection]
    documents = [build(n, rng) for n in range(start, min(start + BATCH, SIZES[collection]))]
    request = urllib.request.Request(f"{PROD}/{collection}/update", data=json.dumps(documents).encode(),
                                     headers={"Content-Type": "application/json"})
    urllib.request.urlopen(request, timeout=600).read()


def fill(collection):
    if count(PROD, collection, roots=True) >= SIZES[collection]:
        print(f"prod {collection}: already filled")
        return
    started = time.monotonic()
    with ThreadPoolExecutor(4) as pool:
        list(pool.map(lambda start: post_batch(collection, start), range(0, SIZES[collection], BATCH)))
    get(f"{PROD}/{collection}/update", {"commit": "true"})
    print(f"prod {collection}: {count(PROD, collection, roots=True):,} roots, {count(PROD, collection):,} docs "
          f"in {time.monotonic() - started:.0f}s")


ensure_bucket()
for base in CLUSTERS.values():
    wait_for(base)
    for name in COLLECTIONS:
        ensure_collection(base, name)
for name in COLLECTIONS:
    fill(name)
print("seed done")
