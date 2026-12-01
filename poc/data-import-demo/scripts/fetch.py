import os
import pathlib
import shutil
import subprocess
import sys
import tempfile
import urllib.request

DUCKDB_VERSION = os.environ["DUCKDB_VERSION"]
LEGACY_DIH_VERSION = os.environ["LEGACY_DIH_VERSION"]
LEGACY_DIH_URL = (f"https://github.com/SearchScale/dataimporthandler/releases/download/v{LEGACY_DIH_VERSION}/"
                  f"data-import-handler-{LEGACY_DIH_VERSION}.jar")

httpfs = pathlib.Path("/extensions") / f"v{DUCKDB_VERSION}" / "linux_amd64" / "httpfs.duckdb_extension"
if not httpfs.exists():
    with tempfile.TemporaryDirectory() as download:
        subprocess.run([sys.executable, "-m", "pip", "install", "--quiet", "--no-deps", "--target", download,
                        f"duckdb-extension-httpfs=={DUCKDB_VERSION}"], check=True)
        httpfs.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy(next(pathlib.Path(download).rglob("httpfs.duckdb_extension")), httpfs)
print(f"duckdb httpfs extension: {httpfs}")

legacy_dih = pathlib.Path("/legacy-dih") / f"data-import-handler-{LEGACY_DIH_VERSION}.jar"
if not legacy_dih.exists():
    for old in legacy_dih.parent.glob("*.jar"):
        old.unlink()
    urllib.request.urlretrieve(LEGACY_DIH_URL, legacy_dih)
print(f"legacy DIH: {legacy_dih}")

subprocess.run(["chmod", "-R", "a+rX", "/extensions", "/legacy-dih"], check=True)
