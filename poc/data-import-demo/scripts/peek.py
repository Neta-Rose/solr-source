"""Runs SQL over the exported Parquet files. Usage: peek.py "SELECT count(*) FROM read_parquet('s3://demo/products/*/*/*.parquet')" """
import sys

import duckdb
import yaml

SETTINGS = "/root/.config/solradm/settings.yaml"

connection = duckdb.connect()
with open(SETTINGS) as settings:
    for statement in yaml.safe_load(settings)["parquet"]["duckdb_init"]:
        connection.execute(statement)
connection.sql(sys.argv[1]).show(max_rows=50)
