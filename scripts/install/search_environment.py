import json
import posixpath
import tarfile
import zipfile
from pathlib import PurePosixPath


def acquire_search(setup, root, download):
    search = json.loads((setup / "search-environment.json").read_text())
    records = [search["source"]]
    for architecture in search["architectures"].values():
        records.extend([architecture["python"], *architecture["wheels"]])
    for entry in records:
        target = root / entry["path"]
        if not target.resolve().is_relative_to((root / "build/dependencies").resolve()):
            raise ValueError("Search dependencies must be under build/dependencies")
        download(entry["url"], target, entry["sha256"])
    return search


def bundle_search(files, search, abi, checked, merge):
    architecture = search["architectures"][abi]
    with tarfile.open(checked(architecture["python"])) as archive:
        merge(files, archive, "opt/search/")
    with tarfile.open(checked(search["source"])) as archive:
        for entry in archive:
            relative = PurePosixPath(entry.name).parts[1:]
            if not relative or not entry.isfile():
                continue
            name = "/".join(relative)
            if relative[0] == "searx":
                target = "opt/search/site-packages/" + name
            elif name in ("LICENSE", "AUTHORS.rst"):
                target = "opt/search/licenses/" + name
            else:
                continue
            files[target] = ("file", 0o644, archive.extractfile(entry).read())
    revision = search["source"]["revision"]
    frozen = (
        f'VERSION_STRING = VERSION_TAG = DOCKER_TAG = "{revision}"\n'
        'GIT_URL = "https://github.com/searxng/searxng"\n'
        'GIT_BRANCH = "master"\n'
    )
    files["opt/search/site-packages/searx/version_frozen.py"] = ("file", 0o644, frozen.encode())
    for wheel in architecture["wheels"]:
        with zipfile.ZipFile(checked(wheel)) as archive:
            for entry in archive.infolist():
                name = posixpath.normpath(entry.filename)
                if name.startswith(("/", "../")) or name == "..":
                    raise ValueError("Unsafe search dependency path")
                if entry.is_dir():
                    continue
                payload = archive.read(entry)
                mode = 0o755 if payload.startswith(b"\x7fELF") else 0o644
                files["opt/search/site-packages/" + name] = ("file", mode, payload)
