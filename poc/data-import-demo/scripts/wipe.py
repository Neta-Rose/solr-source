"""Deletes every document in products and orders of the given clusters. Usage: wipe.py control [version]"""
import json
import sys
import urllib.request

from solr import CLUSTERS, COLLECTIONS

DELETE_ALL = json.dumps({"delete": {"query": "*:*"}}).encode()

for cluster in sys.argv[1:]:
    for collection in COLLECTIONS:
        request = urllib.request.Request(f"{CLUSTERS[cluster]}/{collection}/update?commit=true", data=DELETE_ALL,
                                         headers={"Content-Type": "application/json"})
        urllib.request.urlopen(request, timeout=300).read()
    print(f"{cluster}: emptied")
