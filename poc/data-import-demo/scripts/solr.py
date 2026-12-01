import json
import urllib.parse
import urllib.request

CLUSTERS = {
    "prod": "http://solr-prod:8983/solr",
    "control": "http://solr-control:8983/solr",
    "version": "http://solr-version:8983/solr",
}
COLLECTIONS = {"products": False, "orders": True}
ROOTS_ONLY = "-_nest_path_:*"


def get(url, params):
    body = urllib.parse.urlencode({**params, "wt": "json"}, doseq=True).encode()
    with urllib.request.urlopen(urllib.request.Request(url, data=body), timeout=900) as response:
        return json.load(response)


def count(base, collection, roots=False):
    params = {"q": "*:*", "rows": 0}
    if roots and COLLECTIONS[collection]:
        params["fq"] = ROOTS_ONLY
    return get(f"{base}/{collection}/select", params)["response"]["numFound"]
