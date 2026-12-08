"""Publish a GitHub release and its eligible attachments to the Gitee mirror."""

import hashlib
import json
import os
import subprocess
import time
from urllib.error import HTTPError
from urllib.parse import quote
from urllib.request import Request, urlopen
from uuid import uuid4


GITHUB_REPO = "https://github.com/Flysky701/LimingjieDesktop"
GITEE_REPO = "https://gitee.com/flysky701/limingjie-desktop"
GITHUB_RELEASES = "https://api.github.com/repos/Flysky701/LimingjieDesktop/releases"
GITEE_RELEASES = "https://gitee.com/api/v5/repos/flysky701/limingjie-desktop/releases"
MAX_ATTACHMENT_BYTES = 100_000_000
USER_AGENT = "LimingjieDesktop-release-mirror"


def json_request(url, method="GET", *, headers=None, data=None, timeout=30):
    request = Request(
        url, data=data, method=method,
        headers={"User-Agent": USER_AGENT, "Accept": "application/json", **(headers or {})},
    )
    with urlopen(request, timeout=timeout) as response:
        return json.load(response)


def tag_refs(repository, tag):
    ref = f"refs/tags/{tag}"
    result = subprocess.run(
        ["git", "-c", "credential.helper=", "ls-remote", "--tags", repository + ".git", ref, ref + "^{}"],
        check=True, capture_output=True, text=True, timeout=30,
    )
    return {name: sha for sha, name in (line.split("\t") for line in result.stdout.splitlines())}


def wait_for_tag(tag):
    github_refs = tag_refs(GITHUB_REPO, tag)
    ref = f"refs/tags/{tag}"
    if ref not in github_refs:
        raise RuntimeError(f"GitHub tag is missing: {tag}")

    deadline = time.monotonic() + 600
    while tag_refs(GITEE_REPO, tag) != github_refs:
        if time.monotonic() >= deadline:
            raise RuntimeError(f"Gitee tag has not caught up: {tag}. Retry after the code mirror syncs.")
        print(f"Waiting for Gitee to mirror {tag}", flush=True)
        time.sleep(30)
    return github_refs.get(ref + "^{}", github_refs[ref])


def release_description(release):
    notes = (release.get("body") or "").rstrip()
    links = [f"[GitHub 原始发行版]({release['html_url']})"]
    for asset in release["assets"]:
        name = asset["name"].replace("[", r"\[").replace("]", r"\]")
        links.append(f"- [{name}](<{asset['browser_download_url']}>)")
    return "\n\n".join(filter(None, [notes, "\n".join(links)]))


def upsert_release(release, commit, token):
    tag = release["tag_name"]
    try:
        existing = json_request(f"{GITEE_RELEASES}/tags/{quote(tag, safe='')}")
    except HTTPError as error:
        if error.code != 404:
            raise
        existing = None

    fields = {
        "tag_name": tag,
        "name": release.get("name") or tag,
        "body": release_description(release),
        "prerelease": release["prerelease"],
    }
    if existing is not None and all(existing.get(key) == value for key, value in fields.items()):
        return existing["id"]

    if existing is None:
        fields["target_commitish"] = commit
        url, method = GITEE_RELEASES, "POST"
    else:
        url, method = f"{GITEE_RELEASES}/{existing['id']}", "PATCH"
    fields["access_token"] = token
    return json_request(
        url, method, headers={"Content-Type": "application/json"},
        data=json.dumps(fields, ensure_ascii=False).encode("utf-8"),
    )["id"]


def download_asset(asset):
    url = asset["browser_download_url"]
    if not url.startswith(GITHUB_REPO + "/releases/download/"):
        raise RuntimeError(f"Unexpected GitHub asset URL for {asset['name']}")
    with urlopen(Request(url, headers={"User-Agent": USER_AGENT}), timeout=120) as response:
        data = response.read(MAX_ATTACHMENT_BYTES + 1)
    if len(data) != asset["size"]:
        raise RuntimeError(f"GitHub download size mismatch: {asset['name']}")
    if asset.get("digest") and f"sha256:{hashlib.sha256(data).hexdigest()}" != asset["digest"]:
        raise RuntimeError(f"GitHub download checksum mismatch: {asset['name']}")
    return data


def attachment_body(prefix, data, suffix):
    yield prefix
    chunk_size = 256 * 1024
    progress_interval = 16 * 1024 * 1024
    for offset in range(0, len(data), chunk_size):
        end = min(offset + chunk_size, len(data))
        yield data[offset:end]
        if end % progress_interval == 0:
            print(f"Sent {end} of {len(data)} attachment bytes", flush=True)
    yield suffix


def upload_asset(url, asset, data, token):
    boundary = uuid4().hex
    name = asset["name"]
    if any(char in name for char in '\r\n"\\'):
        raise RuntimeError(f"Unsupported attachment name: {name!r}")
    prefix = (
        f'--{boundary}\r\nContent-Disposition: form-data; name="access_token"\r\n\r\n{token}\r\n'
        f'--{boundary}\r\nContent-Disposition: form-data; name="file"; filename="{name}"\r\n'
        'Content-Type: application/octet-stream\r\n\r\n'
    ).encode("utf-8")
    suffix = f"\r\n--{boundary}--\r\n".encode()
    print(f"Uploading {name} ({len(data)} bytes)", flush=True)
    try:
        json_request(
            url, "POST", timeout=120,
            headers={
                "Content-Type": f"multipart/form-data; boundary={boundary}",
                "Content-Length": str(len(prefix) + len(data) + len(suffix)),
            },
            data=attachment_body(prefix, data, suffix),
        )
    except HTTPError as error:
        if error.code == 413:
            print(f"Gitee attachment limit reached for {name}. GitHub download link is available.")
            return
        raise
    print(f"Uploaded {name} ({len(data)} bytes)")


def sync_assets(release_id, assets, token):
    url = f"{GITEE_RELEASES}/{release_id}/attach_files"
    attachments = {
        entry.get("name") or entry.get("file_name"): entry for entry in json_request(url)
    }
    for asset in sorted(assets, key=lambda item: item["size"]):
        name, size = asset["name"], asset["size"]
        if size > MAX_ATTACHMENT_BYTES:
            print(f"Using the GitHub download link for {name} ({size} bytes)")
        elif name in attachments:
            existing_size = attachments[name].get("size")
            if isinstance(existing_size, int) and size != existing_size:
                raise RuntimeError(f"Existing Gitee attachment differs in size: {name}")
            print(f"Attachment already present: {name}")
        else:
            upload_asset(url, asset, download_asset(asset), token)


def main():
    tag = os.environ["RELEASE_TAG"]
    token = os.environ.get("GITEE_RELEASE_TOKEN")
    if not token:
        raise SystemExit("Set the GITEE_RELEASE_TOKEN GitHub Actions secret before mirroring releases.")
    release = json_request(
        f"{GITHUB_RELEASES}/tags/{quote(tag, safe='')}",
        headers={"Authorization": f"Bearer {os.environ['GITHUB_TOKEN']}"},
    )
    if release["draft"] or release["tag_name"] != tag:
        raise SystemExit("Only the requested published GitHub release can be mirrored.")

    commit = wait_for_tag(tag)
    release_id = upsert_release(release, commit, token)
    sync_assets(release_id, release["assets"], token)
    print(f"Gitee release: {GITEE_REPO}/releases/tag/{quote(tag, safe='')}")


if __name__ == "__main__":
    main()
